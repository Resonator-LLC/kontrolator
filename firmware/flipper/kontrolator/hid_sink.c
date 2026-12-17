// SPDX-License-Identifier: Apache-2.0
// Copyright (C) 2026 Resonator LLC and contributors.
#include "hid_sink.h"

#include <string.h>

void hid_sink_init(HidSink* s, HidSinkWrite write, HidSinkNowMs now_ms, void* context) {
    memset(s, 0, sizeof(*s));
    s->write = write;
    s->now_ms = now_ms;
    s->context = context;
}

static bool report_holds_something(const uint8_t* report, size_t len) {
    if(report[0] == HID_REPORT_ID_KEYBOARD) {
        for(size_t i = 1; i < len; i++) {
            if(report[i]) return true;
        }
        return false;
    }
    return (report[1] & 0x1F) != 0;
}

/* Write, or queue for retry. Returns whether the report landed. */
static bool sink_write(HidSink* s, const uint8_t* report, size_t len) {
    if(s->write(s->context, report, len)) {
        s->writes_ok++;
        return true;
    }
    HidSinkPending* p = &s->pending[report[0] - 1];
    p->valid = true;
    p->len = (uint8_t)len;
    memcpy(p->data, report, len);
    s->writes_queued++;
    return false;
}

void hid_sink_touch(HidSink* s) {
    if(s->keys_held || s->buttons_held) {
        s->held_armed = true;
        s->held_since = s->now_ms(s->context);
    } else {
        s->held_armed = false;
    }
}

bool hid_sink_keyboard(HidSink* s, const uint8_t rep8[8]) {
    uint8_t report[9];
    report[0] = HID_REPORT_ID_KEYBOARD;
    memcpy(&report[1], rep8, 8);
    bool ok = sink_write(s, report, sizeof(report));
    bool any = report_holds_something(report, sizeof(report));
    /* Held state follows what reached the host: a release that did not land
     * must leave the watchdog armed so it retries. */
    if(ok) {
        s->keys_held = any;
    } else if(any) {
        s->keys_held = true;
    }
    hid_sink_touch(s);
    return ok;
}

bool hid_sink_mouse_rel(HidSink* s, uint8_t buttons, uint8_t dx, uint8_t dy, uint8_t wheel) {
    uint8_t report[5] = {HID_REPORT_ID_MOUSE, (uint8_t)(buttons & 0x1F), dx, dy, wheel};
    bool ok = sink_write(s, report, sizeof(report));
    if(ok || (buttons & 0x1F)) {
        s->buttons_held = (buttons & 0x1F) != 0;
    }
    hid_sink_touch(s);
    return ok;
}

bool hid_sink_mouse_abs(HidSink* s, uint8_t buttons, uint16_t x, uint16_t y, uint8_t wheel) {
    uint8_t report[7] = {
        HID_REPORT_ID_ABS,
        (uint8_t)(buttons & 0x1F),
        (uint8_t)(x & 0xFF),
        (uint8_t)(x >> 8),
        (uint8_t)(y & 0xFF),
        (uint8_t)(y >> 8),
        wheel};
    bool ok = sink_write(s, report, sizeof(report));
    if(ok || (buttons & 0x1F)) {
        s->buttons_held = (buttons & 0x1F) != 0;
    }
    hid_sink_touch(s);
    return ok;
}

void hid_sink_release_all(HidSink* s) {
    if(s->keys_held || s->buttons_held) s->releases++;
    uint8_t zero8[8] = {0};
    hid_sink_keyboard(s, zero8);
    hid_sink_mouse_rel(s, 0, 0, 0, 0);
    /* The Pi only zeroes IDs 1 and 2; hosts treat ID 3 as a separate pointer,
     * so clear its buttons too. Its outcome does not feed buttons_held
     * because mouse_rel above already established that from the host's view. */
    bool rel_landed = !s->pending[HID_REPORT_ID_MOUSE - 1].valid;
    uint8_t abs0[7] = {HID_REPORT_ID_ABS, 0, 0, 0, 0, 0, 0};
    sink_write(s, abs0, sizeof(abs0));
    if(!rel_landed) s->buttons_held = true;
    hid_sink_touch(s);
}

bool hid_sink_is_held(const HidSink* s) {
    return s->keys_held || s->buttons_held;
}

bool hid_sink_watchdog_expired(const HidSink* s) {
    if(!s->held_armed) return false;
    uint32_t now = s->now_ms(s->context);
    return (uint32_t)(now - s->held_since) > HID_SINK_HELD_TIMEOUT_MS;
}

void hid_sink_flush_pending(HidSink* s) {
    for(size_t i = 0; i < 3; i++) {
        HidSinkPending* p = &s->pending[i];
        if(!p->valid) continue;
        if(!s->write(s->context, p->data, p->len)) continue;
        p->valid = false;
        s->writes_ok++;
        /* Held state from the bytes that actually landed. */
        if(p->data[0] == HID_REPORT_ID_KEYBOARD) {
            s->keys_held = report_holds_something(p->data, p->len);
        } else if(p->data[0] == HID_REPORT_ID_MOUSE) {
            s->buttons_held = report_holds_something(p->data, p->len);
        }
        hid_sink_touch(s);
    }
}
