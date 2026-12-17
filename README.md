<p align="center">
  <img src="docs/assets/kontrolator.png" width="116" height="116" alt="">
</p>
<h1 align="center">Kontrolator</h1>
<p align="center"><strong>An AI assistant that controls any device your Android phone can see and connect to.</strong></p>
<p align="center">
  <strong><a href="https://groups.google.com/g/kontrolator-testers">Join the Android testing group</a>
  &nbsp;→&nbsp; <a href="https://play.google.com/apps/testing/am.resonator.kontrolator">Become a tester on Google Play</a></strong><br>
  Use the same Google account for both steps, then install the app from Google Play.
</p>

<p align="center">
  <a href="https://kontrolator.com/testing">Testing guide</a> ·
  <a href="apps/android/README.md">Android</a> ·
  <a href="firmware/README.md">Firmware</a> ·
  <a href="docs/ble-protocol.md">Protocol</a> ·
  <a href="CONTRIBUTING.md">Contribute</a>
</p>

Point your phone’s camera at the screen, connect over **Bluetooth** or
through a **USB tentacle**, and tell Kontrolator what you want done.

> “Open display settings and tell me the current resolution. Leave it unchanged.”

Kontrolator reads the screen through the camera, sends keystrokes and
clicks to the device, then looks again to see what changed. It can use
that new view to decide what to do next. The device just needs to accept
the relevant keyboard or mouse input. There’s nothing to install on it.

## Give the assistant a task

1. **Connect your device.** Install the Android test build above or
   [build from source](apps/android/README.md#build-from-source).
   [Pair directly](apps/android/README.md#pair-directly) or
   [connect a tentacle](apps/android/README.md#connect-a-tentacle).
2. **Show Kontrolator the screen.** Keep the whole display in view and
   the text legible. Your selected model receives your instruction and
   a still image, so keep private information out of frame.
3. **Say or type what you want.** In snap mode, review the first step
   and tap **Run**. Kontrolator can continue as the screen changes.
   Higher-risk actions require confirmation. Tap **Stop** to interrupt.

Choose the hosted AI or bring your own model key under **Model**.
The [Android guide](apps/android/README.md#assistant) covers hands-free
control, camera setup and model costs.

## How Kontrolator reaches the device

| Connection | What you need | Setup |
| --- | --- | --- |
| Direct Bluetooth | An Android 9+ phone with the Bluetooth HID device profile and a target that accepts Bluetooth input | [Pair the phone](apps/android/README.md#pair-directly) |
| USB tentacle | A Raspberry Pi Zero 2 W and a target that accepts a USB keyboard and mouse | [Build the bridge](firmware/pi-image/README.md) |
| Flipper Zero | A Flipper connected to the target over USB. The assistant uses keyboard actions only on this experimental link. | [Build the Flipper app](firmware/flipper/kontrolator/README.md) |

A **tentacle** receives the assistant’s actions from the phone over
Bluetooth LE and delivers them to the target over USB.

> [!IMPORTANT]
> Use a tentacle in trusted surroundings and unplug it when finished.
> Nearby devices can send input through its unpaired Bluetooth LE
> control service. [Read the security notes](SECURITY.md) before connecting.

## Take over manually

You can also use the camera view as a trackpad and type from your phone.
[Manual controls](apps/android/README.md#manual-controls) work without
a model request.

## Inside the repository

| Directory | What lives there |
| --- | --- |
| [apps/android/app](apps/android/app/) | Assistant UI, camera capture, Bluetooth and manual controls |
| [apps/android/core](apps/android/core/) | Task planning, action checks, input coordination, codecs and JVM tests |
| [firmware](firmware/README.md) | Bridge implementations and the Raspberry Pi image builder |
| [docs](docs/ble-protocol.md) | Frame format, HID reports, capability flags and test vectors |

## Contributing and licensing

Start with the [contribution guide](CONTRIBUTING.md) for tests and commit
sign-off. Report security issues [privately](SECURITY.md#report-a-vulnerability).

Original app and firmware code uses [Apache 2.0](LICENSE). The Flipper USB
adapter is GPLv3 and brand assets are reserved. See the [licensing details](COPYING.md),
[notice](NOTICE) and [trademark policy](TRADEMARKS.md) before distributing a build.

[Website](https://kontrolator.com) · [Privacy](https://kontrolator.com/privacy) · [Terms](https://kontrolator.com/terms)
