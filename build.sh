#!/usr/bin/env bash
# Build / flash the ESP32 firmware (ESP-IDF + Bluepad32, vendored under ./tools).
#
#   ./build.sh            compile only
#   ./build.sh flash      compile and upload
#   ./build.sh monitor    raw serial monitor (Ctrl-] to quit)
#   ./build.sh idf ARGS   run any idf.py command, e.g. ./build.sh idf menuconfig
#
# Environment: PORT=/dev/ttyUSB0  LED_PIN=2
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
export IDF_PATH="$HERE/tools/esp-idf"
export IDF_TOOLS_PATH="$HERE/tools/espressif"
PROJECT="$HERE/firmware"
PORT="${PORT:-$(ls /dev/ttyUSB* /dev/ttyACM* 2>/dev/null | head -n1 || true)}"
LED_PIN="${LED_PIN:-2}"

[[ -f "$IDF_PATH/export.sh" ]] || { echo "Run ./setup.sh first"; exit 1; }
# shellcheck disable=SC1091
. "$IDF_PATH/export.sh" > /dev/null

idf() { idf.py -C "$PROJECT" -B "$HERE/build" -DLED_PIN="$LED_PIN" "$@"; }

case "${1:-build}" in
    build) idf build ;;
    flash)
        [[ -n "$PORT" ]] || { echo "No serial port found"; exit 1; }
        idf -p "$PORT" -b 921600 flash
        ;;
    monitor) idf -p "$PORT" -b 921600 monitor ;;
    idf) shift; idf "$@" ;;
    *) echo "usage: $0 [build|flash|monitor|idf ...]"; exit 1 ;;
esac
