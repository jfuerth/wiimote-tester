#!/usr/bin/env bash
# Sets up everything needed to build/flash the ESP32 firmware and run the
# Linux host tool.
#
#  * System packages come from the Ubuntu repos (needs sudo, skipped if present).
#  * ESP-IDF, its toolchain and Python env, and Bluepad32 (+ BTstack) are
#    vendored under ./tools, so nothing is installed into your home directory.
#  * Local fixes to Bluepad32 live in ./patches and are applied here.
#
# Safe to re-run.
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
TOOLS="$HERE/tools"

IDF_VERSION="${IDF_VERSION:-v5.5.6}"
BLUEPAD32_VERSION="${BLUEPAD32_VERSION:-4.2.0}"

# ---------------------------------------------------------------- apt packages
# ESP-IDF prerequisites (docs.espressif.com, "Linux and macOS setup") + host tool.
APT_PKGS=(git wget curl ca-certificates flex bison gperf python3 python3-pip python3-venv
          cmake ninja-build ccache libffi-dev libssl-dev dfu-util libusb-1.0-0 python3-serial)
missing=()
for p in "${APT_PKGS[@]}"; do
    dpkg-query -W -f='${Status}' "$p" 2>/dev/null | grep -q "install ok installed" || missing+=("$p")
done
if ((${#missing[@]})); then
    echo ">> Installing Ubuntu packages: ${missing[*]}"
    sudo apt-get update
    sudo apt-get install -y "${missing[@]}"
else
    echo ">> Ubuntu packages already installed"
fi

mkdir -p "$TOOLS"

# ---------------------------------------------------------------- ESP-IDF
export IDF_TOOLS_PATH="$TOOLS/espressif"
if [[ ! -f "$TOOLS/esp-idf/export.sh" ]]; then
    echo ">> Downloading ESP-IDF $IDF_VERSION"
    git clone --depth 1 --branch "$IDF_VERSION" --recursive --shallow-submodules \
        https://github.com/espressif/esp-idf.git "$TOOLS/esp-idf"
fi
echo ">> Installing ESP-IDF toolchain for ESP32 (large download the first time)"
"$TOOLS/esp-idf/install.sh" esp32

# ---------------------------------------------------------------- Bluepad32 + BTstack
BP="$TOOLS/bluepad32"
if [[ ! -d "$BP/.git" ]]; then
    echo ">> Downloading Bluepad32 $BLUEPAD32_VERSION"
    git clone --depth 1 --branch "$BLUEPAD32_VERSION" https://github.com/ricardoquesada/bluepad32.git "$BP"
    git -C "$BP" submodule update --init --depth 1 external/btstack
fi

if [[ ! -f "$BP/.wiimote-tester-patched" ]]; then
    echo ">> Patching BTstack (Bluepad32's patches) and Bluepad32 (ours)"
    git -C "$BP/external/btstack" apply "$BP"/external/patches/*.patch
    for p in "$HERE"/patches/*.patch; do
        git -C "$BP" apply "$p"
    done
    echo ">> Installing BTstack as an ESP-IDF component inside Bluepad32"
    (cd "$BP/external/btstack/port/esp32" && IDF_PATH=../../../../src python3 ./integrate_btstack.py > /dev/null)
    touch "$BP/.wiimote-tester-patched"
fi

# ---------------------------------------------------------------- serial access
port="$(ls /dev/ttyUSB* /dev/ttyACM* 2>/dev/null | head -n1 || true)"
if [[ -n "$port" && ! -w "$port" ]]; then
    echo ">> $port is not writable by you. Adding $USER to the dialout group (log out/in afterwards)."
    sudo usermod -aG dialout "$USER"
fi

echo
echo "Done. Next steps:"
echo "  ./build.sh flash          # compile + flash firmware to the ESP32"
echo "  ./host/wiimote_tester.py  # run the tester UI"
