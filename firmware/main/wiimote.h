// Wiimote HID protocol: initialisation, extension / MotionPlus detection,
// IR camera setup and input report decoding.
#pragma once
#include <stdint.h>

struct uni_hid_device_s;

namespace wm {

void attach(struct uni_hid_device_s *d);       // take over a connected, ready Wiimote
void onData(const uint8_t *r, uint16_t n);     // input report, starting with the report ID
void detach();                                 // it disconnected
void poll();                                   // call every few ms

bool streaming();                              // init done, input reports flowing

void setRumble(bool on);
void setLeds(uint8_t mask);                    // bits 0..3 = LED 1..4
void requestStatus();
void sendInfo();                               // re-send the info line, if a Wiimote is attached
void reinit();                                 // re-run detection

// Diagnostics: raw memory/register access. Replies arrive as "mem"/"ack" lines.
void rawRead(uint32_t addr, uint16_t n);
void rawWrite(uint32_t addr, const uint8_t *d, uint8_t n);

}  // namespace wm
