<p align="center">
  <img src="docs/assets/kontrolator.png" width="116" height="116" alt="">
</p>
<h1 align="center">kontrolator</h1>
<p align="center"><strong>Use your phone as a keyboard and trackpad for a nearby screen.</strong></p>
<p align="center">
  <strong><a href="https://groups.google.com/g/kontrolator-testers">Join the Android testing group</a>
  &nbsp;→&nbsp; <a href="https://play.google.com/apps/testing/am.resonator.kontrolator">Become a tester on Google Play</a></strong><br>
  Use the same Google account for both steps, then install the app from Google Play.
</p>

<p align="center">
  <a href="https://kontrolator.com/testing">Testing guide</a> ·
  <a href="apps/android/README.md">Android</a> ·
  <a href="apps/ios/README.md">iPhone</a> ·
  <a href="firmware/README.md">Firmware</a> ·
  <a href="docs/ble-protocol.md">Protocol</a> ·
  <a href="CONTRIBUTING.md">Contribute</a>
</p>

Point the camera at a monitor, move the cursor on the live view and type
from your phone. The computer sees a standard Bluetooth or USB input device.
You can leave its software and network settings alone.

## Choose a connection

| What you have | How it connects | Start here |
| --- | --- | --- |
| Android 9+ and a computer that accepts a Bluetooth keyboard | The phone acts as a Bluetooth keyboard and mouse. Requires the Android HID device profile. | [Pair directly](apps/android/README.md#pair-directly) |
| Android 9+ or iOS 17+ and a computer with USB | A Raspberry Pi Zero 2 W receives input over Bluetooth LE and sends it over USB. We call this bridge a **tentacle**. | [Build a USB tentacle](firmware/pi-image/README.md) |
| A Flipper Zero for experimenting | The Flipper bridges Bluetooth LE to USB. The Android assistant uses keyboard actions only on this link. | [Build the Flipper app](firmware/flipper/kontrolator/README.md) |

> [!IMPORTANT]
> Use a bridge in trusted surroundings and unplug it when finished.
> Nearby devices can send input through the bridge's unpaired Bluetooth LE
> control service. [Read the security notes](SECURITY.md) before connecting.

## Your first connection

**Android without a bridge** — install the test build above or
[build from source](apps/android/README.md#build-from-source). In **Devices**,
tap **Make discoverable**. Open Bluetooth settings on the computer and pair
with the phone.

**Android or iPhone with a bridge** — connect a tentacle to the computer
with a USB data cable. Tap **Scan** on Android or select the bridge under
**Bridges** in the [iPhone app](apps/ios/README.md).

Open an empty document on the computer and point the camera at the screen.
Drag a finger across the view to move the pointer. Tap to click, tap with
two fingers to right-click or drag with two fingers to scroll. Open the
keyboard and type a few words.

## Optional Android assistant

Manual control works without a model or API key. To try the assistant,
choose a provider under **Model** and ask a question about the screen.
The phone sends your instruction and a still image to the selected service.
Keep sensitive content out of frame. The [Android guide](apps/android/README.md#assistant)
explains provider choices and when actions need approval.

## Inside the repository

| Directory | What lives there |
| --- | --- |
| [apps/android/app](apps/android/app/) | Camera, touch controls, Bluetooth and assistant UI |
| [apps/android/core](apps/android/core/) | Kotlin codecs, connection state, input coordination, planning and JVM tests |
| [apps/ios](apps/ios/) | Swift app, XcodeGen project and tests |
| [firmware](firmware/README.md) | Bridge implementations and the Raspberry Pi image builder |
| [docs](docs/ble-protocol.md) | Frame format, HID reports, capability flags and test vectors |

## Contributing and licensing

Start with the [contribution guide](CONTRIBUTING.md) for tests and commit
sign-off. Report security issues [privately](SECURITY.md#report-a-vulnerability).

Original app and firmware code uses [Apache 2.0](LICENSE). The Flipper USB
adapter is GPLv3 and brand assets are reserved. See the [licensing details](COPYING.md),
[notice](NOTICE) and [trademark policy](TRADEMARKS.md) before distributing a build.

[Website](https://kontrolator.com) · [Privacy](https://kontrolator.com/privacy) · [Terms](https://kontrolator.com/terms)
