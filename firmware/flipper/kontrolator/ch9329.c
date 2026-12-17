// SPDX-License-Identifier: Apache-2.0
// Copyright (C) 2026 Resonator LLC and contributors.
#include "ch9329.h"

#include <string.h>

void ch9329_parser_init(
    Ch9329Parser* p,
    Ch9329FrameCallback on_frame,
    Ch9329InvalidCallback on_invalid,
    void* context) {
    memset(p, 0, sizeof(*p));
    p->on_frame = on_frame;
    p->on_invalid = on_invalid;
    p->context = context;
}

void ch9329_parser_reset(Ch9329Parser* p) {
    p->len = 0;
    /* last_invalid is a property of the last parse pass; a fresh link starts clean. */
    if(p->last_invalid) {
        p->last_invalid = false;
        if(p->on_invalid) p->on_invalid(p->context, false);
    }
}

static uint8_t sum8(const uint8_t* b, size_t n) {
    unsigned s = 0;
    for(size_t i = 0; i < n; i++)
        s += b[i];
    return (uint8_t)(s & 0xFF);
}

/* Find "57 AB" at or after `from`; -1 if absent. */
static long find_hdr(const uint8_t* b, size_t n, size_t from) {
    for(size_t i = from; i + 1 < n; i++) {
        if(b[i] == CH9329_HDR0 && b[i + 1] == CH9329_HDR1) return (long)i;
    }
    return -1;
}

/* One parse pass over p->buf; compacts the leftover to the front. */
static void parse(Ch9329Parser* p) {
    uint8_t* buf = p->buf;
    size_t n = p->len;
    size_t i = 0;
    bool any_bad = false;

    while(i < n) {
        long j = find_hdr(buf, n, i);
        if(j < 0) {
            /* No header anywhere: everything is garbage except a lone trailing
             * 0x57 that may be the first byte of a split header. */
            size_t keep = (n > i && buf[n - 1] == CH9329_HDR0) ? 1 : 0;
            if(n - i > keep) {
                any_bad = true;
                p->bad++;
            }
            i = n - keep;
            break;
        }
        if((size_t)j > i) {
            any_bad = true; /* one "bad" per garbage run, not per byte */
            p->bad++;
        }
        i = (size_t)j;
        if(i + 5 > n) break; /* partial header: wait for more */
        uint8_t addr = buf[i + 2];
        uint8_t cmd = buf[i + 3];
        uint8_t ln = buf[i + 4];
        size_t total = 5 + (size_t)ln + 1;
        if(i + total > n) break; /* partial body: wait for more */
        if(addr != 0 || sum8(&buf[i], total - 1) != buf[i + total - 1]) {
            any_bad = true;
            p->bad++;
            i += 2; /* resync: skip only the 57 AB, never a forged LEN */
            continue;
        }
        if(p->on_frame) p->on_frame(p->context, cmd, &buf[i + 5], ln);
        i += total;
    }

    if(i > 0) {
        memmove(buf, buf + i, n - i);
        p->len = n - i;
    }
    if(any_bad != p->last_invalid) {
        p->last_invalid = any_bad;
        if(p->on_invalid) p->on_invalid(p->context, any_bad);
    }
}

void ch9329_parser_feed(Ch9329Parser* p, const uint8_t* data, size_t len) {
    while(len > 0) {
        size_t room = CH9329_BUF_SIZE - p->len;
        if(room == 0) {
            /* Only reachable with >261 bytes of headerless garbage or an
             * over-long LEN: drop the carry-over and start over. */
            p->len = 0;
            p->bad++;
            room = CH9329_BUF_SIZE;
        }
        size_t take = len < room ? len : room;
        memcpy(p->buf + p->len, data, take);
        p->len += take;
        data += take;
        len -= take;
        parse(p);
    }
}

size_t ch9329_build(uint8_t* out, size_t cap, uint8_t cmd, const uint8_t* data, uint8_t len) {
    size_t total = 5 + (size_t)len + 1;
    if(cap < total) return 0;
    out[0] = CH9329_HDR0;
    out[1] = CH9329_HDR1;
    out[2] = 0x00;
    out[3] = cmd;
    out[4] = len;
    if(len) memcpy(&out[5], data, len);
    out[total - 1] = sum8(out, total - 1);
    return total;
}

size_t ch9329_build_info(
    uint8_t* out,
    size_t cap,
    uint8_t version,
    bool target_connected,
    uint8_t leds) {
    uint8_t info[CH9329_INFO_LEN] = {
        version, target_connected ? 1 : 0, (uint8_t)(leds & 0x07), 0, 0, 0, 0, 0};
    return ch9329_build(out, cap, CH9329_CMD_GET_INFO | CH9329_RESPONSE_BIT, info, sizeof(info));
}

size_t ch9329_build_reset_ack(uint8_t* out, size_t cap) {
    uint8_t zero = 0;
    return ch9329_build(out, cap, CH9329_CMD_RESET | CH9329_RESPONSE_BIT, &zero, 1);
}
