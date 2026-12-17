#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (C) 2026 Resonator LLC and contributors.
"""Sustained Bluetooth soak against a tentacle, to test the radio risk.

The question: these boards serve Wi-Fi and Bluetooth from one radio, and our
development units have twice vanished after Bluetooth work. The shipped image
associates no Wi-Fi at all, so a flashed unit is Bluetooth-only. If such a unit
survives sustained Bluetooth traffic, the shipping configuration is stable and
the risk clears, whatever our bench units do.

Pass: the unit answers for the whole run.
Fail: it stops answering, and the run reports when and after how many cycles.

Usage: soak-bluetooth.py <access-code> [--name kontrolator-XXXX] [--minutes 30]
"""
from __future__ import annotations

import argparse
import sys
import time

from CoreBluetooth import (CBCentralManager, CBUUID,
                           CBCharacteristicWriteWithResponse)
from Foundation import NSObject, NSRunLoop, NSDate, NSData

SVC = "4B564D00-6B76-6D5F-6B6E-74726C723031"
CFG_REQ = "4B564D05-6B76-6D5F-6B6E-74726C723031"
CFG_DATA = "4B564D06-6B76-6D5F-6B6E-74726C723031"

state: dict = {"peripheral": None, "chars": {}, "subscribed": False, "doc": "",
               "last_chunk": 0.0, "connected": False}
chunks: dict[int, bytes] = {}


def stamp() -> str:
    return time.strftime("%H:%M:%S")


class D(NSObject):
    def centralManagerDidUpdateState_(self, c):
        if c.state() == 5:
            state["ready"] = True

    def centralManager_didDiscoverPeripheral_advertisementData_RSSI_(self, c, p, d, rssi):
        name = d.get("kCBAdvDataLocalName") or ""
        if state["peripheral"] or (WANT and not name.startswith(WANT)):
            return
        state["peripheral"], state["rssi"] = p, rssi
        c.stopScan()
        p.setDelegate_(self)
        c.connectPeripheral_options_(p, None)

    def centralManager_didConnectPeripheral_(self, c, p):
        state["connected"] = True
        p.discoverServices_([CBUUID.UUIDWithString_(SVC)])

    def centralManager_didDisconnectPeripheral_error_(self, c, p, err):
        state["connected"] = False

    def peripheral_didDiscoverServices_(self, p, err):
        for s in p.services():
            if str(s.UUID()).upper() == SVC:
                p.discoverCharacteristics_forService_(None, s)

    def peripheral_didDiscoverCharacteristicsForService_error_(self, p, svc, err):
        for c in svc.characteristics():
            state["chars"][str(c.UUID()).upper()] = c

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


def one_cycle(manager, code: str) -> tuple[bool, str]:
    """Connect, subscribe, authorise, read, disconnect. Returns (ok, detail)."""
    state.update({"peripheral": None, "chars": {}, "subscribed": False,
                  "doc": "", "connected": False})
    chunks.clear()
    manager.scanForPeripheralsWithServices_options_([CBUUID.UUIDWithString_(SVC)], None)
    deadline = time.time() + 20
    while time.time() < deadline and not state["peripheral"]:
        pump(0.3)
    manager.stopScan()
    if not state["peripheral"]:
        return False, "not advertising"

    deadline = time.time() + 12
    while time.time() < deadline and CFG_REQ not in state["chars"]:
        pump(0.3)
    if CFG_REQ not in state["chars"]:
        return False, "characteristics never discovered"

    for _ in range(3):
        state["peripheral"].setNotifyValue_forCharacteristic_(True, state["chars"][CFG_DATA])
        pump(4)
        if state["subscribed"]:
            break
    if not state["subscribed"]:
        return False, "would not subscribe"

    for req in (f"AUTH {code}", "GET"):
        chunks.clear()
        state["doc"] = ""
        data = NSData.dataWithBytes_length_(req.encode(), len(req.encode()))
        state["peripheral"].writeValue_forCharacteristic_type_(
            data, state["chars"][CFG_REQ], CBCharacteristicWriteWithResponse)
        deadline = time.time() + 8
        while time.time() < deadline and not state["doc"]:
            pump(0.3)
        if not state["doc"]:
            return False, f"no reply to {req.split()[0]}"

    ok = "ktr:Tentacle" in state["doc"]
    manager.cancelPeripheralConnection_(state["peripheral"])
    pump(2)
    return ok, f"{len(state['doc'])} bytes, rssi {state['rssi']}"


ap = argparse.ArgumentParser()
ap.add_argument("code")
ap.add_argument("--name", default="kontrolator")
ap.add_argument("--minutes", type=float, default=30.0)
a = ap.parse_args()
WANT = a.name

delegate = D.alloc().init()
manager = CBCentralManager.alloc().initWithDelegate_queue_(delegate, None)
pump(3)

print(f"{stamp()} soaking {a.name} for {a.minutes:g} minutes")
end = time.time() + a.minutes * 60
cycles = failures = 0
first_failure = None
while time.time() < end:
    cycles += 1
    ok, detail = one_cycle(manager, a.code)
    if not ok:
        failures += 1
        if first_failure is None:
            first_failure = (cycles, stamp(), detail)
        print(f"{stamp()} cycle {cycles}: FAIL - {detail}")
    elif cycles % 5 == 0 or cycles == 1:
        print(f"{stamp()} cycle {cycles}: ok - {detail}")
    pump(3)

print(f"\n{stamp()} done: {cycles} cycles, {failures} failures")
if first_failure:
    c, when, why = first_failure
    print(f"first failure at cycle {c} ({when}): {why}")
    print("RESULT: the unit stopped answering under sustained Bluetooth work")
else:
    print("RESULT: the unit answered every cycle; the shipping configuration held")
sys.exit(1 if failures else 0)
