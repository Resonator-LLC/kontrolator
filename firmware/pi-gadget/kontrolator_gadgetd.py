#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (C) 2026 Resonator LLC and contributors.
"""kontrolator pi-gadget daemon.

One process owns /dev/hidg* and serves two front-ends that speak the identical
CH9329 frame contract (docs/ble-protocol.md, Addenda A and C):

  * TCP  : port 8329, bidirectional, GET_INFO/RESET answered inline.
  * BLE  : BlueZ GATT peripheral, control service 4b564d00-...
           frames char (write / write-without-response),
           status char (read / notify), responses char (notify).

Safety rule (C.1 item 9): a drop of ANY control link releases all keys and
mouse buttons, whether or not a RESET frame arrived.

  /dev/hidg0  keyboard          (report ID 1)
  /dev/hidg1  mouse (ID 2) + absolute pointer (ID 3)

Usage: kontrolator_gadgetd.py [--bind 0.0.0.0] [--port 8329]
                              [--kbd /dev/hidg0] [--mouse /dev/hidg1]
                              [--no-ble] [--adapter hci0]
"""
from __future__ import annotations

import argparse
import asyncio
import os
import select
import subprocess
import sys
import time

HDR = b"\x57\xab"
CMD_GET_INFO, CMD_KB, CMD_MOUSE_ABS, CMD_MOUSE_REL, CMD_RESET = 0x01, 0x02, 0x04, 0x05, 0x0F
RID_KB, RID_MOUSE, RID_ABS = 1, 2, 3

# A short, bounded record of what was relayed, for the panel's log view. Kept in
# memory and flushed to tmpfs at most twice a second, so it costs the hot path
# nothing and never grows.
RECENT_PATH = "/run/kontrolator-recent.log"
RECENT_MAX = 14
_USAGE_NAMES = {0x28: "enter", 0x29: "esc", 0x2A: "bksp", 0x2B: "tab", 0x2C: "space",
                0x39: "caps", 0x4F: "right", 0x50: "left", 0x51: "down", 0x52: "up"}
_MOD_NAMES = ["ctrl", "shift", "alt", "gui", "ctrl", "shift", "alt", "gui"]


def key_name(usage: int) -> str:
    if 0x04 <= usage <= 0x1D:
        return chr(ord("a") + usage - 0x04)
    if 0x1E <= usage <= 0x26:
        return chr(ord("1") + usage - 0x1E)
    if usage == 0x27:
        return "0"
    if 0x3A <= usage <= 0x45:
        return f"F{usage - 0x39}"
    return _USAGE_NAMES.get(usage, f"0x{usage:02x}")


def describe_keyboard(data: bytes) -> str:
    mods = [n for i, n in enumerate(_MOD_NAMES) if data[0] & (1 << i)]
    keys = [key_name(u) for u in data[2:8] if u]
    if not mods and not keys:
        return "release"
    return "+".join(dict.fromkeys(mods) | dict.fromkeys(keys)) if (mods and keys) else \
           "+".join(mods + keys)

# Addendum C.3: release held state after this long without a refreshing frame.
HELD_STATE_TIMEOUT = 3.0

# How long to wait for a busy HID endpoint before queueing the report.
WRITE_WAIT = 0.05

# Status bitfield (spec Status characteristic)
ST_TARGET_UP, ST_NUM, ST_CAPS, ST_SCROLL = 0x01, 0x02, 0x04, 0x08
ST_ABS_DEGRADED, ST_LAST_INVALID = 0x40, 0x80

BLUEZ = "org.bluez"
SVC_UUID = "4b564d00-6b76-6d5f-6b6e-74726c723031"
FRAMES_UUID = "4b564d01-6b76-6d5f-6b6e-74726c723031"
STATUS_UUID = "4b564d02-6b76-6d5f-6b6e-74726c723031"
RESP_UUID = "4b564d03-6b76-6d5f-6b6e-74726c723031"
# Free-text note from the connected central, shown on the panel's thinking tab.
# Outside the CH9329 frame contract on purpose: it is UTF-8, not HID.
NOTE_UUID = "4b564d04-6b76-6d5f-6b6e-74726c723031"
NOTE_PATH = "/opt/kontrolator/thinking.txt"
NOTE_MAX = 240

# Addendum G: self-describing settings in RDF. The tentacle publishes what it
# has; the app renders whatever it is told, so new hardware needs no app change.
CFG_REQ_UUID = "4b564d05-6b76-6d5f-6b6e-74726c723031"
CFG_DATA_UUID = "4b564d06-6b76-6d5f-6b6e-74726c723031"
KTR = "https://kontrolator.dev/ns#"
VERSION_PATH = "/etc/kontrolator-version"
APP_PATH = "/com/kontrolator/gatt"
AGENT_PATH = "/com/kontrolator/agent"
# Pairing hand-off to the display service, which owns the panel. A file pair is
# used rather than drawing from here, because two processes on one SPI bus
# produce garbage and the display already serialises every draw.
PAIRING_ASK = "/run/kontrolator-pairing.json"
PAIRING_ANSWER = "/run/kontrolator-pairing-answer"
PAIRING_TIMEOUT = 30.0
# Per-unit access code for the config characteristics. BlueZ generates pairing
# passkeys itself and offers no supported way to pin a fixed one, so the
# device's own code is enforced ABOVE the link instead of inside it. That also
# makes it portable: btstack and the Flipper's stack need no special support.
PASSKEY_PATH = "/opt/kontrolator/passkey"


def default_passkey() -> str:
    """Six digits derived from this unit's Bluetooth address.

    Per-unit, not a global constant: a single code baked into open firmware is
    public the day the source is, and gives no protection at all.
    """
    import hashlib
    mac = ""
    for line in _sh(["bluetoothctl", "show"]).splitlines():
        if "Controller" in line:
            mac = line.split()[1]
            break
    if not mac:
        try:
            with open("/proc/cpuinfo") as f:
                for line in f:
                    if line.startswith("Serial"):
                        mac = line.split(":", 1)[1].strip()
        except OSError:
            pass
    digest = hashlib.sha256(("kontrolator/" + (mac or "unknown")).encode()).digest()
    return f"{int.from_bytes(digest[:4], 'big') % 1000000:06d}"


def passkey_matches(offered: str) -> bool:
    """Compare against the owner's code if one is set, else the derived default."""
    import hashlib
    import hmac
    try:
        with open(PASSKEY_PATH) as f:
            stored = f.read().strip()
    except OSError:
        stored = ""
    expected = stored or hashlib.sha256(default_passkey().encode()).hexdigest()
    got = hashlib.sha256(offered.strip().encode()).hexdigest()
    return hmac.compare_digest(expected, got)


def set_passkey(new: str) -> str:
    digits = "".join(c for c in new if c.isdigit())
    if len(digits) < 6:
        return "passkey must be at least 6 digits"
    import hashlib
    try:
        with open(PASSKEY_PATH, "w") as f:
            f.write(hashlib.sha256(digits.encode()).hexdigest() + "\n")
        os.chmod(PASSKEY_PATH, 0o600)
    except OSError as e:
        return f"could not store passkey: {e}"
    return "passkey changed"


def display_present() -> bool:
    """Whether this board has the optional e-paper panel fitted."""
    return any(os.path.exists(f"/dev/spidev0.{n}") for n in (0, 1))


def ask_user_to_confirm(passkey: int, device: str) -> bool:
    """Show a passkey on the panel and wait for a touch.

    Returns True only on an explicit confirmation. A timeout is a refusal:
    pairing that nobody acknowledged must not succeed.
    """
    import json
    try:
        os.unlink(PAIRING_ANSWER)
    except OSError:
        pass
    try:
        with open(PAIRING_ASK, "w") as f:
            json.dump({"passkey": f"{passkey:06d}", "device": device,
                       "expires": time.time() + PAIRING_TIMEOUT}, f)
    except OSError as e:
        log(f"cannot ask the display to confirm pairing: {e}")
        return False

    deadline = time.time() + PAIRING_TIMEOUT
    try:
        while time.time() < deadline:
            try:
                with open(PAIRING_ANSWER) as f:
                    answer = f.read().strip()
                if answer:
                    log(f"pairing {'confirmed' if answer == 'yes' else 'refused'} at the panel")
                    return answer == "yes"
            except OSError:
                pass
            time.sleep(0.25)
        log("pairing timed out with no confirmation at the panel")
        return False
    finally:
        for path in (PAIRING_ASK, PAIRING_ANSWER):
            try:
                os.unlink(path)
            except OSError:
                pass
ADV_PATH = "/com/kontrolator/adv0"


TRACE = False          # toggled at runtime with SIGUSR1, no restart needed


def log(msg: str) -> None:
    t = time.time()
    stamp = time.strftime("%H:%M:%S", time.localtime(t)) + f".{int((t % 1) * 1000):03d}"
    print(stamp, msg, file=sys.stderr, flush=True)


def trace(msg: str) -> None:
    if TRACE:
        log(msg)


def _toggle_trace(signum, frame) -> None:
    global TRACE
    TRACE = not TRACE
    log(f"trace {'ON' if TRACE else 'OFF'}")


def frame(cmd: int, data: bytes = b"") -> bytes:
    body = HDR + bytes([0x00, cmd, len(data)]) + data
    return body + bytes([sum(body) & 0xFF])


class Stats:
    ok = bad = dropped = 0
    notes_invalid = 0


def _sh(cmd: list[str], timeout: float = 12.0) -> str:
    """Run a helper command. Only the expected failures are swallowed: a broad
    except here once turned a missing import into empty settings, silently."""
    try:
        r = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
        return r.stdout.strip()
    except (OSError, subprocess.SubprocessError) as e:
        log(f"helper {cmd[0]} failed: {e}")
        return ""


class Settings:
    """The tentacle's own description of itself, and the ability to change it.

    Values are published as Turtle so the document drops straight into a
    resonator store. Secrets are WRITE-ONLY (Addendum G): a password is never
    published back, only the fact that one is set.
    """

    pending: dict[str, str] = {}

    @staticmethod
    def wifi_current() -> str:
        for line in _sh(["nmcli", "-t", "-f", "active,ssid", "dev", "wifi"]).splitlines():
            if line.startswith("yes:"):
                return line.split(":", 1)[1]
        return ""

    @staticmethod
    def wifi_available() -> bool:
        return bool(_sh(["nmcli", "-t", "-f", "device,type", "dev"]).count("wifi"))

    @staticmethod
    def ble_name() -> str:
        """What a phone actually sees: the adapter alias, not the hostname."""
        for line in _sh(["bluetoothctl", "show"]).splitlines():
            if "Alias:" in line:
                return line.split("Alias:", 1)[1].strip()
        return ""

    @staticmethod
    def version() -> str:
        try:
            with open(VERSION_PATH) as f:
                return f.read().strip()
        except OSError:
            return "dev"

    @classmethod
    def turtle(cls, hid) -> str:
        """The whole description: what this tentacle is and what can be set."""
        def lit(v: str) -> str:
            return '"' + v.replace("\\", "\\\\").replace('"', '\\"') + '"'

        rows = [
            "@prefix ktr: <" + KTR + "> .",
            "@prefix xsd: <http://www.w3.org/2001/XMLSchema#> .",
            "",
            "<urn:kontrolator:tentacle> a ktr:Tentacle ;",
            f"    ktr:model {lit('pi-gadget')} ;",
            f"    ktr:version {lit(cls.version())} ;",
            f"    ktr:targetConnected {'true' if hid.configured() else 'false'} ;",
        ]
        settings = []
        if cls.wifi_available():
            # A tentacle without Wi-Fi simply omits these, and the app shows
            # nothing: no capability flags and no version negotiation needed.
            settings.append(
                f"    [ ktr:key {lit('wifi.ssid')} ; ktr:label {lit('Wi-Fi network')} ;\n"
                f"      ktr:type xsd:string ; ktr:writable true ;\n"
                f"      ktr:value {lit(cls.wifi_current())} ]")
            settings.append(
                f"    [ ktr:key {lit('wifi.psk')} ; ktr:label {lit('Wi-Fi password')} ;\n"
                f"      ktr:type xsd:string ; ktr:writable true ; ktr:secret true ]")
        settings.append(
            f"    [ ktr:key {lit('pairing.passkey')} ; ktr:label {lit('Access code')} ;\n"
            f"      ktr:type xsd:string ; ktr:writable true ; ktr:secret true ]")
        settings.append(
            f"    [ ktr:key {lit('ble.name')} ; ktr:label {lit('Bluetooth name')} ;\n"
            f"      ktr:type xsd:string ; ktr:writable false ;\n"
            f"      ktr:value {lit(cls.ble_name())} ]")
        if settings:
            rows.append("    ktr:setting\n" + " ,\n".join(settings) + " ;")
        rows[-1] = rows[-1].rstrip(" ;") + " ."
        return "\n".join(rows) + "\n"

    @classmethod
    def set(cls, key: str, value: str) -> str:
        if key not in ("wifi.ssid", "wifi.psk"):
            return f"unknown or read-only setting: {key}"
        cls.pending[key] = value
        shown = "(secret)" if key.endswith("psk") else value
        return f"pending {key}={shown}"

    @classmethod
    def apply(cls) -> str:
        ssid = cls.pending.pop("wifi.ssid", "")
        psk = cls.pending.pop("wifi.psk", "")
        if not ssid:
            return "nothing to apply: no wifi.ssid set"
        cmd = ["nmcli", "device", "wifi", "connect", ssid]
        if psk:
            cmd += ["password", psk]
        out = _sh(cmd, timeout=45)
        ok = "successfully activated" in out.lower()
        log(f"wifi apply for {ssid!r}: {'ok' if ok else out[:120]}")
        return ("connected to " + ssid) if ok else ("failed: " + out[:160])


class Recent:
    """Ring of recent activity, flushed to tmpfs for the display to read."""

    items: list[str] = []
    dirty = False
    last_flush = 0.0

    @classmethod
    def add(cls, text: str) -> None:
        cls.items.append(f"{time.strftime('%H:%M:%S')} {text}")
        del cls.items[:-RECENT_MAX]
        cls.dirty = True

    @classmethod
    def flush(cls, now: float) -> None:
        if not cls.dirty or now - cls.last_flush < 0.5:
            return
        try:
            tmp = RECENT_PATH + ".tmp"
            with open(tmp, "w") as f:
                f.write("\n".join(cls.items) + "\n")
            os.replace(tmp, RECENT_PATH)
        except OSError:
            pass
        cls.dirty, cls.last_flush = False, now


class HidSink:
    """Owns the HID gadget devices and the state that must be released on a drop."""

    def __init__(self, kbd_path: str, mouse_path: str):
        self.kbd_path, self.mouse_path = kbd_path, mouse_path
        self.kbd = self.mouse = None
        self.leds = 0
        self._pending = {}       # reports that could not be written yet
        self.keys_held = False
        self.buttons_held = False
        self.held_since = None   # monotonic time of the last frame while held
        self.on_status_change = None  # set by the daemon

    # -- device plumbing -------------------------------------------------
    def _open(self, path: str):
        try:
            return os.open(path, os.O_RDWR | os.O_NONBLOCK)
        except OSError as e:
            log(f"open {path}: {e}")
            return None

    def configured(self) -> bool:
        try:
            udc = os.listdir("/sys/class/udc")[0]
            with open(f"/sys/class/udc/{udc}/state") as f:
                return f.read().strip() == "configured"
        except (OSError, IndexError):
            return False

    def _write(self, which: str, report: bytes, wait: float = WRITE_WAIT) -> bool:
        """Write one HID report, waiting briefly for the endpoint to drain.

        A key-up must never be dropped. Two frames can arrive in the same
        millisecond, and f_hid queues only a report or two, so the second write
        gets EAGAIN; the host drains at its polling interval, a few milliseconds
        away. A report that still cannot be written is queued for retry rather
        than discarded, and the caller is told it did not land.
        """
        fd = getattr(self, which)
        if fd is None:
            fd = self._open(self.kbd_path if which == "kbd" else self.mouse_path)
            setattr(self, which, fd)
            if fd is None:
                self._pending[which] = report
                return False
        deadline = time.monotonic() + wait
        while True:
            try:
                os.write(fd, report)
                self._pending.pop(which, None)
                trace(f"HID -> {'hidg0/kbd' if which == 'kbd' else 'hidg1/mouse'} "
                      f"{len(report)}B {report.hex(' ')}")
                return True
            except BlockingIOError:
                if time.monotonic() >= deadline:
                    self._pending[which] = report
                    log(f"{which} endpoint busy, report queued for retry: {report.hex(' ')}")
                    return False
                select.select([], [fd], [], 0.002)
            except OSError as e:
                log(f"write {which}: {e}; reopening")
                try:
                    os.close(fd)
                except OSError:
                    pass
                setattr(self, which, None)
                self._pending[which] = report
                return False

    def flush_pending(self) -> None:
        """Retry reports the endpoint could not take. Called from the main loop."""
        for which, report in list(self._pending.items()):
            fd = getattr(self, which)
            if fd is None:
                continue
            try:
                os.write(fd, report)
                self._pending.pop(which, None)
                trace(f"HID retry -> {which} {report.hex(' ')}")
                if which == "kbd":
                    self.keys_held = any(report[1:])
                else:
                    self.buttons_held = bool(report[1] & 0x1F)
                self.touch()
            except (BlockingIOError, OSError):
                pass

    # -- reports ---------------------------------------------------------
    def keyboard(self, rep8: bytes) -> bool:
        ok = self._write("kbd", bytes([RID_KB]) + rep8)
        # Held state follows what actually reached the host: a release that did
        # not land must leave the watchdog armed so it retries.
        if ok:
            self.keys_held = any(rep8)
        elif any(rep8):
            self.keys_held = True
        self.touch()
        return ok

    def mouse_rel(self, buttons: int, dx: int, dy: int, wheel: int) -> bool:
        ok = self._write("mouse", bytes([RID_MOUSE, buttons & 0x1F,
                                         dx & 0xFF, dy & 0xFF, wheel & 0xFF]))
        if ok or buttons:
            self.buttons_held = bool(buttons)
        self.touch()
        return ok

    def mouse_abs(self, buttons: int, x: int, y: int, wheel: int) -> bool:
        ok = self._write("mouse", bytes([RID_ABS, buttons & 0x1F,
                                         x & 0xFF, x >> 8, y & 0xFF, y >> 8,
                                         wheel & 0xFF]))
        if ok or buttons:
            self.buttons_held = bool(buttons)
        self.touch()
        return ok

    def touch(self) -> None:
        """Mark held state as fresh (Addendum C.3). Armed only while something is held."""
        self.held_since = time.monotonic() if (self.keys_held or self.buttons_held) else None

    def watchdog_expired(self, timeout: float = HELD_STATE_TIMEOUT) -> bool:
        """True when something is held and no valid frame refreshed it in time.

        Clients re-send held state every second, so silence past the timeout means
        the link died without BlueZ having noticed yet.
        """
        if self.held_since is None:
            return False
        return (time.monotonic() - self.held_since) > timeout

    def release_all(self, reason: str = "") -> None:
        if self.keys_held or self.buttons_held:
            log(f"release-all ({reason})")
        self.keyboard(bytes(8))
        self.mouse_rel(0, 0, 0, 0)
        self.held_since = None

    # -- host output reports (lock LEDs) ---------------------------------
    def poll_leds(self) -> None:
        if self.kbd is None:
            return
        try:
            data = os.read(self.kbd, 8)
        except (BlockingIOError, OSError):
            return
        if not data:
            return
        leds = data[-1]
        if leds != self.leds:
            self.leds = leds
            if self.on_status_change:
                self.on_status_change()

    def status_byte(self, last_invalid: bool) -> int:
        s = ST_TARGET_UP if self.configured() else 0
        if self.leds & 0x01:
            s |= ST_NUM
        if self.leds & 0x02:
            s |= ST_CAPS
        if self.leds & 0x04:
            s |= ST_SCROLL
        if last_invalid:
            s |= ST_LAST_INVALID
        return s


class Session:
    """Per-link parser state. One per TCP client and one per BLE central."""

    def __init__(self, daemon: "Daemon", name: str, reply):
        self.d, self.name, self.reply = daemon, name, reply
        self.buf = b""
        self.last_invalid = False

    def feed(self, data: bytes) -> None:
        self.buf += data
        self.buf = self._parse(self.buf)

    def _parse(self, buf: bytes) -> bytes:
        i, n, any_bad = 0, len(buf), False
        while i < n:
            j = buf.find(HDR, i)
            if j < 0:
                # keep a trailing 0x57 that might start the next frame
                return buf[-1:] if n and buf[-1] == 0x57 else b""
            if j > i:
                any_bad = True
                Stats.bad += 1
            i = j
            if i + 5 > n:
                break
            addr, cmd, ln = buf[i + 2], buf[i + 3], buf[i + 4]
            total = 5 + ln + 1
            if i + total > n:
                break
            if addr != 0 or (sum(buf[i:i + total - 1]) & 0xFF) != buf[i + total - 1]:
                any_bad = True
                Stats.bad += 1
                i += 2
                continue
            self.d.handle_frame(cmd, bytes(buf[i + 5:i + 5 + ln]), self.reply)
            i += total
        if any_bad != self.last_invalid:
            self.last_invalid = any_bad
            self.d.publish_status()
        return buf[i:]


class Daemon:
    def __init__(self, hid: HidSink):
        self.hid = hid
        self.sessions: set[Session] = set()
        self.status_notifiers = []      # callables(bytes)
        self.last_status = None
        self.mgmt_adv = None
        hid.on_status_change = self.publish_status

    # -- frame dispatch ---------------------------------------------------
    def handle_frame(self, cmd: int, data: bytes, reply) -> None:
        h = self.hid
        if cmd == CMD_KB:
            if len(data) != 8:
                Stats.dropped += 1
                return
            h.keyboard(data)
            Recent.add(f"key {describe_keyboard(data)}")
        elif cmd == CMD_MOUSE_ABS:
            if len(data) != 7 or data[0] != 0x02:
                Stats.dropped += 1
                return
            x = min(data[2] | (data[3] << 8), 4095) * 8
            y = min(data[4] | (data[5] << 8), 4095) * 8
            h.mouse_abs(data[1], x, y, data[6])
            Recent.add(f"mouse abs {x // 8},{y // 8}" + (" btn" if data[1] else ""))
        elif cmd == CMD_MOUSE_REL:
            if len(data) != 5 or data[0] != 0x01:
                Stats.dropped += 1
                return
            h.mouse_rel(data[1], data[2], data[3], data[4])
            dx = data[2] - 256 if data[2] > 127 else data[2]
            dy = data[3] - 256 if data[3] > 127 else data[3]
            Recent.add(f"mouse {dx:+d},{dy:+d}" + (" btn" if data[1] else ""))
        elif cmd == CMD_RESET:
            h.release_all("RESET frame")
            Recent.add("reset")
            reply(frame(CMD_RESET | 0x80, b"\x00"))
        elif cmd == CMD_GET_INFO:
            info = bytes([0x30, 1 if h.configured() else 0, h.leds & 0x07, 0, 0, 0, 0, 0])
            reply(frame(CMD_GET_INFO | 0x80, info))
        else:
            Stats.dropped += 1
            return
        h.touch()          # any valid frame refreshes held state (Addendum C.3)
        Stats.ok += 1

    # -- status -----------------------------------------------------------
    def status_value(self) -> bytes:
        invalid = any(s.last_invalid for s in self.sessions)
        return bytes([self.hid.status_byte(invalid)])

    def publish_status(self) -> None:
        v = self.status_value()
        if v == self.last_status:
            return
        self.last_status = v
        for notify in self.status_notifiers:
            try:
                notify(v)
            except Exception as e:  # a dead subscriber must not kill the daemon
                log(f"status notify failed: {e}")

    def link_gone(self, session: Session, why: str) -> None:
        self.sessions.discard(session)
        self.hid.release_all(why)
        self.publish_status()


# ---------------------------------------------------------------------------
# TCP front-end
# ---------------------------------------------------------------------------
async def tcp_server(d: Daemon, bind: str, port: int):
    async def handle(reader: asyncio.StreamReader, writer: asyncio.StreamWriter):
        peer = writer.get_extra_info("peername")
        def reply(b: bytes):
            try:
                writer.write(b)
            except Exception:
                pass
        sess = Session(d, f"tcp{peer}", reply)
        d.sessions.add(sess)
        log(f"tcp client {peer}")
        try:
            while True:
                data = await reader.read(4096)
                if not data:
                    break
                trace(f"TCP WRITE <- {peer} {len(data)}B {data.hex(' ')}")
                sess.feed(data)
                await writer.drain()
        except (ConnectionError, asyncio.IncompleteReadError):
            pass
        finally:
            d.link_gone(sess, f"tcp {peer} closed")
            try:
                writer.close()
            except Exception:
                pass

    srv = await asyncio.start_server(handle, bind, port)
    log(f"tcp listening on {bind}:{port}")
    return srv



# ---------------------------------------------------------------------------
# Advertising via the kernel management socket.
#
# Why this exists: on this board (BCM43438, no LE Extended Advertising)
# bluetoothd drives advertising through Add Extended Advertising Parameters /
# Data, and the kernel rejects the Data command with Invalid Parameters no
# matter what we put in it -- an empty advertisement, a bare service UUID, and
# a four-character name all fail identically, so it is not the 31-byte budget.
# The legacy Add Advertising command accepts the very same payload, so we drive
# it ourselves and leave GATT to BlueZ. See BLE-STATUS.md.
# ---------------------------------------------------------------------------
HCI_CHANNEL_CONTROL = 3
HCI_DEV_NONE = 0xFFFF
MGMT_OP_SET_CONNECTABLE = 0x0007
MGMT_OP_SET_BONDABLE = 0x0009
MGMT_OP_ADD_ADVERTISING = 0x003E
MGMT_OP_REMOVE_ADVERTISING = 0x003F
MGMT_EV_CMD_COMPLETE = 0x0001
MGMT_EV_CMD_STATUS = 0x0002
MGMT_ADV_FLAG_CONNECTABLE = 0x0001
MGMT_ADV_FLAG_DISCOV = 0x0002
ADV_INSTANCE = 1


class MgmtAdvertiser:
    """Legacy-path advertiser: service UUID in the AD, local name in the scan response."""

    def __init__(self, index: int = 0):
        self.index = index
        self.sock = None
        self._params = None

    def _open(self):
        import ctypes
        import socket as _socket
        import struct as _struct
        s = _socket.socket(_socket.AF_BLUETOOTH, _socket.SOCK_RAW, _socket.BTPROTO_HCI)
        libc = ctypes.CDLL("libc.so.6", use_errno=True)
        addr = _struct.pack("<HHH", _socket.AF_BLUETOOTH, HCI_DEV_NONE, HCI_CHANNEL_CONTROL)
        if libc.bind(s.fileno(), ctypes.create_string_buffer(addr), len(addr)) != 0:
            err = ctypes.get_errno()
            raise OSError(err, os.strerror(err))
        s.settimeout(5)
        return s

    def _request(self, opcode: int, params: bytes):
        import struct as _struct
        self.sock.send(_struct.pack("<HHH", opcode, self.index, len(params)) + params)
        deadline = time.time() + 5
        while time.time() < deadline:
            pkt = self.sock.recv(1024)
            ev, _idx, plen = _struct.unpack("<HHH", pkt[:6])
            payload = pkt[6:6 + plen]
            if len(payload) >= 3 and _struct.unpack("<H", payload[:2])[0] == opcode:
                if ev in (MGMT_EV_CMD_COMPLETE, MGMT_EV_CMD_STATUS):
                    return payload[2], payload[3:]
        raise TimeoutError("no reply from the management socket")

    def ensure_pairable(self) -> None:
        """Make the controller connectable and bondable.

        These are controller settings, not BlueZ ones, and a fresh install has
        them off: a tentacle would advertise and then refuse every pairing
        attempt. The first Pi only worked because they had been set by hand
        during debugging, which is exactly the sort of thing that never reaches
        an image.
        """
        if self.sock is None:
            self.sock = self._open()
        for opcode, name in ((MGMT_OP_SET_CONNECTABLE, "connectable"),
                             (MGMT_OP_SET_BONDABLE, "bondable")):
            try:
                status, _ = self._request(opcode, bytes([1]))
                if status not in (0, 0x0B):        # 0x0B = already in that state
                    log(f"could not set {name}: status 0x{status:02x}")
            except Exception as e:
                log(f"could not set {name}: {e}")

    def start(self, service_uuid: str, local_name: str) -> None:
        import struct as _struct
        self.sock = self._open()
        adv = bytes([17, 0x07]) + bytes.fromhex(service_uuid.replace("-", ""))[::-1]
        name = local_name.encode()[:29]
        rsp = bytes([1 + len(name), 0x09]) + name
        flags = MGMT_ADV_FLAG_CONNECTABLE | MGMT_ADV_FLAG_DISCOV
        params = (_struct.pack("<BIHHBB", ADV_INSTANCE, flags, 0, 0, len(adv), len(rsp))
                  + adv + rsp)
        self._params = params
        try:
            self._request(MGMT_OP_REMOVE_ADVERTISING, bytes([ADV_INSTANCE]))
        except Exception:
            pass  # nothing to clear
        status, _ = self._request(MGMT_OP_ADD_ADVERTISING, params)
        if status != 0:
            raise OSError(f"Add Advertising rejected with status 0x{status:02x}")

    def rearm(self) -> bool:
        """Re-add the instance. The controller stops advertising once a central
        connects and does not resume by itself after the disconnect."""
        if self.sock is None or self._params is None:
            return False
        try:
            self._request(MGMT_OP_REMOVE_ADVERTISING, bytes([ADV_INSTANCE]))
        except Exception:
            pass
        try:
            status, _ = self._request(MGMT_OP_ADD_ADVERTISING, self._params)
        except Exception as e:
            log(f"advertising re-arm failed: {e}")
            return False
        if status != 0:
            log(f"advertising re-arm rejected with status 0x{status:02x}")
            return False
        return True

    def stop(self) -> None:
        if self.sock is None:
            return
        try:
            self._request(MGMT_OP_REMOVE_ADVERTISING, bytes([ADV_INSTANCE]))
        except Exception:
            pass
        try:
            self.sock.close()
        finally:
            self.sock = None


# ---------------------------------------------------------------------------
# BLE front-end (BlueZ GATT via D-Bus)
# ---------------------------------------------------------------------------
async def ble_server(d: Daemon, adapter: str, name_suffix: str):
    from dbus_fast import BusType, DBusError, PropertyAccess, Variant
    from dbus_fast.aio import MessageBus
    from dbus_fast.service import ServiceInterface, dbus_property, method

    bus = await MessageBus(bus_type=BusType.SYSTEM).connect()
    adapter_path = f"/org/bluez/{adapter}"

    class ObjectManager(ServiceInterface):
        """BlueZ requires the application root to export an ObjectManager."""

        def __init__(self):
            super().__init__("org.freedesktop.DBus.ObjectManager")
            self.objects: dict[str, dict[str, dict[str, Variant]]] = {}

        def add(self, path: str, iface: str, props: dict[str, Variant]) -> None:
            self.objects.setdefault(path, {})[iface] = props

        @method()
        def GetManagedObjects(self) -> "a{oa{sa{sv}}}":  # noqa: F821
            return self.objects

    class Service(ServiceInterface):
        def __init__(self, path: str):
            super().__init__("org.bluez.GattService1")
            self.path = path

        @dbus_property(access=PropertyAccess.READ)
        def UUID(self) -> "s":  # noqa: F821
            return SVC_UUID

        @dbus_property(access=PropertyAccess.READ)
        def Primary(self) -> "b":  # noqa: F821
            return True

    class Characteristic(ServiceInterface):
        def __init__(self, path: str, uuid: str, flags: list[str], svc_path: str):
            super().__init__("org.bluez.GattCharacteristic1")
            self.path, self.uuid, self.flags, self.svc_path = path, uuid, flags, svc_path
            self.value = bytes()
            self.notifying = False

        @dbus_property(access=PropertyAccess.READ)
        def UUID(self) -> "s":  # noqa: F821
            return self.uuid

        @dbus_property(access=PropertyAccess.READ)
        def Service(self) -> "o":  # noqa: F821
            return self.svc_path

        @dbus_property(access=PropertyAccess.READ)
        def Flags(self) -> "as":  # noqa: F821
            return self.flags

        @dbus_property(access=PropertyAccess.READ)
        def Value(self) -> "ay":  # noqa: F821
            return self.value

        @method()
        def ReadValue(self, options: "a{sv}") -> "ay":  # noqa: F821
            return self.value

        @method()
        def StartNotify(self):
            self.notifying = True
            log(f"notify started on {self.uuid[:8]}")

        @method()
        def StopNotify(self):
            self.notifying = False
            log(f"notify stopped on {self.uuid[:8]}")

        def push(self, data: bytes) -> None:
            """Notify subscribers by emitting PropertiesChanged on Value."""
            self.value = bytes(data)
            if self.notifying:
                self.emit_properties_changed({"Value": self.value})

    class FramesCharacteristic(Characteristic):
        def __init__(self, path, svc_path, daemon: Daemon, responses: Characteristic):
            super().__init__(path, FRAMES_UUID,
                             ["write", "write-without-response"], svc_path)
            self.d = daemon
            self.responses = responses
            self.sessions: dict[str, Session] = {}

        def _session(self, device: str) -> Session:
            s = self.sessions.get(device)
            if s is None:
                s = Session(self.d, f"ble{device}", self.responses.push)
                self.sessions[device] = s
                self.d.sessions.add(s)
                log(f"ble session for {device}")
            return s

        @method()
        def WriteValue(self, value: "ay", options: "a{sv}"):  # noqa: F821
            dev = options.get("device")
            dev = dev.value if hasattr(dev, "value") else str(dev)
            raw = bytes(value)
            trace(f"BLE WRITE <- {dev.rsplit('/', 1)[-1]} {len(raw)}B {raw.hex(' ')}")
            self._session(dev).feed(raw)

        def drop(self, device: str) -> None:
            s = self.sessions.pop(device, None)
            if s is not None:
                self.d.link_gone(s, f"ble {device} disconnected")

    class NoteCharacteristic(Characteristic):
        """Accepts UTF-8 text and puts it where the display can read it."""

        def __init__(self, path, svc_path):
            super().__init__(path, NOTE_UUID, ["write", "write-without-response"], svc_path)

        @method()
        def WriteValue(self, value: "ay", options: "a{sv}"):  # noqa: F821
            # Addendum E: invalid UTF-8 is dropped and counted, never decoded
            # lossily. Replacement characters on a status display are worse than
            # showing nothing, because they look like real content.
            try:
                text = bytes(value).decode("utf-8")
            except UnicodeDecodeError:
                Stats.notes_invalid += 1
                log(f"note rejected: invalid UTF-8 ({len(value)} bytes)")
                return
            text = " ".join(text[:NOTE_MAX].split())
            try:
                tmp = NOTE_PATH + ".tmp"
                with open(tmp, "w") as f:
                    f.write(text + "\n")
                os.replace(tmp, NOTE_PATH)
                log(f"note set ({len(text)} chars)")
            except OSError as e:
                log(f"note write failed: {e}")


    class ConfigDataCharacteristic(Characteristic):
        """Chunked Turtle out to the central.

        A GATT notification is bounded by the negotiated MTU, so a settings
        document has to be split. Each chunk is prefixed "<i>/<n> " so the
        central can reassemble it and notice a gap, which a bare stream cannot.
        Encrypted notify: settings never travel over an unpaired link.
        """

        def __init__(self, path, svc_path):
            super().__init__(path, CFG_DATA_UUID, ["encrypt-notify"], svc_path)

        def send_document(self, text: str, mtu: int = 20) -> None:
            body = text.encode()
            room = max(8, mtu - 3 - 12)          # ATT overhead, then the prefix
            parts = [body[i:i + room] for i in range(0, len(body), room)] or [b""]
            for i, part in enumerate(parts, 1):
                self.push(f"{i}/{len(parts)} ".encode() + part)
                time.sleep(0.02)                  # let the stack drain
            log(f"config document sent in {len(parts)} chunk(s), {len(body)} bytes")


    class ConfigRequestCharacteristic(Characteristic):
        """GET, SET <key> <value>, APPLY. Encrypted write only (Addendum G).

        The HID path stays unpaired on purpose; this one carries credentials, so
        BlueZ is told to refuse it unless the link is encrypted and bonded.
        """

        def __init__(self, path, svc_path, data: "ConfigDataCharacteristic", hid):
            super().__init__(path, CFG_REQ_UUID, ["encrypt-write"], svc_path)
            self.data, self.hid = data, hid
            self.mtu = 20
            # Per connected device, and genuinely dropped on disconnect: see
            # forget() below. Keeping it across links would mean a central that
            # authorised once stays authorised for every future connection,
            # which is not what "per connection" means.
            self.authorised: set[str] = set()

        def forget(self, device: str) -> None:
            if device in self.authorised:
                self.authorised.discard(device)
                log(f"config authorisation cleared for {device.rsplit('/', 1)[-1]}")

        @method()
        def WriteValue(self, value: "ay", options: "a{sv}"):  # noqa: F821
            mtu = options.get("mtu")
            if mtu is not None:
                self.mtu = mtu.value if hasattr(mtu, "value") else int(mtu)
            try:
                req = bytes(value).decode("utf-8").strip()
            except UnicodeDecodeError:
                log("config request rejected: invalid UTF-8")
                return
            dev = options.get("device")
            dev = (dev.value if hasattr(dev, "value") else str(dev)) if dev else "?"
            verb, _, rest = req.partition(" ")
            verb = verb.upper()

            if verb == "AUTH":
                if passkey_matches(rest):
                    self.authorised.add(dev)
                    log(f"config authorised for {dev.rsplit('/', 1)[-1]}")
                    self.data.send_document("authorised\n", self.mtu)
                else:
                    log(f"config authorisation REFUSED for {dev.rsplit('/', 1)[-1]}")
                    self.data.send_document("refused\n", self.mtu)
                return

            if dev not in self.authorised:
                # Pairing encrypts the link; it does not prove who is on it.
                self.data.send_document("unauthorised: send AUTH <passkey> first\n", self.mtu)
                return

            if verb == "GET":
                self.data.send_document(Settings.turtle(self.hid), self.mtu)
            elif verb == "SET":
                key, _, val = rest.partition(" ")
                self.data.send_document(Settings.set(key.strip(), val.strip()) + "\n", self.mtu)
            elif verb == "APPLY":
                self.data.send_document(Settings.apply() + "\n", self.mtu)
            elif verb == "PASSKEY":
                self.data.send_document(set_passkey(rest) + "\n", self.mtu)
            else:
                self.data.send_document(f"unknown request: {verb}\n", self.mtu)


    class PairingAgent(ServiceInterface):
        """Accepts Just Works pairing without a human at a console.

        Encryption on the config characteristics is worthless if nothing can
        establish it, and a headless tentacle has no one to type a passkey or
        run bluetoothctl. BlueZ will not pair at all without a registered
        agent, so the daemon provides one.

        The method depends on what the hardware can do (Addendum G.1). With a
        panel fitted, BlueZ is told DisplayYesNo and the passkey is shown for a
        person to confirm by touch, which defeats an attacker who simply pairs
        first. With no panel there is nothing to show, so it falls back to Just
        Works: encrypted against passive listeners, but open to someone who
        bonds before the owner does. The residual risk is a config-window one;
        secrets remain write-only either way.
        """

        def __init__(self):
            super().__init__("org.bluez.Agent1")

        @method()
        def Release(self):
            log("pairing agent released")

        @method()
        def RequestConfirmation(self, device: "o", passkey: "u"):  # noqa: F821
            who = device.rsplit("/", 1)[-1]
            if not display_present():
                log(f"pairing accepted for {who} (Just Works, no panel to confirm on)")
                return
            log(f"pairing requested by {who}, passkey {passkey:06d}; asking at the panel")
            if not ask_user_to_confirm(passkey, who):
                raise DBusError("org.bluez.Error.Rejected", "not confirmed at the device")

        @method()
        def RequestAuthorization(self, device: "o"):  # noqa: F821
            log(f"pairing authorised for {device.rsplit('/', 1)[-1]}")

        @method()
        def AuthorizeService(self, device: "o", uuid: "s"):  # noqa: F821
            pass

        @method()
        def Cancel(self):
            log("pairing cancelled by the remote end")


    class Advertisement(ServiceInterface):
        def __init__(self, path: str, local_name: str):
            super().__init__("org.bluez.LEAdvertisement1")
            self.path, self.local_name = path, local_name

        @dbus_property(access=PropertyAccess.READ)
        def Type(self) -> "s":  # noqa: F821
            return "peripheral"

        @dbus_property(access=PropertyAccess.READ)
        def ServiceUUIDs(self) -> "as":  # noqa: F821
            return [SVC_UUID]

        @dbus_property(access=PropertyAccess.READ)
        def LocalName(self) -> "s":  # noqa: F821
            return self.local_name

        @method()
        def Release(self):
            log("advertisement released by bluez")

    # --- build the object tree ---
    om = ObjectManager()
    svc_path = f"{APP_PATH}/service0"
    svc = Service(svc_path)
    resp = Characteristic(f"{svc_path}/char2", RESP_UUID, ["notify"], svc_path)
    status = Characteristic(f"{svc_path}/char1", STATUS_UUID, ["read", "notify"], svc_path)
    frames = FramesCharacteristic(f"{svc_path}/char0", svc_path, d, resp)
    note = NoteCharacteristic(f"{svc_path}/char3", svc_path)
    cfg_data = ConfigDataCharacteristic(f"{svc_path}/char5", svc_path)
    cfg_req = ConfigRequestCharacteristic(f"{svc_path}/char4", svc_path, cfg_data, d.hid)

    bus.export(APP_PATH, om)
    for obj in (svc, frames, status, resp, note, cfg_req, cfg_data):
        bus.export(obj.path, obj)
    om.add(svc_path, "org.bluez.GattService1",
           {"UUID": Variant("s", SVC_UUID), "Primary": Variant("b", True)})
    for c in (frames, status, resp, note, cfg_req, cfg_data):
        om.add(c.path, "org.bluez.GattCharacteristic1", {
            "UUID": Variant("s", c.uuid),
            "Service": Variant("o", svc_path),
            "Flags": Variant("as", c.flags),
        })

    d.status_notifiers.append(status.push)
    status.value = d.status_value()

    # --- register application and advertisement ---
    # A blocked or unpowered radio must not be reported as advertising. On a
    # fresh install Bluetooth is often rfkill-blocked, and every layer above
    # will happily succeed while nothing reaches the air.
    subprocess.run(["rfkill", "unblock", "bluetooth"], capture_output=True)

    intro = await bus.introspect(BLUEZ, adapter_path)
    proxy = bus.get_proxy_object(BLUEZ, adapter_path, intro)
    gatt = proxy.get_interface("org.bluez.GattManager1")
    advmgr = proxy.get_interface("org.bluez.LEAdvertisingManager1")

    await gatt.call_register_application(APP_PATH, {})
    log("gatt application registered")

    # Pairing: needed for the encrypted config characteristics to be reachable.
    #
    # Note for anyone tempted to call Device1.Pair() from here: it is a
    # CENTRAL-role operation. In the peripheral role, where the phone connected
    # to us, it returns success in milliseconds having done nothing at all, and
    # leaves the device unpaired. A peripheral asks for security by having BlueZ
    # emit an SMP Security Request when an ATT operation touches an encrypted
    # characteristic; it is not something this daemon calls.
    try:
        bus.export(AGENT_PATH, PairingAgent())
        agent_intro = await bus.introspect(BLUEZ, "/org/bluez")
        agent_mgr = bus.get_proxy_object(BLUEZ, "/org/bluez", agent_intro) \
                       .get_interface("org.bluez.AgentManager1")
        capability = "DisplayYesNo" if display_present() else "NoInputNoOutput"
        await agent_mgr.call_register_agent(AGENT_PATH, capability)
        await agent_mgr.call_request_default_agent(AGENT_PATH)
        adapter_iface = proxy.get_interface("org.bluez.Adapter1")
        await adapter_iface.set_pairable(True)
        await adapter_iface.set_pairable_timeout(0)     # stay pairable; no console to re-enable it
        log(f"pairing agent registered ({capability}); adapter pairable")
    except Exception as e:
        log(f"pairing unavailable: {e!r}; config characteristics will refuse to bond")

    mac_intro = proxy.get_interface("org.bluez.Adapter1")

    # Registering an advertisement against an unpowered adapter SUCCEEDS and
    # transmits nothing, so wait for the radio before going any further. Lifting
    # the rfkill block above takes a moment to reach BlueZ.
    deadline = time.time() + 15
    while not await mac_intro.get_powered():
        try:
            await mac_intro.set_powered(True)
        except Exception:
            pass
        if time.time() >= deadline:
            log("ADAPTER WILL NOT POWER ON; nothing can be advertised. "
                "Check 'rfkill list bluetooth' and that the firmware is present.")
            break
        await asyncio.sleep(0.5)
    else:
        log("bluetooth adapter powered")

    # Controller-level pairing settings, whichever advertising path is used.
    try:
        MgmtAdvertiser().ensure_pairable()
    except Exception as e:
        log(f"could not set controller pairing flags: {e}")

    mac = await mac_intro.get_address()
    local_name = f"kontrolator-{mac.replace(':', '')[-4:].lower()}"
    adv = Advertisement(ADV_PATH, local_name)
    bus.export(ADV_PATH, adv)
    try:
        await advmgr.call_register_advertisement(ADV_PATH, {})
        log(f"advertising as {local_name} with service {SVC_UUID} (bluez)")
    except Exception as e:
        log(f"bluez RegisterAdvertisement refused ({e}); using the management socket")
        bus.unexport(ADV_PATH)
        # BlueZ appends the adapter alias to the scan response, so make it match.
        try:
            await mac_intro.set_alias(local_name)
        except Exception as ae:
            log(f"could not set adapter alias: {ae}")
        mgmt = MgmtAdvertiser()
        mgmt.start(SVC_UUID, local_name)
        d.mgmt_adv = mgmt
        # Say what is true: the instance is registered, but only a powered
        # radio actually transmits.
        powered = await mac_intro.get_powered()
        log(f"advertising as {local_name} with service {SVC_UUID} (mgmt)"
            if powered else
            f"advertising instance added for {local_name} but THE ADAPTER IS NOT "
            "POWERED, so nothing is on air")

    # --- watch for central disconnects (C.1 item 9) ---
    root_intro = await bus.introspect(BLUEZ, "/")
    root = bus.get_proxy_object(BLUEZ, "/", root_intro)
    root_om = root.get_interface("org.freedesktop.DBus.ObjectManager")

    connected: set[str] = set()

    async def watch_device(path: str):
        try:
            di = await bus.introspect(BLUEZ, path)
            dp = bus.get_proxy_object(BLUEZ, path, di)
            dev = dp.get_interface("org.bluez.Device1")
        except Exception:
            return

        def on_props(iface, changed, invalidated):
            if iface != "org.bluez.Device1" or "Connected" not in changed:
                return
            if changed["Connected"].value:
                connected.add(path)
                log(f"ble central connected: {path}")
                # C.1 item 11: try to stay discoverable while one central is up.
                if d.mgmt_adv and not d.mgmt_adv.rearm():
                    log("controller will not advertise while connected")
            else:
                connected.discard(path)
                log(f"ble central disconnected: {path}")
                frames.drop(path)
                cfg_req.forget(path)
                if d.mgmt_adv and d.mgmt_adv.rearm():
                    log("advertising re-armed after disconnect")

        props = dp.get_interface("org.freedesktop.DBus.Properties")
        props.on_properties_changed(on_props)

        # A device object often appears ALREADY connected, so waiting for a
        # change misses it entirely: the connect path would never run for the
        # very centrals it exists to serve.
        try:
            if await dev.get_connected() and path not in connected:
                connected.add(path)
                log(f"ble central connected: {path} (already up when first seen)")
        except Exception:
            pass

    def on_added(path, ifaces):
        if "org.bluez.Device1" in ifaces:
            asyncio.create_task(watch_device(path))

    def on_removed(path, ifaces):
        if "org.bluez.Device1" in ifaces:
            connected.discard(path)
            frames.drop(path)
            cfg_req.forget(path)
            if d.mgmt_adv:
                d.mgmt_adv.rearm()

    root_om.on_interfaces_added(on_added)
    root_om.on_interfaces_removed(on_removed)
    for path, ifaces in (await root_om.call_get_managed_objects()).items():
        if "org.bluez.Device1" in ifaces:
            await watch_device(path)

    return bus


# ---------------------------------------------------------------------------
async def main_async(a) -> None:
    import signal
    signal.signal(signal.SIGUSR1, _toggle_trace)
    global TRACE
    TRACE = a.trace

    hid = HidSink(a.kbd, a.mouse)
    d = Daemon(hid)
    await tcp_server(d, a.bind, a.port)

    if not a.no_ble:
        try:
            await ble_server(d, a.adapter, "")
        except Exception as e:
            log(f"BLE front-end unavailable: {e!r} (TCP keeps working)")

    main._advertiser = d.mgmt_adv
    d.publish_status()
    last_stats = time.time()
    while True:
        await asyncio.sleep(0.05)
        hid.poll_leds()
        hid.flush_pending()
        Recent.flush(time.time())
        if hid.watchdog_expired():
            hid.release_all(f"held-state watchdog, no frame for {HELD_STATE_TIMEOUT:g}s")
            d.publish_status()
        if time.time() - last_stats > 30:
            last_stats = time.time()
            d.publish_status()
            log(f"stats ok={Stats.ok} bad={Stats.bad} dropped={Stats.dropped} "
                f"notes_invalid={Stats.notes_invalid} "
                f"links={len(d.sessions)} configured={hid.configured()} "
                f"status=0x{d.status_value()[0]:02X}")


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--bind", default="0.0.0.0")
    ap.add_argument("--port", type=int, default=8329)
    ap.add_argument("--kbd", default="/dev/hidg0")
    ap.add_argument("--mouse", default="/dev/hidg1")
    ap.add_argument("--adapter", default="hci0")
    ap.add_argument("--no-ble", action="store_true")
    ap.add_argument("--trace", action="store_true",
                    help="log every inbound write and every HID report; SIGUSR1 toggles it live")
    a = ap.parse_args()
    try:
        asyncio.run(main_async(a))
    except KeyboardInterrupt:
        pass
    finally:
        adv = getattr(main, "_advertiser", None)
        if adv is not None:
            adv.stop()


if __name__ == "__main__":
    main()
