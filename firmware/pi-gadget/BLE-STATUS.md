# BLE front-end status — working (verified 2026-09-05)

The Pi serves the control service over Bluetooth LE alongside the TCP endpoint,
from one process that owns `/dev/hidg*`. All eleven hard requirements in
Addendum C.1 are implemented and verified from a macOS central.

## The bluetoothd advertising bug on this board, and the fix

`RegisterAdvertisement` fails on this Pi. BlueZ logs:

    src/advertising.c:add_client_complete() Failed to add advertisement: Invalid Parameters (0x0d)

A `btmon` capture shows why this is not a payload problem. BlueZ drives
advertising through Add Extended Advertising Parameters, which **succeeds** and
returns "available adv data len 31, available scan rsp data len 31", and then
Add Extended Advertising Data, which fails while carrying 18 bytes of
advertisement and 18 bytes of scan response. Both are inside the budget the
kernel itself just reported.

Five property combinations were probed through BlueZ and all five failed
identically: service UUID alone with no scan response at all, name alone,
UUID with a sixteen-character name, with an eight-character name, and with a
four-character name. A bare service UUID cannot exceed any budget, so the
31-byte limit is not the cause. The controller here is a BCM43438 with no LE
Extended Advertising, and bluetoothd's extended path is broken against it.

The legacy Add Advertising command accepts the identical bytes. So the daemon
tries BlueZ first and falls back to driving that command over the kernel
management socket, leaving GATT to BlueZ. It also sets the adapter alias,
because BlueZ appends that name to the scan response.

Two behaviours needed handling on the legacy path. The controller stops
advertising when a central connects and does not resume after the disconnect,
so the daemon re-arms the instance on both events. Re-arming on connect also
keeps the peripheral discoverable while one central is attached, which is
requirement 11.

## Verified from a macOS central

| Requirement | Result |
|---|---|
| 1, service UUID in the advertisement | Found by a UUID-filtered scan |
| 2, local name | `kontrolator-16bf`, complete, in the scan response |
| 3, three characteristics | frames 0x0c write and write-without-response, status 0x12 read and notify, responses 0x10 notify |
| 4, subscribe descriptors | Subscribed to responses and status |
| 5, GET_INFO on responses | `57 ab 00 81 08 30 01 …`, byte-identical to TCP |
| 6, no pairing | Connected and wrote with no bonding |
| 7, whole frames, resync | Same parser as TCP, per-link state |
| 8, MTU | Negotiated 182 for write-without-response |
| 9, release-all on drop | Modifier held, link cancelled with no RESET, daemon logged release-all |
| 10, status on change | Caps Lock produced status `05` then `01` |
| 11, advertise while connected | A second scan found it during a live connection |

The wired path is unchanged: a TCP GET_INFO still answers with target
connected, and all three services are active.

## Held-state watchdog (Addendum C.3, implemented)

Release-all originally fired only when BlueZ reported a disconnect, which lagged
about twenty seconds behind an abrupt drop while the link supervision timeout
expired. The ruling was a watchdog armed by held state rather than by idleness,
so a legitimate hold is never broken: the client refreshes held state every
second, and the bridge releases everything when something is held and no valid
frame has arrived for three seconds. An idle link with nothing held never trips
it, and any valid frame counts as a refresh.

Measured on the bridge, both transports:

| Case | Result |
|---|---|
| Wired, modifier held, no refresh | Released after exactly 3 s |
| Wired, modifier held, 1 s keepalives for 6 s | Never released, as intended |
| Bluetooth, modifier held, link cancelled | Released 3 s after the drop, not 20 s |

The client half of the contract, the one-second refresh while anything is held,
belongs to the phone app and is queued with the iOS work.

## Dropped-report defect and fix (Addendum C.5, 2026-09-05)

A stuck, auto-repeating key was reported in the field. Instrumenting the bridge
to log every inbound write and every HID report split the fault in one keystroke:

    14:27:46.407 BLE WRITE <- 14B 57 ab 00 02 08 00 00 14 00 00 00 00 00 20
    14:27:46.407 HID -> hidg0/kbd 01 00 00 14 00 00 00 00 00
    14:27:46.407 BLE WRITE <- 14B 57 ab 00 02 08 00 00 00 00 00 00 00 00 0c
    (no HID report for the release)

Two writes arrived and only one report went out, so the bug was here, not in the
client. Two defects compounded.

The HID devices are opened non-blocking, and the write path discarded any report
the endpoint could not take immediately. Both frames landed in the same
millisecond, the first report was still queued in the gadget driver, and the
release hit a busy endpoint and was thrown away. Dropping a mouse delta is
reasonable; dropping a state transition never is.

Worse, the safety net shared the failure domain with the thing it guarded. Held
state was recomputed from the report the bridge *intended* to send, so the
discarded release marked the keyboard as idle and disarmed the watchdog. The key
stayed down for eight seconds until a manual reset.

The fix waits briefly for the endpoint to drain instead of discarding, queues
anything still unwritten for retry from the main loop, and derives held state
from reports that actually reached the host, so a release that did not land
leaves the watchdog armed.

Verified: a burst of forty transitions in a single packet produced forty reports
with none queued or dropped, and the field keystroke test now shows every
key-down paired with its key-up, including pairs one millisecond apart.
