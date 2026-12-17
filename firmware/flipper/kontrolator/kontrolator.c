// SPDX-License-Identifier: Apache-2.0
// Copyright (C) 2026 Resonator LLC and contributors.
/* kontrolator bridge for Flipper Zero.
 *
 * Phone --BLE (control service)--> Flipper --USB HID--> target.
 * Wire contract: docs/ble-protocol.md. Reference bridge: firmware/pi-gadget.
 *
 * Threads:
 *   main    GUI (view port + input), start/stop of BLE and USB
 *   worker  owns the frame parser, the HID sink, status publishing, watchdog
 *   BLE/USB stack callbacks only post events into the worker queue
 */
#include "kontrolator.h"

#include <furi_hal_bt.h>
#include <storage/storage.h>
#include <input/input.h>

#include <stdio.h>

#define TAG "kontrolator"

#define KVM_KEYS_FILE            APP_DATA_PATH("kontrolator.keys")
#define KVM_TICK_MS              50
#define KVM_USB_WRITE_WAIT_TICKS 10
#define KVM_RX_BUFFER_SIZE       1024
#define KVM_WORKER_STACK         3 * 1024

/* ---- stack callbacks (foreign threads): post and return ------------------ */

static void kvm_post(KvmApp* app, KvmEvtType type, uint32_t data) {
    KvmEvt evt = {.type = type, .data = data};
    furi_message_queue_put(app->worker_queue, &evt, 0);
}

static void kvm_ble_rx(void* context, const uint8_t* data, size_t len) {
    KvmApp* app = context;
    furi_stream_buffer_send(app->rx, data, len, 0);
    kvm_post(app, KvmEvtFrames, 0);
}

static void kvm_bt_status_changed(BtStatus status, void* context) {
    KvmApp* app = context;
    kvm_post(app, KvmEvtBtStatus, status);
}

static void kvm_usb_event(KvmUsbEvent event, void* context) {
    KvmApp* app = context;
    kvm_post(app, KvmEvtUsb, event);
}

/* ---- HID sink plumbing ---------------------------------------------------- */

static bool kvm_sink_write(void* context, const uint8_t* report, size_t len) {
    UNUSED(context);
    return kvm_usb_write(report, len, KVM_USB_WRITE_WAIT_TICKS);
}

static uint32_t kvm_now_ms(void* context) {
    UNUSED(context);
    uint32_t tick = furi_get_tick();
    uint32_t hz = furi_kernel_get_tick_frequency();
    if(hz == 1000) return tick; /* the Flipper kernel ticks at 1 kHz */
    return (uint32_t)(((uint64_t)tick * 1000) / hz);
}

/* ---- status --------------------------------------------------------------- */

static uint8_t kvm_status_byte(KvmApp* app) {
    uint8_t s = kvm_usb_target_up() ? KVM_ST_TARGET_UP : 0;
    uint8_t leds = kvm_usb_leds();
    if(leds & 0x01) s |= KVM_ST_NUM;
    if(leds & 0x02) s |= KVM_ST_CAPS;
    if(leds & 0x04) s |= KVM_ST_SCROLL;
    if(app->parser.last_invalid) s |= KVM_ST_LAST_INVALID;
    return s;
}

/* Notify on change only (Addendum C.1 #10), deduped like the Pi daemon. */
static void kvm_publish_status(KvmApp* app) {
    uint8_t s = kvm_status_byte(app);
    if(app->status_ever_published && s == app->last_status_published) return;
    app->last_status_published = s;
    app->status_ever_published = true;
    if(app->profile) kvm_ble_notify_status(app->profile, s);
}

static void kvm_reply(KvmApp* app, const uint8_t* frame, size_t len) {
    if(!app->profile) return;
    if(!kvm_ble_notify_response(app->profile, frame, len)) {
        FURI_LOG_W(TAG, "response notify failed");
    }
}

/* ---- frame dispatch (Daemon.handle_frame) -------------------------------- */

static void kvm_on_frame(void* context, uint8_t cmd, const uint8_t* data, uint8_t len) {
    KvmApp* app = context;
    HidSink* sink = &app->sink;
    uint8_t out[CH9329_MAX_FRAME];

    switch(cmd) {
    case CH9329_CMD_KEYBOARD:
        if(len != 8) {
            app->frames_dropped++;
            return;
        }
        hid_sink_keyboard(sink, data);
        break;
    case CH9329_CMD_MOUSE_ABS: {
        if(len != 7 || data[0] != 0x02) {
            app->frames_dropped++;
            return;
        }
        uint16_t x = data[2] | (data[3] << 8);
        uint16_t y = data[4] | (data[5] << 8);
        if(x > 4095) x = 4095;
        if(y > 4095) y = 4095;
        hid_sink_mouse_abs(sink, data[1], x * 8, y * 8, data[6]);
        break;
    }
    case CH9329_CMD_MOUSE_REL:
        if(len != 5 || data[0] != 0x01) {
            app->frames_dropped++;
            return;
        }
        hid_sink_mouse_rel(sink, data[1], data[2], data[3], data[4]);
        break;
    case CH9329_CMD_RESET:
        hid_sink_release_all(sink);
        kvm_reply(app, out, ch9329_build_reset_ack(out, sizeof(out)));
        break;
    case CH9329_CMD_GET_INFO:
        kvm_reply(
            app,
            out,
            ch9329_build_info(
                out,
                sizeof(out),
                CH9329_INFO_VERSION_FLIPPER,
                kvm_usb_target_up(),
                kvm_usb_leds()));
        break;
    default:
        app->frames_dropped++;
        return;
    }
    hid_sink_touch(sink); /* any valid frame refreshes held state (Addendum C.3) */
    app->frames_ok++;
}

static void kvm_on_invalid(void* context, bool last_invalid) {
    UNUSED(last_invalid);
    kvm_publish_status(context);
}

/* ---- worker --------------------------------------------------------------- */

static void kvm_drain_rx(KvmApp* app) {
    uint8_t chunk[128];
    size_t n;
    while((n = furi_stream_buffer_receive(app->rx, chunk, sizeof(chunk), 0)) > 0) {
        ch9329_parser_feed(&app->parser, chunk, n);
    }
}

static void kvm_self_test(KvmApp* app, KvmSelfTest test) {
    HidSink* sink = &app->sink;
    switch(test) {
    case KvmSelfTestKeyA: {
        uint8_t down[8] = {0, 0, 0x04, 0, 0, 0, 0, 0};
        uint8_t up[8] = {0};
        hid_sink_keyboard(sink, down);
        hid_sink_keyboard(sink, up);
        break;
    }
    case KvmSelfTestMouseUp:
        hid_sink_mouse_rel(sink, 0, 0, (uint8_t)-20, 0);
        break;
    case KvmSelfTestMouseDown:
        hid_sink_mouse_rel(sink, 0, 0, 20, 0);
        break;
    case KvmSelfTestMouseLeft:
        hid_sink_mouse_rel(sink, 0, (uint8_t)-20, 0, 0);
        break;
    case KvmSelfTestMouseRight:
        hid_sink_mouse_rel(sink, 0, 20, 0, 0);
        break;
    case KvmSelfTestAbsCenter:
        hid_sink_mouse_abs(sink, 0, 2048 * 8, 2048 * 8, 0);
        break;
    }
    hid_sink_touch(sink);
}

static void kvm_update_snapshot(KvmApp* app) {
    furi_mutex_acquire(app->mutex, FuriWaitForever);
    app->snap.bt_status = app->bt_status;
    app->snap.usb_error = app->usb_error;
    app->snap.ble_error = app->ble_error;
    app->snap.target_up = kvm_usb_target_up();
    app->snap.leds = kvm_usb_leds();
    app->snap.status_byte = kvm_status_byte(app);
    app->snap.keys_held = app->sink.keys_held;
    app->snap.buttons_held = app->sink.buttons_held;
    app->snap.frames_ok = app->frames_ok;
    app->snap.frames_bad = app->parser.bad;
    app->snap.frames_dropped = app->frames_dropped;
    app->snap.watchdog_fires = app->watchdog_fires;
    app->snap.releases = app->sink.releases;
    app->snap.writes_queued = app->sink.writes_queued;
    furi_mutex_release(app->mutex);
    view_port_update(app->view_port);
}

static int32_t kvm_worker(void* context) {
    KvmApp* app = context;
    bool running = true;
    uint32_t last_draw = 0;

    while(running) {
        KvmEvt evt;
        if(furi_message_queue_get(app->worker_queue, &evt, KVM_TICK_MS) == FuriStatusOk) {
            switch(evt.type) {
            case KvmEvtFrames:
                kvm_drain_rx(app);
                break;
            case KvmEvtBtStatus: {
                BtStatus status = evt.data;
                bool up = (status == BtStatusConnected);
                if(up && !app->link_was_up) {
                    FURI_LOG_I(TAG, "central connected");
                    ch9329_parser_reset(&app->parser);
                } else if(!up && app->link_was_up) {
                    /* Addendum C.1 #9: release-all on ANY control-link drop. */
                    FURI_LOG_I(TAG, "central gone: release-all");
                    kvm_drain_rx(app);
                    hid_sink_release_all(&app->sink);
                    ch9329_parser_reset(&app->parser);
                    kvm_publish_status(app);
                }
                app->link_was_up = up;
                app->bt_status = status;
                break;
            }
            case KvmEvtUsb:
                if(evt.data == KvmUsbEventConfigured || evt.data == KvmUsbEventWakeup) {
                    FURI_LOG_I(TAG, "target link up");
                }
                kvm_publish_status(app);
                break;
            case KvmEvtSelfTest:
                kvm_self_test(app, evt.data);
                break;
            case KvmEvtStop:
                running = false;
                break;
            }
        }

        /* Periodic maintenance, as the Pi daemon's 50 ms main loop. */
        if(furi_stream_buffer_bytes_available(app->rx)) kvm_drain_rx(app);
        hid_sink_flush_pending(&app->sink);
        if(hid_sink_watchdog_expired(&app->sink)) {
            FURI_LOG_W(TAG, "held-state watchdog: release-all");
            app->watchdog_fires++;
            hid_sink_release_all(&app->sink);
            kvm_publish_status(app);
        }
        kvm_publish_status(app);

        uint32_t now = furi_get_tick();
        if(now - last_draw >= furi_ms_to_ticks(200)) {
            last_draw = now;
            kvm_update_snapshot(app);
        }
    }

    /* Leaving: nothing may stay held on the target. */
    hid_sink_release_all(&app->sink);
    hid_sink_flush_pending(&app->sink);
    return 0;
}

/* ---- GUI ------------------------------------------------------------------ */

static const char* kvm_bt_label(BtStatus s) {
    switch(s) {
    case BtStatusConnected:
        return "phone";
    case BtStatusAdvertising:
        return "adv";
    case BtStatusOff:
        return "off";
    default:
        return "n/a";
    }
}

static void kvm_draw(Canvas* canvas, void* context) {
    KvmApp* app = context;
    KvmSnapshot s;
    furi_mutex_acquire(app->mutex, FuriWaitForever);
    s = app->snap;
    furi_mutex_release(app->mutex);

    char line[40];
    canvas_clear(canvas);
    canvas_set_font(canvas, FontPrimary);
    canvas_draw_str(canvas, 2, 11, app->adv_name);
    canvas_set_font(canvas, FontSecondary);
    snprintf(line, sizeof(line), "BLE: %s", s.ble_error ? "ERROR" : kvm_bt_label(s.bt_status));
    canvas_draw_str(canvas, 66, 11, line);

    snprintf(
        line,
        sizeof(line),
        "USB: %s%s%s%s",
        s.usb_error ? "ERROR" : (s.target_up ? "target up" : "no target"),
        (s.leds & 0x02) ? " CAPS" : "",
        (s.leds & 0x01) ? " NUM" : "",
        (s.leds & 0x04) ? " SCRL" : "");
    canvas_draw_str(canvas, 2, 23, line);

    snprintf(
        line,
        sizeof(line),
        "ok %lu  bad %lu  drop %lu",
        (unsigned long)s.frames_ok,
        (unsigned long)s.frames_bad,
        (unsigned long)s.frames_dropped);
    canvas_draw_str(canvas, 2, 35, line);

    snprintf(
        line,
        sizeof(line),
        "held %s%s  wd %lu  q %lu",
        s.keys_held ? "K" : "",
        s.buttons_held ? "M" : "",
        (unsigned long)s.watchdog_fires,
        (unsigned long)s.writes_queued);
    if(!s.keys_held && !s.buttons_held) {
        snprintf(
            line,
            sizeof(line),
            "held -  wd %lu  q %lu  st %02X",
            (unsigned long)s.watchdog_fires,
            (unsigned long)s.writes_queued,
            s.status_byte);
    }
    canvas_draw_str(canvas, 2, 47, line);

    canvas_draw_line(canvas, 0, 52, 127, 52);
    canvas_draw_str(canvas, 2, 62, "OK:a  arrows:mouse  hold Back:exit");
}

static void kvm_input(InputEvent* event, void* context) {
    KvmApp* app = context;
    furi_message_queue_put(app->input_queue, event, 0);
}

/* ---- lifecycle ----------------------------------------------------------- */

static KvmApp* kvm_app_alloc(void) {
    KvmApp* app = malloc(sizeof(KvmApp));
    app->mutex = furi_mutex_alloc(FuriMutexTypeNormal);
    app->worker_queue = furi_message_queue_alloc(32, sizeof(KvmEvt));
    app->input_queue = furi_message_queue_alloc(8, sizeof(InputEvent));
    app->rx = furi_stream_buffer_alloc(KVM_RX_BUFFER_SIZE, 1);
    ch9329_parser_init(&app->parser, kvm_on_frame, kvm_on_invalid, app);
    hid_sink_init(&app->sink, kvm_sink_write, kvm_now_ms, app);
    app->bt_status = BtStatusOff;
    kvm_ble_adv_name(app->adv_name, sizeof(app->adv_name));

    app->gui = furi_record_open(RECORD_GUI);
    app->view_port = view_port_alloc();
    view_port_draw_callback_set(app->view_port, kvm_draw, app);
    view_port_input_callback_set(app->view_port, kvm_input, app);
    gui_add_view_port(app->gui, app->view_port, GuiLayerFullscreen);
    return app;
}

static void kvm_app_free(KvmApp* app) {
    gui_remove_view_port(app->gui, app->view_port);
    view_port_free(app->view_port);
    furi_record_close(RECORD_GUI);
    furi_stream_buffer_free(app->rx);
    furi_message_queue_free(app->input_queue);
    furi_message_queue_free(app->worker_queue);
    furi_mutex_free(app->mutex);
    free(app);
}

static void kvm_usb_start(KvmApp* app) {
    app->usb_prev = furi_hal_usb_get_config();
    kvm_usb_set_callback(kvm_usb_event, app);
    furi_hal_usb_unlock();
    if(!furi_hal_usb_set_config(&usb_kvm, NULL)) {
        FURI_LOG_E(TAG, "USB mode switch refused");
        app->usb_error = true;
    }
}

static void kvm_usb_stop(KvmApp* app) {
    /* Callback first: deinit runs on the USB thread once the queue is gone. */
    kvm_usb_set_callback(NULL, NULL);
    furi_hal_usb_set_config(app->usb_prev, NULL);
}

static void kvm_ble_start(KvmApp* app) {
    app->bt = furi_record_open(RECORD_BT);
    bt_disconnect(app->bt);
    furi_delay_ms(200);
    /* Own key file: keeps the Flipper's bonds untouched (nothing bonds here anyway). */
    bt_keys_storage_set_storage_path(app->bt, KVM_KEYS_FILE);
    app->ble_params.rx = kvm_ble_rx;
    app->ble_params.context = app;
    app->profile = bt_profile_start(app->bt, kvm_ble_profile, &app->ble_params);
    if(!app->profile) {
        FURI_LOG_E(TAG, "BLE profile start failed");
        app->ble_error = true;
        return;
    }
    furi_hal_bt_start_advertising();
    bt_set_status_changed_callback(app->bt, kvm_bt_status_changed, app);
}

static void kvm_ble_stop(KvmApp* app) {
    bt_set_status_changed_callback(app->bt, NULL, NULL);
    bt_disconnect(app->bt);
    furi_delay_ms(200);
    bt_keys_storage_set_default_path(app->bt);
    app->profile = NULL;
    if(!bt_profile_restore_default(app->bt)) {
        FURI_LOG_E(TAG, "restoring the default BLE profile failed");
    }
    furi_record_close(RECORD_BT);
}

int32_t kontrolator_app(void* p) {
    UNUSED(p);
    KvmApp* app = kvm_app_alloc();

    kvm_usb_start(app);
    kvm_ble_start(app);

    app->worker = furi_thread_alloc_ex("KvmWorker", KVM_WORKER_STACK, kvm_worker, app);
    furi_thread_start(app->worker);

    InputEvent input;
    bool running = true;
    while(running) {
        if(furi_message_queue_get(app->input_queue, &input, 250) != FuriStatusOk) continue;
        if(input.key == InputKeyBack && input.type == InputTypeLong) {
            running = false;
        } else if(input.type == InputTypeShort) {
            switch(input.key) {
            case InputKeyOk:
                kvm_post(app, KvmEvtSelfTest, KvmSelfTestKeyA);
                break;
            case InputKeyUp:
                kvm_post(app, KvmEvtSelfTest, KvmSelfTestMouseUp);
                break;
            case InputKeyDown:
                kvm_post(app, KvmEvtSelfTest, KvmSelfTestMouseDown);
                break;
            case InputKeyLeft:
                kvm_post(app, KvmEvtSelfTest, KvmSelfTestMouseLeft);
                break;
            case InputKeyRight:
                kvm_post(app, KvmEvtSelfTest, KvmSelfTestMouseRight);
                break;
            default:
                break;
            }
        } else if(input.key == InputKeyOk && input.type == InputTypeLong) {
            kvm_post(app, KvmEvtSelfTest, KvmSelfTestAbsCenter);
        }
    }

    kvm_post(app, KvmEvtStop, 0);
    furi_thread_join(app->worker);
    furi_thread_free(app->worker);

    /* Worker is gone: nothing touches the profile or the USB interface now. */
    kvm_ble_stop(app);
    kvm_usb_stop(app);
    kvm_app_free(app);
    return 0;
}
