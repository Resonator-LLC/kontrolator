#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (C) 2026 Resonator LLC and contributors.
"""Status display for the kontrolator pi-gadget bridge on a 2.13" e-paper HAT.

Left over from a previous project on this Pi, the panel is put to work showing
what the bridge is doing: USB target state, Bluetooth state, live link count,
frames relayed, address and uptime, plus a face that reflects how the bridge
feels about its situation.

Nothing here touches the bridge daemon. State is read the same way any client
would: a GET_INFO frame on the local port, systemd for service state, and the
daemon's own stats line from the journal.

E-paper wears out if you rewrite it constantly, so the panel is only redrawn
when the rendered text actually changes, with a full refresh occasionally to
clear ghosting.

Usage: kontrolator_display.py [--variant V4|V3|V2] [--interval 20] [--once] [--test]
"""
from __future__ import annotations

import argparse
import os
import re
import socket
import subprocess
import sys
import time

sys.path.insert(0, "/opt/kontrolator")

from PIL import Image, ImageDraw, ImageFont  # noqa: E402

FONT_DIR = "/usr/share/fonts/truetype/dejavu"
LOCK_PATH = "/run/kontrolator-epd.lock"
ASSET_DIR = "/opt/kontrolator/assets"
_logo_cache: dict = {}
BRIDGE_PORT = 8329
FULL_REFRESH_EVERY = 30          # redraws between full refreshes

# ---------------------------------------------------------------------------
# Touch input on bare GPIO
# ---------------------------------------------------------------------------
# Pins the visualiser sweeps, and the level register they are read from.
TOUCH_PINS = [4, 5, 6, 12, 13, 16, 19, 20, 21, 22, 23, 26, 27]
GPLEV0 = 0x34

# Three pins mapped to tabs. They sit together at the far end of the header
# (physical 36, 38, 40), so they can be found by feel. GPIO 14 and 15 read well
# too but carry the serial console, so they are deliberately left alone.
BUTTONS = [(16, "status"), (20, "log"), (21, "thinking")]
TABS = [name for _, name in BUTTONS]

# Every free pin from 16 up is sensed, not just the mapped three: a hand on the
# header couples into all of them, and that spread IS the usable signal.
SENSE_PINS = [16, 19, 20, 21, 22, 23, 26, 27]
TOUCH_MIN = 6              # transitions in a window before a pin counts as live
TOUCH_MARGIN = 2.0         # how far one pin must lead to read as a deliberate pick
CONTACT_PINS = 2           # this many live pins means a hand is on the header
LOG_MIN_REDRAW = 4.0       # seconds between log-tab redraws; activity can be constant
PRESS_WINDOWS = 2          # consecutive contact windows before a press registers
RELEASE_WINDOWS = 2        # consecutive quiet windows before the next press arms

NODE_DIR = "/home/developer/.rsntr/pi"
RECENT_PATH = "/run/kontrolator-recent.log"
PAIRING_ASK = "/run/kontrolator-pairing.json"
PAIRING_ANSWER = "/run/kontrolator-pairing-answer"
# Anything may write here; the panel shows whatever it finds. Owned by the login
# user so it can be set over ssh with a plain echo, no privileges needed.
THINKING_PATH = "/opt/kontrolator/thinking.txt"


def load_epd(variant: str, wait: float = 8.0):
    """Import the panel driver, retrying while another process still holds it.

    The driver claims the panel's GPIO lines at IMPORT time (epdconfig builds a
    RaspberryPi() at module scope), so retrying around the EPD constructor is
    too late: the failure happens inside the import. A failed import can also
    leave a half-initialised module behind, so its entries are purged before
    each attempt.
    """
    import sys as _sys
    deadline = time.time() + wait
    while True:
        try:
            return __import__(f"waveshare_epd.epd2in13_{variant}", fromlist=["EPD"])
        except Exception:
            for name in [n for n in _sys.modules if n.startswith("waveshare_epd")]:
                del _sys.modules[name]
            if time.time() >= deadline:
                raise
            time.sleep(0.3)


class NoPanel(Exception):
    """No e-paper fitted. Not an error: the HAT is optional hardware."""


def panel_present() -> bool:
    """Cheap check for the SPI bus the panel hangs off."""
    return any(os.path.exists(f"/dev/spidev0.{n}") for n in (0, 1))


class Panel:
    """Wraps the e-paper, hiding the full-versus-partial refresh bookkeeping.

    Measured on this 2.13" V4 panel: a full refresh takes 2.3 s, a partial
    refresh 0.62 s, so animation runs at about 1.6 frames per second and looks
    like stop motion. Every refresh also costs panel life, so animation is
    event-driven rather than continuous, and long idle stretches redraw nothing.
    """

    PARTIAL_BUDGET = 40          # partial refreshes before a full one clears ghosting

    def __init__(self, variant: str):
        if not panel_present():
            raise NoPanel("no SPI device; e-paper not fitted")
        try:
            mod = load_epd(variant)
            self.epd = mod.EPD()
        except Exception as e:
            raise NoPanel(f"panel did not answer within 8s: {e}") from e
        self.epd.init()
        self.w, self.h = self.epd.height, self.epd.width      # landscape
        self.partials = 0
        self.based = False

    def full(self, img) -> None:
        self.epd.init()
        self.epd.display(self.epd.getbuffer(img))
        self.partials, self.based = 0, False

    def base(self, img) -> None:
        """Set the reference image partial updates are drawn against."""
        self.epd.displayPartBaseImage(self.epd.getbuffer(img))
        self.based = True

    def partial(self, img) -> None:
        if not self.based or self.partials >= self.PARTIAL_BUDGET:
            self.full(img)
            self.base(img)
            return
        self.epd.displayPartial(self.epd.getbuffer(img))
        self.partials += 1

    def sleep(self) -> None:
        try:
            self.epd.sleep()
        except Exception:
            pass


class PanelLock:
    """Serialises panel access. Boot draws several frames from different units,
    and two processes on one SPI bus would produce garbage."""

    def __init__(self, timeout: float = 60.0):
        self.timeout, self.fd = timeout, None

    def __enter__(self):
        import fcntl
        self.fd = os.open(LOCK_PATH, os.O_CREAT | os.O_RDWR, 0o666)
        deadline = time.time() + self.timeout
        while True:
            try:
                fcntl.flock(self.fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
                return self
            except OSError:
                if time.time() >= deadline:
                    raise TimeoutError("panel busy")
                time.sleep(0.2)

    def __exit__(self, *exc):
        import fcntl
        try:
            fcntl.flock(self.fd, fcntl.LOCK_UN)
            os.close(self.fd)
        except OSError:
            pass


def font(name: str, size: int):
    return ImageFont.truetype(os.path.join(FONT_DIR, name), size)


def logo(name: str):
    """Load a pre-thresholded 1-bit logo, or None when missing.

    The artwork is converted and thresholded at build time, not resampled here:
    scaling this line art down at runtime turns the thin strokes to mush, and a
    1-bit panel has no greys to hide it in.
    """
    if name not in _logo_cache:
        try:
            _logo_cache[name] = Image.open(os.path.join(ASSET_DIR, name)).convert("1")
        except Exception:
            _logo_cache[name] = None
    return _logo_cache[name]


def sh(cmd: list[str]) -> str:
    try:
        return subprocess.run(cmd, capture_output=True, text=True, timeout=5).stdout.strip()
    except Exception:
        return ""


def get_info() -> tuple[bool, int] | None:
    """Ask the bridge for target state the same way any client would."""
    try:
        s = socket.create_connection(("127.0.0.1", BRIDGE_PORT), 2)
        s.settimeout(2)
        s.sendall(b"\x57\xab\x00\x01\x00\x03")
        r = s.recv(64)
        s.close()
        if len(r) >= 8 and r[0:2] == b"\x57\xab" and r[3] == 0x81:
            return bool(r[6]), r[7]        # target connected, lock LEDs
    except OSError:
        pass
    return None


def journal_state() -> dict:
    out = sh(["journalctl", "-u", "kontrolator-gadgetd", "-n", "400", "--no-pager"])
    st = {"ok": 0, "bad": 0, "dropped": 0, "links": 0, "ble": "off"}
    for line in out.splitlines():
        m = re.search(r"stats ok=(\d+) bad=(\d+) dropped=(\d+) links=(\d+)", line)
        if m:
            st["ok"], st["bad"], st["dropped"], st["links"] = (int(g) for g in m.groups())
        if "advertising as" in line:
            st["ble"] = "advertising"
        if "ble central connected" in line:
            st["ble"] = "linked"
        elif "ble central disconnected" in line and st["ble"] == "linked":
            st["ble"] = "advertising"
        if "BLE front-end unavailable" in line:
            st["ble"] = "off"
    return st


def uptime() -> str:
    try:
        with open("/proc/uptime") as f:
            s = int(float(f.read().split()[0]))
    except OSError:
        return "?"
    d, s = divmod(s, 86400)
    h, s = divmod(s, 3600)
    m = s // 60
    return f"{d}d {h}h" if d else (f"{h}h {m}m" if h else f"{m}m")


def ip_addr() -> str:
    out = sh(["hostname", "-I"])
    return out.split()[0] if out else "no network"


def read_recent(limit: int = 6) -> list[str]:
    """Latest relayed commands, newest first, written by the bridge daemon."""
    try:
        with open(RECENT_PATH) as f:
            lines = [ln.rstrip() for ln in f if ln.strip()]
        return lines[-limit:][::-1]
    except OSError:
        return []


def pairing_request() -> dict | None:
    """A pending pairing the daemon wants a person to confirm, if any."""
    import json
    try:
        with open(PAIRING_ASK) as f:
            req = json.load(f)
    except (OSError, ValueError):
        return None
    if req.get("expires", 0) < time.time():
        return None
    return req


def answer_pairing(ok: bool) -> None:
    try:
        with open(PAIRING_ANSWER, "w") as f:
            f.write("yes" if ok else "no")
    except OSError:
        pass


def render_pairing(req: dict, w: int, h: int) -> Image.Image:
    """The passkey, large, with what to do about it.

    This is the one screen that must interrupt whatever tab is showing: it is
    the only thing standing between a stranger in radio range and this device's
    settings.
    """
    img = Image.new("1", (w, h), 255)
    d = ImageDraw.Draw(img)
    d.rectangle([0, 0, w - 1, h - 1], outline=0, width=3)
    d.text((10, 6), "pair?", font=font("DejaVuSans-Bold.ttf", 15), fill=0)
    who = req.get("device", "")[-8:]
    d.text((w - 10 - d.textlength(who, font("DejaVuSans.ttf", 10)), 9), who,
           font=font("DejaVuSans.ttf", 10), fill=0)
    key = req.get("passkey", "??????")
    f_key = font("DejaVuSans-Bold.ttf", 40)
    d.text(((w - d.textlength(key, f_key)) / 2, 30), key, font=f_key, fill=0)
    msg = "touch a pin to confirm"
    d.text(((w - d.textlength(msg, font("DejaVuSans.ttf", 12))) / 2, h - 26),
           msg, font=font("DejaVuSans.ttf", 12), fill=0)
    return img


def read_thinking() -> tuple[str, str]:
    """Free text for the thinking tab, plus when it was last written."""
    try:
        with open(THINKING_PATH) as f:
            text = " ".join(f.read().split())
        when = time.strftime("%H:%M", time.localtime(os.path.getmtime(THINKING_PATH)))
        return text, when
    except OSError:
        return "", ""


def ble_name() -> str:
    """The name the bridge advertises over Bluetooth, from the adapter alias.

    The daemon sets the alias to match what it advertises, because BlueZ appends
    the alias to the scan response, so this is the name a phone actually sees.
    """
    out = sh(["bluetoothctl", "show"])
    for line in out.splitlines():
        if "Alias:" in line:
            return line.split("Alias:", 1)[1].strip()
    return ""


def wifi_ssid() -> str:
    """Current Wi-Fi network name, empty when not associated."""
    out = sh(["nmcli", "-t", "-f", "active,ssid", "dev", "wifi"])
    for line in out.splitlines():
        if line.startswith("yes:"):
            return line.split(":", 1)[1]
    return sh(["iwgetid", "-r"])


def gather() -> dict:
    info = get_info()
    st = journal_state()
    running = sh(["systemctl", "is-active", "kontrolator-gadgetd"]) == "active"
    return {
        "running": running,
        "target": (info[0] if info else False),
        "leds": (info[1] if info else 0),
        "reachable": info is not None,
        "ip": ip_addr(),
        "up": uptime(),
        "host": sh(["hostname"]) or "kntrltr",
        "ssid": wifi_ssid(),
        "ble_name": ble_name(),
        **st,
    }


def demo(panel: "Panel") -> None:
    """Minimal showcase: logo, then name, then the live card.

    Three frames, not fourteen. Every refresh costs panel life and the panel
    manages about 1.6 a second, so motion here is punctuation, not animation.
    """
    blank = Image.new("1", (panel.w, panel.h), 255)
    with PanelLock():
        panel.full(blank)
        panel.base(blank)
    mark = logo("logo-boot.png")
    for step in range(3):
        img = blank.copy()
        d = ImageDraw.Draw(img)
        if mark:
            x = (panel.w - mark.width) // 2 if step == 0 else 8
            img.paste(mark, (x, (panel.h - mark.height) // 2))
        if step >= 1:
            d.text((124, 34), "kontrolator", font=font("DejaVuSans-Bold.ttf", 18), fill=0)
        if step >= 2:
            d.text((124, 60), "bridge online", font=font("DejaVuSans.ttf", 12), fill=0)
        with PanelLock():
            panel.partial(img)
    time.sleep(1)


def open_touch():
    """Prepare the sense pins and map the level register. Returns (mem, masks)."""
    import mmap
    pins = SENSE_PINS
    subprocess.run(["pinctrl", "set", ",".join(map(str, pins)), "ip", "pn"], capture_output=True)
    fd = os.open("/dev/gpiomem", os.O_RDONLY | os.O_SYNC)
    mem = mmap.mmap(fd, 4096, mmap.MAP_SHARED, mmap.PROT_READ)
    return mem, [(p, 1 << p) for p in pins]


class TouchInput:
    """Turns hum coupling on the header into tab changes.

    A finger does not touch one pin cleanly: it couples into every nearby
    floating pin, which is why ranking alone rejected most real touches. So
    contact is defined by SPREAD - two or more live pins - and that is treated
    as the event. If one mapped pin clearly leads, it selects its own tab;
    otherwise the touch simply advances to the next tab, which is the behaviour
    a smudged multi-pin contact can support honestly.

    Edge triggered: one change per touch, and the hand must leave before the
    next one registers, so resting a finger does not spin through the tabs.
    """

    def __init__(self):
        self.contact_run = 0
        self.quiet_run = RELEASE_WINDOWS
        self.armed = True

    def poll(self, mem, masks, window: float = 0.18):
        """Returns a tab index to switch to, or None."""
        trans = touch_sample(mem, masks, window)
        live = {p: v for p, v in trans.items() if v >= TOUCH_MIN}
        contact = len(live) >= CONTACT_PINS or (live and max(live.values()) >= TOUCH_MIN * 4)

        if contact:
            self.quiet_run = 0
            self.contact_run += 1
            if self.armed and self.contact_run >= PRESS_WINDOWS:
                self.armed = False
                return self._decide(live)
        else:
            self.contact_run = 0
            self.quiet_run += 1
            if self.quiet_run >= RELEASE_WINDOWS:
                self.armed = True
        return None

    @staticmethod
    def _decide(live: dict):
        """A clear winner picks its tab; an ambiguous smudge advances one tab."""
        mapped = {p: v for p, v in live.items() if p in dict(BUTTONS)}
        if mapped:
            ranked = sorted(mapped.items(), key=lambda kv: kv[1], reverse=True)
            others = [v for p, v in live.items() if p != ranked[0][0]]
            runner = max(others) if others else 0
            if runner == 0 or ranked[0][1] >= runner * TOUCH_MARGIN:
                return [p for p, _ in BUTTONS].index(ranked[0][0])
        return "next"


def touch_sample(mem, masks, window: float) -> dict:
    """Count level transitions per pin within one window.

    Every pin is read from the SAME register read, so their counts are directly
    comparable. Sampling pins one after another cannot rank them: a hand near
    the header couples mains hum into every floating pin at once.
    """
    trans = {p: 0 for p, _ in masks}
    prev = None
    stop = time.monotonic() + window
    while time.monotonic() < stop:
        word = int.from_bytes(mem[GPLEV0:GPLEV0 + 4], "little")
        if prev is not None:
            changed = word ^ prev
            if changed:
                for p, m in masks:
                    if changed & m:
                        trans[p] += 1
        prev = word
    return trans


# Physical 40-pin header: index is the physical pin number, value is what sits
# there. Odd pins form one row, even pins the row beside them, exactly as on the
# board, so the drawing matches what your fingers are touching.
HEADER = {
    1: "3V3", 2: "5V", 3: 2, 4: "5V", 5: 3, 6: "GND", 7: 4, 8: 14, 9: "GND", 10: 15,
    11: 17, 12: 18, 13: 27, 14: "GND", 15: 22, 16: 23, 17: "3V3", 18: 24, 19: 10,
    20: "GND", 21: 9, 22: 25, 23: 11, 24: 8, 25: "GND", 26: 7, 27: "ID", 28: "ID",
    29: 5, 30: "GND", 31: 6, 32: 12, 33: 13, 34: "GND", 35: 19, 36: 16, 37: 26,
    38: 20, 39: "GND", 40: 21,
}
DISPLAY_PINS = {8, 9, 10, 11, 17, 24, 25}      # claimed by the e-paper HAT


def render_touch(trans: dict, w: int, h: int, peak: int) -> Image.Image:
    """Draw the real header, two rows of twenty, and light up what is touched."""
    img = Image.new("1", (w, h), 255)
    d = ImageDraw.Draw(img)
    f_title = font("DejaVuSans-Bold.ttf", 13)
    f_big = font("DejaVuSans-Bold.ttf", 20)
    f_tiny = font("DejaVuSans.ttf", 8)

    top_p = max(trans, key=lambda p: trans[p]) if trans else None
    top_v = trans.get(top_p, 0) if top_p is not None else 0

    d.text((3, 0), "touch", font=f_title, fill=0)
    if top_v > 2:
        d.text((58, -3), f"GPIO{top_p}", font=f_big, fill=0)
    else:
        d.text((58, 1), "no contact", font=f_title, fill=0)

    # geometry: 20 columns across the panel, two rows of pads
    x0, step, r = 7, 12, 5
    y_odd, y_even = 44, 66
    for phys in range(1, 41):
        col = (phys - 1) // 2
        cx = x0 + col * step + r
        cy = y_odd if phys % 2 else y_even
        what = HEADER[phys]
        box = [cx - r, cy - r, cx + r, cy + r]

        if what in ("GND", "3V3", "5V", "ID"):
            d.ellipse([cx - 2, cy - 2, cx + 2, cy + 2], fill=0)      # power or reserved
        elif what in DISPLAY_PINS:
            d.rectangle(box, outline=0)                              # taken by the panel
            d.line([box[0], box[1], box[2], box[3]], fill=0)
        else:
            v = trans.get(what, 0)
            d.ellipse(box, outline=0)
            if v > 2 and peak > 0:
                fill_r = max(1, min(r - 1, int((r - 1) * v / peak)))
                d.ellipse([cx - fill_r, cy - fill_r, cx + fill_r, cy + fill_r], fill=0)

    d.rectangle([x0 - 2, y_odd - r - 3, x0 + 2 * r, y_odd + r + 1], outline=0)  # pin 1
    d.text((x0 - 2, y_odd - r - 14), "1", font=f_tiny, fill=0)
    d.text((w - 16, y_even + r + 2), "40", font=f_tiny, fill=0)
    d.text((3, h - 12), "o free   x panel   . power/gnd", font=f_tiny, fill=0)
    return img


def draw_tabs(d: ImageDraw.ImageDraw, w: int, active: int) -> int:
    """Tab strip across the top; returns the y where content may start."""
    f = font("DejaVuSans-Bold.ttf", 11)
    x, height = 0, 17
    for i, name in enumerate(TABS):
        tw = int(d.textlength(name, f)) + 14
        if i == active:
            d.rectangle([x, 0, x + tw, height], fill=0)
            d.text((x + 7, 2), name, font=f, fill=255)
        else:
            d.rectangle([x, 0, x + tw, height], outline=0)
            d.text((x + 7, 2), name, font=f, fill=0)
        x += tw + 2
    d.line([0, height + 1, w, height + 1], fill=0)
    return height + 4


def render_log(w: int, h: int) -> Image.Image:
    """What the bridge has actually relayed: key presses and mouse moves."""
    img = Image.new("1", (w, h), 255)
    d = ImageDraw.Draw(img)
    y = draw_tabs(d, w, 1)
    f_time = font("DejaVuSans.ttf", 9)
    f_what = font("DejaVuSans-Bold.ttf", 11)
    rows = read_recent(6)
    if not rows:
        d.text((4, y + 22), "nothing relayed yet", font=f_what, fill=0)
        return img
    for line in rows:
        when, _, what = line.partition(" ")
        d.text((3, y + 1), when, font=f_time, fill=0)
        while what and d.textlength(what, f_what) > w - 62:
            what = what[:-1]
        d.text((56, y), what, font=f_what, fill=0)
        y += 15
        if y > h - 12:
            break
    return img


def render_thinking(w: int, h: int) -> Image.Image:
    img = Image.new("1", (w, h), 255)
    d = ImageDraw.Draw(img)
    y = draw_tabs(d, w, 2)
    f_body = font("DejaVuSans.ttf", 12)
    f_meta = font("DejaVuSans.ttf", 9)
    text, when = read_thinking()
    if not text:
        d.text((4, y + 22), "not thinking about anything", font=f_body, fill=0)
        return img
    if when:
        d.text((w - 4 - d.textlength(when, f_meta), y), when, font=f_meta, fill=0)
        y += 11
    # greedy word wrap; the panel is small, so overflow is trimmed rather than scrolled
    line = ""
    for word in text.split():
        trial = f"{line} {word}".strip()
        if d.textlength(trial, f_body) > w - 8:
            d.text((4, y), line, font=f_body, fill=0)
            y += 14
            line = word
            if y > h - 16:
                d.text((4, y), "...", font=f_body, fill=0)
                return img
        else:
            line = trial
    if line:
        d.text((4, y), line, font=f_body, fill=0)
    return img


def render(s: dict, w: int, h: int) -> Image.Image:
    img = Image.new("1", (w, h), 255)
    d = ImageDraw.Draw(img)
    f_title, f_key, f_val, f_small = (font("DejaVuSans-Bold.ttf", 15),
                                      font("DejaVuSans.ttf", 11),
                                      font("DejaVuSans-Bold.ttf", 11),
                                      font("DejaVuSans.ttf", 9))

    draw_tabs(d, w, 0)
    name = s.get("ble_name") or s["host"]
    d.text((w - 3 - d.textlength(name, f_small), 4), name, font=f_small, fill=0)

    if not s["running"] or not s["reachable"]:
        rows = [("BRIDGE", "DOWN"), ("", ""), ("WIFI", s["ssid"] or "not connected"),
                ("NET", s["ip"])]
        pass
    else:
        locks = "".join(n for bit, n in ((0x01, "N"), (0x02, "C"), (0x04, "S")) if s["leds"] & bit)
        rows = [
            ("USB", "target up" + (f"  [{locks}]" if locks else "") if s["target"] else "no host"),
            ("BLE", s["ble"] + (f"  ({s['links']} live)" if s["links"] else "")),
            ("KEYS", f"{s['ok']}" + (f"  bad {s['bad']}" if s["bad"] else "")),
            ("WIFI", s["ssid"] or "not connected"),
            ("NET", s["ip"]),
        ]


    y = 22
    max_val_px = w - 96 - 44          # keep values clear of the logo
    for k, v in rows:
        if k:
            d.text((3, y), k, font=f_key, fill=0)
            while v and d.textlength(v, f_val) > max_val_px:
                v = v[:-1]
            d.text((44, y), v, font=f_val, fill=0)
        y += 14

    mark = logo("logo-80.png")
    if mark:
        # vertically centred in the area below the tab strip
        img.paste(mark, (w - mark.width - 4, 19 + (h - 19 - mark.height) // 2))
    return img


def signature(s: dict) -> str:
    return "|".join(str(s[k]) for k in
                    ("running", "target", "leds", "ok", "bad", "links", "ble", "ip", "ssid",
                     "ble_name"))


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--variant", default=os.environ.get("EPD_VARIANT", "V4"),
                    choices=["V4", "V3", "V2"])
    ap.add_argument("--interval", type=float, default=20.0)
    ap.add_argument("--once", action="store_true")
    ap.add_argument("--test", action="store_true", help="draw an identification pattern and exit")
    ap.add_argument("--demo", action="store_true", help="run the showcase animation and exit")
    ap.add_argument("--touch", type=float, metavar="SECONDS", default=None,
                    help="live touch visualisation on the panel for this long, then exit")
    ap.add_argument("--progress", type=float, default=None,
                    help="with --emit, draw a progress bar at this fraction (0..1)")
    ap.add_argument("--emit", nargs=2, metavar=("TEXT", "PATH"),
                    help="render TEXT as a panel-ready buffer at PATH and exit; "
                         "used to pre-render splash frames so boot needs no Pillow")
    a = ap.parse_args()

    if a.emit:
        text, path = a.emit
        mod = __import__(f"waveshare_epd.epd2in13_{a.variant}", fromlist=["EPD"])
        epd = mod.EPD()
        w, h = epd.height, epd.width
        img = Image.new("1", (w, h), 255)
        d = ImageDraw.Draw(img)
        mark = logo("logo-boot.png")
        tx = 8
        if mark:
            img.paste(mark, (6, (h - mark.height) // 2))
            tx = 6 + mark.width + 12
        d.text((tx, 22), "kontrolator", font=font("DejaVuSans-Bold.ttf", 17), fill=0)
        d.line([tx, 44, w - 8, 44], fill=0, width=1)
        d.text((tx, 50), text, font=font("DejaVuSans.ttf", 14), fill=0)
        if a.progress is not None:
            frac = max(0.0, min(1.0, a.progress))
            d.rectangle([tx, h - 26, w - 10, h - 14], outline=0, width=1)
            inner = int((w - 10 - tx - 4) * frac)
            if inner > 0:
                d.rectangle([tx + 2, h - 24, tx + 2 + inner, h - 16], fill=0)
            d.text((w - 10 - 26, h - 40), f"{int(frac * 100)}%",
                   font=font("DejaVuSans.ttf", 10), fill=0)
        with open(path, "wb") as f:
            f.write(bytes(epd.getbuffer(img)))
        print(f"wrote {path} for {w}x{h}")
        return

    try:
        panel = Panel(a.variant)
    except NoPanel as e:
        # The display is optional hardware. Exiting 0 tells systemd this is a
        # normal outcome, so the unit does not restart forever on a Pi that
        # simply has no panel fitted. The bridge is unaffected either way.
        print(f"no e-paper display ({e}); nothing to show, exiting cleanly", file=sys.stderr)
        return

    if a.test:
        img = Image.new("1", (panel.w, panel.h), 255)
        d = ImageDraw.Draw(img)
        d.rectangle([0, 0, panel.w - 1, panel.h - 1], outline=0, width=3)
        d.text((8, 10), "kontrolator", font=font("DejaVuSans-Bold.ttf", 20), fill=0)
        d.text((8, 36), f"driver {a.variant}   {panel.w}x{panel.h}",
               font=font("DejaVuSans.ttf", 13), fill=0)
        d.text((8, 56), "if this is sharp and", font=font("DejaVuSans.ttf", 12), fill=0)
        d.text((8, 71), "upright, the variant", font=font("DejaVuSans.ttf", 12), fill=0)
        d.text((8, 86), "is correct.", font=font("DejaVuSans.ttf", 12), fill=0)
        for i in range(6):
            d.rectangle([panel.w - 30, 8 + i * 16, panel.w - 8, 20 + i * 16],
                        fill=(0 if i % 2 else 255), outline=0)
        with PanelLock():
            panel.full(img)
        panel.sleep()
        print(f"test pattern drawn with driver {a.variant} at {panel.w}x{panel.h}")
        return

    if a.touch:
        import mmap
        subprocess.run(["pinctrl", "set", ",".join(map(str, TOUCH_PINS)), "ip", "pn"],
                       capture_output=True)
        time.sleep(0.2)
        fd = os.open("/dev/gpiomem", os.O_RDONLY | os.O_SYNC)
        mem = mmap.mmap(fd, 4096, mmap.MAP_SHARED, mmap.PROT_READ)
        masks = [(p, 1 << p) for p in TOUCH_PINS]
        # A quiet baseline is what makes a touch obvious; measure it first.
        base_peak = max(touch_sample(mem, masks, 0.3).values())
        peak = max(base_peak * 4, 20)
        blank = Image.new("1", (panel.w, panel.h), 255)
        with PanelLock():
            panel.full(blank)
            panel.base(blank)
        end = time.time() + a.touch
        try:
            while time.time() < end:
                trans = touch_sample(mem, masks, 0.25)
                hi = max(trans.values())
                if hi > peak:
                    peak = hi                     # autoscale to the strongest touch seen
                with PanelLock():
                    panel.partial(render_touch(trans, panel.w, panel.h, peak))
        finally:
            mem.close()
            os.close(fd)
        with PanelLock():
            panel.full(render(gather(), panel.w, panel.h))
        panel.sleep()
        print("touch visualisation finished")
        return

    if a.demo:
        demo(panel)
        card = render(gather(), panel.w, panel.h)
        panel.full(card)
        panel.sleep()
        print("demo finished")
        return

    last_sig, card = None, None
    last_ok = None
    tab = 0
    touch = TouchInput()
    try:
        mem, masks = open_touch()
    except Exception as e:
        mem = masks = None
        print(f"touch input unavailable: {e}", file=sys.stderr)

    last_data = 0.0
    last_log_draw = 0.0
    try:
        while True:
            # Buttons are polled continuously; the panel only redraws on a change,
            # so an untouched idle bridge costs no refreshes at all.
            if mem is not None:
                want = touch.poll(mem, masks)
                if want is not None:
                    tab = (tab + 1) % len(TABS) if want == "next" else want
                    last_sig = None                # force a redraw of the new tab

            # A pairing request pre-empts every tab until it is answered.
            req = pairing_request()
            if req is not None:
                with PanelLock():
                    panel.partial(render_pairing(req, panel.w, panel.h))
                confirmed = False
                while time.time() < req.get("expires", 0):
                    if mem is not None and touch.poll(mem, masks) is not None:
                        confirmed = True
                        break
                    time.sleep(0.05)
                answer_pairing(confirmed)
                log_line = "confirmed" if confirmed else "not confirmed"
                print(f"pairing {log_line} at the panel", file=sys.stderr)
                last_sig = None          # force the normal view back
                continue

            due = time.time() - last_data >= a.interval
            if due or last_sig is None:
                s_now = gather()
                last_data = time.time()

            if tab == 0:
                sig = "status" + signature(s_now)
            elif tab == 1:
                sig = "log" + str(read_recent(6))
            else:
                sig = "thinking" + str(read_thinking())

            # A busy bridge rewrites the activity file many times a second; the
            # panel must not chase it, so the log view redraws at a floor rate.
            if tab == 1 and sig != last_sig and time.time() - last_log_draw < LOG_MIN_REDRAW:
                time.sleep(0.05)
                continue

            if sig != last_sig:
                if tab == 0:
                    card = render(s_now, panel.w, panel.h)
                elif tab == 1:
                    card = render_log(panel.w, panel.h)
                else:
                    card = render_thinking(panel.w, panel.h)
                with PanelLock():
                    if last_sig is None and panel.partials == 0:
                        panel.full(card)
                        panel.base(card)
                    else:
                        panel.partial(card)
                last_sig = sig
                if tab == 1:
                    last_log_draw = time.time()

            last_ok = s_now["ok"]
            if a.once:
                break
            time.sleep(0.05 if mem is not None else a.interval)
    except KeyboardInterrupt:
        pass
    finally:
        panel.sleep()


if __name__ == "__main__":
    main()
