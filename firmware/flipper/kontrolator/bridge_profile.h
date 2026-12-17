// SPDX-License-Identifier: Apache-2.0
// Copyright (C) 2026 Resonator LLC and contributors.
/* BLE side of the bridge: the kontrolator control GATT service
 * (docs/ble-protocol.md, Addendum C) served by a FAP-defined BLE profile.
 *
 *   service    4b564d00-6b76-6d5f-6b6e-74726c723031  primary, advertised
 *   frames     4b564d01-…  write-without-response, write   (CH9329 frames in)
 *   status     4b564d02-…  read, notify                     (1-byte bitfield)
 *   responses  4b564d03-…  notify                           (CH9329 responses out)
 */
#pragma once

#include <furi_ble/profile_interface.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

/* Called on the BLE event thread for every write to the frames characteristic.
 * Must not block: copy the bytes out and return. */
typedef void (*KvmBleRxCallback)(void* context, const uint8_t* data, size_t len);

typedef struct {
    KvmBleRxCallback rx;
    void* context;
    /* Diagnostics: override the advertised name (NULL = "kxxxx") and/or
     * advertise a 16-bit service UUID instead of the 128-bit control UUID (0 = 128-bit). */
    const char* adv_name;
    uint16_t adv_uuid16;
} KvmBleProfileParams;

/* Pass to bt_profile_start() with a KvmBleProfileParams* (must outlive the profile). */
extern const FuriHalBleProfileTemplate* kvm_ble_profile;

/* Notify a CH9329 response frame (GET_INFO reply, RESET ack). */
bool kvm_ble_notify_response(FuriHalBleProfileBase* profile, const uint8_t* data, uint8_t len);

/* Update + notify the status bitfield. */
bool kvm_ble_notify_status(FuriHalBleProfileBase* profile, uint8_t status);

/* The advertised local name, "kxxxx" (5 chars: all the ADV packet has room
 * for next to a 128-bit service UUID; 6+ is rejected by the stack). */
void kvm_ble_adv_name(char* out, size_t cap);
