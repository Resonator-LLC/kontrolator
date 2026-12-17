# Kontrolator bridge for Flipper Zero

Phone --BLE--> Flipper --USB--> target. The Flipper serves the Kontrolator control
GATT service ([bridge protocol](../../../docs/ble-protocol.md#flipper), Addenda C and D) and appears to the machine on
its USB port as the same keyboard + mouse + absolute pointer the Pi gadget presents.

Layout:

    application.fam       FAP manifest (appid kontrolator_bridge, category Bluetooth)
    kontrolator.c/.h      app: worker thread, status publishing, watchdog, screen
    ch9329.c/.h           frame parser/builder (host-tested, see ../test)
    hid_sink.c/.h         report state, retry queue, held-state watchdog
    bridge_profile.c/.h   BLE profile + control service (frames/status/responses)
    usb_hid_kvm.c/.h      custom USB HID interface, report map from the Pi gadget
    hid_report_desc.inc   generated from firmware/pi-gadget/kontrolator-gadget.sh
    advprobe.c            second FAP (kontrolator_advprobe): BLE-only advertising diagnostic

## License

The bridge includes a GPLv3 USB adapter. See [firmware licensing](../../../COPYING.md#flipper-zero)
and the [GPLv3 text](../LICENSE-GPL-3.0) before distributing the bridge FAP.

## Build

Official release firmware (SDK channel `release`, API 87.x as of 1.4.3).

    uv tool install ufbt            # once
    ufbt update --channel=release   # once, matches the Flipper's firmware
    ufbt                            # -> dist/kontrolator_bridge.fap
    ufbt lint                       # clang-format check (ufbt format to fix)

Host tests for the codec and sink (no toolchain needed):

    cd ../test && gcc -std=c11 -Wall -Wextra -Werror -I../kontrolator \
        test_ch9329.c ../kontrolator/ch9329.c ../kontrolator/hid_sink.c -o /tmp/t && /tmp/t

## Install

Copy `dist/kontrolator_bridge.fap` to `SD/apps/Bluetooth/` with qFlipper.
Open the app and connect the Flipper to a test machine. The app takes over
the USB port as a keyboard and mouse. Hold Back to return to USB serial mode.

## On the Flipper

Screen: advertised name (`kXXXX`), BLE state (adv / phone), USB state
(target up / no target + lock LEDs), frame counters (ok / bad / dropped), held
state, watchdog fires, queued reports, status byte. Buttons for self-test
without a phone: OK types `a`, arrows move the mouse, long OK jumps the absolute
pointer to screen centre. Hold Back to exit.

## Notes

- Name budget: the radio stack accepts at most 5 name characters next to the
  128-bit service UUID (flags + UUID list + the stack's own TX-power entry fill
  the rest of the 31 bytes; 6+ characters fail with BLE_STATUS_INVALID_PARAMS,
  measured with the `kontrolator_advprobe` FAP in this directory). The SDK
  exposes no scan-response control, hence `kXXXX`. Apps discover by UUID and
  show whatever name is advertised.
- macOS shows Keyboard Setup Assistant on first enumeration and swallows keys
  until it is dismissed (same as the Pi gadget).
- No pairing/bonding on the control service; the app keeps its own (empty) key
  file under apps_data so the Flipper's bonds are never touched.
