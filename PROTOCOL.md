# Dongle serial protocol

USB serial, **921600 baud, 8N1**. On most ESP32 dev boards, RTS asserted
without DTR resets the chip, which drops the Wiimote. Both asserted or both
released is fine. Linux raises both on open, so the Python tool leaves them
asserted (pyserial's `dtr=False` would drop DTR first). usb-serial-for-android
opens a CP210x with both released, so the app never touches them.

The protocol is line-based in both directions, so an Android app (for example
with usb-serial-for-android) can reuse it unchanged.

## Dongle → host: one JSON object per line

Lines also carry non-JSON text: Bluepad32's log output, and boot ROM noise
after a reset. Take each line from the first `{"t":` onwards and ignore lines
without one.

| `t` | fields | meaning |
|---|---|---|
| `hello` | `fw` | firmware version (also sent in reply to `hello`) |
| `state` | `s`, `scan`, `local` | `s` is one of `idle`, `scanning`, `connecting`, `initializing`, `streaming`, `error`. `scan` is whether auto-scan is on. `local` is the ESP32's Bluetooth address |
| `log` | `msg` | text for humans |
| `info` | see below | identity and detection results, sent when the name arrives and every time streaming (re)starts |
| `status` | `bat`, `low`, `ext`, `ir`, `spk`, `leds` | Wiimote status report. `bat` is raw (≈ 0xC8 = full) |
| `in` | `b`, `a`, `ir`, `mp`, `n`, `e` | input report, ≤100 per second, plus one immediately on every button change |
| `mem` | `addr`, `err`, `data` | reply to `rd` |
| `ack` | `report`, `err` | unsolicited acknowledge, e.g. for `wr` |

### `info`

```json
{"t":"info","addr":"2C:10:C1:57:CB:10","name":"Nintendo RVL-CNT-01-TR","ready":true,
 "ext":true,"ext_id":"0000a4200405","ext_type":"motionplus",
 "mp_present":true,"mp_active":true,"mp_id":"0100a6200005","mp_mode":4,
 "calib":[514,512,513,612,613,614],"ir_ok":true}
```

* `ready` is true once initialisation has finished and input is streaming.
* `ext_type` is one of `nunchuk`, `classic controller`, `classic controller pro`,
  `motionplus`, `motionplus+nunchuk`, `motionplus+classic`, `guitar`, `drums`,
  `balance board`, `udraw tablet`, `unknown`, `not responding`.
* `mp_present` means the MotionPlus answered at 0xA600FA (as `xxxx a620 0005`,
  or `xxxx a420 0005` on a genuine Wii Remote Plus), or a blind activation
  succeeded. `mp_active` means it then identified itself at 0xA400FA as an
  active MotionPlus. `mp_id` is what it answered at 0xA600FA (all zeros after a
  blind activation).
* `calib` is the accelerometer's 10-bit zero point (x, y, z) followed by its
  1 g point (x, y, z). g = (raw − zero) / (one − zero).

### `in`

* `b`: buttons as `(core byte 0 << 8) | core byte 1`.
  Left 0x0100, Right 0x0200, Down 0x0400, Up 0x0800, Plus 0x1000,
  Two 0x0001, One 0x0002, B 0x0004, A 0x0008, Minus 0x0010, Home 0x0080.
* `a`: `[x, y, z]`, 10-bit raw accelerometer values.
* `ir`: list of `[x, y]` points, x 0–1023, y 0–767. Empty means nothing seen.
* `mp`: `[yaw, roll, pitch, flags]`, 14-bit raw gyro values, ≈8192 at rest.
  `flags` bit 0 is yaw slow mode, bit 1 roll slow, bit 2 pitch slow, bit 3 an
  extension is plugged into the MotionPlus. Slow mode is ≈ 8192/595 units per
  °/s. Fast mode is 2000/440 times coarser.
* `n`: nunchuk `[sx, sy, ax, ay, az, c, z]`. Stick 0–255, accel 10-bit, buttons 1 = pressed.
* `e`: raw 6 extension bytes as hex, for extensions that aren't decoded.

## Host → dongle: one command per line

| command | effect |
|---|---|
| `hello` | reply with `hello` and `state`, plus `info` and a fresh `status` if a Wiimote is connected. Send it whenever you open the port |
| `state` | reply with `state` |
| `scan 1` / `scan 0` | turn auto-scan on or off (on by default) |
| `stop` | same as `scan 0` |
| `disconnect` | drop the current Wiimote |
| `rumble 1` / `rumble 0` | rumble motor on or off |
| `leds N` | player LEDs, bit mask 0–15 (bit 0 = LED 1) |
| `status` | ask the Wiimote for a status report |
| `reinit` | re-run extension, MotionPlus and IR detection |
| `rd AAAAAA N` | read N bytes (≤16) of Wiimote memory or registers. Hex address, e.g. `rd a600fa 6` |
| `wr AAAAAA HH HH ..` | write up to 16 bytes, e.g. `wr a400f0 55` |

Addresses ≥ 0xA00000 go to the register space (extensions, IR camera,
speaker). Lower addresses go to the EEPROM.
