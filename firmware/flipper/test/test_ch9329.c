// SPDX-License-Identifier: Apache-2.0
// Copyright (C) 2026 Resonator LLC and contributors.
/* Host-side tests for ch9329.c and hid_sink.c: gcc -I../kontrolator test_ch9329.c ../kontrolator/ch9329.c ../kontrolator/hid_sink.c */
#include "ch9329.h"
#include "hid_sink.h"

#include <assert.h>
#include <stdio.h>
#include <string.h>

static int frames;
static uint8_t last_cmd, last_len, last_data[255];
static int invalid_calls;
static bool invalid_state;

static void on_frame(void* ctx, uint8_t cmd, const uint8_t* data, uint8_t len) {
    (void)ctx;
    frames++;
    last_cmd = cmd;
    last_len = len;
    memcpy(last_data, data, len);
}
static void on_invalid(void* ctx, bool v) {
    (void)ctx;
    invalid_calls++;
    invalid_state = v;
}

#define B(...) ((const uint8_t[]){__VA_ARGS__})
#define FEED(p, ...) ch9329_parser_feed(p, B(__VA_ARGS__), sizeof(B(__VA_ARGS__)))

static void test_parser(void) {
    Ch9329Parser p;
    ch9329_parser_init(&p, on_frame, on_invalid, NULL);

    /* golden: 'a' down */
    FEED(&p, 0x57, 0xAB, 0x00, 0x02, 0x08, 0x00, 0x00, 0x04, 0, 0, 0, 0, 0, 0x10);
    assert(frames == 1 && last_cmd == 0x02 && last_len == 8 && last_data[2] == 0x04);
    /* two frames in one write: all up + GET_INFO */
    FEED(&p, 0x57, 0xAB, 0x00, 0x02, 0x08, 0, 0, 0, 0, 0, 0, 0, 0, 0x0C, 0x57, 0xAB, 0x00, 0x01, 0x00, 0x03);
    assert(frames == 3 && last_cmd == 0x01 && last_len == 0);
    /* split across writes */
    FEED(&p, 0x57, 0xAB, 0x00, 0x05);
    assert(frames == 3 && p.len == 4);
    FEED(&p, 0x05, 0x01, 0x00, 0x0A, 0x0A, 0x00, 0x21);
    assert(frames == 4 && last_cmd == 0x05 && last_len == 5 && p.len == 0);
    assert(invalid_calls == 0 && p.bad == 0);

    /* garbage then a frame: one bad run, status flips on then off */
    FEED(&p, 0x01, 0x02, 0x03, 0x57, 0xAB, 0x00, 0x0F, 0x00, 0x11);
    assert(frames == 5 && last_cmd == 0x0F && p.bad == 1);
    assert(invalid_calls == 1 && invalid_state == true);
    FEED(&p, 0x57, 0xAB, 0x00, 0x0F, 0x00, 0x11);
    assert(frames == 6 && invalid_calls == 2 && invalid_state == false);

    /* bad checksum: resync skips only the header, the good frame right after parses */
    FEED(&p, 0x57, 0xAB, 0x00, 0x0F, 0x00, 0x12, 0x57, 0xAB, 0x00, 0x0F, 0x00, 0x11);
    assert(frames == 7 && p.bad == 3 && invalid_state == true); /* bad frame + the garbage run behind it */
    /* ADDR != 0 is a bad frame */
    FEED(&p, 0x57, 0xAB, 0x01, 0x0F, 0x00, 0x12);
    assert(frames == 7 && p.bad == 5); /* bad header + garbage run */
    /* lone trailing 0x57 is kept and completed by the next write */
    FEED(&p, 0x57);
    assert(p.len == 1 && p.bad == 5);
    FEED(&p, 0xAB, 0x00, 0x01, 0x00, 0x03);
    assert(frames == 8 && last_cmd == 0x01 && p.len == 0);
    /* headerless garbage is dropped and counted */
    FEED(&p, 0x00, 0x00, 0x00);
    assert(p.len == 0 && p.bad == 6 && invalid_state == true);

    /* forged LEN: waits, then resyncs once enough bytes arrive; nothing lost */
    ch9329_parser_reset(&p);
    FEED(&p, 0x57, 0xAB, 0x00, 0x02, 0xFF, 0x00);
    assert(p.len == 6 && frames == 8);
    uint8_t filler[300];
    memset(filler, 0, sizeof(filler));
    ch9329_parser_feed(&p, filler, 256);
    assert(frames == 8); /* still waiting: 5+255+1 = 261 needed, have 262 -> parsed as bad */
    FEED(&p, 0x57, 0xAB, 0x00, 0x01, 0x00, 0x03);
    assert(frames == 9 && last_cmd == 0x01);

    /* reset clears carry-over and the invalid flag */
    FEED(&p, 0x57, 0xAB, 0x00);
    assert(p.len == 3);
    ch9329_parser_reset(&p);
    assert(p.len == 0 && p.last_invalid == false);
    printf("parser ok (bad=%u)\n", (unsigned)p.bad);
}

static void test_builders(void) {
    uint8_t out[32];
    size_t n = ch9329_build_info(out, sizeof(out), 0x30, true, 0);
    assert(n == 14);
    (void)n;
    assert(memcmp(out, B(0x57, 0xAB, 0x00, 0x81, 0x08, 0x30, 0x01, 0, 0, 0, 0, 0, 0, 0xBC), 14) == 0);
    n = ch9329_build_info(out, sizeof(out), 0x30, false, 0);
    assert(out[13] == 0xBB);
    n = ch9329_build_info(out, sizeof(out), 0x31, true, 0x02);
    assert(memcmp(out, B(0x57, 0xAB, 0x00, 0x81, 0x08, 0x31, 0x01, 0x02, 0, 0, 0, 0, 0, 0xBF), 14) == 0);
    n = ch9329_build_reset_ack(out, sizeof(out));
    assert(n == 7 && memcmp(out, B(0x57, 0xAB, 0x00, 0x8F, 0x01, 0x00, 0x92), 7) == 0);
    assert(ch9329_build(out, 5, 0x01, NULL, 0) == 0);
    printf("builders ok\n");
}

/* ---- sink ---- */
static bool write_ok = true;
static int writes;
static uint8_t wlast[16];
static uint32_t fake_now;
static bool mock_write(void* ctx, const uint8_t* r, size_t len) {
    (void)ctx;
    writes++;
    memcpy(wlast, r, len);
    return write_ok;
}
static uint32_t mock_now(void* ctx) {
    (void)ctx;
    return fake_now;
}

static void test_sink(void) {
    HidSink s;
    hid_sink_init(&s, mock_write, mock_now, NULL);
    uint8_t a_down[8] = {0, 0, 0x04, 0, 0, 0, 0, 0};
    uint8_t up[8] = {0};

    assert(hid_sink_keyboard(&s, a_down));
    assert(wlast[0] == 1 && wlast[3] == 0x04 && s.keys_held && s.held_armed);
    assert(!hid_sink_watchdog_expired(&s));
    fake_now += 2999;
    assert(!hid_sink_watchdog_expired(&s));
    hid_sink_touch(&s); /* keepalive refresh */
    fake_now += 2999;
    assert(!hid_sink_watchdog_expired(&s));
    fake_now += 2;
    assert(hid_sink_watchdog_expired(&s));

    /* a release that does not land keeps the watchdog armed and is retried */
    write_ok = false;
    assert(!hid_sink_keyboard(&s, up));
    assert(s.keys_held && s.held_armed && s.pending[0].valid);
    hid_sink_flush_pending(&s);
    assert(s.pending[0].valid && s.keys_held);
    write_ok = true;
    hid_sink_flush_pending(&s);
    assert(!s.pending[0].valid && !s.keys_held && !s.held_armed);

    /* buttons: held only while pressed; failed press still counts as held */
    assert(hid_sink_mouse_rel(&s, 0x01, 0, 0, 0) && s.buttons_held);
    assert(hid_sink_mouse_rel(&s, 0x00, 5, 0xFB, 0) && !s.buttons_held);
    assert(wlast[0] == 2 && wlast[2] == 5 && wlast[3] == 0xFB);
    write_ok = false;
    assert(!hid_sink_mouse_rel(&s, 0x02, 0, 0, 0) && s.buttons_held);
    write_ok = true;
    hid_sink_flush_pending(&s);
    assert(s.buttons_held); /* the queued press landed: still held, correct */

    /* abs report layout and held tracking */
    assert(hid_sink_mouse_abs(&s, 0x04, 32760, 8, 0xFF));
    assert(wlast[0] == 3 && wlast[1] == 0x04 && wlast[2] == 0xF8 && wlast[3] == 0x7F && wlast[4] == 8 && wlast[5] == 0 && wlast[6] == 0xFF);
    assert(s.buttons_held);

    /* release_all zeroes IDs 1, 2 and 3 and disarms */
    writes = 0;
    hid_sink_release_all(&s);
    assert(writes == 3 && !s.keys_held && !s.buttons_held && !s.held_armed && s.releases == 1);

    /* newest pending report wins */
    write_ok = false;
    hid_sink_keyboard(&s, a_down);
    hid_sink_keyboard(&s, up);
    assert(s.pending[0].valid && s.pending[0].data[3] == 0 && s.keys_held);
    write_ok = true;
    hid_sink_flush_pending(&s);
    assert(!s.keys_held);
    printf("sink ok\n");
}

int main(void) {
    test_parser();
    test_builders();
    test_sink();
    printf("all ok\n");
    return 0;
}
