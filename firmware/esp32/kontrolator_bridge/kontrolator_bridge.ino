// SPDX-License-Identifier: Apache-2.0
// Copyright (C) 2026 Resonator LLC and contributors.
// kontrolator BLE bridge firmware, v0.1
// Spec: docs/ble-protocol.md. Target: classic ESP32 (FQBN esp32:esp32:esp32),
// Arduino core 3.3.x, NimBLE-Arduino 2.5.x.
//
// Roles: one NimBLE peripheral, two hats.
//   1. Control service: phone writes CH9329 frames (write-without-response).
//   2. OUT_BLE_HID (default): HOGP keyboard + mouse + absolute pointer the
//      target machine bonds to. Frames are decoded into HID input reports.
//   OUT_UART_CH9329: frames forwarded verbatim to UART2 (a CH9329 module).

#include <NimBLEDevice.h>
#include <NimBLEHIDDevice.h>
#include <HIDTypes.h>
#include <esp_mac.h>

// ---------- build-time config ----------
#define OUT_BLE_HID 1
#define OUT_UART_CH9329 2
#ifndef OUT_MODE
#define OUT_MODE OUT_BLE_HID
#endif
#define UART_TX_PIN 17
#define UART_RX_PIN 16
#define UART_BAUD 57600
#define MAX_CONNECTIONS 2
#define LOG_FRAMES 1

// ---------- CH9329 ----------
#define CH_HDR0 0x57
#define CH_HDR1 0xAB
#define CH_CMD_GET_INFO 0x01
#define CH_CMD_KB_GENERAL 0x02
#define CH_CMD_MOUSE_ABS 0x04
#define CH_CMD_MOUSE_REL 0x05
#define CH_CMD_RESET 0x0F
#define CH_MAX_FRAME (5 + 255 + 1)

// ---------- GATT UUIDs (spec) ----------
static const char* UUID_CONTROL_SVC = "4b564d00-6b76-6d5f-6b6e-74726c723031";
static const char* UUID_FRAMES_CHR  = "4b564d01-6b76-6d5f-6b6e-74726c723031";
static const char* UUID_STATUS_CHR  = "4b564d02-6b76-6d5f-6b6e-74726c723031";

// ---------- status bits (spec) ----------
#define ST_TARGET_UP     (1 << 0)
#define ST_NUM_LOCK      (1 << 1)
#define ST_CAPS_LOCK     (1 << 2)
#define ST_SCROLL_LOCK   (1 << 3)
#define ST_ABS_DEGRADED  (1 << 6)
#define ST_LAST_INVALID  (1 << 7)

// ---------- HID report map ----------
// Report ID 1: boot-layout keyboard. Report ID 2: relative mouse.
// Report ID 3: absolute pointer, logical 0..32767 X/Y.
#define RID_KEYBOARD 1
#define RID_MOUSE    2
#define RID_ABS      3

static const uint8_t REPORT_MAP[] = {
  // --- keyboard ---
  USAGE_PAGE(1),      0x01,
  USAGE(1),           0x06,
  COLLECTION(1),      0x01,
    REPORT_ID(1),     RID_KEYBOARD,
    USAGE_PAGE(1),    0x07,
    USAGE_MINIMUM(1), 0xE0,
    USAGE_MAXIMUM(1), 0xE7,
    LOGICAL_MINIMUM(1), 0x00,
    LOGICAL_MAXIMUM(1), 0x01,
    REPORT_SIZE(1),   0x01,
    REPORT_COUNT(1),  0x08,
    HIDINPUT(1),      0x02,          // modifiers
    REPORT_COUNT(1),  0x01,
    REPORT_SIZE(1),   0x08,
    HIDINPUT(1),      0x01,          // reserved
    REPORT_COUNT(1),  0x05,
    REPORT_SIZE(1),   0x01,
    USAGE_PAGE(1),    0x08,
    USAGE_MINIMUM(1), 0x01,
    USAGE_MAXIMUM(1), 0x05,
    HIDOUTPUT(1),     0x02,          // LEDs
    REPORT_COUNT(1),  0x01,
    REPORT_SIZE(1),   0x03,
    HIDOUTPUT(1),     0x01,          // LED padding
    REPORT_COUNT(1),  0x06,
    REPORT_SIZE(1),   0x08,
    LOGICAL_MINIMUM(1), 0x00,
    LOGICAL_MAXIMUM(1), 0x65,
    USAGE_PAGE(1),    0x07,
    USAGE_MINIMUM(1), 0x00,
    USAGE_MAXIMUM(1), 0x65,
    HIDINPUT(1),      0x00,          // 6 key slots
  END_COLLECTION(0),
  // --- relative mouse ---
  USAGE_PAGE(1),      0x01,
  USAGE(1),           0x02,
  COLLECTION(1),      0x01,
    REPORT_ID(1),     RID_MOUSE,
    USAGE(1),         0x01,
    COLLECTION(1),    0x00,
      USAGE_PAGE(1),  0x09,
      USAGE_MINIMUM(1), 0x01,
      USAGE_MAXIMUM(1), 0x05,
      LOGICAL_MINIMUM(1), 0x00,
      LOGICAL_MAXIMUM(1), 0x01,
      REPORT_SIZE(1), 0x01,
      REPORT_COUNT(1), 0x05,
      HIDINPUT(1),    0x02,          // 5 buttons
      REPORT_SIZE(1), 0x03,
      REPORT_COUNT(1), 0x01,
      HIDINPUT(1),    0x01,          // padding
      USAGE_PAGE(1),  0x01,
      USAGE(1),       0x30,
      USAGE(1),       0x31,
      USAGE(1),       0x38,
      LOGICAL_MINIMUM(1), 0x81,
      LOGICAL_MAXIMUM(1), 0x7F,
      REPORT_SIZE(1), 0x08,
      REPORT_COUNT(1), 0x03,
      HIDINPUT(1),    0x06,          // X, Y, wheel
    END_COLLECTION(0),
  END_COLLECTION(0),
  // --- absolute pointer ---
  USAGE_PAGE(1),      0x01,
  USAGE(1),           0x02,
  COLLECTION(1),      0x01,
    REPORT_ID(1),     RID_ABS,
    USAGE(1),         0x01,
    COLLECTION(1),    0x00,
      USAGE_PAGE(1),  0x09,
      USAGE_MINIMUM(1), 0x01,
      USAGE_MAXIMUM(1), 0x05,
      LOGICAL_MINIMUM(1), 0x00,
      LOGICAL_MAXIMUM(1), 0x01,
      REPORT_SIZE(1), 0x01,
      REPORT_COUNT(1), 0x05,
      HIDINPUT(1),    0x02,          // 5 buttons
      REPORT_SIZE(1), 0x03,
      REPORT_COUNT(1), 0x01,
      HIDINPUT(1),    0x01,          // padding
      USAGE_PAGE(1),  0x01,
      USAGE(1),       0x30,
      USAGE(1),       0x31,
      LOGICAL_MINIMUM(1), 0x00,
      LOGICAL_MAXIMUM(2), 0xFF, 0x7F,
      REPORT_SIZE(1), 0x10,
      REPORT_COUNT(1), 0x02,
      HIDINPUT(1),    0x02,          // X, Y absolute
      USAGE(1),       0x38,
      LOGICAL_MINIMUM(1), 0x81,
      LOGICAL_MAXIMUM(1), 0x7F,
      REPORT_SIZE(1), 0x08,
      REPORT_COUNT(1), 0x01,
      HIDINPUT(1),    0x06,          // wheel
    END_COLLECTION(0),
  END_COLLECTION(0),
};

// ---------- state ----------
static NimBLEServer*         g_server   = nullptr;
static NimBLEHIDDevice*      g_hid      = nullptr;
static NimBLECharacteristic* g_kbInput  = nullptr;
static NimBLECharacteristic* g_kbOutput = nullptr;
static NimBLECharacteristic* g_msInput  = nullptr;
static NimBLECharacteristic* g_absInput = nullptr;
static NimBLECharacteristic* g_statusChr = nullptr;

static uint16_t g_hidConnHandle = BLE_HS_CONN_HANDLE_NONE;  // target (bonded HID host)
static bool     g_hidSubscribed = false;
static uint8_t  g_status = 0;
static uint8_t  g_lastKb[8] = {0};
static uint8_t  g_lastButtons = 0;

struct Stats {
  uint32_t frames_ok, frames_bad, frames_dropped, writes;
} g_stats = {0, 0, 0, 0};

#if OUT_MODE == OUT_UART_CH9329
static HardwareSerial g_uart(2);
#endif

static void logf(const char* fmt, ...) {
  char buf[160];
  va_list ap; va_start(ap, fmt); vsnprintf(buf, sizeof buf, fmt, ap); va_end(ap);
  Serial.println(buf);
}

static void publishStatus() {
  if (!g_statusChr) return;
  g_statusChr->setValue(&g_status, 1);
  g_statusChr->notify();
}

static void setStatusBit(uint8_t bit, bool on) {
  uint8_t next = on ? (g_status | bit) : (g_status & ~bit);
  if (next != g_status) { g_status = next; publishStatus(); }
}

static void updateTargetUp() {
#if OUT_MODE == OUT_UART_CH9329
  setStatusBit(ST_TARGET_UP, true);
#else
  setStatusBit(ST_TARGET_UP, g_hidConnHandle != BLE_HS_CONN_HANDLE_NONE && g_hidSubscribed);
#endif
}

// ---------- HID output ----------
static bool hidReady() {
  return g_hidConnHandle != BLE_HS_CONN_HANDLE_NONE && g_hidSubscribed;
}

static void sendKeyboard(const uint8_t rep[8]) {
  memcpy(g_lastKb, rep, 8);
  if (!hidReady()) return;
  g_kbInput->setValue(rep, 8);
  g_kbInput->notify(g_hidConnHandle);
}

static void sendMouseRel(uint8_t buttons, int8_t dx, int8_t dy, int8_t wheel) {
  g_lastButtons = buttons;
  if (!hidReady()) return;
  uint8_t rep[4] = { (uint8_t)(buttons & 0x1F), (uint8_t)dx, (uint8_t)dy, (uint8_t)wheel };
  g_msInput->setValue(rep, 4);
  g_msInput->notify(g_hidConnHandle);
}

static void sendMouseAbs(uint8_t buttons, uint16_t x, uint16_t y, int8_t wheel) {
  g_lastButtons = buttons;
  if (!hidReady()) return;
  uint8_t rep[6] = { (uint8_t)(buttons & 0x1F),
                     (uint8_t)(x & 0xFF), (uint8_t)(x >> 8),
                     (uint8_t)(y & 0xFF), (uint8_t)(y >> 8),
                     (uint8_t)wheel };
  g_absInput->setValue(rep, 6);
  g_absInput->notify(g_hidConnHandle);
}

static void releaseAll() {
  uint8_t zero[8] = {0};
  sendKeyboard(zero);
  sendMouseRel(0, 0, 0, 0);
}

// ---------- CH9329 frame handling ----------
// Returns true if the frame was a valid one and consumed.
static void handleFrame(uint8_t cmd, const uint8_t* data, uint8_t len) {
#if OUT_MODE == OUT_UART_CH9329
  // Forward verbatim; rebuild the exact bytes (header + cmd + len + data + sum).
  uint8_t sum = CH_HDR0 + CH_HDR1 + 0x00 + cmd + len;
  for (uint8_t i = 0; i < len; i++) sum += data[i];
  uint8_t hdr[5] = { CH_HDR0, CH_HDR1, 0x00, cmd, len };
  g_uart.write(hdr, 5);
  if (len) g_uart.write(data, len);
  g_uart.write(sum);
  g_stats.frames_ok++;
  return;
#else
  switch (cmd) {
    case CH_CMD_KB_GENERAL:
      if (len != 8) { g_stats.frames_dropped++; return; }
      sendKeyboard(data);
      break;
    case CH_CMD_MOUSE_ABS: {
      if (len != 7 || data[0] != 0x02) { g_stats.frames_dropped++; return; }
      uint16_t x = (uint16_t)data[2] | ((uint16_t)data[3] << 8);   // 0..4095
      uint16_t y = (uint16_t)data[4] | ((uint16_t)data[5] << 8);
      if (x > 4095) x = 4095;
      if (y > 4095) y = 4095;
      sendMouseAbs(data[1], (uint16_t)(x * 8), (uint16_t)(y * 8), (int8_t)data[6]);
      break;
    }
    case CH_CMD_MOUSE_REL:
      if (len != 5 || data[0] != 0x01) { g_stats.frames_dropped++; return; }
      sendMouseRel(data[1], (int8_t)data[2], (int8_t)data[3], (int8_t)data[4]);
      break;
    case CH_CMD_RESET:
      releaseAll();
      break;
    case CH_CMD_GET_INFO:
      // v0.1: no reply path on write-without-response. Counted only.
      g_stats.frames_dropped++;
      return;
    default:
      g_stats.frames_dropped++;
      return;
  }
  g_stats.frames_ok++;
#endif
}

// Parse a write payload holding 1..n complete frames. Invalid bytes are
// skipped up to the next 0x57 0xAB resync point.
static void parsePayload(const uint8_t* buf, size_t n) {
  size_t i = 0;
  bool anyBad = false;
  while (i < n) {
    if (buf[i] != CH_HDR0 || i + 1 >= n || buf[i + 1] != CH_HDR1) {
      anyBad = true; i++; continue;
    }
    if (i + 5 > n) { anyBad = true; break; }            // truncated header
    uint8_t addr = buf[i + 2], cmd = buf[i + 3], len = buf[i + 4];
    size_t total = 5 + (size_t)len + 1;
    if (i + total > n) { anyBad = true; g_stats.frames_bad++; i += 2; continue; }
    uint8_t sum = 0;
    for (size_t k = 0; k < total - 1; k++) sum += buf[i + k];
    if (addr != 0x00 || sum != buf[i + total - 1]) {
      anyBad = true; g_stats.frames_bad++; i += 2; continue;  // resync after header
    }
    handleFrame(cmd, buf + i + 5, len);
    i += total;
  }
  setStatusBit(ST_LAST_INVALID, anyBad);
}

// ---------- BLE callbacks ----------
class ServerCB : public NimBLEServerCallbacks {
  void onConnect(NimBLEServer* s, NimBLEConnInfo& ci) override {
    logf("connect %s handle=%u count=%u", ci.getAddress().toString().c_str(),
         ci.getConnHandle(), s->getConnectedCount());
    if (s->getConnectedCount() < MAX_CONNECTIONS) NimBLEDevice::startAdvertising();
  }
  void onDisconnect(NimBLEServer* s, NimBLEConnInfo& ci, int reason) override {
    logf("disconnect %s handle=%u reason=%d", ci.getAddress().toString().c_str(),
         ci.getConnHandle(), reason);
    if (ci.getConnHandle() == g_hidConnHandle) {
      g_hidConnHandle = BLE_HS_CONN_HANDLE_NONE;
      g_hidSubscribed = false;
      updateTargetUp();
    }
    NimBLEDevice::startAdvertising();
  }
  void onMTUChange(uint16_t mtu, NimBLEConnInfo& ci) override {
    logf("mtu %u handle=%u", mtu, ci.getConnHandle());
  }
  void onAuthenticationComplete(NimBLEConnInfo& ci) override {
    logf("auth handle=%u encrypted=%d bonded=%d", ci.getConnHandle(),
         ci.isEncrypted(), ci.isBonded());
  }
};

class FramesCB : public NimBLECharacteristicCallbacks {
  void onWrite(NimBLECharacteristic* c, NimBLEConnInfo& ci) override {
    NimBLEAttValue v = c->getValue();
    g_stats.writes++;
#if LOG_FRAMES
    if (v.length() <= 32) {
      char hex[3 * 32 + 1] = {0};
      for (size_t i = 0; i < v.length(); i++) sprintf(hex + 3 * i, "%02X ", v[i]);
      logf("write %u bytes from handle=%u: %s", (unsigned)v.length(), ci.getConnHandle(), hex);
    } else {
      logf("write %u bytes from handle=%u", (unsigned)v.length(), ci.getConnHandle());
    }
#endif
    parsePayload(v.data(), v.length());
  }
};

// Any HID input report subscription marks that connection as the target.
class HidInputCB : public NimBLECharacteristicCallbacks {
  void onSubscribe(NimBLECharacteristic* c, NimBLEConnInfo& ci, uint16_t subValue) override {
    logf("hid subscribe handle=%u sub=%u", ci.getConnHandle(), subValue);
    if (subValue) {
      g_hidConnHandle = ci.getConnHandle();
      g_hidSubscribed = true;
    } else if (ci.getConnHandle() == g_hidConnHandle) {
      g_hidSubscribed = false;
    }
    updateTargetUp();
  }
};

// Keyboard LED output report from the host: NUM/CAPS/SCROLL lock.
class KbOutputCB : public NimBLECharacteristicCallbacks {
  void onWrite(NimBLECharacteristic* c, NimBLEConnInfo& ci) override {
    NimBLEAttValue v = c->getValue();
    if (v.length() < 1) return;
    uint8_t leds = v[0];
    uint8_t s = g_status & ~(ST_NUM_LOCK | ST_CAPS_LOCK | ST_SCROLL_LOCK);
    if (leds & 0x01) s |= ST_NUM_LOCK;
    if (leds & 0x02) s |= ST_CAPS_LOCK;
    if (leds & 0x04) s |= ST_SCROLL_LOCK;
    if (s != g_status) { g_status = s; publishStatus(); }
  }
};

// ---------- setup ----------
static std::string deviceName() {
  uint8_t mac[6];
  esp_read_mac(mac, ESP_MAC_BT);
  char buf[24];
  snprintf(buf, sizeof buf, "kontrolator-%02x%02x", mac[4], mac[5]);
  return std::string(buf);
}

void setup() {
  Serial.begin(115200);
  delay(100);
  logf("kontrolator bridge v0.1, mode=%s",
       OUT_MODE == OUT_UART_CH9329 ? "OUT_UART_CH9329" : "OUT_BLE_HID");

#if OUT_MODE == OUT_UART_CH9329
  g_uart.begin(UART_BAUD, SERIAL_8N1, UART_RX_PIN, UART_TX_PIN);
#endif

  std::string name = deviceName();
  NimBLEDevice::init(name);
  NimBLEDevice::setPower(ESP_PWR_LVL_P9);
  NimBLEDevice::setMTU(247);
  // HOGP hosts require bonding + encryption; Just Works (no IO caps).
  NimBLEDevice::setSecurityAuth(true, false, true);
  NimBLEDevice::setSecurityIOCap(BLE_HS_IO_NO_INPUT_OUTPUT);

  g_server = NimBLEDevice::createServer();
  g_server->setCallbacks(new ServerCB());
  g_server->advertiseOnDisconnect(false);   // we restart advertising ourselves

  // --- control service (no encryption required, per spec v0.1) ---
  NimBLEService* ctl = g_server->createService(UUID_CONTROL_SVC);
  NimBLECharacteristic* frames = ctl->createCharacteristic(
      UUID_FRAMES_CHR, NIMBLE_PROPERTY::WRITE | NIMBLE_PROPERTY::WRITE_NR, CH_MAX_FRAME);
  frames->setCallbacks(new FramesCB());
  g_statusChr = ctl->createCharacteristic(
      UUID_STATUS_CHR, NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::NOTIFY, 1);
  g_statusChr->setValue(&g_status, 1);

#if OUT_MODE == OUT_BLE_HID
  // --- HOGP ---
  g_hid = new NimBLEHIDDevice(g_server);
  g_hid->setManufacturer("kontrolator");
  g_hid->setPnp(0x02, 0x303A, 0x4B56, 0x0001);   // USB-IF source, Espressif VID
  g_hid->setHidInfo(0x00, 0x01);                 // country 0, remote wake
  g_hid->setReportMap((uint8_t*)REPORT_MAP, sizeof REPORT_MAP);
  g_kbInput  = g_hid->getInputReport(RID_KEYBOARD);
  g_kbOutput = g_hid->getOutputReport(RID_KEYBOARD);
  g_msInput  = g_hid->getInputReport(RID_MOUSE);
  g_absInput = g_hid->getInputReport(RID_ABS);
  HidInputCB* hidCb = new HidInputCB();
  g_kbInput->setCallbacks(hidCb);
  g_msInput->setCallbacks(hidCb);
  g_absInput->setCallbacks(hidCb);
  g_kbOutput->setCallbacks(new KbOutputCB());
  g_hid->setBatteryLevel(100);
#endif

  g_server->start();

  NimBLEAdvertising* adv = NimBLEDevice::getAdvertising();
  adv->setName(name);
  adv->addServiceUUID(UUID_CONTROL_SVC);
#if OUT_MODE == OUT_BLE_HID
  adv->addServiceUUID(g_hid->getHidService()->getUUID());
  adv->setAppearance(0x03C1);   // keyboard
#endif
  adv->enableScanResponse(true);
  adv->start();

  updateTargetUp();
  logf("advertising as %s, bonds=%d", name.c_str(), NimBLEDevice::getNumBonds());
}

void loop() {
  static uint32_t last = 0;
  if (millis() - last > 10000) {
    last = millis();
    logf("stats writes=%lu ok=%lu bad=%lu dropped=%lu conns=%u target=%s status=0x%02X",
         (unsigned long)g_stats.writes, (unsigned long)g_stats.frames_ok,
         (unsigned long)g_stats.frames_bad, (unsigned long)g_stats.frames_dropped,
         g_server ? g_server->getConnectedCount() : 0,
         hidReady() ? "up" : "down", g_status);
  }
  delay(50);
}
