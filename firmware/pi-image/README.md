# kontrolator tentacle image

A flashable Raspberry Pi image that boots straight into the tentacle: USB HID
gadget up, bridge daemon listening, Bluetooth advertising, no manual steps.

## Build locally

Run from `firmware/pi-image` on a Linux host with Git, curl, Docker, xz,
sha256sum and internet access. On x86 Ubuntu install `qemu-user` and
`qemu-user-binfmt` for ARM emulation. pi-gen runs a privileged Docker
container, so use a trusted checkout and a dedicated build host.

```sh
./build.sh 2026.10.02
cd .build/pi-gen/deploy
sha256sum -c kontrolator-tentacle-2026.10.02.img.xz.sha256
```

Omit the version to use the date and Git revision. To rebuild the same
version, set `KONTROLATOR_BUILD_DIR` to an empty directory. The script
refuses to reuse an existing output file. Keep the image and checksum
together when moving them.

The script pins the arm64 pi-gen revision and verifies Waveshare driver
files against `waveshare.sha256`. Review upstream changes before updating
these hashes. OS packages and the Docker base can change between builds.
Keep published images for anyone who needs the exact original bytes.

## GitHub Releases

Review [firmware licensing](../../COPYING.md#raspberry-pi-image-and-third-party-code) and bundled package notices
before publishing an image. The build includes the project's license
and attribution in `/usr/share/doc/kontrolator/`.

Run **Tentacle image** manually in Actions for a test build. Download the
artifact within seven days. Manual runs never publish a release.

To publish a reviewed revision, push a new tag such as `tentacle-v1.2.3`.
The workflow uses the part after `tentacle-v` as the image version. It
creates a GitHub Release with the compressed image and checksum after the
build succeeds. The release job needs permission to write repository
contents. Generated files and the build cache stay out of Git.

Download both files from the same release. Verify the checksum as above
with the matching filename, then write the compressed image to a microSD
card using Raspberry Pi Imager.

## What boots on the Pi

The image runs 64-bit Raspberry Pi OS Lite on a Zero 2 W. The older Zero W
requires a 32-bit image. Connect the **USB** data port to the target
computer. The optional Waveshare e-paper panel can be left disconnected.

- The USB gadget presents a keyboard, mouse and absolute pointer.
- Bluetooth LE carries phone input. The image restricts the development
  listener on port 8329 to loopback. Review the [security notes](../../SECURITY.md).
- SSH is disabled, the default account has no usable password and Wi-Fi
  is unconfigured. For shell access, configure your own user, SSH key
  and network using Raspberry Pi Imager.
- The [bridge daemon](../pi-gadget/README.md) starts at boot. The image
  includes no shared service identity or credentials.
