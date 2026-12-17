# Kontrolator bridge protocol

Use this reference for CH9329 frames, Bluetooth LE and USB HID. The Pi Zero
2 W daemon is the reference bridge. The Android direct HID path translates
the same frames locally. Letters A through I are stable references in code
and tests. G.4, H's proposed wire format and I describe future work.

| Topic | Section |
|---|---|
| Wire bytes and test vectors | [Frames](#frames-characteristic--payload) and [checklist](#test-checklist) |
| TCP and encoding | [A and B](#addendum-a--pi-zero-2-w-gadget-bridge) |
| BLE, replies and held input | [C](#addendum-c--ble-transport-served-by-the-pi-bluez--active) |
| Flipper, optional display text, Android HID | [D](#flipper), [E](#note), [F](#phone-hid) |
| Paired configuration | [G](#config) |
| Capability reports and remote operation | [H](#capabilities) and [I](#remote) |

## Roles

The phone acts as a BLE central. A tentacle advertises the control service
as a peripheral and presents HID to the target over USB. Discover by service
UUID and let the user choose among nearby devices. The advertised name is
a label. An address may rotate. The retired ESP32 prototype used different
output modes and is outside this contract.

## Frames characteristic — payload

Send one or more complete frames per BLE write. Keep the total within
ATT MTU minus 3 and respect the characteristic limit. Support a 20-byte
payload. TCP is a byte stream and may split a frame anywhere.

`57 AB 00 CMD LEN DATA… SUM` uses hexadecimal bytes. LEN counts DATA only.
SUM is the low byte of the sum of all preceding bytes. Validate framing,
length and checksum. On corruption, resynchronize at the next header and
record invalid input. The Pi drops unsupported commands.

| CMD | Payload | Result |
|---|---|---|
| 01 GET_INFO | Empty | 81 reply, eight bytes of data |
| 02 KB_GENERAL | Modifiers, reserved zero, six key usages | Keyboard report ID 1 |
| 04 MOUSE_ABS | 02, buttons, xL, xH, yL, yH, wheel | Absolute ID 3. The Pi clamps each little-endian axis to 4095 and multiplies by 8. |
| 05 MOUSE_REL | 01, buttons, dx, dy, wheel | Relative ID 2. Motion and wheel use signed bytes. |
| 0F RESET | Empty | Release input. The Pi replies 8F with one zero byte. |

## Status characteristic

Read or subscribe to one byte. On the Pi, bit 0 means the USB gadget is
configured. Bits 1, 2 and 3 indicate Num Lock, Caps Lock and Scroll Lock.
Bit 6 is reserved for absolute input degraded to relative. The Pi currently
does not set it. Bit 7 flags invalid input. A cleared degradation bit alone
cannot prove that a host moved its cursor.

## Test checklist

Use these vectors to check the Android, Swift and desktop codecs.
Use an inert target for physical checks.

| Action | Hexadecimal frame |
|---|---|
| GET_INFO | `57 AB 00 01 00 03` |
| Press A | `57 AB 00 02 08 00 00 04 00 00 00 00 00 10` |
| Release keys | `57 AB 00 02 08 00 00 00 00 00 00 00 00 0C` |
| Move +10, +10 | `57 AB 00 05 05 01 00 0A 0A 00 21` |
| RESET | `57 AB 00 0F 00 11` |

Subscribe before probing. Verify the reply, key release, relative movement,
status changes and disconnect behavior. See [testing](../CONTRIBUTING.md#testing).

## Addendum A — Pi Zero 2 W gadget bridge

The [daemon](../firmware/pi-gadget/kontrolator_gadgetd.py) translates
frames to `/dev/hidg0` for keyboard and `/dev/hidg1` for pointer reports.
TCP port 8329 is a plaintext development path without authentication.
The [image stage](../firmware/pi-image/stage-tentacle/00-install/01-run.sh)
sets the service to loopback. The standalone daemon defaults to all
interfaces. Check the actual launch arguments before testing.

### Addendum A.1 — port convention

On TCP, replies come back on the same connection. GET_INFO data is
`[version, target, LEDs, 0, 0, 0, 0, 0]` on the Pi and Flipper.
Version 0x30 identifies the Pi, 0x31 the Flipper and 0x38 the NanoKVM
CH9329 chip. LEDs use bits 0 through 2 for Num, Caps and Scroll.

### Addendum B — client encoder semantics
- Six-slot overflow: a 7th simultaneous key press is dropped by the client encoder
  (no HID rollover-error report). Revisit only if an NKRO-ish use case appears.
- On release, remaining held keys compact toward slot 0: the report is a function
  of the held set, not press order.
- MOUSE_ABS support and an ASCII→usage typing table belong to the encoder contract
  even where a client's UI does not yet use them.

### Addendum A.2 — field notes from the first wired verification (2026-09-04, macOS target)
- Enumerates as "kontrolator pi-gadget" (VID 0x1d6b PID 0x0104), two HID interfaces,
  both bound by AppleUserHIDEventDriver. Abs pointer is pixel-exact on macOS — no
  abs→rel degradation (status bit 6 clear).
- macOS pops KeyboardSetupAssistant on first connect and swallows keystrokes until
  dismissed (mouse works throughout). A first-run "keyboard does nothing" report on
  macOS is expected behavior.
- Pi Zero 2 W: only the MIDDLE micro-USB socket (marked USB, next to mini-HDMI)
  carries data; the outer PWR IN is power-only.
- LED output-report path verified: host Caps Lock → GET_INFO lock byte 0x00→0x02→0x00.

## Addendum C — BLE transport served by the Pi (BlueZ) — ACTIVE

The phone talks to the Pi over **Bluetooth LE**. BLE GATT and the development
TCP endpoint on port 8329 share the same frame parser and HID devices.

### GATT layout
| item | UUID | properties |
|---|---|---|
| Control service | `4b564d00-6b76-6d5f-6b6e-74726c723031` | primary, advertised |
| Frames | `4b564d01-6b76-6d5f-6b6e-74726c723031` | write-without-response, write |
| Status | `4b564d02-6b76-6d5f-6b6e-74726c723031` | read, notify (bitfield per spec §Status) |
| Responses | `4b564d03-6b76-6d5f-6b6e-74726c723031` | notify — **CH9329 response frames verbatim** |

- Advertised name: `kontrolator-<last 2 MAC bytes>`; service UUID in adv payload
  (centrals scan-filter on it).
- Frames carry the same bytes as TCP. Send 1..n complete CH9329 frames per
  write, ≤ MTU−3, no fragmentation across writes. Centrals request the largest MTU
  (iOS negotiates ~185+ automatically).
- **GET_INFO over BLE**: answered on the Responses characteristic with the same
  bytes as TCP (`57 AB 00 81 08 30 …`) — a central's existing response parser
  reuses unchanged. RESET ack likewise. Subscribe to Responses before probing.
- Ordinary control writes do not require pairing. Configuration has separate
  requirements in G. The same daemon serves both transports.

### Addendum C.1 — hard requirements for the Pi's BLE side (from the iOS central, ratified)
1. Service UUID advertised in the advertisement itself (LEAdvertisement1 ServiceUUIDs), not just the GATT table.
2. LocalName "kontrolator-XXXX" in the advertisement.
3. All three characteristics present (frames WNR+write, status read+notify, responses notify).
4. Responses (and status) must carry a CCCD — centrals subscribe before probing and refuse the bridge otherwise.
5. GET_INFO answered on responses, byte-identical to TCP (LEN-8 shape frozen).
6. No pairing/encryption on the control service in v1.
7. Accept 1..n whole frames per write; resync on garbage.
8. Accept small MTUs (20-byte payloads legal); ≥185 welcome.
9. **SAFETY: release-all (keyboard + buttons) on ANY control-link drop** — BLE disconnect,
   TCP close, or timeout — regardless of whether a RESET frame arrived. An abrupt drop
   after a key-down must not leave the key held on the target. (Applies to both transports.)
10. Notify status on change, not only on read.
11. Keep advertising while one central is connected.

### Addendum C.2 — Pi advertising

Try BlueZ RegisterAdvertisement first. On a clean Pi it advertised the full
name and UUID. A manual advertising session can interfere with registration.
The fallback uses legacy Add Advertising over the kernel management socket.
Verify the radio is powered, unblocked and discoverable from a second device.
Registration alone can succeed while the adapter is unpowered.

### Addendum C.3 — held input and status

BLE disconnect detection can take longer than a safe key hold. While a
key or button is down, clients refresh its state once per second without
repeating movement deltas. A bridge must attempt release after three
seconds without a valid frame if state is held. There is no keepalive
requirement while idle. Direct phone HID has no separate bridge watchdog.

Derive status from observations. A successful registration call does not
prove that an advertisement reached the air or that a host received input.

### Addendum C.4 — identity and verification

BLE addresses may rotate. Use the BlueZ device path for per-connection
parser state. Persistent identity needs a bond or authenticated application
identifier. Do not retain authorization across connections.

For each documented invariant, include a test that would fail if it were
false. Repeat it across connections when state might leak. For example,
after a successful AUTH, reconnect and verify that GET is refused until
a new AUTH succeeds.

### Addendum C.5 — bridge HID writes

- Preserve key and button transitions during bursts. On EAGAIN wait for
  endpoint writability and retry. Only pure movement deltas may be dropped.
- Track the last successfully written state. A failed release must leave
  the watchdog armed so the bridge can retry.

Test a failed release explicitly. The current Pi `release_all` clears the
hold timer after attempting both writes. A successful RESET response alone
cannot establish that the host released the key.

<a id="flipper"></a>

## Addendum D — Flipper Zero bridge (`firmware/flipper/kontrolator`, 2026-09-07)

The [Flipper app](../firmware/flipper/kontrolator/README.md) serves
the BLE control service and uses its USB port for wired HID. It follows
the same framing and watchdog rules as the Pi with these differences.

- GET_INFO reports 0x31. The short name `kXXXX` uses the last two address
  bytes. On firmware 1.4.3 the full UUID and five name characters fit.
  A sixth character caused advertising to fail. Check from a second device.
- The stack accepts one central. Advertising resumes on disconnect.
  The Frames characteristic limits a write to 255 bytes even with a
  larger negotiated MTU.
- USB VID/PID is 1d6b:0104. One boot keyboard interface carries report
  IDs 1, 2 and 3. Target connected means the host configured the device
  and the bus is active. The app replaces the USB serial console until exit.
- Flipper release also zeroes report 3. The Pi sends reports 1 and 2.

### Addendum D.1 — field evidence

The 7 September 2026 Mac self-test verified local keyboard and pointer
reports. A Mac central also observed status 01 → 05 → 01 on Caps Lock,
GET_INFO `57 AB 00 81 08 31 01 00 00 00 00 00 00 BD` and RESET response
`57 AB 00 8F 01 00 92`. On 12 September, Android → BLE → Flipper → iPad
delivered keyboard input but showed no pointer movement. See H.2.

<a id="note"></a>

## Addendum E — Note characteristic

| item | UUID | properties |
|---|---|---|
| Note | `4b564d04-6b76-6d5f-6b6e-74726c723031` | write, write-without-response |

- Payload: UTF-8 text, NOT CH9329 frames. Bridges MAY display it (e.g. the Pi's
  panel); they MUST NOT interpret it as input under any circumstances.
- Bridges truncate at 240 bytes and collapse whitespace. A write replaces any
  previous note (idempotent). No response, no notify.
- Invalid UTF-8: the write is dropped and counted, never lossy-decoded onto a display.
- OPTIONAL on both sides: a bridge simply omits the characteristic; a central MUST
  treat its absence as normal and degrade silently.
- Client caveat (field-verified): a central that caches the GATT table from before a
  service gained this characteristic may not see it — re-discover services or
  forget-and-reconnect after a bridge upgrade.
- Rationale: display text rides a separate characteristic so the frames
  characteristic stays a pure binary HID contract.

<a id="phone-hid"></a>

## Addendum F — Android phone as HID

The phone is the bridge. The app
registers as a Bluetooth HID device (classic HID profile over BR/EDR via
Android's `BluetoothHidDevice`; not HOGP) and the target pairs with the phone
as it would with any keyboard+mouse. Everything above the link seam is
unchanged — the input coordinator still emits CH9329 frames, and this link
decodes them back into the HID reports they carry (`HidReportDecoder`) instead
of sending CH9329 bytes over the air. iOS uses the bridge path.

### Identity (SDP record)

| field | value |
|---|---|
| service name | `kontrolator` |
| description | `kontrolator phone keyboard and trackpad` |
| provider | `rahar` |
| device subclass | `SUBCLASS1_COMBO` (keyboard + pointing device) |
| report map | below |

Hosts pair with the *phone*, so the evdev/IOHID names follow the phone's
Bluetooth name, not the SDP service name (Debian shows "REDMI A7 Pro Keyboard"
/ "… Mouse"). Pairing/bonding is required here — it is the host's own HID
pairing (standard SSP), unlike the control service (C.1 #6, no bonding).
Reconnect targets come from the adapter's bond list, i.e. bonding-derived
identity, which is what C.4 permits.

### Report map — identity with the bridges, and the ID 3 difference

Keyboard and relative mouse are byte-identical to the pi-gadget's descriptors
(`firmware/pi-gadget/kontrolator-gadget.sh`): `hid.usb0`'s keyboard descriptor
= **report ID 1** (boot layout, 8-bit modifiers, reserved byte, 5 LED output
bits + 3 padding, six key slots 0..101). The *relative* collection
of `hid.usb1` = **report ID 2** (5 buttons + 3 padding, int8 X/Y/wheel). Since
app 0.4.4 the *absolute* collection of `hid.usb1` follows as **report ID 3**
(5 buttons + 3 padding, X/Y 16-bit 0..32767 absolute, int8 relative wheel) —
with two descriptor changes described below.

Android now declares the collections in order 1, 3, 2. The Mac grouped both
sets of buttons under RelativePointer. Putting the relative buttons last
restored clicks in the tested Mac window.
The report IDs and payloads stay the same.

| CMD | report | bytes on the interrupt channel |
|---|---|---|
| 0x02 KB_GENERAL | ID 1 | the 8 data bytes verbatim |
| 0x05 MOUSE_REL | ID 2 | data minus its `0x01` marker: `[buttons, dx, dy, wheel]` |
| 0x04 MOUSE_ABS | ID 3 | `[buttons, xL, xH, yL, yH, wheel]`, x/y = CH9329 4096ths ×8 (as gadgetd) |
| 0x0F RESET | IDs 1, 2 (+3) | zero reports on 1 and 2; on 3 the LAST x/y with buttons and wheel cleared (a zero report would fling the pointer to the top-left corner); nothing on 3 if no absolute report was ever sent |
| 0x01 GET_INFO | — | never leaves the phone (see below) |
| anything else | — | dropped and counted (`droppedFrames`); never a report |

**Pointer application usage (measured 2026-10-05, XPS 15 / Ubuntu
22.04 / BlueZ):** with the Pi's bytes verbatim, both collections declare the
application usage Mouse (`09 02`). Linux hid-input then merges them into ONE
evdev device carrying REL and ABS, libinput treats it as a relative mouse, and
the ABS_X/ABS_Y events — exact to the unit — never move the cursor. With the
absolute collection's application usage set to Pointer (`09 01`) it becomes its
own device ("REDMI A7 Pro", ABS X/Y only), handled like a QEMU/VirtualBox
tablet: `point 0.5,0.5` lands at (1919,1079) on a 3840×2160 screen from any
starting position. **The Pi gadget's `hid.usb1` likely has the same blind spot
on Linux hosts** (not yet measured there).

**X/Y preferred state on Android.** ID 3 now uses `81 22` (absolute,
No Preferred State) for X/Y. With `81 02`, macOS classified these axes
as MultiAxisPointer and the cursor stayed
still. With the updated map, all four quadrants and center passed on macOS 26.7.3.
The payload is unchanged. Linux verification of the new flag is pending.

Used by the pilotator's `point` action (`{"t":"point","x":0..1,"y":0..1}`,
fractions of the target screen), offered only to app ≥ 0.4.4 with
`pointer.absolute = forwards`.

**Re-pair cost:** the report map is part of the SDP record, and hosts cache it
at pairing (see F.1), so a host paired with a build before 0.4.4 must forget
the phone and pair again before it sees ID 3. On a BlueZ host, dropping
`/var/lib/bluetooth/<adapter>/cache/<phone>`, connecting once from the host
(`bluetoothctl connect`) and restarting bluetoothd also works without unpairing.
iOS/iPadOS handling of ID 3 is untested.

### GET_INFO, status, state

- GET_INFO is answered locally: the link synthesizes a `BridgeInfo` labelled
  `phone-HID` the moment a host connects, target-connected = host connected.
  There is no version byte on any wire in this mode; clients that show the raw
  reply show nothing.
- Status bitfield is synthesized from the host's LED output report (arrives as
  SET_REPORT on the control channel or, more often, on the interrupt channel):
  bit 0 = host connected, bits 1–3 = Num/Caps/Scroll from the LED byte. Same
  bit layout as §Status characteristic, so the Control screen is unchanged.
- GET_REPORT is answered from the last report sent per ID (all-zero before any);
  an unknown ID gets `ERROR_RSP_INVALID_RPT_ID`.
- Held-state keepalive (C.3) stays on — identical absolute reports are
  idempotent and cost nothing — **but there is no 3 s watchdog behind it**: no
  bridge exists to release a key if the process dies. Mitigations: a foreground
  service (type `connectedDevice`) keeps the process alive and the link up with
  the screen off; release-all (RESET → zero reports) runs on every teardown
  path (leave screen, background, stop mode, unregister). Documented gap, not a
  hidden one.
- One host at a time (the platform's HID device role). A host that drops the
  link within 2 s of connecting is treated as a flap (backoff keeps climbing,
  message: "it may not know this phone as a keyboard yet"); a session that
  lasted resets the retry ladder.
- The HID app registration MUST be unregistered on every teardown: a leaked
  registration blocks the HID device role phone-wide until Bluetooth restarts.
  Some OEM stacks never provide the role at all; the mode then fails with an
  honest message and the gateway modes are unaffected.

### Addendum F.1 — field notes (2026-09-06 iPhone target; 2026-09-07 Debian 13 / BlueZ 5.82 target)

- **BlueZ caches the HID SDP record at pairing.** Pairing the phone while the
  app is NOT in "This phone" mode (no HID app registered) leaves BlueZ with a
  record that has no HID descriptor; every later connection fails with
  `Could not parse HID SDP record` and no input device appears, even after the
  app registers. Recovery: on the host `bluetoothctl remove <phone>`, then pair
  again while the app is in "This phone" mode with "Make discoverable" active.
  After that: two evdev devices, "<phone name> Keyboard" and "<phone name>
  Mouse", keyboard and pointer verified. This is also why the report map is a
  pairing-time commitment (see ID 3 above). Same class of caveat as Addendum E's
  GATT cache: **re-pair after any report-map change.**
- **iPhone:** pairs from Settings → Bluetooth; keyboard works at once. The
  pointer works only with AssistiveTouch enabled (iOS policy: no pointer
  without it) — a "no mouse on iPhone" report is expected behaviour, not a bug.
- Pair-confirmation dialog on the phone: the *Pair* button sits below the fold
  in landscape; rotate or scroll. (UX note for the tester guide, not protocol.)
- Foreground-service start must happen in the service's `onCreate` on Android
  12+; deferring it past the HID proxy callback trips
  `ForegroundServiceDidNotStartInTimeException` (fixed 2026-09-07).

<a id="config"></a>

## Addendum G — Pi settings

The [Pi implementation](../firmware/pi-gadget/kontrolator_gadgetd.py)
uses encrypted GATT characteristics. The Android and iOS control paths
do not need these characteristics. A settings UI is separate work.

| Characteristic | UUID | Operation |
|---|---|---|
| Config request | `4b564d05-6b76-6d5f-6b6e-74726c723031` | Encrypted write, one UTF-8 request |
| Config data | `4b564d06-6b76-6d5f-6b6e-74726c723031` | Encrypted notify, subscribe before requesting |

| Request | Expected behavior |
|---|---|
| `AUTH <code>` | Authorize this connected device, or return a refusal. |
| `GET` | Return the Turtle settings document. Each setting describes its key, label, type and write permissions. |
| `SET <key> <value>` | Stage a Wi-Fi setting such as `wifi.ssid` or `wifi.psk`. |
| `APPLY` | Apply pending Wi-Fi settings. |
| `PASSKEY <new-code>` | Change the access code. |

### G.1 — access code and lifecycle

The [first-boot script](../firmware/pi-image/files/kontrolator-firstboot.sh)
generates a random six-digit code. It writes the code to
`kontrolator-access-code.txt` on the boot partition and the hash to
`/opt/kontrolator/passkey`. Protect the boot copy. The daemon still has
an address-derived fallback when the hash is absent. Treat a missing hash
as a provisioning issue. A subsequent code change updates the stored hash.
Secret settings must never be returned by GET or included in test logs.

### G.2 — scope of pairing

Ordinary Frames, Status and Responses require no pairing. Configuration
uses pairing and encryption plus application authorization. A bond can
persist across connections. AUTH must expire on disconnect. The Pi supports
panel confirmation and a headless pairing path. Verify the configured
method on actual hardware. Repeat the unauthorised GET check on a second
connection. See [the BlueZ verifier](../firmware/pi-image/verify-tentacle-bluez.py).

### G.3 — chunk recovery

Each notification starts with ASCII `i/N ` including the trailing space.
Numbering starts at 1. Assemble payload bytes in order before UTF-8 decoding.
Require all chunks from one reply and reject gaps or inconsistent totals.
For an incomplete GET, time out after three seconds of silence from the
request or last chunk. Retry the whole GET up to three times, then report
failure. Do not retry mutating operations on the assumption they failed.
Distinguish a failed settings probe from a device with no such setting.

<a id="capabilities"></a>

## Addendum H — bridge capabilities and observations

Today Android [derives capabilities](../apps/android/core/src/main/kotlin/am/resonator/kontrolator/core/pilotator/Capabilities.kt)
from identity and status. It labels the source `derived`. A bridge declaration
would use `declared`. An unknown link with no report differs from a report
that explicitly omits a role. The following contract guides future work.

### H.1 — roles and observations

Roles are `keyboard.boot`, `pointer.relative`, `pointer.absolute` and
`consumer`. Distinguish a report accepted by the output driver from a
verified action on the target. For every role, test a real write and an
observable result. A host should be able to request a subset of roles and
learn which the bridge can provide.

Keep slow-changing capabilities separate from live status. Identify host
configuration, protocol negotiation and feedback independently. The proposed
`responsive` bit means “seen responding” after an LED report. A quiet host
may never toggle a lock key. Test with an awake positive control before
interpreting the absence of feedback.

### H.2 — corrections and scope

1. The Flipper observation was 47 frames handed to the app's link. The
   counter cannot establish where pointer reports were lost. Compare the
   bridge's own accepted, bad and dropped counters with the target.
2. A connection or SET_PROTOCOL alone cannot prove the target is awake.
3. Use three role states. `forwards` needs evidence of a successful
   output write for a declaration. `degraded` permits only the described
   reduced behavior. `absent` excludes the role. Within a declared report,
   omitted roles are absent.
4. The Note characteristic remains optional.
5. Keep capability exchange on unpaired Status and Responses. Do not use
   configuration to discover roles. That would trigger pairing for basic
   control. The earlier configuration-based NEEDS proposal is superseded.
6. No new capability message format is implied by today's one-byte status.
   Confirm the actual encoding on both ends before relying on an extension.

<a id="remote"></a>

## Addendum I — remote operation design

The Pi image excludes the Resonator node and binds TCP to loopback.
Remote access remains a design direction. Require local opt-in, per-peer
admission, a persistent authenticated driver indicator and an immediate
local stop. A transport that cannot identify the driver cannot satisfy
that requirement. Verify each condition before making a public claim.

### G.4 — reserved remote vocabulary

The proposed settings are `ktr:remote.enabled` (default false),
`ktr:remote.admitted` (empty means nobody) and `ktr:remote.name`
(display only). Admission and enablement are local operations. Omit these
settings on units without a panel. Proposed observations are
`ktr:remote.state` (off, starting, idle, driving), `ktr:remote.driver`
(authenticated peer ID only), `ktr:remote.frames` (accepted, dropped,
coalesced) and `ktr:remote.resyncs`. These names reserve vocabulary only.
