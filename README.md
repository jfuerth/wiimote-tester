# Wiimote / Wii MotionPlus tester

Checks second-hand Wii Remotes: buttons, accelerometer, IR camera, rumble,
LEDs, battery. It also checks whether a MotionPlus is really there and its
gyro works. A Wii Remote Plus (RVL-CNT-01-TR) has one built in; an original
remote can have one as a plug-in adapter.

An ESP32-WROOM dev board acts as a USB Bluetooth dongle. A Linux terminal UI
talks to it over USB serial. The serial protocol is plain JSON lines (see
[PROTOCOL.md](PROTOCOL.md)), so a side-loaded Android app can later use the
same dongle over USB OTG.

## Setup

```sh
./setup.sh                 # Ubuntu packages (sudo), plus ESP-IDF and Bluepad32 vendored into tools/
./build.sh flash           # build and flash the firmware
host/wiimote_tester.py     # tester UI
```

`./build.sh` alone only compiles. `./build.sh monitor` opens a raw serial
monitor. `./build.sh idf <args>` runs any `idf.py` command, for example
`menuconfig`. Set `PORT=` to choose the serial port, and `LED_PIN=` if your
board's LED isn't on GPIO 2.

## Testing a remote

1. Run `host/wiimote_tester.py`.
2. Press the red **SYNC** button under the battery cover, or hold **1+2**.
   The dongle connects on its own; a 1+2 connection may take one extra
   attempt (see below).
3. Work through the checklist on screen:
   * press every button;
   * turn the remote every way, so each accelerometer axis sees ±1 g;
   * point it at an IR source (a sensor bar, a candle or a TV remote);
   * rotate it both ways around each axis, to test each gyro axis;
   * shake it, so the gyro switches between its slow and fast modes;
   * press `r` to feel the rumble and `1`–`4` to toggle the LEDs.

The verdict line at the top says whether a MotionPlus was found, whether it
switched on, and whether all three gyro axes responded. It also flags a
remote that is named "-TR" (Wii Remote Plus) but has no MotionPlus. That
usually means a fake or a faulty remote.

Board LED: slow blink = scanning, fast blink = connecting/initialising,
solid = connected and streaming.

## How it works

* `firmware/`: ESP-IDF project. **Bluepad32** (with BTstack) handles the
  Bluetooth Classic connection. Once Bluepad32 reports the Wiimote ready,
  `platform.cpp` swaps in our own report handlers. `wiimote.cpp` then runs
  the tester's setup: status, accelerometer calibration, extension ID,
  MotionPlus probe and activation, IR camera setup, and reporting mode 0x37.
  After that it decodes every input report into JSON.
* `patches/`: local fixes applied to Bluepad32 4.2.0 by `setup.sh`:
  * `bluepad32-idf55-cmd_system.patch`: adds a missing include for ESP-IDF 5.5.
  * `bluepad32-wiimote-1+2-pin.patch`: Bluepad32 only sends the SYNC-button
    PIN. A 1+2 connection needs the remote's own address instead, so we
    alternate between the two PINs on retries.
* `host/wiimote_tester.py`: curses UI (python3 + pyserial).

### Lessons learned

* The Wii Remote Plus **requires authentication**. If the host never sends a
  PIN, the remote answers for a few packets after the HID channels open, then
  drops the link and powers off (all LEDs go dark).
* An inactive built-in MotionPlus on a genuine RVL-CNT-01-TR identifies itself
  at 0xA600FA as `0100 a420 0005`, not the documented `xxxx a620 0005`.
* Bluepad32/BTstack's stdio helper sets up the UART with a 1 MHz reference
  clock, which can't produce 921600 baud. The firmware sets up the UART
  itself.
* With FreeRTOS at 100 Hz, a BTstack timer shorter than 10 ms busy-waits and
  trips the task watchdog. The firmware sets `CONFIG_FREERTOS_HZ=1000`.
