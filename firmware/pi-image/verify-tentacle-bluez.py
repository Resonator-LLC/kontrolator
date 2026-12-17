#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (C) 2026 Resonator LLC and contributors.
"""BlueZ (bleak) port of verify-tentacle.py's BLE/config checks, for a Linux central.

Usage: verify-tentacle-bluez.py <name> [code] [--pair]

--pair bonds before connecting. On a tentacle with a panel this is numeric
comparison: the passkey appears on the panel and must be confirmed THERE by
touch within the timeout, or the tentacle refuses (by design, Addendum G.1).
This script registers a BlueZ agent that confirms on the central side.
Without a code: checks discovery, chars, encrypted subscription, GET refused
before AUTH, and a wrong code refused. With a code: also AUTH, GET document,
write-only psk, and authorisation not carried across a reconnect.
"""
import asyncio
import sys

from bleak import BleakClient, BleakScanner

U = "4B564D0{}-6B76-6D5F-6B6E-74726C723031"
SVC = U.format(0)
CHARS = {"frames": U.format(1), "status": U.format(2), "responses": U.format(3),
         "note": U.format(4), "config-req": U.format(5), "config-data": U.format(6)}

results = []


def check(name, ok, detail=""):
    results.append((name, ok))
    print(f"  {'PASS' if ok else 'FAIL'}  {name}{'  ' + detail if detail else ''}", flush=True)


class Doc:
    def __init__(self):
        self.chunks, self.n, self.done = {}, None, asyncio.Event()

    def reset(self):
        self.chunks.clear()
        self.n = None
        self.done.clear()

    def on(self, _c, data: bytearray):
        head, _, body = bytes(data).partition(b" ")
        try:
            i, n = (int(x) for x in head.split(b"/"))
        except ValueError:
            return
        self.chunks[i], self.n = body, n
        if len(self.chunks) == n:
            self.done.set()

    def text(self):
        return b"".join(self.chunks[k] for k in sorted(self.chunks)).decode("utf-8", "replace")


async def request(client, doc, text, wait=6.0, tries=3):
    for _ in range(tries):
        doc.reset()
        await client.write_gatt_char(CHARS["config-req"], text.encode(), response=True)
        try:
            await asyncio.wait_for(doc.done.wait(), wait)
            return doc.text()
        except asyncio.TimeoutError:
            continue
    return doc.text() if doc.done.is_set() else ""


SEEN = {}


def on_adv(dev, adv):
    if adv.local_name:
        SEEN[adv.local_name] = dev


async def wait_seen(name, timeout):
    for _ in range(int(timeout * 4)):
        if name in SEEN:
            return SEEN[name]
        await asyncio.sleep(0.25)
    return None


async def open_client(name, doc=None):
    """Connect while the one long-running scanner keeps the device known to BlueZ."""
    for attempt in range(4):
        dev = await wait_seen(name, 20)
        if dev is None:
            return None
        try:
            client = BleakClient(dev, timeout=30, pair="--pair" in sys.argv)
            await client.connect()
            if doc is not None:
                await client.start_notify(CHARS["config-data"], doc.on)
            return client
        except Exception as e:  # noqa: BLE001
            print(f"        (connect attempt {attempt + 1} failed: {e!r:.80})", flush=True)
            await asyncio.sleep(2)
    return None


async def main():
    name = sys.argv[1]
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    code = args[1] if len(args) > 1 else None
    dev = await wait_seen(name, 25)
    check("BLE: advertising", dev is not None, f"{name} {dev.address if dev else ''}")
    if not dev:
        return
    doc = Doc()
    client = await open_client(name)
    check("BLE: connected", client is not None)
    if client is None:
        return
    have = {c.uuid.upper() for s in client.services for c in s.characteristics}
    missing = [n for n, u in CHARS.items() if u not in have]
    check("BLE: all six characteristics present", not missing, f"missing: {missing}" if missing else "")
    try:
        await client.start_notify(CHARS["config-data"], doc.on)
        check("BLE: encrypted subscription (pairing works)", True)
    except Exception as e:  # noqa: BLE001
        check("BLE: encrypted subscription (pairing works)", False, repr(e)[:120])
        await client.disconnect()
        return

    d = await request(client, doc, "GET")
    check("config: refused before authorisation", "unauthorised" in d, d.strip()[:48])
    # Not six digits, so it cannot collide with a real code.
    d = await request(client, doc, "AUTH not-a-code")
    check("config: wrong code refused", d.strip() == "refused", d.strip()[:48])
    d = await request(client, doc, "GET")
    check("config: still refused after wrong code", "unauthorised" in d, d.strip()[:48])

    if code:
        d = await request(client, doc, f"AUTH {code}")
        check("config: access code accepted", d.strip().startswith("authorised"), d.strip()[:48])
        d = await request(client, doc, "GET", 8)
        check("config: settings document returned", "ktr:Tentacle" in d, f"{len(d)} bytes")
        ver = [l.strip() for l in d.splitlines() if "ktr:version" in l]
        check("config: version is 2026.10.02", any("2026.10.02" in l for l in ver), ver[0] if ver else "no version line")
        check("config: password is write-only", "wifi.psk" in d and "ktr:secret true" in d)
        print("\n  reconnecting, to test that authorisation does not persist:", flush=True)
        await client.disconnect()
        await asyncio.sleep(4)
        client = await open_client(name, doc)
        if client is None:
            check("BLE: reconnected", False)
            return
        d = await request(client, doc, "GET")
        check("config: authorisation NOT carried across a new connection",
              "unauthorised" in d, d.strip()[:48] or "no reply")
    await client.disconnect()


from dbus_fast.aio import MessageBus
from dbus_fast import BusType
from dbus_fast.service import ServiceInterface, method


class AutoAgent(ServiceInterface):
    """Confirms numeric comparison like a phone user tapping Pair."""
    def __init__(self):
        super().__init__("org.bluez.Agent1")

    @method()
    def Release(self): pass

    @method()
    def RequestConfirmation(self, device: "o", passkey: "u"):
        print(f"        (agent: confirming passkey {passkey:06d})", flush=True)

    @method()
    def RequestAuthorization(self, device: "o"): pass

    @method()
    def AuthorizeService(self, device: "o", uuid: "s"): pass

    @method()
    def Cancel(self): print("        (agent: cancelled)", flush=True)


async def register_agent():
    bus = await MessageBus(bus_type=BusType.SYSTEM).connect()
    bus.export("/test/autoagent", AutoAgent())
    intro = await bus.introspect("org.bluez", "/org/bluez")
    mgr = bus.get_proxy_object("org.bluez", "/org/bluez", intro).get_interface("org.bluez.AgentManager1")
    await mgr.call_register_agent("/test/autoagent", "DisplayYesNo")
    await mgr.call_request_default_agent("/test/autoagent")
    return bus


async def run():
    bus = await register_agent()
    # BlueZ forgets an LE device as soon as discovery stops, so keep a scanner
    # running for the whole test (bluetoothctl connects fine with scan on).
    async with BleakScanner(detection_callback=on_adv):
        await main()


asyncio.run(run())
failed = [r for r in results if not r[1]]
print(f"\n{len(results) - len(failed)}/{len(results)} checks passed")
sys.exit(1 if failed else 0)
