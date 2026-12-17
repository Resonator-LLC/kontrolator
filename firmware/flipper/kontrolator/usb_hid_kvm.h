// SPDX-License-Identifier: GPL-3.0-only
// Adapted from Flipper Zero firmware furi_hal_usb_hid.c by Flipper Devices and contributors.
// Kontrolator modifications (2026) add the bridge report map and USB event handling.
/* USB side of the bridge: a HID interface whose report map is byte-identical
 * to the Pi gadget's (keyboard ID 1, relative mouse ID 2, absolute pointer
 * ID 3), so the target sees the same device whichever bridge is plugged in.
 * Adapted from the firmware's furi_hal_usb_hid.c.
 */
#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <furi.h>
#include <furi_hal_usb.h>

typedef enum {
    KvmUsbEventConfigured, /* host issued SET_CONFIGURATION: target link up */
    KvmUsbEventDeconfigured,
    KvmUsbEventSuspend,
    KvmUsbEventWakeup,
    KvmUsbEventLeds, /* host wrote the LED output report */
} KvmUsbEvent;

/* Runs on the USB thread / IRQ path — post to a queue, never block. */
typedef void (*KvmUsbCallback)(KvmUsbEvent event, void* context);

/* Pass to furi_hal_usb_set_config(). */
extern FuriHalUsbInterface usb_kvm;

void kvm_usb_set_callback(KvmUsbCallback callback, void* context);

/* True while the host has the interface configured and not suspended. */
bool kvm_usb_target_up(void);

/* Lock LEDs as last written by the host: bit0 NUM, bit1 CAPS, bit2 SCROLL. */
uint8_t kvm_usb_leds(void);

/* Send one report (data[0] = report ID). Waits up to wait_ticks for the IN
 * endpoint; returns true only if the report was handed to the endpoint. In
 * boot-protocol mode non-keyboard reports are accepted and discarded. */
bool kvm_usb_write(const uint8_t* report, size_t len, uint32_t wait_ticks);
