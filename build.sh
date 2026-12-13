#!/usr/bin/env bash
# Build the ESP32 firmware and the Android app (toolchains set up by ./setup.sh).
#
# Firmware (ESP-IDF + Bluepad32, vendored under ./tools):
#   ./build.sh            compile only
#   ./build.sh flash      compile and upload
#   ./build.sh monitor    raw serial monitor (Ctrl-] to quit)
#   ./build.sh idf ARGS   run any idf.py command, e.g. ./build.sh idf menuconfig
#
# Android app (android/):
#   ./build.sh apk        build a debug APK
#   ./build.sh install    build it and install on the phone connected with adb
#   ./build.sh test       run the app's unit tests
#   ./build.sh gradle ARGS  run any Gradle task
#
# Environment: PORT=/dev/ttyUSB0  LED_PIN=2
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

firmware_env() {
    export IDF_PATH="$HERE/tools/esp-idf"
    export IDF_TOOLS_PATH="$HERE/tools/espressif"
    [[ -f "$IDF_PATH/export.sh" ]] || { echo "Run ./setup.sh first"; exit 1; }
    # shellcheck disable=SC1091
    . "$IDF_PATH/export.sh" > /dev/null
}

idf() {
    idf.py -C "$HERE/firmware" -B "$HERE/build" -DLED_PIN="${LED_PIN:-2}" "$@"
}

gradle() {
    [[ -f "$HERE/tools/android-env.sh" ]] || { echo "Run ./setup.sh first (or ./setup.sh --no-firmware)"; exit 1; }
    # shellcheck disable=SC1091
    . "$HERE/tools/android-env.sh"
    (cd "$HERE/android" && ./gradlew "$@")
}

port() {
    local p="${PORT:-$(ls /dev/ttyUSB* /dev/ttyACM* 2>/dev/null | head -n1 || true)}"
    [[ -n "$p" ]] || { echo "No serial port found" >&2; exit 1; }
    echo "$p"
}

case "${1:-build}" in
    build) firmware_env; idf build ;;
    flash) firmware_env; idf -p "$(port)" -b 921600 flash ;;
    monitor) firmware_env; idf -p "$(port)" -b 921600 monitor ;;
    idf) shift; firmware_env; idf "$@" ;;
    apk) gradle assembleDebug && ls "$HERE"/android/app/build/outputs/apk/debug/*.apk ;;
    install) gradle installDebug ;;
    test) gradle testDebugUnitTest ;;
    gradle) shift; gradle "$@" ;;
    *) sed -n '2,17p' "$0"; exit 1 ;;
esac
