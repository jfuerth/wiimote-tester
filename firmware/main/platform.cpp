// Bluepad32 "platform": glue between Bluepad32 (which owns the Bluetooth
// connection) and the tester (wiimote.cpp), plus the serial command line and
// the board LED.
//
// Bluepad32 connects the Wiimote and runs its own Wii setup. Once it reports
// the device ready, we replace the device's report handlers with ours and run
// the tester's initialisation (MotionPlus, IR camera, reporting mode).
//
// On-board LED (GPIO 2 on most ESP32-WROOM dev boards, override with LED_PIN):
//   off             idle (scanning paused)
//   slow blink 1 Hz scanning for a Wiimote
//   fast blink 5 Hz connecting / initialising
//   solid on        connected and streaming

#include <stdio.h>
#include <ctype.h>
#include <stdlib.h>
#include <string.h>

#include <btstack_run_loop.h>
#include <uni.h>
#include <uni_version.h>

#include "driver/gpio.h"
#include "driver/uart.h"
#include "driver/uart_vfs.h"
#include "freertos/FreeRTOS.h"
#include "freertos/queue.h"
#include "freertos/task.h"
#include "out.h"
#include "wiimote.h"

#ifndef LED_PIN
#define LED_PIN 2
#endif

static const char *FW_VERSION = "0.2.0";

static uni_hid_device_t *g_dev;     // connected Wiimote (connecting or ready)
static bool g_ready;                // handed to wiimote.cpp
static bool g_scan = true;
static bool g_btUp;
static btstack_timer_source_t g_tick;

// ------------------------------------------------------------------ state
static const char *stateName() {
    if (!g_btUp) return "off";
    if (g_dev && g_ready) return wm::streaming() ? "streaming" : "initializing";
    if (g_dev) return "connecting";
    return g_scan ? "scanning" : "idle";
}

static void emitState() {
    bd_addr_t local;
    gap_local_bd_addr(local);
    char b[160];
    snprintf(b, sizeof b, "{\"t\":\"state\",\"s\":\"%s\",\"scan\":%s,\"local\":\"%s\"}", stateName(),
             g_scan ? "true" : "false", bd_addr_to_str(local));
    outLine(b);
}

static void emitHello() {
    char b[96];
    snprintf(b, sizeof b, "{\"t\":\"hello\",\"fw\":\"%s\"}", FW_VERSION);
    outLine(b);
}

// ------------------------------------------------------------------ LED
static void updateLed() {
    uint32_t t = millis();
    bool on = false;
    if (g_dev && g_ready && wm::streaming()) on = true;
    else if (g_dev) on = (t / 100) % 2;
    else if (g_btUp && g_scan) on = (t / 500) % 2;
    gpio_set_level((gpio_num_t)LED_PIN, on);
}

// ------------------------------------------------------------------ commands
static void setScan(bool on) {
    g_scan = on;
    if (on) uni_bt_start_scanning_and_autoconnect_unsafe();
    else uni_bt_stop_scanning_unsafe();
    emitState();
}

static void handleCommand(char *line) {
    char *arg = strchr(line, ' ');
    if (arg) *arg++ = 0;
    int val = arg ? atoi(arg) : -1;

    if (!strcmp(line, "scan")) setScan(val != 0);
    else if (!strcmp(line, "stop")) setScan(false);
    else if (!strcmp(line, "disconnect")) {
        if (g_dev) uni_hid_device_disconnect(g_dev);
    } else if (!strcmp(line, "rumble")) wm::setRumble(val > 0);
    else if (!strcmp(line, "leds")) wm::setLeds(val < 0 ? 1 : val);
    else if (!strcmp(line, "status")) wm::requestStatus();
    else if (!strcmp(line, "reinit")) wm::reinit();
    else if (!strcmp(line, "state")) emitState();
    else if (!strcmp(line, "hello")) {
        // A host that (re)opens the port mid-session needs the current picture.
        emitHello();
        emitState();
        wm::sendInfo();
        if (wm::streaming()) wm::requestStatus();
    } else if (!strcmp(line, "rd") && arg) {  // rd <hex addr> <len>
        char *end;
        uint32_t addr = strtoul(arg, &end, 16);
        wm::rawRead(addr, *end ? atoi(end) : 1);
    } else if (!strcmp(line, "wr") && arg) {  // wr <hex addr> <hex bytes>
        char *end;
        uint32_t addr = strtoul(arg, &end, 16);
        while (*end == ' ') end++;
        uint8_t d[16];
        uint8_t n = 0;
        while (n < 16 && isxdigit((unsigned char)end[0]) && isxdigit((unsigned char)end[1])) {
            char h[3] = {end[0], end[1], 0};
            d[n++] = strtoul(h, nullptr, 16);
            end += 2;
            while (*end == ' ') end++;
        }
        if (n) wm::rawWrite(addr, d, n);
    } else if (line[0]) outLog("Unknown command '%s'", line);
}

// ------------------------------------------------------------------ serial port
// The console UART carries the protocol. A reader task queues incoming bytes;
// the BTstack tick drains the queue, so commands run on the BTstack thread.
static QueueHandle_t g_rxq;

static void uartReader(void *) {
    uint8_t buf[64];
    for (;;) {
        int n = uart_read_bytes((uart_port_t)CONFIG_ESP_CONSOLE_UART_NUM, buf, sizeof buf, pdMS_TO_TICKS(20));
        for (int i = 0; i < n; i++) xQueueSend(g_rxq, &buf[i], 0);
    }
}

static void serialInit() {
    const uart_port_t port = (uart_port_t)CONFIG_ESP_CONSOLE_UART_NUM;
    uart_config_t cfg = {};
    cfg.baud_rate = CONFIG_ESP_CONSOLE_UART_BAUDRATE;
    cfg.data_bits = UART_DATA_8_BITS;
    cfg.parity = UART_PARITY_DISABLE;
    cfg.stop_bits = UART_STOP_BITS_1;
    cfg.flow_ctrl = UART_HW_FLOWCTRL_DISABLE;
    cfg.source_clk = UART_SCLK_DEFAULT;  // APB: accurate at 921600 (REF_TICK is not)
    fflush(stdout);
    uart_driver_install(port, 1024, 8192, 0, nullptr, 0);
    uart_param_config(port, &cfg);
    uart_vfs_dev_use_driver(port);  // stdout now goes through the buffered driver
    g_rxq = xQueueCreate(256, 1);
    xTaskCreate(uartReader, "uart_rx", 3072, nullptr, 5, nullptr);
}

// Runs on the BTstack run loop, so it may call Bluepad32 directly.
static void onStdin(char c) {
    static char buf[64];
    static size_t n = 0;
    if (c == '\r') return;
    if (c == '\n') {
        buf[n] = 0;
        handleCommand(buf);
        n = 0;
    } else if (n < sizeof(buf) - 1) {
        buf[n++] = c;
    }
}

// ------------------------------------------------------------------ periodic tick
static void onTick(btstack_timer_source_t *ts) {
    static bool wasStreaming = false;
    char c;
    while (g_rxq && xQueueReceive(g_rxq, &c, 0) == pdTRUE) onStdin(c);
    wm::poll();
    if (wm::streaming() != wasStreaming) {
        wasStreaming = wm::streaming();
        emitState();
    }
    updateLed();
    btstack_run_loop_set_timer(ts, 10);
    btstack_run_loop_add_timer(ts);
}

// ------------------------------------------------------------------ our report handlers
static void wiiInput(uni_hid_device_t *d, const uint8_t *report, uint16_t len) {
    if (d == g_dev && len > 0) wm::onData(report, len);
}
static void wiiNoop(uni_hid_device_t *) {}
static void wiiLeds(uni_hid_device_t *, uint8_t leds) { wm::setLeds(leds); }

// ------------------------------------------------------------------ Bluepad32 callbacks
static void platInit(int, const char **) {
    gpio_reset_pin((gpio_num_t)LED_PIN);
    gpio_set_direction((gpio_num_t)LED_PIN, GPIO_MODE_OUTPUT);
    serialInit();
}

static void platInitComplete(void) {
    g_btUp = true;
    // The Wii Remote Plus drops an unauthenticated link after a few seconds, so
    // keep Bluepad32's default security (authenticate with a PIN).
    uni_bt_set_gap_security_level(2);
    gap_set_security_level(LEVEL_2);
    uni_bt_del_keys_unsafe();  // never auto-reconnect to an old remote
    uni_bt_allow_incoming_connections(false);
    if (g_scan) uni_bt_start_scanning_and_autoconnect_unsafe();
    g_tick.process = onTick;
    btstack_run_loop_set_timer(&g_tick, 10);
    btstack_run_loop_add_timer(&g_tick);
    emitHello();
    outLog("Bluetooth ready (Bluepad32 %s)", UNI_VERSION_STRING);
    emitState();
}

static bool codIsGamepad(uint32_t cod) {
    // 0x002504 = original Wiimote, 0x000508 = Wii Remote Plus (RVL-CNT-01-TR)
    uint8_t major = (cod >> 8) & 0x1F, minor = (cod >> 2) & 0x3F;
    return major == 0x05 && (minor == 0x01 || minor == 0x02);
}

static uni_error_t platDiscovered(bd_addr_t addr, const char *name, uint16_t cod, uint8_t rssi) {
    if (g_dev) return UNI_ERROR_IGNORE_DEVICE;  // one remote at a time
    if (!codIsGamepad(cod)) return UNI_ERROR_IGNORE_DEVICE;
    if (name && name[0] && strncmp(name, "Nintendo RVL-CNT-01", 19) != 0) return UNI_ERROR_IGNORE_DEVICE;
    outLog("Found controller %s (CoD %06x, RSSI %d), connecting", bd_addr_to_str(addr), cod, (int8_t)rssi);
    return UNI_ERROR_SUCCESS;
}

static void platConnected(uni_hid_device_t *d) {
    if (g_dev && g_dev != d) {
        outLog("Second controller connected, dropping it");
        uni_hid_device_disconnect(d);
        return;
    }
    g_dev = d;
    g_ready = false;
    outLog("Connected to %s, waiting for Bluepad32 setup", bd_addr_to_str(d->conn.btaddr));
    emitState();
}

static void platDisconnected(uni_hid_device_t *d) {
    if (d != g_dev) return;
    outLog("Disconnected");
    wm::detach();
    g_dev = nullptr;
    g_ready = false;
    emitState();
}

static uni_error_t platReady(uni_hid_device_t *d) {
    if (d != g_dev) return UNI_ERROR_IGNORE_DEVICE;
    if (d->controller_type != CONTROLLER_TYPE_WiiController ||
        strncmp(d->name, "Nintendo RVL-CNT-01", 19) != 0 || strstr(d->name, "-UC")) {
        outLog("'%s' is not a Wii Remote, ignoring it", d->name);
        return UNI_ERROR_IGNORE_DEVICE;  // Bluepad32 disconnects it
    }
    // Take over the report handling from Bluepad32's Wii driver.
    d->report_parser.init_report = wiiNoop;
    d->report_parser.parse_input_report = wiiInput;
    d->report_parser.parse_usage = nullptr;
    d->report_parser.set_player_leds = wiiLeds;
    d->report_parser.play_dual_rumble = nullptr;
    d->report_parser.set_lightbar_color = nullptr;
    g_ready = true;
    wm::attach(d);
    emitState();
    return UNI_ERROR_SUCCESS;
}

static void platControllerData(uni_hid_device_t *, uni_controller_t *) {}

static const uni_property_t *platGetProperty(uni_property_idx_t) { return nullptr; }

static void platOob(uni_platform_oob_event_t, void *) {}

extern "C" struct uni_platform *tester_platform(void) {
    static struct uni_platform plat = {};
    plat.name = "wiimote-tester";
    plat.init = platInit;
    plat.on_init_complete = platInitComplete;
    plat.on_device_discovered = platDiscovered;
    plat.on_device_connected = platConnected;
    plat.on_device_disconnected = platDisconnected;
    plat.on_device_ready = platReady;
    plat.on_controller_data = platControllerData;
    plat.get_property = platGetProperty;
    plat.on_oob_event = platOob;
    return &plat;
}
