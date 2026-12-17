#!/bin/bash -e
# SPDX-License-Identifier: Apache-2.0
# Copyright (C) 2026 Resonator LLC and contributors.
# Install the tentacle onto the image rootfs and make it come up by itself.

VERSION="$(cat "${STAGE_DIR}/00-install/files/VERSION")"

install -d "${ROOTFS_DIR}/opt/kontrolator/waveshare_epd"
install -d "${ROOTFS_DIR}/opt/kontrolator/assets"
install -d "${ROOTFS_DIR}/usr/share/doc/kontrolator"
install -m 644 files/LICENSE files/NOTICE "${ROOTFS_DIR}/usr/share/doc/kontrolator/"

install -m 755 files/bin/kontrolator_gadgetd.py   "${ROOTFS_DIR}/usr/local/bin/"
install -m 755 files/bin/kontrolator-gadget.sh    "${ROOTFS_DIR}/usr/local/bin/"
install -m 755 files/bin/kontrolator_display.py   "${ROOTFS_DIR}/usr/local/bin/"
install -m 755 files/bin/kontrolator_splash.py    "${ROOTFS_DIR}/usr/local/bin/"
install -m 755 files/bin/kontrolator-firstboot.sh "${ROOTFS_DIR}/usr/local/bin/"
install -m 644 files/waveshare_epd/*.py           "${ROOTFS_DIR}/opt/kontrolator/waveshare_epd/"
install -m 644 files/assets/*.png                 "${ROOTFS_DIR}/opt/kontrolator/assets/"
install -m 644 files/VERSION                      "${ROOTFS_DIR}/opt/kontrolator/VERSION"

for unit in kontrolator-gadget kontrolator-gadgetd kontrolator-display kontrolator-boot-splash \
            kontrolator-firstboot; do
	install -m 644 "files/units/${unit}.service" "${ROOTFS_DIR}/etc/systemd/system/"
done

# The shipped bridge listens on LOOPBACK ONLY. The device's whole purpose is
# typing into the attached computer, and the TCP endpoint has no authentication
# whatsoever, so exposing it on a network would let anyone on that network type
# into the target. Bluetooth is the intended remote path. Exposing the port on
# the network is a deliberate, documented opt-in, not the default, and it must
# not become an accident of someone turning Wi-Fi on.
sed -i "s|--port 8329|--bind 127.0.0.1 --port 8329|" \
	"${ROOTFS_DIR}/etc/systemd/system/kontrolator-gadgetd.service"

# USB gadget mode. The stock image sets dwc2 to host only under a
# compute-module section, which does not apply to a Zero, so the peripheral
# overlay has to be stated explicitly or no USB device controller appears.
cat >> "${ROOTFS_DIR}/boot/firmware/config.txt" <<-EOF

	[all]
	dtoverlay=dwc2,dr_mode=peripheral
	dtparam=spi=on
EOF
sed -i 's/$/ modules-load=dwc2/' "${ROOTFS_DIR}/boot/firmware/cmdline.txt"
sed -i 's/  */ /g' "${ROOTFS_DIR}/boot/firmware/cmdline.txt"
grep -q '^libcomposite$' "${ROOTFS_DIR}/etc/modules" || echo libcomposite >> "${ROOTFS_DIR}/etc/modules"

on_chroot << EOF
set -e
systemctl enable kontrolator-gadget.service
systemctl enable kontrolator-gadgetd.service
systemctl enable kontrolator-display.service
systemctl enable kontrolator-boot-splash.service
systemctl enable kontrolator-firstboot.service

# Bluetooth ships rfkill-BLOCKED on a fresh install, and every layer above will
# report success while nothing reaches the air. Unblocking is persisted by
# systemd-rfkill across reboots. Found on a clean second unit; the first one
# only worked because it had been unblocked by hand during debugging.
rfkill unblock bluetooth || true

# Bluetooth must be powered at boot; the appliance has no other control path.
sed -i 's/^#*AutoEnable=.*/AutoEnable=true/' /etc/bluetooth/main.conf || true
grep -q '^AutoEnable=true' /etc/bluetooth/main.conf || echo 'AutoEnable=true' >> /etc/bluetooth/main.conf

# Wi-Fi is left PRESENT but UNCONFIGURED, not blocked. The phone configures it
# over Bluetooth, so blocking the radio would break the feature; and an rfkill
# block would also defeat Imager's own network customisation, which people
# reasonably expect to work.
systemctl disable ssh.service 2>/dev/null || true

# A serial console on the OTG port would fight the HID gadget for the same port.
systemctl disable serial-getty@ttyGS0.service 2>/dev/null || true

echo "${VERSION}" > /etc/kontrolator-version
EOF

# The boot frames are rendered here rather than on the Pi so first boot draws
# them without loading an imaging library.
echo "tentacle image ${VERSION} staged"
