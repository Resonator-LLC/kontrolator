# Contributing to Kontrolator

Bug reports, fixes, tests and documentation are welcome. For security
issues, use the [private reporting channel](SECURITY.md#report-a-vulnerability).

## Find a starting point

- **Assistant behavior** — describe the request, what the camera could see,
  the proposed actions and the result on the device. Include the model,
  connection type and whether you used snap or hands-free mode.
- **Connection or input bug** — include the phone model and OS, target OS,
  app revision, connection type and bridge firmware version. Describe
  what you saw on the target and what you expected.
- **Protocol change** — check the [frame format and test vectors](docs/ble-protocol.md).
  Update the encoders, consumers and relevant vectors together.
- **Build or documentation fix** — try the instructions from a clean checkout.
  Identify any local tool, device or account needed to reproduce the result.

Remove keys, wallet codes, device addresses and private screen content from
reports, logs and screenshots.

## Testing

Choose the checks that exercise your change. Run these commands from the
repository root.

| Area | Check |
| --- | --- |
| [Android](apps/android/README.md) | `(cd apps/android && ./gradlew :core:test :app:assembleDebug)` |
| [Pi bridge](firmware/pi-gadget/README.md) | `python3 -m compileall -q firmware/pi-gadget firmware/pi-image` and `bash -n firmware/pi-image/build.sh` check syntax. Validate USB and Bluetooth on hardware. |
| [Pi image](firmware/pi-image/README.md) | Use the manual **Tentacle image** workflow or build locally and verify the checksum. |

To test the Flipper frame parser and HID state handling with a host C compiler,
run the following without attaching a device.

```sh
cd firmware/flipper
cc -std=c11 -Wall -Wextra -Werror -Ikontrolator test/test_ch9329.c \
  kontrolator/ch9329.c kontrolator/hid_sink.c -o /tmp/kontrolator-hid-test
/tmp/kontrolator-hid-test
```

For input changes, use a test computer with an empty document. Verify typing,
pointer movement and clicks separately. Disconnect while holding a modifier,
reconnect and confirm that the next key arrives unmodified. Record the
connection type and any hardware checks you could not run.

## Submit a change

Keep each pull request focused. Describe the problem, how you fixed it and
how you tested the result. Add regression tests for changed behavior.
Identify the origin and license of any third-party material and preserve
the applicable notices.

### Sign off your commits

We use the [Developer Certificate of Origin](https://developercertificate.org/).
Sign off each commit to certify that you have the right to submit your
contribution under the applicable license.

```sh
git commit -s
```

This adds a `Signed-off-by: Your Name <you@example.com>` line. New project
code uses [Apache 2.0](LICENSE). Changes to the [Flipper USB adapter](COPYING.md#flipper-zero)
remain GPLv3. No separate contributor license agreement is required.

Review the [trademark policy](TRADEMARKS.md) before distributing your own build.
