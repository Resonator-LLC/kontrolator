// SPDX-License-Identifier: GPL-3.0-only
// Adapted from Flipper Zero firmware furi_hal_usb_hid.c by Flipper Devices and contributors.
// Kontrolator modifications (2026) add the bridge report map and USB event handling.
#include "usb_hid_kvm.h"

#include <furi.h>
#include <furi_hal_version.h>
#include <usb.h>
#include <usb_hid.h>

#include <string.h>

#define TAG "KvmUsb"

#define HID_EP_IN    0x81
#define HID_EP_OUT   0x01
#define HID_EP_SZ    0x10
#define HID_INTERVAL 2
#define KVM_EP0_SIZE 8 /* USB_EP0_SIZE in furi_hal_usb_i.h, not in the SDK */

/* Same identity as the Pi gadget (kontrolator-gadget.sh). */
#define KVM_USB_VID     0x1d6b
#define KVM_USB_PID     0x0104
#define KVM_USB_MANUF   "kontrolator"
#define KVM_USB_PRODUCT "kontrolator flipper"

/* String descriptor indices served by furi_hal_usb (furi_hal_usb_i.h, not in the SDK). */
enum {
    UsbDevLang = 0,
    UsbDevManuf = 1,
    UsbDevProduct = 2,
    UsbDevSerial = 3,
};

#include "hid_report_desc.inc"

struct HidIntfDescriptor {
    struct usb_interface_descriptor hid;
    struct usb_hid_descriptor hid_desc;
    struct usb_endpoint_descriptor hid_ep_in;
    struct usb_endpoint_descriptor hid_ep_out;
};

struct HidConfigDescriptor {
    struct usb_config_descriptor config;
    struct HidIntfDescriptor intf_0;
} FURI_PACKED;

static struct usb_device_descriptor kvm_device_desc = {
    .bLength = sizeof(struct usb_device_descriptor),
    .bDescriptorType = USB_DTYPE_DEVICE,
    .bcdUSB = VERSION_BCD(2, 0, 0),
    .bDeviceClass = USB_CLASS_PER_INTERFACE,
    .bDeviceSubClass = USB_SUBCLASS_NONE,
    .bDeviceProtocol = USB_PROTO_NONE,
    .bMaxPacketSize0 = KVM_EP0_SIZE,
    .idVendor = KVM_USB_VID,
    .idProduct = KVM_USB_PID,
    .bcdDevice = VERSION_BCD(1, 0, 0),
    .iManufacturer = UsbDevManuf,
    .iProduct = UsbDevProduct,
    .iSerialNumber = UsbDevSerial,
    .bNumConfigurations = 1,
};

static const struct HidConfigDescriptor kvm_cfg_desc = {
    .config =
        {
            .bLength = sizeof(struct usb_config_descriptor),
            .bDescriptorType = USB_DTYPE_CONFIGURATION,
            .wTotalLength = sizeof(struct HidConfigDescriptor),
            .bNumInterfaces = 1,
            .bConfigurationValue = 1,
            .iConfiguration = NO_DESCRIPTOR,
            .bmAttributes = USB_CFG_ATTR_RESERVED | USB_CFG_ATTR_SELFPOWERED,
            .bMaxPower = USB_CFG_POWER_MA(500),
        },
    .intf_0 =
        {
            .hid =
                {
                    .bLength = sizeof(struct usb_interface_descriptor),
                    .bDescriptorType = USB_DTYPE_INTERFACE,
                    .bInterfaceNumber = 0,
                    .bAlternateSetting = 0,
                    .bNumEndpoints = 2,
                    .bInterfaceClass = USB_CLASS_HID,
                    .bInterfaceSubClass = USB_HID_SUBCLASS_BOOT,
                    .bInterfaceProtocol = USB_HID_PROTO_KEYBOARD,
                    .iInterface = NO_DESCRIPTOR,
                },
            .hid_desc =
                {
                    .bLength = sizeof(struct usb_hid_descriptor),
                    .bDescriptorType = USB_DTYPE_HID,
                    .bcdHID = VERSION_BCD(1, 0, 0),
                    .bCountryCode = USB_HID_COUNTRY_NONE,
                    .bNumDescriptors = 1,
                    .bDescriptorType0 = USB_DTYPE_HID_REPORT,
                    .wDescriptorLength0 = sizeof(kvm_hid_report_desc),
                },
            .hid_ep_in =
                {
                    .bLength = sizeof(struct usb_endpoint_descriptor),
                    .bDescriptorType = USB_DTYPE_ENDPOINT,
                    .bEndpointAddress = HID_EP_IN,
                    .bmAttributes = USB_EPTYPE_INTERRUPT,
                    .wMaxPacketSize = HID_EP_SZ,
                    .bInterval = HID_INTERVAL,
                },
            .hid_ep_out =
                {
                    .bLength = sizeof(struct usb_endpoint_descriptor),
                    .bDescriptorType = USB_DTYPE_ENDPOINT,
                    .bEndpointAddress = HID_EP_OUT,
                    .bmAttributes = USB_EPTYPE_INTERRUPT,
                    .wMaxPacketSize = HID_EP_SZ,
                    .bInterval = HID_INTERVAL,
                },
        },
};

/* Last report per ID, served on GET_REPORT. */
static struct {
    uint8_t keyboard[9];
    uint8_t mouse[5];
    uint8_t abs[7];
} FURI_PACKED kvm_last;

static void kvm_init(usbd_device* dev, FuriHalUsbInterface* intf, void* ctx);
static void kvm_deinit(usbd_device* dev);
static void kvm_on_wakeup(usbd_device* dev);
static void kvm_on_suspend(usbd_device* dev);
static usbd_respond kvm_ep_config(usbd_device* dev, uint8_t cfg);
static usbd_respond kvm_control(usbd_device* dev, usbd_ctlreq* req, usbd_rqc_callback* callback);

FuriHalUsbInterface usb_kvm = {
    .init = kvm_init,
    .deinit = kvm_deinit,
    .wakeup = kvm_on_wakeup,
    .suspend = kvm_on_suspend,
    .dev_descr = &kvm_device_desc,
    .str_manuf_descr = NULL,
    .str_prod_descr = NULL,
    .str_serial_descr = NULL,
    .cfg_descr = (void*)&kvm_cfg_desc,
};

static usbd_device* usb_dev;
static FuriSemaphore* tx_semaphore;
static volatile bool configured;
static volatile bool suspended;
static volatile bool boot_protocol;
static volatile uint8_t led_state;
static KvmUsbCallback callback;
static void* callback_context;

static void emit(KvmUsbEvent event) {
    if(callback) callback(event, callback_context);
}

void kvm_usb_set_callback(KvmUsbCallback cb, void* context) {
    callback = cb;
    callback_context = context;
}

bool kvm_usb_target_up(void) {
    return configured && !suspended;
}

uint8_t kvm_usb_leds(void) {
    return led_state;
}

static void* kvm_string_descr(const char* str) {
    size_t len = strlen(str);
    struct usb_string_descriptor* d = malloc(len * 2 + 2);
    d->bLength = len * 2 + 2;
    d->bDescriptorType = USB_DTYPE_STRING;
    for(size_t i = 0; i < len; i++)
        d->wString[i] = str[i];
    return d;
}

static void kvm_init(usbd_device* dev, FuriHalUsbInterface* intf, void* ctx) {
    UNUSED(intf);
    UNUSED(ctx);
    if(tx_semaphore == NULL) tx_semaphore = furi_semaphore_alloc(1, 1);
    usb_dev = dev;
    memset(&kvm_last, 0, sizeof(kvm_last));
    kvm_last.keyboard[0] = 1;
    kvm_last.mouse[0] = 2;
    kvm_last.abs[0] = 3;
    configured = false;
    suspended = false;
    boot_protocol = false;
    led_state = 0;

    usb_kvm.str_manuf_descr = kvm_string_descr(KVM_USB_MANUF);
    usb_kvm.str_prod_descr = kvm_string_descr(KVM_USB_PRODUCT);
    const char* name = furi_hal_version_get_name_ptr();
    usb_kvm.str_serial_descr = kvm_string_descr(name ? name : "flipper");

    usbd_reg_config(dev, kvm_ep_config);
    usbd_reg_control(dev, kvm_control);
    usbd_connect(dev, true);
}

static void kvm_deinit(usbd_device* dev) {
    usbd_reg_config(dev, NULL);
    usbd_reg_control(dev, NULL);
    bool was_up = kvm_usb_target_up();
    configured = false;
    free(usb_kvm.str_manuf_descr);
    free(usb_kvm.str_prod_descr);
    free(usb_kvm.str_serial_descr);
    usb_kvm.str_manuf_descr = NULL;
    usb_kvm.str_prod_descr = NULL;
    usb_kvm.str_serial_descr = NULL;
    if(was_up) emit(KvmUsbEventDeconfigured);
}

static void kvm_on_wakeup(usbd_device* dev) {
    UNUSED(dev);
    if(suspended) {
        suspended = false;
        emit(KvmUsbEventWakeup);
    }
}

static void kvm_on_suspend(usbd_device* dev) {
    UNUSED(dev);
    if(!suspended) {
        suspended = true;
        furi_semaphore_release(tx_semaphore);
        emit(KvmUsbEventSuspend);
    }
}

bool kvm_usb_write(const uint8_t* report, size_t len, uint32_t wait_ticks) {
    if(tx_semaphore == NULL || !kvm_usb_target_up()) return false;
    if(boot_protocol && report[0] != 1) return true; /* BIOS mode: no mouse, nothing to retry */

    FuriStatus status = furi_semaphore_acquire(tx_semaphore, wait_ticks);
    if(status != FuriStatusOk) return false;
    if(!kvm_usb_target_up()) {
        furi_semaphore_release(tx_semaphore);
        return false;
    }
    int32_t written;
    if(boot_protocol) {
        written = usbd_ep_write(usb_dev, HID_EP_IN, report + 1, 8);
    } else {
        written = usbd_ep_write(usb_dev, HID_EP_IN, report, len);
    }
    if(written < 0) {
        furi_semaphore_release(tx_semaphore);
        return false;
    }
    switch(report[0]) {
    case 1:
        memcpy(kvm_last.keyboard, report, MIN(len, sizeof(kvm_last.keyboard)));
        break;
    case 2:
        memcpy(kvm_last.mouse, report, MIN(len, sizeof(kvm_last.mouse)));
        break;
    case 3:
        memcpy(kvm_last.abs, report, MIN(len, sizeof(kvm_last.abs)));
        break;
    default:
        break;
    }
    return true; /* semaphore is released by the TX-complete callback */
}

static void kvm_txrx_ep_callback(usbd_device* dev, uint8_t event, uint8_t ep) {
    UNUSED(dev);
    if(event == usbd_evt_eptx) {
        furi_semaphore_release(tx_semaphore);
        return;
    }
    uint8_t buf[HID_EP_SZ];
    int32_t n = usbd_ep_read(usb_dev, ep, buf, sizeof(buf));
    if(n <= 0) return;
    uint8_t leds;
    if(boot_protocol) {
        leds = buf[0];
    } else {
        if(n < 2 || buf[0] != 1) return;
        leds = buf[1];
    }
    if(leds != led_state) {
        led_state = leds;
        emit(KvmUsbEventLeds);
    }
}

static usbd_respond kvm_ep_config(usbd_device* dev, uint8_t cfg) {
    switch(cfg) {
    case 0:
        usbd_ep_deconfig(dev, HID_EP_OUT);
        usbd_ep_deconfig(dev, HID_EP_IN);
        usbd_reg_endpoint(dev, HID_EP_OUT, 0);
        usbd_reg_endpoint(dev, HID_EP_IN, 0);
        if(configured) {
            configured = false;
            furi_semaphore_release(tx_semaphore);
            emit(KvmUsbEventDeconfigured);
        }
        return usbd_ack;
    case 1:
        usbd_ep_config(dev, HID_EP_IN, USB_EPTYPE_INTERRUPT, HID_EP_SZ);
        usbd_ep_config(dev, HID_EP_OUT, USB_EPTYPE_INTERRUPT, HID_EP_SZ);
        usbd_reg_endpoint(dev, HID_EP_IN, kvm_txrx_ep_callback);
        usbd_reg_endpoint(dev, HID_EP_OUT, kvm_txrx_ep_callback);
        usbd_ep_write(dev, HID_EP_IN, 0, 0);
        boot_protocol = false; /* BIOS will SET_PROTOCOL if it wants this */
        if(!configured) {
            configured = true;
            emit(KvmUsbEventConfigured);
        }
        return usbd_ack;
    default:
        return usbd_fail;
    }
}

static usbd_respond kvm_control(usbd_device* dev, usbd_ctlreq* req, usbd_rqc_callback* cb) {
    UNUSED(cb);
    if(((USB_REQ_RECIPIENT | USB_REQ_TYPE) & req->bmRequestType) ==
           (USB_REQ_INTERFACE | USB_REQ_CLASS) &&
       req->wIndex == 0) {
        switch(req->bRequest) {
        case USB_HID_SETIDLE:
            return usbd_ack;
        case USB_HID_GETREPORT: {
            uint8_t report_id = req->wValue & 0xFF;
            if(boot_protocol) {
                dev->status.data_ptr = &kvm_last.keyboard[1];
                dev->status.data_count = 8;
            } else if(report_id == 2) {
                dev->status.data_ptr = kvm_last.mouse;
                dev->status.data_count = sizeof(kvm_last.mouse);
            } else if(report_id == 3) {
                dev->status.data_ptr = kvm_last.abs;
                dev->status.data_count = sizeof(kvm_last.abs);
            } else {
                dev->status.data_ptr = kvm_last.keyboard;
                dev->status.data_count = sizeof(kvm_last.keyboard);
            }
            return usbd_ack;
        }
        case USB_HID_SETPROTOCOL:
            if(req->wValue == 0) {
                boot_protocol = true;
            } else if(req->wValue == 1) {
                boot_protocol = false;
            } else {
                return usbd_fail;
            }
            return usbd_ack;
        default:
            return usbd_fail;
        }
    }
    if(((USB_REQ_RECIPIENT | USB_REQ_TYPE) & req->bmRequestType) ==
           (USB_REQ_INTERFACE | USB_REQ_STANDARD) &&
       req->wIndex == 0 && req->bRequest == USB_STD_GET_DESCRIPTOR) {
        switch(req->wValue >> 8) {
        case USB_DTYPE_HID:
            dev->status.data_ptr = (uint8_t*)&(kvm_cfg_desc.intf_0.hid_desc);
            dev->status.data_count = sizeof(kvm_cfg_desc.intf_0.hid_desc);
            return usbd_ack;
        case USB_DTYPE_HID_REPORT:
            boot_protocol = false; /* BIOS does not read this */
            dev->status.data_ptr = (uint8_t*)kvm_hid_report_desc;
            dev->status.data_count = sizeof(kvm_hid_report_desc);
            return usbd_ack;
        default:
            return usbd_fail;
        }
    }
    return usbd_fail;
}
