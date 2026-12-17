// SPDX-License-Identifier: Apache-2.0
// Copyright (C) 2026 Resonator LLC and contributors.
#pragma once

#include <furi.h>
#include <gui/gui.h>
#include <bt/bt_service/bt.h>
#include <furi_hal_usb.h>

#include "bridge_profile.h"
#include "ch9329.h"
#include "hid_sink.h"
#include "usb_hid_kvm.h"

/* Status characteristic bitfield (docs/ble-protocol.md §Status). */
#define KVM_ST_TARGET_UP    0x01
#define KVM_ST_NUM          0x02
#define KVM_ST_CAPS         0x04
#define KVM_ST_SCROLL       0x08
#define KVM_ST_ABS_DEGRADED 0x40
#define KVM_ST_LAST_INVALID 0x80

typedef enum {
    KvmEvtFrames, /* bytes waiting in the rx stream buffer */
    KvmEvtBtStatus, /* data = BtStatus */
    KvmEvtUsb, /* data = KvmUsbEvent */
    KvmEvtSelfTest, /* data = KvmSelfTest */
    KvmEvtStop,
} KvmEvtType;

typedef enum {
    KvmSelfTestKeyA, /* type 'a' */
    KvmSelfTestMouseUp,
    KvmSelfTestMouseDown,
    KvmSelfTestMouseLeft,
    KvmSelfTestMouseRight,
    KvmSelfTestAbsCenter,
} KvmSelfTest;

typedef struct {
    KvmEvtType type;
    uint32_t data;
} KvmEvt;

/* Snapshot the view draws from; guarded by KvmApp.mutex. */
typedef struct {
    BtStatus bt_status;
    bool usb_error;
    bool ble_error;
    bool target_up;
    uint8_t leds;
    uint8_t status_byte;
    bool keys_held;
    bool buttons_held;
    uint32_t frames_ok;
    uint32_t frames_bad;
    uint32_t frames_dropped;
    uint32_t watchdog_fires;
    uint32_t releases;
    uint32_t writes_queued;
} KvmSnapshot;

typedef struct {
    Gui* gui;
    ViewPort* view_port;
    Bt* bt;
    FuriHalBleProfileBase* profile;
    KvmBleProfileParams ble_params;
    FuriHalUsbInterface* usb_prev;

    FuriThread* worker;
    FuriMessageQueue* worker_queue; /* KvmEvt */
    FuriMessageQueue* input_queue; /* InputEvent */
    FuriStreamBuffer* rx; /* raw bytes from BLE writes */
    FuriMutex* mutex;

    /* worker-owned state */
    Ch9329Parser parser;
    HidSink sink;
    BtStatus bt_status;
    bool link_was_up;
    uint8_t last_status_published;
    bool status_ever_published;
    uint32_t frames_ok;
    uint32_t frames_dropped;
    uint32_t watchdog_fires;

    KvmSnapshot snap;
    char adv_name[16];
    bool usb_error;
    bool ble_error;
} KvmApp;
