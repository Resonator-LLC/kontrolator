#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (C) 2026 Resonator LLC and contributors.
"""Black-box acceptance test for a freshly flashed tentacle.

The shipped image has no login account and no ssh, by design, so a flashed unit
can only be judged from outside: what it puts on the USB bus and what it does
over Bluetooth. That is exactly what a customer gets, which is why this test
looks the way it does.

Usage:
    verify-tentacle.py <access-code> [--name kontrolator-XXXX] [--ssid S --psk P]

The access code is printed on the boot partition as kontrolator-access-code.txt.
Supplying --ssid/--psk also exercises the settings write path; without them the
test stops after reading the settings document, which changes nothing.

Exit status is 0 only if every required check passes.
"""
from __future__ import annotations

import argparse
import re
import subprocess
import sys
import time

from CoreBluetooth import (CBCentralManager, CBUUID,
                           CBCharacteristicWriteWithResponse)
from Foundation import NSObject, NSRunLoop, NSDate, NSData

SVC = "4B564D00-6B76-6D5F-6B6E-74726C723031"
CHARS = {
    "frames":    "4B564D01-6B76-6D5F-6B6E-74726C723031",
    "status":    "4B564D02-6B76-6D5F-6B6E-74726C723031",
    "responses": "4B564D03-6B76-6D5F-6B6E-74726C723031",
    "note":      "4B564D04-6B76-6D5F-6B6E-74726C723031",
    "config-req":  "4B564D05-6B76-6D5F-6B6E-74726C723031",
    "config-data": "4B564D06-6B76-6D5F-6B6E-74726C723031",
}

results: list[tuple[str, bool, str]] = []
state = {"peripheral": None, "chars": {}, "subscribed": False, "doc": ""}
chunks: dict[int, bytes] = {}


def check(name: str, ok: bool, detail: str = "") -> None:
    results.append((name, ok, detail))
    print(f"  {'PASS' if ok else 'FAIL'}  {name}{'  ' + detail if detail else ''}")


def usb_check() -> None:
    """What the target machine sees on the wire."""
    out = subprocess.run(["ioreg", "-c", "IOHIDDevice", "-r", "-l"],
                         capture_output=True, text=True).stdout
    blocks = [b for b in out.split("+-o ") if "kontrolator" in b]
    check("USB: device enumerates as a kontrolator HID device", bool(blocks),
          f"{len(blocks)} HID node(s)")
    usages = {m for b in blocks for m in re.findall(r'"PrimaryUsage" = (\d+)', b)}
    check("USB: keyboard usage present", "6" in usages, f"usages seen: {sorted(usages)}")


class D(NSObject):
    def centralManagerDidUpdateState_(self, c):
        if c.state() == 5:
            c.scanForPeripheralsWithServices_options_([CBUUID.UUIDWithString_(SVC)], None)

    def centralManager_didDiscoverPeripheral_advertisementData_RSSI_(self, c, p, d, rssi):
        if state["peripheral"]:
            return
        name = d.get("kCBAdvDataLocalName") or ""
        if WANT and not name.startswith(WANT):
            return
        state["name"], state["rssi"] = name, rssi
        state["peripheral"] = p
        c.stopScan()
        p.setDelegate_(self)
        c.connectPeripheral_options_(p, None)

    def centralManager_didConnectPeripheral_(self, c, p):
        p.discoverServices_([CBUUID.UUIDWithString_(SVC)])

    def peripheral_didDiscoverServices_(self, p, err):
        for s in p.services():
            if str(s.UUID()).upper() == SVC:
                p.discoverCharacteristics_forService_(None, s)

    def peripheral_didDiscoverCharacteristicsForService_error_(self, p, svc, err):
        for c in svc.characteristics():
            state["chars"][str(c.UUID()).upper()] = c
        state["discovered"] = True

    def peripheral_didUpdateNotificationStateForCharacteristic_error_(self, p, c, err):
        if not err:
            state["subscribed"] = True

    def peripheral_didUpdateValueForCharacteristic_error_(self, p, c, err):
        if err:
            return
        raw = bytes(c.value())
        head, _, body = raw.partition(b" ")
        try:
            i, n = (int(x) for x in head.split(b"/"))
        except ValueError:
            return
        chunks[i] = body
        state["last_chunk"] = time.time()
        if len(chunks) == n:
            state["doc"] = b"".join(chunks[k] for k in sorted(chunks)).decode("utf-8", "replace")


def pump(seconds: float) -> None:
    end = time.time() + seconds
    while time.time() < end:
        NSRunLoop.currentRunLoop().runUntilDate_(NSDate.dateWithTimeIntervalSinceNow_(0.2))


def request(text: str, wait: float = 6.0, tries: int = 3) -> str:
    """Send a request and reassemble the reply, per Addendum G.3.

    The i/N prefix tells the client how many chunks to expect, so a lost
    notification is detectable: wait a short while after the last chunk, and if
    the document is still incomplete, re-issue the whole request. GET is
    idempotent and documents are hundreds of bytes, so repeating is cheap.
    """
    data = NSData.dataWithBytes_length_(text.encode(), len(text.encode()))
    for attempt in range(1, tries + 1):
        chunks.clear()
        state["doc"] = ""
        state["last_chunk"] = time.time()
        state["peripheral"].writeValue_forCharacteristic_type_(
            data, state["chars"][CHARS["config-req"]], CBCharacteristicWriteWithResponse)
        deadline = time.time() + wait
        while time.time() < deadline:
            pump(0.3)
            if state["doc"]:
                return state["doc"]
            # 3 s of silence after something arrived means a chunk was lost.
            if chunks and time.time() - state["last_chunk"] > 3.0:
                break
        if attempt < tries:
            print(f"        (incomplete reply, re-requesting: attempt {attempt + 1})")
    return state["doc"]


ap = argparse.ArgumentParser()
ap.add_argument("code", help="access code from kontrolator-access-code.txt")
ap.add_argument("--name", default="kontrolator", help="advertised name prefix")
ap.add_argument("--ssid")
ap.add_argument("--psk")
a = ap.parse_args()
WANT = a.name

print("USB, as the target machine sees it:")
usb_check()

print("\nBluetooth, as a phone sees it:")
delegate = D.alloc().init()
manager = CBCentralManager.alloc().initWithDelegate_queue_(delegate, None)
pump(20)

check("BLE: advertising and connectable", state["peripheral"] is not None,
      f"{state.get('name', '')} rssi={state.get('rssi', '')}")
if not state["peripheral"]:
    sys.exit(1)

pump(4)
missing = [n for n, u in CHARS.items() if u not in state["chars"]]
check("BLE: all six characteristics present", not missing,
      f"missing: {missing}" if missing else "")

for attempt in range(4):
    state["peripheral"].setNotifyValue_forCharacteristic_(
        True, state["chars"][CHARS["config-data"]])
    pump(5)
    if state["subscribed"]:
        break
check("BLE: encrypted subscription (pairing works)", state["subscribed"],
      "" if state["subscribed"] else "central would not bond")

if state["subscribed"]:
    doc = request("GET")
    check("config: refused before authorisation", "unauthorised" in doc, doc.strip()[:48])
    doc = request(f"AUTH {a.code}")
    check("config: access code accepted", "authorised" in doc, doc.strip()[:48])
    doc = request("GET", 8)
    check("config: settings document returned", "ktr:Tentacle" in doc, f"{len(doc)} bytes")
    check("config: password is write-only", "wifi.psk" in doc and "ktr:secret true" in doc)
    # Addendum C.4: the claim "authorisation is per connection and forgotten on
    # disconnect" only means something if a test would FAIL when it is false.
    # A single connection cannot show it; this is the check that caught the bug.
    print("\n  reconnecting, to test that authorisation does not persist:")
    manager.cancelPeripheralConnection_(state["peripheral"])
    pump(4)
    state["subscribed"] = False
    manager.connectPeripheral_options_(state["peripheral"], None)
    pump(6)
    for attempt in range(3):
        state["peripheral"].setNotifyValue_forCharacteristic_(
            True, state["chars"][CHARS["config-data"]])
        pump(4)
        if state["subscribed"]:
            break
    doc = request("GET")
    check("config: authorisation NOT carried across a new connection",
          "unauthorised" in doc, doc.strip()[:48] or "no reply")

    if a.ssid:
        request(f"AUTH {a.code}")
        request(f"SET wifi.ssid {a.ssid}")
        if a.psk:
            request(f"SET wifi.psk {a.psk}")
        out = request("APPLY", 45)
        check("config: Wi-Fi applied", "connected" in out.lower(), out.strip()[:60])

failed = [r for r in results if not r[1]]
print(f"\n{len(results) - len(failed)}/{len(results)} checks passed")
sys.exit(1 if failed else 0)
