// SPDX-License-Identifier: Apache-2.0
// Copyright (C) 2026 Resonator LLC and contributors.
/* HID report sink with the bridge's safety rules (docs/ble-protocol.md
 * Addenda C.1 #9, C.3, C.5), ported from HidSink in kontrolator_gadgetd.py.
 *
 * - Held state (keys/buttons) derives from reports that actually reached the
 *   host. A release that did not land keeps the watchdog armed.
 * - A report the endpoint could not take is queued (one per report ID, newest
 *   wins) and retried from the worker tick; nothing carrying a state transition
 *   is ever dropped.
 * - Watchdog: armed only while something is held; expires after
 *   HID_SINK_HELD_TIMEOUT_MS without a refreshing frame.
 *
 * Pure C; the transport and clock are injected so it is host-testable.
 */
#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define HID_SINK_HELD_TIMEOUT_MS 3000

#define HID_REPORT_ID_KEYBOARD 1
#define HID_REPORT_ID_MOUSE    2
#define HID_REPORT_ID_ABS      3
#define HID_REPORT_MAX_LEN     9 /* keyboard: id + 8 */

/* Write one report (report ID is data[0]); true if it reached the host. */
typedef bool (*HidSinkWrite)(void* context, const uint8_t* report, size_t len);
typedef uint32_t (*HidSinkNowMs)(void* context);

typedef struct {
    bool valid;
    uint8_t len;
    uint8_t data[HID_REPORT_MAX_LEN];
} HidSinkPending;

typedef struct {
    HidSinkWrite write;
    HidSinkNowMs now_ms;
    void* context;
    bool keys_held;
    bool buttons_held;
    bool held_armed; /* held_since is valid */
    uint32_t held_since;
    HidSinkPending pending[3]; /* indexed by report id - 1 */
    uint32_t writes_ok;
    uint32_t writes_queued;
    uint32_t releases;
} HidSink;

void hid_sink_init(HidSink* s, HidSinkWrite write, HidSinkNowMs now_ms, void* context);

bool hid_sink_keyboard(HidSink* s, const uint8_t rep8[8]);
bool hid_sink_mouse_rel(HidSink* s, uint8_t buttons, uint8_t dx, uint8_t dy, uint8_t wheel);
bool hid_sink_mouse_abs(HidSink* s, uint8_t buttons, uint16_t x, uint16_t y, uint8_t wheel);

/* Zero every collection (IDs 1, 2 and 3) and disarm the watchdog. */
void hid_sink_release_all(HidSink* s);

/* Any valid frame refreshes held state (Addendum C.3). */
void hid_sink_touch(HidSink* s);

bool hid_sink_watchdog_expired(const HidSink* s);
bool hid_sink_is_held(const HidSink* s);

/* Retry queued reports; call from the periodic tick. */
void hid_sink_flush_pending(HidSink* s);

#ifdef __cplusplus
}
#endif
