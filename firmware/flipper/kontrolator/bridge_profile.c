// SPDX-License-Identifier: Apache-2.0
// Copyright (C) 2026 Resonator LLC and contributors.
#include "bridge_profile.h"

#include <furi.h>
#include <furi_hal_version.h>
#include <furi_ble/event_dispatcher.h>
#include <furi_ble/gatt.h>
#include <ble/core/ble_defs.h>
#include <ble/core/ble_std.h>
#include <gap.h>

#include <stdio.h>
#include <string.h>

#define TAG "KvmBle"

/* The SDK ships the stack's command/event tables but not the HCI packet
 * framing structs; these are the stable ST layouts used by the firmware's own
 * services (serial_service.c). */
#ifndef ACI_GATT_ATTRIBUTE_MODIFIED_VSEVT_CODE
#define ACI_GATT_ATTRIBUTE_MODIFIED_VSEVT_CODE 0x0C01U
#endif
typedef struct __attribute__((packed)) {
    uint8_t type;
    uint8_t data[1];
} kvm_hci_uart_pckt;
typedef struct __attribute__((packed)) {
    uint8_t evt;
    uint8_t plen;
    uint8_t data[1];
} kvm_hci_event_pckt;
typedef struct __attribute__((packed)) {
    uint16_t ecode;
    uint8_t data[1];
} kvm_evt_blecore_aci;

/* 4b564d0X-6b76-6d5f-6b6e-74726c723031 as the stack wants it: little-endian,
 * byte 12 enumerates the item (00 service, 01 frames, 02 status, 03 responses). */
#define KVM_UUID(item) \
    {0x31,             \
     0x30,             \
     0x72,             \
     0x6c,             \
     0x72,             \
     0x74,             \
     0x6e,             \
     0x6b,             \
     0x5f,             \
     0x6d,             \
     0x76,             \
     0x6b,             \
     (item),           \
     0x4d,             \
     0x56,             \
     0x4b}

#define KVM_FRAMES_MAX_LEN    255
#define KVM_RESPONSE_MAX_LEN  20
#define KVM_GATT_ATTR_RECORDS 12

typedef enum {
    KvmCharFrames = 0,
    KvmCharStatus,
    KvmCharResponses,
    KvmCharCount,
} KvmCharId;

typedef struct {
    const uint8_t* ptr;
    uint16_t len;
} KvmDataWrapper;

static bool kvm_response_data_callback(const void* context, const uint8_t** data, uint16_t* len) {
    const KvmDataWrapper* w = context;
    if(data) {
        *data = w->ptr;
        *len = w->len;
    } else {
        *len = KVM_RESPONSE_MAX_LEN;
    }
    return false;
}

static const BleGattCharacteristicParams kvm_chars[KvmCharCount] = {
    [KvmCharFrames] =
        {.name = "Frames",
         .data_prop_type = FlipperGattCharacteristicDataFixed,
         .data.fixed.length = KVM_FRAMES_MAX_LEN,
         .data.fixed.ptr = NULL,
         .uuid.Char_UUID_128 = KVM_UUID(0x01),
         .uuid_type = UUID_TYPE_128,
         .char_properties = CHAR_PROP_WRITE_WITHOUT_RESP | CHAR_PROP_WRITE,
         .security_permissions = ATTR_PERMISSION_NONE,
         .gatt_evt_mask = GATT_NOTIFY_ATTRIBUTE_WRITE,
         .is_variable = CHAR_VALUE_LEN_VARIABLE},
    [KvmCharStatus] =
        {.name = "Status",
         .data_prop_type = FlipperGattCharacteristicDataFixed,
         .data.fixed.length = 1,
         .data.fixed.ptr = NULL,
         .uuid.Char_UUID_128 = KVM_UUID(0x02),
         .uuid_type = UUID_TYPE_128,
         .char_properties = CHAR_PROP_READ | CHAR_PROP_NOTIFY,
         .security_permissions = ATTR_PERMISSION_NONE,
         .gatt_evt_mask = GATT_DONT_NOTIFY_EVENTS,
         .is_variable = CHAR_VALUE_LEN_CONSTANT},
    [KvmCharResponses] =
        {.name = "Responses",
         .data_prop_type = FlipperGattCharacteristicDataCallback,
         .data.callback.fn = kvm_response_data_callback,
         .data.callback.context = NULL,
         .uuid.Char_UUID_128 = KVM_UUID(0x03),
         .uuid_type = UUID_TYPE_128,
         .char_properties = CHAR_PROP_NOTIFY,
         .security_permissions = ATTR_PERMISSION_NONE,
         .gatt_evt_mask = GATT_DONT_NOTIFY_EVENTS,
         .is_variable = CHAR_VALUE_LEN_VARIABLE},
};

typedef struct {
    FuriHalBleProfileBase base;
    uint16_t svc_handle;
    BleGattCharacteristicInstance chars[KvmCharCount];
    GapSvcEventHandler* event_handler;
    KvmBleRxCallback rx;
    void* rx_context;
} KvmBleProfile;
_Static_assert(offsetof(KvmBleProfile, base) == 0, "Wrong layout");

static BleEventAckStatus kvm_svc_event_handler(void* event, void* context) {
    KvmBleProfile* profile = context;
    kvm_hci_event_pckt* event_pckt = (kvm_hci_event_pckt*)(((kvm_hci_uart_pckt*)event)->data);
    if(event_pckt->evt != HCI_VENDOR_SPECIFIC_DEBUG_EVT_CODE) return BleEventNotAck;
    kvm_evt_blecore_aci* blecore_evt = (kvm_evt_blecore_aci*)event_pckt->data;
    if(blecore_evt->ecode != ACI_GATT_ATTRIBUTE_MODIFIED_VSEVT_CODE) return BleEventNotAck;

    aci_gatt_attribute_modified_event_rp0* modified =
        (aci_gatt_attribute_modified_event_rp0*)blecore_evt->data;
    uint16_t h = modified->Attr_Handle;

    if(h == profile->chars[KvmCharFrames].handle + 1) {
        if(profile->rx) {
            profile->rx(profile->rx_context, modified->Attr_Data, modified->Attr_Data_Length);
        }
        return BleEventAckFlowEnable;
    }
    if(h == profile->chars[KvmCharResponses].handle + 2 ||
       h == profile->chars[KvmCharStatus].handle + 2) {
        /* CCCD subscribe/unsubscribe: nothing to do, the stack gates notifies. */
        return BleEventAckFlowEnable;
    }
    return BleEventNotAck;
}

static FuriHalBleProfileBase* kvm_profile_start(FuriHalBleProfileParams profile_params) {
    KvmBleProfileParams* params = profile_params;
    KvmBleProfile* profile = malloc(sizeof(KvmBleProfile));
    profile->base.config = kvm_ble_profile;
    profile->rx = params ? params->rx : NULL;
    profile->rx_context = params ? params->context : NULL;

    profile->event_handler =
        ble_event_dispatcher_register_svc_handler(kvm_svc_event_handler, profile);

    Service_UUID_t svc_uuid = {.Service_UUID_128 = KVM_UUID(0x00)};
    if(!ble_gatt_service_add(
           UUID_TYPE_128, &svc_uuid, PRIMARY_SERVICE, KVM_GATT_ATTR_RECORDS, &profile->svc_handle)) {
        FURI_LOG_E(TAG, "control service add failed");
        ble_event_dispatcher_unregister_svc_handler(profile->event_handler);
        free(profile);
        return NULL;
    }
    for(size_t i = 0; i < KvmCharCount; i++) {
        ble_gatt_characteristic_init(profile->svc_handle, &kvm_chars[i], &profile->chars[i]);
    }
    uint8_t status = 0;
    ble_gatt_characteristic_update(profile->svc_handle, &profile->chars[KvmCharStatus], &status);
    FURI_LOG_I(TAG, "control service up, handle %u", profile->svc_handle);
    return &profile->base;
}

static void kvm_profile_stop(FuriHalBleProfileBase* base) {
    furi_check(base);
    furi_check(base->config == kvm_ble_profile);
    KvmBleProfile* profile = (KvmBleProfile*)base;
    ble_event_dispatcher_unregister_svc_handler(profile->event_handler);
    for(size_t i = 0; i < KvmCharCount; i++) {
        ble_gatt_characteristic_delete(profile->svc_handle, &profile->chars[i]);
    }
    ble_gatt_service_delete(profile->svc_handle);
    free(profile);
}

static GapConfig kvm_gap_template = {
    .adv_service =
        {
            .UUID_Type = UUID_TYPE_128,
            .Service_UUID_128 = KVM_UUID(0x00),
        },
    .appearance_char = GAP_APPEARANCE_KEYBOARD,
    .bonding_mode = false,
    .pairing_method = GapPairingNone, /* Addendum C.1 #6: no pairing on the control service */
    .conn_param =
        {
            .conn_int_min = 0x06, /* 7.5 ms */
            .conn_int_max = 0x24, /* 45 ms */
            .slave_latency = 0,
            .supervisor_timeout = 0,
        },
};

void kvm_ble_adv_name(char* out, size_t cap) {
    const uint8_t* mac = furi_hal_version_get_ble_mac();
    /* 5 characters is all the ADV packet holds next to the 128-bit UUID
     * (measured 2026-09-07: 6+ chars -> BLE_STATUS_INVALID_PARAMS). The stack
     * stores the address little-endian; scanners show mac[1]:mac[0] last. */
    snprintf(out, cap, "k%02x%02x", mac[1], mac[0]);
}

static void kvm_profile_get_gap_config(GapConfig* config, FuriHalBleProfileParams profile_params) {
    KvmBleProfileParams* params = profile_params;
    furi_check(config);
    memcpy(config, &kvm_gap_template, sizeof(GapConfig));
    if(params && params->adv_uuid16) {
        config->adv_service.UUID_Type = UUID_TYPE_16;
        config->adv_service.Service_UUID_16 = params->adv_uuid16;
    }
    memcpy(config->mac_address, furi_hal_version_get_ble_mac(), sizeof(config->mac_address));
    /* Distinct identity from the Flipper's own profile, as the HID profile does. */
    config->mac_address[2]++;
    memset(config->adv_name, 0, sizeof(config->adv_name));
    config->adv_name[0] = AD_TYPE_SHORTENED_LOCAL_NAME;
    if(params && params->adv_name) {
        strncpy(config->adv_name + 1, params->adv_name, sizeof(config->adv_name) - 2);
    } else {
        kvm_ble_adv_name(config->adv_name + 1, sizeof(config->adv_name) - 1);
    }
}

bool kvm_ble_notify_response(FuriHalBleProfileBase* base, const uint8_t* data, uint8_t len) {
    furi_check(base);
    furi_check(base->config == kvm_ble_profile);
    if(len > KVM_RESPONSE_MAX_LEN) return false;
    KvmBleProfile* profile = (KvmBleProfile*)base;
    KvmDataWrapper w = {.ptr = data, .len = len};
    return ble_gatt_characteristic_update(
        profile->svc_handle, &profile->chars[KvmCharResponses], &w);
}

bool kvm_ble_notify_status(FuriHalBleProfileBase* base, uint8_t status) {
    furi_check(base);
    furi_check(base->config == kvm_ble_profile);
    KvmBleProfile* profile = (KvmBleProfile*)base;
    return ble_gatt_characteristic_update(
        profile->svc_handle, &profile->chars[KvmCharStatus], &status);
}

static const FuriHalBleProfileTemplate kvm_profile_template = {
    .start = kvm_profile_start,
    .stop = kvm_profile_stop,
    .get_gap_config = kvm_profile_get_gap_config,
};

const FuriHalBleProfileTemplate* kvm_ble_profile = &kvm_profile_template;
