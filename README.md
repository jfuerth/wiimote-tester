# Wiimote Tester

Test second-hand Wii Remotes before you keep them. Check every button, the
accelerometer, the IR camera, rumble, LEDs and the battery. Above all, check
whether a **Wii MotionPlus** is really there and its gyro works on all three
axes.

![The Android app confirming a Wii Remote Plus with a working built-in MotionPlus](docs/android-app.png)

A cheap ESP32 dev board becomes a USB Bluetooth dongle for Wii remotes. Plug it
into an Android phone with a USB OTG adapter and test anywhere. You can also
plug it into a Linux computer and use the terminal UI.

## How it works

```
 Wii Remote  ))) Bluetooth Classic )))  ESP32 dongle  ── USB serial ──  Android app
                                        (firmware/)    JSON lines      (android/)
                                                                   or  Linux terminal UI
                                                                       (host/)
```

* **The dongle** (`firmware/`) runs ESP-IDF with
  [Bluepad32](https://github.com/ricardoquesada/bluepad32) and BTstack. Bluepad32
  handles Bluetooth discovery, pairing and the HID connection. After that the
  tester's own code takes the remote over. It reads the accelerometer
  calibration and identifies any extension. It looks for a MotionPlus (built in
  or plugged in) and switches it on, then turns on the IR camera. From then on
  it streams every input report to USB as one line of JSON.
* **The app** (`android/`, Kotlin + Jetpack Compose) reads those lines with
  [usb-serial-for-android](https://github.com/mik3y/usb-serial-for-android) and
  shows a live checklist. Each button turns green once pressed, and each bar
  remembers the range you've reached. A verdict at the top sums up the result.
* **The terminal UI** (`host/wiimote_tester.py`) does the same on Linux.
* The serial protocol is documented in [PROTOCOL.md](PROTOCOL.md), so you can
  write your own client.

### What the verdict means

| Verdict | Meaning |
|---|---|
| MotionPlus PRESENT and WORKING | A MotionPlus was found and switched on, and all three gyro axes responded. It also says whether the MotionPlus is built in (Wii Remote Plus) or an external adapter |
| MotionPlus PRESENT… now rotate it | Found and switched on. Rotate the remote both ways around each axis to finish the test |
| MotionPlus answered but would not activate | Something answered as a MotionPlus but never switched on: suspect hardware |
| NO MotionPlus, but it claims to be a Wii Remote Plus | The remote calls itself RVL-CNT-01-TR but has no MotionPlus: fake or faulty |
| No MotionPlus | An original Wii Remote (RVL-CNT-01) with no adapter |

## What you need

* An **ESP32 dev board with the original ESP32 chip** (ESP32-WROOM-32 or
  ESP32-WROVER), such as an ESP32-DevKitC or "ESP32 DEVKIT V1". The ESP32-S2,
  S3, C3 and C6 **won't work**: they have no Bluetooth Classic radio, which Wii
  remotes need. The board's USB serial chip can be a CP210x, CH340/CH9102 or
  FTDI.
* A Linux computer to build and flash it. The scripts expect Ubuntu or Debian
  on x86-64 (tested on Ubuntu 26.04). They need about 3 GB of disk space and,
  once, `sudo` for apt.
* For the app: an Android 8.0+ phone that supports USB OTG, a USB OTG adapter or
  cable, and a USB cable to the computer for installing.

## 1. Set up the toolchains

```sh
git clone https://github.com/jfuerth/wiimote-tester.git
cd wiimote-tester
./setup.sh
```

`setup.sh` installs the Ubuntu packages it needs, then puts everything else
under `tools/`. Nothing goes into your home directory:

* ESP-IDF 5.5.6 and its compiler for the ESP32;
* Bluepad32 4.2.0 with BTstack, plus the small fixes in `patches/`;
* the Android toolchain (see below).

It's safe to run again. Useful options:

| Option | Effect |
|---|---|
| `--android-sdk DIR` | Use an Android SDK you already have, e.g. `--android-sdk ~/Android/Sdk`. Any missing packages (platform 37, build-tools 37, platform-tools) are added to it with its `sdkmanager`. Setting `ANDROID_HOME` does the same. Without either, an SDK is downloaded into `tools/android-sdk` |
| `--jdk DIR` | JDK for Android builds. By default it uses `JAVA_HOME` or the `java` on your PATH if that's JDK 17 or newer, and otherwise downloads Temurin 21 into `tools/` |
| `--no-android` | Firmware only |
| `--no-firmware` | Android only |

If setup adds you to the `dialout` group (needed to use the serial port), log
out and back in before flashing.

## 2. Build and flash the ESP32

1. Plug the ESP32 board into the computer with a USB **data** cable.
2. Build and flash:

   ```sh
   ./build.sh flash
   ```

   This builds the firmware and flashes it to the first `/dev/ttyUSB*` or
   `/dev/ttyACM*`. Pick a different port with `PORT=/dev/ttyUSB1 ./build.sh flash`.
   If flashing can't connect, hold the board's **BOOT** button while it says
   "Connecting…".
3. Check it's alive:

   ```sh
   host/wiimote_tester.py
   ```

   The top line should show `dongle: scanning` and the firmware version.
   Press `q` to quit.

The firmware drives a status LED on GPIO 2, which is the blue LED on many
boards:
- slow blink: scanning for remotes;
- fast blink: connecting or initialising a remote;
- solid: streaming.

If your board's LED is on another pin, flash with `LED_PIN=<gpio> ./build.sh flash`.

Other firmware commands:

| Command | Effect |
|---|---|
| `./build.sh` | Compile only |
| `./build.sh monitor` | Raw serial monitor (`Ctrl-]` quits) |
| `./build.sh idf <args>` | Any `idf.py` command, e.g. `menuconfig` |

## 3. Install the Android app

1. Turn on **USB debugging** on the phone:
   1. Open **Settings → About phone** and tap **Build number** seven times.
   2. Open **Settings → System → Developer options** and switch on **USB debugging**.
2. Connect the phone to the computer and tap **Allow** on the "Allow USB
   debugging?" prompt. `~/Android/Sdk/platform-tools/adb devices` (or
   `tools/android-sdk/platform-tools/adb devices`) should list it as `device`.
   If it shows `no permissions`, install Ubuntu's USB rules with
   `sudo apt install android-sdk-platform-tools-common` and replug the phone.
3. Build and install:

   ```sh
   ./build.sh install
   ```

   To install by hand instead, run `./build.sh apk` and copy
   `android/app/build/outputs/apk/debug/app-debug.apk` to the phone.
4. Unplug the phone from the computer. Plug the ESP32 into the phone with the
   OTG adapter. Android asks whether to open **Wiimote Tester** for the USB
   device: tick **always** and tap **OK**. From then on, plugging in the dongle
   opens the app.

The phone powers the ESP32 through the OTG adapter, so nothing else is needed.

`./build.sh test` runs the app's unit tests, and `./build.sh gradle <task>`
runs any Gradle task.

## 4. Test a remote

1. With the dongle plugged into the phone (or the computer, with
   `host/wiimote_tester.py` running), wait for the slow blink.
2. Press the red **SYNC** button under the remote's battery cover, or hold
   **1 + 2**. The dongle connects by itself. A 1+2 connection may take an
   extra attempt, because the dongle alternates between the two pairing PINs.
3. Keep the remote still for a moment while the gyro measures its zero point.
4. Work down the checklist:
   * press every button;
   * point each end of the remote up and down, so every accelerometer axis sees ±1 g;
   * point it at an IR source: a sensor bar, a candle, or a TV remote with a button held;
   * rotate it both ways around each axis (yaw, roll, pitch);
   * give it a shake, so the gyro switches between its slow and fast ranges;
   * try rumble and the four LEDs.
5. Tap **Disconnect** (`d` in the terminal UI) and pair the next remote. The
   dongle tests one remote at a time.

Keys in the terminal UI:

| Key | Effect |
|---|---|
| `r` | Rumble |
| `1`–`4` | LEDs |
| `z` | Re-zero the gyro |
| `c` | Clear the checklist |
| `i` | Re-detect extensions |
| `s` | Battery status |
| `d` | Disconnect |
| `a` | Auto-connect on/off |
| `q` | Quit |

## Repository layout

| Path | What |
|---|---|
| `firmware/` | ESP-IDF project: `platform.cpp` (Bluepad32 glue, serial commands, LED) and `wiimote.cpp` (detection, MotionPlus, IR, report decoding) |
| `android/` | Android app. `DongleLink.kt` (USB), `TesterModel.kt` (checklist and verdict logic, unit tested), `ui/` (Compose screens) |
| `host/wiimote_tester.py` | Linux terminal UI (Python 3 + pyserial) |
| `patches/` | Fixes applied to Bluepad32 by `setup.sh` |
| `PROTOCOL.md` | Dongle ⇄ host serial protocol |
| `setup.sh`, `build.sh` | Toolchain setup, then build/flash/install |

## Notes and lessons learned

* **A Wii Remote Plus requires authentication.** If the host never sends a PIN,
  the remote answers for a few packets after the HID channels open, then drops
  the link and powers off (all LEDs go dark). The PIN is the host's Bluetooth
  address, reversed, when you press SYNC. It's the remote's own address,
  reversed, when you hold 1+2. Bluepad32 only sent the SYNC PIN, so
  `patches/bluepad32-wiimote-1+2-pin.patch` alternates the two on retries.
* An inactive built-in MotionPlus on a genuine RVL-CNT-01-TR identifies itself
  at 0xA600FA as `0100 a420 0005`, not the documented `xxxx a620 0005`.
* On most ESP32 boards, RTS active with DTR inactive resets the chip. Clients
  must not drop DTR before RTS (see PROTOCOL.md).
* BTstack's stdio helper sets up the UART with a 1 MHz reference clock, which
  can't produce 921600 baud, so the firmware sets up the UART itself.
* With FreeRTOS at 100 Hz, a BTstack timer shorter than 10 ms busy-waits and
  trips the task watchdog, so the firmware runs FreeRTOS at 1000 Hz.

## Licence

This project is licensed under the [Apache License 2.0](LICENSE).

The firmware is built on the libraries below, which `setup.sh` downloads; they
aren't part of this repository. **BTstack's licence only allows personal,
non-commercial use**, so ESP32 firmware built from this project can only be
used or shared non-commercially unless you get a commercial BTstack licence
from BlueKitchen.

| Library | Licence |
|---|---|
| [Bluepad32](https://github.com/ricardoquesada/bluepad32) | Apache 2.0 |
| [BTstack](https://github.com/bluekitchen/btstack) | BSD-style, non-commercial use only |
| [ESP-IDF](https://github.com/espressif/esp-idf) | Apache 2.0 |
| [usb-serial-for-android](https://github.com/mik3y/usb-serial-for-android) | MIT |
| AndroidX / Jetpack Compose | Apache 2.0 |
| [pyserial](https://github.com/pyserial/pyserial) | BSD |

Wii, Wii Remote and Wii MotionPlus are trademarks of Nintendo. This project
isn't affiliated with Nintendo.
