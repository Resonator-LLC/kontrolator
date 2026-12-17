#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Copyright (C) 2026 Resonator LLC and contributors.
# kontrolator pi-gadget bridge: build a USB HID composite gadget via configfs.
# Report map mirrors the ESP32 HOGP one (docs/ble-protocol.md):
#   /dev/hidg0 = keyboard (report ID 1, boot layout, 8 bytes + ID)
#   /dev/hidg1 = mouse (ID 2, relative) + absolute pointer (ID 3)
# Requires: dtoverlay=dwc2,dr_mode=peripheral and the libcomposite module.
set -e
G=/sys/kernel/config/usb_gadget/kontrolator

if [ "$1" = "down" ]; then
  [ -d $G ] || exit 0
  echo "" > $G/UDC || true
  rm -f $G/configs/c.1/hid.usb0 $G/configs/c.1/hid.usb1
  rmdir $G/configs/c.1/strings/0x409 $G/configs/c.1 2>/dev/null || true
  rmdir $G/functions/hid.usb0 $G/functions/hid.usb1 2>/dev/null || true
  rmdir $G/strings/0x409 $G 2>/dev/null || true
  exit 0
fi

modprobe libcomposite
mountpoint -q /sys/kernel/config || mount -t configfs none /sys/kernel/config
[ -d $G ] && exit 0

mkdir -p $G && cd $G
echo 0x1d6b > idVendor        # Linux Foundation
echo 0x0104 > idProduct       # Multifunction composite gadget
echo 0x0100 > bcdDevice
echo 0x0200 > bcdUSB
mkdir -p strings/0x409
echo "kontrolator"    > strings/0x409/manufacturer
echo "kontrolator pi-gadget" > strings/0x409/product
cat /proc/cpuinfo | awk '/Serial/{print $3}' > strings/0x409/serialnumber
mkdir -p configs/c.1/strings/0x409
echo "HID keyboard+mouse" > configs/c.1/strings/0x409/configuration
echo 250 > configs/c.1/MaxPower

# --- keyboard, report ID 1 ---
mkdir -p functions/hid.usb0
echo 1 > functions/hid.usb0/protocol      # keyboard
echo 1 > functions/hid.usb0/subclass      # boot interface
echo 9 > functions/hid.usb0/report_length # ID + 8
printf '\x05\x01\x09\x06\xa1\x01\x85\x01\x05\x07\x19\xe0\x29\xe7\x15\x00\x25\x01\x75\x01\x95\x08\x81\x02\x95\x01\x75\x08\x81\x01\x95\x05\x75\x01\x05\x08\x19\x01\x29\x05\x91\x02\x95\x01\x75\x03\x91\x01\x95\x06\x75\x08\x15\x00\x25\x65\x05\x07\x19\x00\x29\x65\x81\x00\xc0' > functions/hid.usb0/report_desc

# --- mouse (ID 2, relative) + absolute pointer (ID 3) ---
mkdir -p functions/hid.usb1
echo 2 > functions/hid.usb1/protocol      # mouse
echo 1 > functions/hid.usb1/subclass
echo 7 > functions/hid.usb1/report_length # largest: ID + 6 (abs)
printf '\x05\x01\x09\x02\xa1\x01\x85\x02\x09\x01\xa1\x00\x05\x09\x19\x01\x29\x05\x15\x00\x25\x01\x75\x01\x95\x05\x81\x02\x75\x03\x95\x01\x81\x01\x05\x01\x09\x30\x09\x31\x09\x38\x15\x81\x25\x7f\x75\x08\x95\x03\x81\x06\xc0\xc0\x05\x01\x09\x02\xa1\x01\x85\x03\x09\x01\xa1\x00\x05\x09\x19\x01\x29\x05\x15\x00\x25\x01\x75\x01\x95\x05\x81\x02\x75\x03\x95\x01\x81\x01\x05\x01\x09\x30\x09\x31\x15\x00\x26\xff\x7f\x75\x10\x95\x02\x81\x02\x09\x38\x15\x81\x25\x7f\x75\x08\x95\x01\x81\x06\xc0\xc0' > functions/hid.usb1/report_desc

ln -s functions/hid.usb0 configs/c.1/
ln -s functions/hid.usb1 configs/c.1/
ls /sys/class/udc | head -1 > UDC
echo "gadget up: $(cat UDC)"
