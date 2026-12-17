// SPDX-License-Identifier: Apache-2.0
// Copyright (C) 2026 Resonator LLC and contributors.
/* BLE advertising probe: BLE only (USB stays CDC so the CLI log is readable),
 * cycles advertising configurations so a scanner can tell which ones the
 * radio actually puts on the air. Diagnostic tool, not part of the product. */
#include <furi.h>
#include <furi_hal_bt.h>
#include <gui/gui.h>
#include <input/input.h>
#include <bt/bt_service/bt.h>
#include <storage/storage.h>

#include "bridge_profile.h"

#include <stdio.h>
#include <string.h>

#define TAG           "KvmAdvProbe"
#define STAGE_SECONDS 35

typedef struct {
    char label;
    const char* desc;
    uint8_t name_len; /* 0xFF = full default name */
    uint16_t uuid16;
} ProbeStage;

static const ProbeStage stages[] = {
    {'A', "128b uuid + 5ch", 5, 0},
    {'B', "128b uuid + 4ch", 4, 0},
    {'C', "128b uuid + no name", 0, 0},
    {'D', "128b uuid + 6ch", 6, 0},
};

typedef struct {
    Gui* gui;
    ViewPort* vp;
    Bt* bt;
    FuriMessageQueue* input;
    FuriMutex* mutex;
    FuriHalBleProfileBase* profile;
    KvmBleProfileParams params;
    char name[16];
    char full_name[16];
    size_t stage;
    uint32_t seconds_left;
    BtStatus status;
    bool active;
} Probe;

static void probe_draw(Canvas* canvas, void* ctx) {
    Probe* p = ctx;
    char line[40];
    furi_mutex_acquire(p->mutex, FuriWaitForever);
    canvas_clear(canvas);
    canvas_set_font(canvas, FontPrimary);
    snprintf(line, sizeof(line), "adv probe %c", stages[p->stage].label);
    canvas_draw_str(canvas, 2, 11, line);
    canvas_set_font(canvas, FontSecondary);
    canvas_draw_str(canvas, 2, 23, stages[p->stage].desc);
    snprintf(line, sizeof(line), "name '%s'  %lus", p->name, (unsigned long)p->seconds_left);
    canvas_draw_str(canvas, 2, 35, line);
    snprintf(line, sizeof(line), "bt %d  active %d", (int)p->status, p->active ? 1 : 0);
    canvas_draw_str(canvas, 2, 47, line);
    canvas_draw_str(canvas, 2, 62, "Back: exit");
    furi_mutex_release(p->mutex);
}

static void probe_input(InputEvent* e, void* ctx) {
    Probe* p = ctx;
    furi_message_queue_put(p->input, e, 0);
}

static void probe_status(BtStatus s, void* ctx) {
    Probe* p = ctx;
    p->status = s;
    FURI_LOG_I(TAG, "bt status %d", (int)s);
}

static void probe_stage_start(Probe* p) {
    const ProbeStage* st = &stages[p->stage];
    if(st->name_len == 0xFF) {
        strncpy(p->name, p->full_name, sizeof(p->name));
    } else {
        memset(p->name, 0, sizeof(p->name));
        memcpy(p->name, p->full_name, st->name_len);
    }
    p->params.adv_name = p->name;
    p->params.adv_uuid16 = st->uuid16;

    bt_set_status_changed_callback(p->bt, NULL, NULL);
    if(p->profile) {
        bt_disconnect(p->bt);
        furi_delay_ms(100);
        if(!bt_profile_restore_default(p->bt)) FURI_LOG_E(TAG, "restore default failed");
        p->profile = NULL;
    }
    FURI_LOG_I(
        TAG, "stage %c: %s name='%s' uuid16=%04x", st->label, st->desc, p->name, st->uuid16);
    p->profile = bt_profile_start(p->bt, kvm_ble_profile, &p->params);
    if(!p->profile) {
        FURI_LOG_E(TAG, "profile start FAILED");
        return;
    }
    furi_hal_bt_start_advertising();
    bt_set_status_changed_callback(p->bt, probe_status, p);
    furi_delay_ms(300);
    p->active = furi_hal_bt_is_active();
    FURI_LOG_I(TAG, "stage %c started, is_active=%d", st->label, p->active ? 1 : 0);
}

int32_t kontrolator_advprobe_app(void* arg) {
    UNUSED(arg);
    Probe* p = malloc(sizeof(Probe));
    p->mutex = furi_mutex_alloc(FuriMutexTypeNormal);
    p->input = furi_message_queue_alloc(8, sizeof(InputEvent));
    kvm_ble_adv_name(p->full_name, sizeof(p->full_name));
    p->gui = furi_record_open(RECORD_GUI);
    p->vp = view_port_alloc();
    view_port_draw_callback_set(p->vp, probe_draw, p);
    view_port_input_callback_set(p->vp, probe_input, p);
    gui_add_view_port(p->gui, p->vp, GuiLayerFullscreen);

    p->bt = furi_record_open(RECORD_BT);
    bt_disconnect(p->bt);
    furi_delay_ms(200);
    bt_keys_storage_set_storage_path(p->bt, APP_DATA_PATH("kontrolator.keys"));

    bool running = true;
    while(running) {
        probe_stage_start(p);
        p->seconds_left = STAGE_SECONDS;
        while(running && p->seconds_left > 0) {
            InputEvent e;
            if(furi_message_queue_get(p->input, &e, 1000) == FuriStatusOk) {
                if(e.key == InputKeyBack && e.type == InputTypeShort) running = false;
                continue;
            }
            p->seconds_left--;
            p->active = furi_hal_bt_is_active();
            if(p->seconds_left % 10 == 0) {
                FURI_LOG_I(
                    TAG,
                    "stage %c t-%lu is_active=%d status=%d",
                    stages[p->stage].label,
                    (unsigned long)p->seconds_left,
                    p->active ? 1 : 0,
                    (int)p->status);
            }
            view_port_update(p->vp);
        }
        p->stage = (p->stage + 1) % COUNT_OF(stages);
    }

    bt_set_status_changed_callback(p->bt, NULL, NULL);
    bt_disconnect(p->bt);
    furi_delay_ms(200);
    bt_keys_storage_set_default_path(p->bt);
    if(!bt_profile_restore_default(p->bt)) FURI_LOG_E(TAG, "restore default failed");
    furi_record_close(RECORD_BT);

    gui_remove_view_port(p->gui, p->vp);
    view_port_free(p->vp);
    furi_record_close(RECORD_GUI);
    furi_message_queue_free(p->input);
    furi_mutex_free(p->mutex);
    free(p);
    return 0;
}
