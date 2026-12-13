#include "wiimote.h"

#include <stdio.h>
#include <string.h>

#include <uni.h>

#include "out.h"

namespace wm {

static uni_hid_device_t *g_dev;  // the Wiimote we drive, or nullptr

// Initialisation runs as a chain of phases; each sends one output report and
// (optionally) waits for the matching reply before moving on.
enum Phase : uint8_t {
    P_IDLE,
    P_SETTLE,
    P_LEDS,
    P_STATUS,
    P_CALIB,
    P_EXT_INIT1,
    P_EXT_INIT2,
    P_EXT_ID,
    P_MP_PROBE,
    P_MP_PROBE_INIT,
    P_MP_PROBE_WAIT,
    P_MP_PROBE2,
    P_MP_BLIND,
    P_MP_INIT,
    P_MP_ACT,
    P_MP_WAIT,
    P_MP_SETTLE,
    P_MP_ID,
    P_IR1,
    P_IR2,
    P_IR3,
    P_IR4,
    P_IR5,
    P_IR6,
    P_IR7,
    P_MODE,
    P_STREAM,
};
enum Expect : uint8_t { E_NONE, E_ACK, E_READ, E_STATUS };

static Phase g_phase = P_IDLE;
static Expect g_expect = E_NONE;
static uint32_t g_deadline;
static uint8_t g_tries;

// Output state
static bool g_rumble;
static uint8_t g_leds = 0x01;

// Identity / status
static char g_name[64];
static uint8_t g_battery;
static bool g_batLow, g_ext, g_irOn, g_spk, g_statusSeen;

// Detection results
static uint8_t g_calib[10];
static bool g_calibOk;
static uint8_t g_extId[6];
static bool g_extIdOk;
static uint8_t g_mpId[6];
static bool g_mpPresent, g_mpActive;
static uint8_t g_mpMode;  // value written to 0xA600FE: 4 standalone, 5 nunchuk passthrough, 7 classic passthrough
static bool g_irDone;
static bool g_sawExtStatus;

// Last reply
static uint8_t g_readBuf[16];
static uint8_t g_readLen, g_readErr;
static uint8_t g_ackErr;
static bool g_mpBlind;  // MotionPlus found only by blind activation

// Input report emission
static uint16_t g_lastButtons = 0xFFFF;
static uint32_t g_lastEmit;

static const char *phaseName(Phase p) {
    static const char *names[] = {"idle",     "settle", "leds",    "status",    "calib",     "ext-init1", "ext-init2",
                                  "ext-id",   "mp-probe", "mp-probe-init", "mp-probe-wait", "mp-probe2", "mp-blind", "mp-init",  "mp-activate", "mp-wait", "mp-settle",
                                  "mp-id",    "ir1",     "ir2",       "ir3",       "ir4",       "ir5",
                                  "ir6",      "ir7",     "mode",      "stream"};
    return p < sizeof(names) / sizeof(names[0]) ? names[p] : "?";
}

// ------------------------------------------------------------------ output reports
static void send(const uint8_t *r, uint8_t n) {
    uint8_t b[24];
    if (n + 1 > (int)sizeof(b)) return;
    b[0] = 0xA2;  // HID DATA | Output
    memcpy(b + 1, r, n);
    if (n > 1 && g_rumble) b[2] |= 0x01;  // rumble bit lives in every output report
    if (g_dev) uni_hid_device_send_intr_report(g_dev, b, n + 1);
}

static void writeMem(uint32_t addr, const uint8_t *data, uint8_t n) {
    uint8_t r[22] = {0};
    r[0] = 0x16;
    r[1] = addr >= 0xA00000 ? 0x04 : 0x00;  // control registers vs EEPROM
    r[2] = (addr >> 16) & 0xFF;
    r[3] = (addr >> 8) & 0xFF;
    r[4] = addr & 0xFF;
    r[5] = n;
    memcpy(r + 6, data, n);
    send(r, sizeof r);
}

static uint16_t g_readAddr;  // low 16 bits of the address the state machine is reading

static void readMem(uint32_t addr, uint16_t n) {
    g_readAddr = addr & 0xFFFF;
    uint8_t r[7];
    r[0] = 0x17;
    r[1] = addr >= 0xA00000 ? 0x04 : 0x00;
    r[2] = (addr >> 16) & 0xFF;
    r[3] = (addr >> 8) & 0xFF;
    r[4] = addr & 0xFF;
    r[5] = n >> 8;
    r[6] = n & 0xFF;
    send(r, sizeof r);
}

// ------------------------------------------------------------------ JSON emitters
static const char *extTypeName(const uint8_t *id) {
    static const uint8_t ff[6] = {0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF};
    if (!memcmp(id, ff, 6)) return "not responding";
    if (id[2] != 0xA4 || id[3] != 0x20) return "unknown";
    switch ((id[4] << 8) | id[5]) {
        case 0x0000: return "nunchuk";
        case 0x0101: return id[0] == 0x01 ? "classic controller pro" : "classic controller";
        case 0x0405: return "motionplus";
        case 0x0505: return "motionplus+nunchuk";
        case 0x0705: return "motionplus+classic";
        case 0x0103: return id[0] == 0x01 ? "drums" : "guitar";
        case 0x0402: return "balance board";
        case 0x0112: return "udraw tablet";
        default: return "unknown";
    }
}

static bool isNunchuk(const uint8_t *id) { return id[2] == 0xA4 && id[3] == 0x20 && id[4] == 0 && id[5] == 0; }
static bool isClassic(const uint8_t *id) { return id[2] == 0xA4 && id[3] == 0x20 && id[4] == 1 && id[5] == 1; }
static bool isActiveMp(const uint8_t *id) {
    return id[2] == 0xA4 && id[3] == 0x20 && id[5] == 0x05 && (id[4] == 0x04 || id[4] == 0x05 || id[4] == 0x07);
}

static void emitStatus() {
    char b[128];
    snprintf(b, sizeof b, "{\"t\":\"status\",\"bat\":%u,\"low\":%d,\"ext\":%d,\"ir\":%d,\"spk\":%d,\"leds\":%u}", g_battery,
             g_batLow, g_ext, g_irOn, g_spk, g_leds);
    outLine(b);
}

static void emitInfo() {
    char b[512], hex[13];
    size_t n = 0;
    n += snprintf(b + n, sizeof b - n, "{\"t\":\"info\",\"addr\":\"%s\",\"name\":",
                  g_dev ? bd_addr_to_str(g_dev->conn.btaddr) : "");
    n = jsonStr(b, n, sizeof b, g_name);
    n += snprintf(b + n, sizeof b - n, ",\"ready\":%s,\"ext\":%s", g_phase == P_STREAM ? "true" : "false",
                  g_ext ? "true" : "false");
    if (g_extIdOk) {
        toHex(hex, g_extId, 6);
        n += snprintf(b + n, sizeof b - n, ",\"ext_id\":\"%s\",\"ext_type\":\"%s\"", hex, extTypeName(g_extId));
    } else {
        n += snprintf(b + n, sizeof b - n, ",\"ext_id\":null,\"ext_type\":null");
    }
    n += snprintf(b + n, sizeof b - n, ",\"mp_present\":%s,\"mp_active\":%s", g_mpPresent ? "true" : "false",
                  g_mpActive ? "true" : "false");
    if (g_mpPresent) {
        toHex(hex, g_mpId, 6);
        n += snprintf(b + n, sizeof b - n, ",\"mp_id\":\"%s\",\"mp_mode\":%u", hex, g_mpMode);
    }
    if (g_calibOk) {
        const uint8_t *c = g_calib;
        unsigned x0 = (c[0] << 2) | ((c[3] >> 4) & 3), y0 = (c[1] << 2) | ((c[3] >> 2) & 3), z0 = (c[2] << 2) | (c[3] & 3);
        unsigned x1 = (c[4] << 2) | ((c[7] >> 4) & 3), y1 = (c[5] << 2) | ((c[7] >> 2) & 3), z1 = (c[6] << 2) | (c[7] & 3);
        n += snprintf(b + n, sizeof b - n, ",\"calib\":[%u,%u,%u,%u,%u,%u]", x0, y0, z0, x1, y1, z1);
    }
    n += snprintf(b + n, sizeof b - n, ",\"ir_ok\":%s}", g_irDone ? "true" : "false");
    outLine(b);
}

// ------------------------------------------------------------------ init state machine
static void enter(Phase p);

static void wait(Expect e, uint32_t ms) {
    g_expect = e;
    g_deadline = millis() + ms;
}

static void sendPhase(Phase p) {
    switch (p) {
        case P_SETTLE:
            wait(E_NONE, 500);  // let the remote finish its own connection setup
            break;
        case P_LEDS: {
            uint8_t r[] = {0x11, (uint8_t)(g_leds << 4)};
            send(r, 2);
            wait(E_NONE, 100);
            break;
        }
        case P_STATUS: {
            uint8_t r[] = {0x15, 0x00};
            send(r, 2);
            wait(E_STATUS, 1000);
            break;
        }
        case P_CALIB:
            readMem(0x000016, 10);
            wait(E_READ, 1000);
            break;
        case P_EXT_INIT1: {
            uint8_t v = 0x55;  // disable extension encryption, step 1
            writeMem(0xA400F0, &v, 1);
            wait(E_ACK, 1000);
            break;
        }
        case P_EXT_INIT2: {
            uint8_t v = 0x00;  // step 2
            writeMem(0xA400FB, &v, 1);
            wait(E_ACK, 1000);
            break;
        }
        case P_EXT_ID:
        case P_MP_ID:
            readMem(0xA400FA, 6);
            wait(E_READ, 1000);
            break;
        case P_MP_PROBE:
        case P_MP_PROBE2:
            // An inactive MotionPlus answers at 0xA600FA; a plain Wiimote returns an error.
            readMem(0xA600FA, 6);
            wait(E_READ, 1000);
            break;
        case P_MP_PROBE_INIT: {
            uint8_t v = 0x55;
            writeMem(0xA600F0, &v, 1);
            wait(E_ACK, 1000);
            break;
        }
        case P_MP_PROBE_WAIT:
            wait(E_NONE, 200);
            break;
        case P_MP_BLIND: {
            // Last resort: try to switch a MotionPlus on without having read its ID.
            g_sawExtStatus = false;
            uint8_t v = 0x04;
            writeMem(0xA600FE, &v, 1);
            wait(E_ACK, 1000);
            break;
        }
        case P_MP_INIT: {
            uint8_t v = 0x55;
            writeMem(0xA600F0, &v, 1);
            wait(E_ACK, 1000);
            break;
        }
        case P_MP_ACT:
            g_sawExtStatus = false;
            writeMem(0xA600FE, &g_mpMode, 1);
            wait(E_ACK, 1000);
            break;
        case P_MP_WAIT:
            // Activation makes the Wiimote report "extension connected".
            if (g_sawExtStatus) wait(E_NONE, 0);
            else wait(E_STATUS, 1500);
            break;
        case P_MP_SETTLE:
            wait(E_NONE, 100);
            break;
        case P_IR1: {
            uint8_t r[] = {0x13, 0x04};  // IR camera pixel clock on
            send(r, 2);
            wait(E_NONE, 50);
            break;
        }
        case P_IR2: {
            uint8_t r[] = {0x1A, 0x04};  // IR camera logic on
            send(r, 2);
            wait(E_NONE, 50);
            break;
        }
        case P_IR3:
        case P_IR7: {
            uint8_t v = 0x08;
            writeMem(0xB00030, &v, 1);
            wait(E_ACK, 1000);
            break;
        }
        case P_IR4: {
            // Sensitivity block 1 ("Marcan" setting, wiibrew)
            const uint8_t s[] = {0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x90, 0x00, 0xC0};
            writeMem(0xB00000, s, sizeof s);
            wait(E_ACK, 1000);
            break;
        }
        case P_IR5: {
            const uint8_t s[] = {0x40, 0x00};
            writeMem(0xB0001A, s, sizeof s);
            wait(E_ACK, 1000);
            break;
        }
        case P_IR6: {
            uint8_t v = 0x01;  // basic mode (10 bytes), fits report 0x37
            writeMem(0xB00033, &v, 1);
            wait(E_ACK, 1000);
            break;
        }
        case P_MODE: {
            // Continuous core buttons + accel + 10 IR + 6 extension bytes
            uint8_t r[] = {0x12, 0x04, 0x37};
            send(r, 3);
            wait(E_NONE, 0);
            break;
        }
        case P_STREAM:
            g_expect = E_NONE;
            emitInfo();
            break;
        default:
            g_expect = E_NONE;
            break;
    }
}

static void enter(Phase p) {
    g_phase = p;
    g_tries = 0;
    sendPhase(p);
}

static Phase afterIr() { return g_irDone ? P_MODE : P_IR1; }

// Called when the current phase completed (ok) or gave up (!ok).
static void finish(bool ok) {
    bool readOk = ok && g_readErr == 0;
    Phase next = P_STREAM;
    switch (g_phase) {
        case P_SETTLE: next = P_LEDS; break;
        case P_LEDS: next = P_STATUS; break;
        case P_STATUS: next = P_CALIB; break;
        case P_CALIB:
            if (readOk && g_readLen >= 10) {
                memcpy(g_calib, g_readBuf, 10);
                g_calibOk = true;
            } else {
                outLog("Could not read accelerometer calibration");
            }
            next = g_ext ? P_EXT_INIT1 : P_MP_PROBE;
            break;
        case P_EXT_INIT1: next = P_EXT_INIT2; break;
        case P_EXT_INIT2: next = P_EXT_ID; break;
        case P_EXT_ID:
            g_extIdOk = readOk && g_readLen >= 6;
            if (g_extIdOk) {
                memcpy(g_extId, g_readBuf, 6);
                char hex[13];
                toHex(hex, g_extId, 6);
                outLog("Extension ID %s (%s)", hex, extTypeName(g_extId));
            } else {
                outLog("Extension did not answer ID read (error %u)", g_readErr);
            }
            if (g_extIdOk && isActiveMp(g_extId)) {
                g_mpPresent = g_mpActive = true;
                g_mpMode = g_extId[4];
                next = afterIr();
            } else {
                next = P_MP_PROBE;
            }
            break;
        case P_MP_PROBE:
        case P_MP_PROBE2:
            // Inactive MotionPlus: xx xx A6 20 00 05 (add-on), or xx xx A4 20 00 05 as
            // seen on a genuine RVL-CNT-01-TR.
            if (readOk && g_readLen >= 6 && (g_readBuf[2] == 0xA6 || g_readBuf[2] == 0xA4) &&
                g_readBuf[3] == 0x20 && g_readBuf[4] == 0x00 && g_readBuf[5] == 0x05) {
                memcpy(g_mpId, g_readBuf, 6);
                g_mpPresent = true;
                char hex[13];
                toHex(hex, g_mpId, 6);
                outLog("MotionPlus found (ID %s), activating", hex);
                g_mpMode = 0x04;
                if (g_ext && g_extIdOk && isNunchuk(g_extId)) g_mpMode = 0x05;
                if (g_ext && g_extIdOk && isClassic(g_extId)) g_mpMode = 0x07;
                next = P_MP_INIT;
            } else {
                if (!g_mpActive) g_mpPresent = false;
                if (ok) {
                    char hex[33];
                    toHex(hex, g_readBuf, g_readLen > 16 ? 16 : g_readLen);
                    outLog("%s: 0xA600FA read error %u, data %s", phaseName(g_phase), g_readErr, hex);
                }
                else outLog("%s: 0xA600FA read timed out", phaseName(g_phase));
                next = g_phase == P_MP_PROBE ? P_MP_PROBE_INIT : P_MP_BLIND;
            }
            break;
        case P_MP_PROBE_INIT:
            if (ok && g_ackErr) outLog("Write 0x55 to 0xA600F0 returned error %u", g_ackErr);
            next = P_MP_PROBE_WAIT;
            break;
        case P_MP_PROBE_WAIT: next = P_MP_PROBE2; break;
        case P_MP_BLIND:
            if (ok && g_ackErr == 0) {
                outLog("Blind MotionPlus activation accepted, verifying");
                g_mpBlind = true;
                g_mpMode = 0x04;
                memset(g_mpId, 0, sizeof g_mpId);
                next = P_MP_WAIT;
            } else {
                outLog("No MotionPlus (activation write %s %u)", ok ? "error" : "timeout", g_ackErr);
                next = afterIr();
            }
            break;
        case P_MP_INIT: next = P_MP_ACT; break;
        case P_MP_ACT: next = P_MP_WAIT; break;
        case P_MP_WAIT:
            if (!ok) outLog("No status report after MotionPlus activation; checking anyway");
            next = P_MP_SETTLE;
            break;
        case P_MP_SETTLE: next = P_MP_ID; break;
        case P_MP_ID:
            if (readOk && g_readLen >= 6 && isActiveMp(g_readBuf)) {
                memcpy(g_extId, g_readBuf, 6);
                g_extIdOk = true;
                g_mpActive = true;
                g_mpPresent = true;
                g_ext = true;
                outLog("MotionPlus active (%s)", extTypeName(g_extId));
            } else {
                g_mpActive = false;
                char hex[13];
                toHex(hex, g_readBuf, 6);
                outLog("MotionPlus did not activate (read %s, error %u)", ok ? hex : "timeout", g_readErr);
                if (g_mpBlind) g_mpPresent = false;
            }
            next = afterIr();
            break;
        case P_IR1: next = P_IR2; break;
        case P_IR2: next = P_IR3; break;
        case P_IR3: next = P_IR4; break;
        case P_IR4: next = P_IR5; break;
        case P_IR5: next = P_IR6; break;
        case P_IR6: next = P_IR7; break;
        case P_IR7:
            g_irDone = true;
            next = P_MODE;
            break;
        case P_MODE: next = P_STREAM; break;
        default: return;
    }
    enter(next);
}

static void resetDetection() {
    g_calibOk = g_extIdOk = g_mpPresent = g_mpActive = g_irDone = false;
    g_statusSeen = g_ext = false;
    g_mpMode = 0;
    g_mpBlind = false;
    g_lastButtons = 0xFFFF;
}

// ------------------------------------------------------------------ input decoding
static void handleStatus(const uint8_t *r) {
    bool hadStatus = g_statusSeen, extBefore = g_ext;
    uint8_t lf = r[3];
    g_batLow = lf & 0x01;
    g_ext = lf & 0x02;
    g_spk = lf & 0x04;
    g_irOn = lf & 0x08;
    g_battery = r[6];
    g_statusSeen = true;
    emitStatus();

    if (g_ext && (g_phase == P_MP_ACT || g_phase == P_MP_BLIND || g_phase == P_MP_WAIT)) g_sawExtStatus = true;

    if (g_expect == E_STATUS) {
        finish(true);
        return;
    }
    if (g_phase == P_STREAM || g_phase == P_MODE) {
        if (hadStatus && extBefore != g_ext) {
            outLog("Extension %s", g_ext ? "plugged in" : "removed");
            g_extIdOk = false;
            g_mpActive = false;
            g_mpPresent = false;
            enter(g_ext ? P_EXT_INIT1 : P_MP_PROBE);
        } else {
            // Any status report silently resets the reporting mode.
            enter(P_MODE);
        }
    }
}

static void emitInput(const uint8_t *r, uint8_t id, uint16_t buttons, uint8_t n) {
    char b[320];
    size_t len = snprintf(b, sizeof b, "{\"t\":\"in\",\"b\":%u", buttons);

    bool hasAccel = id == 0x31 || id == 0x33 || id == 0x35 || id == 0x37;
    if (hasAccel && n >= 6) {
        unsigned x = (r[3] << 2) | ((r[1] >> 5) & 3);
        unsigned y = (r[4] << 2) | ((r[2] >> 4) & 2);
        unsigned z = (r[5] << 2) | ((r[2] >> 5) & 2);
        len += snprintf(b + len, sizeof b - len, ",\"a\":[%u,%u,%u]", x, y, z);
    }

    if (id == 0x37 && n >= 16) {  // basic IR: 2 x 5 bytes, two points each
        len += snprintf(b + len, sizeof b - len, ",\"ir\":[");
        bool first = true;
        for (int i = 0; i < 2; i++) {
            const uint8_t *p = r + 6 + 5 * i;
            unsigned x1 = p[0] | ((p[2] & 0x30) << 4), y1 = p[1] | ((p[2] & 0xC0) << 2);
            unsigned x2 = p[3] | ((p[2] & 0x03) << 8), y2 = p[4] | ((p[2] & 0x0C) << 6);
            if (x1 != 1023 || y1 != 1023) {
                len += snprintf(b + len, sizeof b - len, "%s[%u,%u]", first ? "" : ",", x1, y1);
                first = false;
            }
            if (x2 != 1023 || y2 != 1023) {
                len += snprintf(b + len, sizeof b - len, "%s[%u,%u]", first ? "" : ",", x2, y2);
                first = false;
            }
        }
        len += snprintf(b + len, sizeof b - len, "]");
    }

    const uint8_t *e = nullptr;
    if (id == 0x37 && n >= 22) e = r + 16;
    if (id == 0x35 && n >= 12) e = r + 6;
    if (e && g_ext) {
        if (g_mpActive && (e[5] & 0x02)) {  // MotionPlus gyro packet
            unsigned yaw = e[0] | ((e[3] & 0xFC) << 6);
            unsigned roll = e[1] | ((e[4] & 0xFC) << 6);
            unsigned pitch = e[2] | ((e[5] & 0xFC) << 6);
            // flags: bit0 yaw slow, bit1 roll slow, bit2 pitch slow, bit3 extension plugged into M+
            unsigned flags = ((e[3] >> 1) & 1) | (e[4] & 0x02) | ((e[3] & 1) << 2) | ((e[4] & 1) << 3);
            len += snprintf(b + len, sizeof b - len, ",\"mp\":[%u,%u,%u,%u]", yaw, roll, pitch, flags);
        } else if (g_mpActive && g_mpMode == 0x05) {  // nunchuk interleaved through M+
            unsigned ax = (e[2] << 2) | (((e[5] >> 4) & 1) << 1);
            unsigned ay = (e[3] << 2) | (((e[5] >> 5) & 1) << 1);
            unsigned az = ((e[4] & 0xFE) << 2) | (((e[5] >> 6) & 3) << 1);
            len += snprintf(b + len, sizeof b - len, ",\"n\":[%u,%u,%u,%u,%u,%d,%d]", e[0], e[1], ax, ay, az,
                            !(e[5] & 0x08), !(e[5] & 0x04));
        } else if (!g_mpActive && g_extIdOk && isNunchuk(g_extId)) {
            unsigned ax = (e[2] << 2) | ((e[5] >> 2) & 3);
            unsigned ay = (e[3] << 2) | ((e[5] >> 4) & 3);
            unsigned az = (e[4] << 2) | ((e[5] >> 6) & 3);
            len += snprintf(b + len, sizeof b - len, ",\"n\":[%u,%u,%u,%u,%u,%d,%d]", e[0], e[1], ax, ay, az,
                            !(e[5] & 0x02), !(e[5] & 0x01));
        } else if (!g_mpActive) {
            char hex[13];
            toHex(hex, e, 6);
            len += snprintf(b + len, sizeof b - len, ",\"e\":\"%s\"", hex);
        }
    }
    snprintf(b + len, sizeof b - len, "}");
    outLine(b);
}

void onData(const uint8_t *r, uint16_t n) {
    uint8_t id = r[0];
    if (n < 3) return;
    uint16_t buttons = ((r[1] << 8) | r[2]) & 0x1F9F;  // core byte 0 (d-pad, +) << 8 | core byte 1 (2, 1, B, A, -, Home)

    switch (id) {
        case 0x20:
            if (n >= 7) handleStatus(r);
            break;
        case 0x21: {  // memory read reply
            if (n < 22) break;
            if (g_expect == E_READ && ((r[4] << 8) | r[5]) == g_readAddr) {
                g_readErr = r[3] & 0x0F;
                g_readLen = (r[3] >> 4) + 1;
                memcpy(g_readBuf, r + 6, 16);
                finish(true);
            } else {  // reply to a user "rd" command
                char hex[33], b[96];
                uint8_t len = (r[3] >> 4) + 1;
                toHex(hex, r + 6, len);
                snprintf(b, sizeof b, "{\"t\":\"mem\",\"addr\":\"%02x%02x\",\"err\":%u,\"data\":\"%s\"}", r[4], r[5],
                         r[3] & 0x0F, hex);
                outLine(b);
            }
            break;
        }
        case 0x22:  // acknowledge
            if (n >= 5 && g_expect == E_ACK && r[3] == 0x16) {
                g_ackErr = r[4];
                if (r[4]) outLog("Write in phase %s returned error %u", phaseName(g_phase), r[4]);
                finish(true);
            } else if (n >= 5) {
                char b[64];
                snprintf(b, sizeof b, "{\"t\":\"ack\",\"report\":%u,\"err\":%u}", r[3], r[4]);
                outLine(b);
            }
            break;
        default:
            if (id >= 0x30 && id <= 0x37) {
                uint32_t now = millis();
                if (buttons != g_lastButtons || now - g_lastEmit >= 10) {
                    emitInput(r, id, buttons, n);
                    g_lastButtons = buttons;
                    g_lastEmit = now;
                }
            }
            break;
    }
}

// ------------------------------------------------------------------ public API
void attach(uni_hid_device_t *d) {
    g_dev = d;
    strncpy(g_name, d->name, sizeof g_name - 1);
    g_name[sizeof g_name - 1] = 0;
    resetDetection();
    outLog("HID channels open, initialising Wiimote");
    enter(P_SETTLE);
}

void detach() {
    g_dev = nullptr;
    g_phase = P_IDLE;
    g_expect = E_NONE;
    g_rumble = false;
    g_name[0] = 0;
    resetDetection();
}

void poll() {
    if (g_phase == P_IDLE || g_phase == P_STREAM) return;
    if ((int32_t)(millis() - g_deadline) < 0) return;
    if (g_expect == E_NONE) {
        finish(true);
    } else if ((g_expect == E_ACK || g_expect == E_READ) && g_tries < 2) {
        g_tries++;
        outLog("Timeout in phase %s, retrying", phaseName(g_phase));
        sendPhase(g_phase);
    } else {
        outLog("Timeout in phase %s, continuing", phaseName(g_phase));
        finish(false);
    }
}

bool streaming() { return g_phase == P_STREAM; }

void setRumble(bool on) {
    g_rumble = on;
    uint8_t r[] = {0x10, 0x00};
    send(r, 2);
}

void setLeds(uint8_t mask) {
    g_leds = mask & 0x0F;
    uint8_t r[] = {0x11, (uint8_t)(g_leds << 4)};
    send(r, 2);
}

void sendInfo() {
    if (g_dev) emitInfo();
}

void requestStatus() {
    uint8_t r[] = {0x15, 0x00};
    send(r, 2);
}

void rawRead(uint32_t addr, uint16_t n) { readMem(addr, n); }
void rawWrite(uint32_t addr, const uint8_t *d, uint8_t n) { writeMem(addr, d, n > 16 ? 16 : n); }

void reinit() {
    if (!g_dev) return;
    attach(g_dev);
}

}  // namespace wm
