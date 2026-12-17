# Licensing

Copyright 2026 Resonator LLC and contributors.

The original Android app, Swift prototype, firmware and build scripts use the
[Apache License, Version 2.0](LICENSE). See [NOTICE](NOTICE) for attribution
and [CONTRIBUTING.md](CONTRIBUTING.md) for the contribution process.
Use `SPDX-License-Identifier: Apache-2.0` in new project-owned source files.
Third-party components retain their own licenses and notices.

## Flipper Zero

The [USB implementation](firmware/flipper/kontrolator/usb_hid_kvm.c) and
[header](firmware/flipper/kontrolator/usb_hid_kvm.h) adapt the Flipper firmware's
[furi_hal_usb_hid.c](https://github.com/flipperdevices/flipperzero-firmware/blob/1.4.3/targets/f7/furi_hal/furi_hal_usb_hid.c).
They remain under [GNU GPL version 3](firmware/flipper/LICENSE-GPL-3.0).

The `kontrolator_bridge` target in [application.fam](firmware/flipper/kontrolator/application.fam)
includes that adapter. Distribute the combined bridge under GPLv3 with
the corresponding source and license notices. The separate Apache-2.0
files retain their own license when used independently.

## Raspberry Pi image and third-party code

The Apache license covers the project's own code inside the image.
Raspberry Pi OS, its packages, the Waveshare display drivers and other
third-party components keep their own terms and notices. Check the
licenses and source distribution requirements of bundled components
before publishing a complete image. The build installs the Kontrolator
license and notice in `/usr/share/doc/kontrolator/`.

## Brand assets

Resonator LLC reserves all rights to the Kontrolator logos and app icons.
These assets are excluded from the software license and provided to reproduce
the official build. They include the README logo, Android launcher icons,
prototype app icons, the Flipper app icon and logo artwork in `firmware/pi-gadget/assets/`.

See [TRADEMARKS.md](TRADEMARKS.md) for use of the names, logos and app
identifiers when distributing a build.
