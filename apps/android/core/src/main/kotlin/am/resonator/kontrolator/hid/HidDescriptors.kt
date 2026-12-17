//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.
//
//  HidDescriptors.kt
//
//  Keyboard and relative mouse match the Pi gadget. The absolute pointer
//  keeps the same report layout with host-specific descriptor adjustments.
//  Hosts cache this SDP report map at pairing. Refresh the pairing after
//  descriptor changes before testing the new map.

package am.resonator.kontrolator.hid

object HidDescriptors {

    /** Boot-compatible keyboard, report ID 1: 8-bit modifiers, LED output, 6 slots. */
    val KEYBOARD = byteArrayOf(
        0x05, 0x01, // Usage Page (Generic Desktop)
        0x09, 0x06, // Usage (Keyboard)
        0xA1.toByte(), 0x01, // Collection (Application)
        0x85.toByte(), 0x01, //   Report ID (1)
        0x05, 0x07, //   Usage Page (Key Codes)
        0x19, 0xE0.toByte(), //   Usage Minimum (LeftControl)
        0x29, 0xE7.toByte(), //   Usage Maximum (Right GUI)
        0x15, 0x00, //   Logical Minimum (0)
        0x25, 0x01, //   Logical Maximum (1)
        0x75, 0x01, //   Report Size (1)
        0x95.toByte(), 0x08, //   Report Count (8)
        0x81.toByte(), 0x02, //   Input (Data, Variable, Absolute) — modifiers
        0x95.toByte(), 0x01, //   Report Count (1)
        0x75, 0x08, //   Report Size (8)
        0x81.toByte(), 0x01, //   Input (Constant) — reserved byte
        0x95.toByte(), 0x05, //   Report Count (5)
        0x75, 0x01, //   Report Size (1)
        0x05, 0x08, //   Usage Page (LEDs)
        0x19, 0x01, //   Usage Minimum (Num Lock)
        0x29, 0x05, //   Usage Maximum (Kana)
        0x91.toByte(), 0x02, //   Output (Data, Variable, Absolute) — LEDs
        0x95.toByte(), 0x01, //   Report Count (1)
        0x75, 0x03, //   Report Size (3)
        0x91.toByte(), 0x01, //   Output (Constant) — LED padding
        0x95.toByte(), 0x06, //   Report Count (6)
        0x75, 0x08, //   Report Size (8)
        0x15, 0x00, //   Logical Minimum (0)
        0x25, 0x65, //   Logical Maximum (101)
        0x05, 0x07, //   Usage Page (Key Codes)
        0x19, 0x00, //   Usage Minimum (0)
        0x29, 0x65, //   Usage Maximum (101)
        0x81.toByte(), 0x00, //   Input (Data, Array) — the six key slots
        0xC0.toByte(), // End Collection
    )

    /** Relative mouse, report ID 2: 5 buttons, int8 x/y/wheel. */
    val MOUSE = byteArrayOf(
        0x05, 0x01, // Usage Page (Generic Desktop)
        0x09, 0x02, // Usage (Mouse)
        0xA1.toByte(), 0x01, // Collection (Application)
        0x85.toByte(), 0x02, //   Report ID (2)
        0x09, 0x01, //   Usage (Pointer)
        0xA1.toByte(), 0x00, //   Collection (Physical)
        0x05, 0x09, //     Usage Page (Buttons)
        0x19, 0x01, //     Usage Minimum (1)
        0x29, 0x05, //     Usage Maximum (5)
        0x15, 0x00, //     Logical Minimum (0)
        0x25, 0x01, //     Logical Maximum (1)
        0x75, 0x01, //     Report Size (1)
        0x95.toByte(), 0x05, //     Report Count (5)
        0x81.toByte(), 0x02, //     Input (Data, Variable, Absolute) — buttons
        0x75, 0x03, //     Report Size (3)
        0x95.toByte(), 0x01, //     Report Count (1)
        0x81.toByte(), 0x01, //     Input (Constant) — button padding
        0x05, 0x01, //     Usage Page (Generic Desktop)
        0x09, 0x30, //     Usage (X)
        0x09, 0x31, //     Usage (Y)
        0x09, 0x38, //     Usage (Wheel)
        0x15, 0x81.toByte(), //     Logical Minimum (-127)
        0x25, 0x7F, //     Logical Maximum (127)
        0x75, 0x08, //     Report Size (8)
        0x95.toByte(), 0x03, //     Report Count (3)
        0x81.toByte(), 0x06, //     Input (Data, Variable, Relative)
        0xC0.toByte(), //   End Collection
        0xC0.toByte(), // End Collection
    )

    /**
     * Absolute pointer, report ID 3. Keep the Pointer application usage (09 01).
     * Measured on the XPS rig 2026-10-05: with both collections declaring Mouse,
     * Linux merged them into one input device, libinput treated it as a relative
     * mouse and the ABS_X/ABS_Y events (exact to the unit) never moved the cursor.
     * A distinct application usage gets its own device, handled like a QEMU tablet.
     * Report: [buttons, xL, xH, yL, yH, wheel], x/y 0..32767, wheel relative int8.
     */
    val ABSOLUTE = byteArrayOf(
        0x05, 0x01, 0x09, 0x01, 0xA1.toByte(), 0x01, 0x85.toByte(), 0x03,
        0x09, 0x01, 0xA1.toByte(), 0x00,
        0x05, 0x09, 0x19, 0x01, 0x29, 0x05, 0x15, 0x00, 0x25, 0x01,
        0x75, 0x01, 0x95.toByte(), 0x05, 0x81.toByte(), 0x02,
        0x75, 0x03, 0x95.toByte(), 0x01, 0x81.toByte(), 0x01,
        0x05, 0x01, 0x09, 0x30, 0x09, 0x31,
        0x15, 0x00, 0x26, 0xFF.toByte(), 0x7F,
        0x75, 0x10, 0x95.toByte(), 0x02,
        // Preferred-state axes under Pointer were classified as MultiAxisPointer on macOS.
        0x81.toByte(), 0x22, // X/Y: Data, Variable, Absolute, No Preferred State
        0x09, 0x38, 0x15, 0x81.toByte(), 0x25, 0x7F,
        0x75, 0x08, 0x95.toByte(), 0x01, 0x81.toByte(), 0x06,
        0xC0.toByte(), 0xC0.toByte(),
    )

    /** The combined report map registered with BluetoothHidDevice. */
    // macOS groups both sets of button usages under RelativePointer. Its HID
    // driver updates each button in descriptor order, including idle reports.
    // Keep ID 2 last so ID 3's released buttons cannot mask a relative click.
    val REPORT_MAP = KEYBOARD + ABSOLUTE + MOUSE
}
