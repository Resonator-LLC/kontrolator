// SPDX-License-Identifier: Apache-2.0
// Copyright (C) 2026 Resonator LLC and contributors.
/* CH9329 frame codec — the kontrolator wire contract (docs/ble-protocol.md).
 *
 * Pure C, no firmware dependencies, so the same file is unit-tested on the host
 * (see test/) and compiled into the FAP. Ported line-for-line from the Pi
 * gadget daemon (firmware/pi-gadget/kontrolator_gadgetd.py, Session._parse and
 * Daemon.handle_frame), which is the reference implementation.
 */
#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define CH9329_HDR0 0x57
#define CH9329_HDR1 0xAB

#define CH9329_CMD_GET_INFO  0x01
#define CH9329_CMD_KEYBOARD  0x02
#define CH9329_CMD_MOUSE_ABS 0x04
#define CH9329_CMD_MOUSE_REL 0x05
#define CH9329_CMD_RESET     0x0F
#define CH9329_RESPONSE_BIT  0x80

/* Longest legal frame: header(2) + addr + cmd + len + 255 data + sum. */
#define CH9329_MAX_FRAME (5 + 255 + 1)
/* Parser buffer: one partial frame carried over plus one full BLE write. */
#define CH9329_BUF_SIZE  (CH9329_MAX_FRAME + 256)

/* GET_INFO response payload, LEN frozen at 8 (Addendum C.1 #5). */
#define CH9329_INFO_LEN             8
/* Version byte identifying this bridge implementation (Addendum D). */
#define CH9329_INFO_VERSION_FLIPPER 0x31

typedef void (*Ch9329FrameCallback)(void* context, uint8_t cmd, const uint8_t* data, uint8_t len);
/* Fired whenever "the last parse pass saw invalid bytes" flips (status bit 7). */
typedef void (*Ch9329InvalidCallback)(void* context, bool last_invalid);

typedef struct {
    uint8_t buf[CH9329_BUF_SIZE];
    size_t len;
    bool last_invalid;
    uint32_t bad; /* garbage runs / bad frames, diagnostics */
    Ch9329FrameCallback on_frame;
    Ch9329InvalidCallback on_invalid;
    void* context;
} Ch9329Parser;

void ch9329_parser_init(
    Ch9329Parser* p,
    Ch9329FrameCallback on_frame,
    Ch9329InvalidCallback on_invalid,
    void* context);

/* Drop any carried-over partial frame (new link). Keeps callbacks. */
void ch9329_parser_reset(Ch9329Parser* p);

/* Feed 1..n whole frames, or fragments — partials are carried over. */
void ch9329_parser_feed(Ch9329Parser* p, const uint8_t* data, size_t len);

/* Build [57 AB 00 CMD LEN DATA.. SUM] into out; returns frame length, 0 if cap too small. */
size_t ch9329_build(uint8_t* out, size_t cap, uint8_t cmd, const uint8_t* data, uint8_t len);

/* Build the GET_INFO response (57 AB 00 81 08 ver target leds 00 00 00 00 00 SUM). */
size_t ch9329_build_info(
    uint8_t* out,
    size_t cap,
    uint8_t version,
    bool target_connected,
    uint8_t leds);

/* Build the RESET ack (57 AB 00 8F 01 00 92). */
size_t ch9329_build_reset_ack(uint8_t* out, size_t cap);

#ifdef __cplusplus
}
#endif
