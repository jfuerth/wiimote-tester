#!/usr/bin/env bash
# Sets up everything needed to build/flash the ESP32 firmware, run the Linux
# host tool, and build the Android app.
#
#  * System packages come from the Ubuntu repos (needs sudo, skipped if present).
#  * ESP-IDF, its toolchain and Python env, and Bluepad32 (+ BTstack) are
#    vendored under ./tools, so nothing is installed into your home directory.
#  * Local fixes to Bluepad32 live in ./patches and are applied here.
#  * Android: uses an existing SDK if you name one (or ANDROID_HOME is set),
#    otherwise vendors one under ./tools/android-sdk. Same for the JDK.
#
# Usage: ./setup.sh [options]
#   --android-sdk DIR   use the Android SDK in DIR (e.g. ~/Android/Sdk); missing
#                       packages are added to it with its sdkmanager
#   --jdk DIR           use the JDK in DIR for Android builds (17 or newer)
#   --no-firmware       skip ESP-IDF / Bluepad32
#   --no-android        skip the Android toolchain
#
# Safe to re-run.
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
TOOLS="$HERE/tools"

IDF_VERSION="${IDF_VERSION:-v5.5.6}"
BLUEPAD32_VERSION="${BLUEPAD32_VERSION:-4.2.0}"

# Android toolchain used by android/ (keep in step with android/app/build.gradle.kts).
ANDROID_PACKAGES=("platform-tools" "platforms;android-37.0" "build-tools;37.0.0")
CMDLINE_TOOLS_ZIP="commandlinetools-linux-16111833_latest.zip"
CMDLINE_TOOLS_SHA1="e025545c62a8e64c7559119566a569fb1dec5f60"
JDK_MAJOR=21

WANT_FIRMWARE=1
WANT_ANDROID=1
ANDROID_SDK_DIR=""
JDK_DIR=""
while (($#)); do
    case "$1" in
        --android-sdk) ANDROID_SDK_DIR="${2:?--android-sdk needs a directory}"; shift ;;
        --android-sdk=*) ANDROID_SDK_DIR="${1#*=}" ;;
        --jdk) JDK_DIR="${2:?--jdk needs a directory}"; shift ;;
        --jdk=*) JDK_DIR="${1#*=}" ;;
        --no-firmware) WANT_FIRMWARE=0 ;;
        --no-android) WANT_ANDROID=0 ;;
        -h|--help) sed -n '2,20p' "$0"; exit 0 ;;
        *) echo "Unknown option: $1 (see --help)"; exit 1 ;;
    esac
    shift
done

# ---------------------------------------------------------------- apt packages
APT_PKGS=(git curl ca-certificates python3 python3-serial)
if ((WANT_FIRMWARE)); then
    # ESP-IDF prerequisites (docs.espressif.com, "Linux and macOS setup").
    APT_PKGS+=(wget flex bison gperf python3-pip python3-venv cmake ninja-build ccache
               libffi-dev libssl-dev dfu-util libusb-1.0-0)
fi
if ((WANT_ANDROID)); then
    APT_PKGS+=(unzip)
fi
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

setup_firmware() {
    # ------------------------------------------------------------ ESP-IDF
    export IDF_TOOLS_PATH="$TOOLS/espressif"
    if [[ ! -f "$TOOLS/esp-idf/export.sh" ]]; then
        echo ">> Downloading ESP-IDF $IDF_VERSION"
        git clone --depth 1 --branch "$IDF_VERSION" --recursive --shallow-submodules \
            https://github.com/espressif/esp-idf.git "$TOOLS/esp-idf"
    fi
    echo ">> Installing ESP-IDF toolchain for ESP32 (large download the first time)"
    "$TOOLS/esp-idf/install.sh" esp32

    # ------------------------------------------------------------ Bluepad32 + BTstack
    local bp="$TOOLS/bluepad32"
    if [[ ! -d "$bp/.git" ]]; then
        echo ">> Downloading Bluepad32 $BLUEPAD32_VERSION"
        git clone --depth 1 --branch "$BLUEPAD32_VERSION" https://github.com/ricardoquesada/bluepad32.git "$bp"
        git -C "$bp" submodule update --init --depth 1 external/btstack
    fi
    if [[ ! -f "$bp/.wiimote-tester-patched" ]]; then
        echo ">> Patching BTstack (Bluepad32's patches) and Bluepad32 (ours)"
        git -C "$bp/external/btstack" apply "$bp"/external/patches/*.patch
        for p in "$HERE"/patches/*.patch; do
            git -C "$bp" apply "$p"
        done
        echo ">> Installing BTstack as an ESP-IDF component inside Bluepad32"
        (cd "$bp/external/btstack/port/esp32" && IDF_PATH=../../../../src python3 ./integrate_btstack.py > /dev/null)
        touch "$bp/.wiimote-tester-patched"
    fi

    # ------------------------------------------------------------ serial access
    local port
    port="$(ls /dev/ttyUSB* /dev/ttyACM* 2>/dev/null | head -n1 || true)"
    if [[ -n "$port" && ! -w "$port" ]]; then
        echo ">> $port is not writable by you. Adding $USER to the dialout group (log out/in afterwards)."
        sudo usermod -aG dialout "$USER"
    fi
}

# Prints the major version of the JDK in $1, or nothing.
jdk_major() {
    [[ -x "$1/bin/java" ]] || return 0
    "$1/bin/java" -XshowSettings:properties -version 2>&1 |
        sed -n 's/^ *java.specification.version = \([0-9]*\).*/\1/p'
}

setup_android() {
    # ------------------------------------------------------------ JDK
    # An explicit --jdk, else JAVA_HOME, else the java on PATH, else vendor Temurin.
    local jdk="$JDK_DIR"
    if [[ -z "$jdk" && -n "${JAVA_HOME:-}" ]]; then jdk="$JAVA_HOME"; fi
    if [[ -z "$jdk" ]] && command -v java > /dev/null; then
        jdk="$(dirname "$(dirname "$(readlink -f "$(command -v java)")")")"
    fi
    local major
    major="$(jdk_major "$jdk")"
    if [[ -n "$JDK_DIR" && ( -z "$major" || "$major" -lt 17 ) ]]; then
        echo "--jdk $JDK_DIR: not a JDK 17 or newer"; exit 1
    fi
    if [[ -z "$major" || "$major" -lt 17 ]]; then
        jdk="$TOOLS/jdk-$JDK_MAJOR"
        if [[ ! -x "$jdk/bin/java" ]]; then
            echo ">> Downloading Temurin JDK $JDK_MAJOR into tools/"
            local api="https://api.adoptium.net/v3/assets/latest/$JDK_MAJOR/hotspot?architecture=x64&image_type=jdk&os=linux"
            local meta url sha
            meta="$(curl -fsSL "$api")"
            url="$(printf '%s' "$meta" | grep -o '"link": *"[^"]*\.tar\.gz"' | head -1 | sed 's/.*"\(http[^"]*\)"/\1/')"
            sha="$(printf '%s' "$meta" | grep -o '"checksum": *"[0-9a-f]\{64\}"' | head -1 | grep -o '[0-9a-f]\{64\}')"
            curl -fL --retry 3 -o "$TOOLS/jdk.tar.gz" "$url"
            echo "$sha  $TOOLS/jdk.tar.gz" | sha256sum -c -
            rm -rf "$jdk.tmp" && mkdir -p "$jdk.tmp"
            tar -xzf "$TOOLS/jdk.tar.gz" -C "$jdk.tmp" --strip-components=1
            mv "$jdk.tmp" "$jdk" && rm "$TOOLS/jdk.tar.gz"
        fi
        major="$(jdk_major "$jdk")"
    fi
    echo ">> JDK $major: $jdk"

    # ------------------------------------------------------------ SDK
    local sdk="${ANDROID_SDK_DIR:-${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}}"
    if [[ -n "$sdk" ]]; then
        sdk="$(readlink -f "${sdk/#\~/$HOME}")"
        [[ -d "$sdk" ]] || { echo "Android SDK not found: $sdk"; exit 1; }
        echo ">> Using existing Android SDK: $sdk"
    else
        sdk="$TOOLS/android-sdk"
        echo ">> No Android SDK given (--android-sdk DIR or ANDROID_HOME): vendoring one in tools/android-sdk"
    fi
    local sdkmanager="$sdk/cmdline-tools/latest/bin/sdkmanager"

    local needed=()
    for p in "${ANDROID_PACKAGES[@]}"; do
        [[ -d "$sdk/${p//;//}" ]] || needed+=("$p")
    done
    if ((${#needed[@]})); then
        if [[ ! -x "$sdkmanager" ]]; then
            if [[ "$sdk" != "$TOOLS/android-sdk" ]]; then
                echo "$sdk is missing ${needed[*]} and has no cmdline-tools/latest/bin/sdkmanager to add them."
                exit 1
            fi
            echo ">> Downloading Android command-line tools"
            curl -fL --retry 3 -o "$TOOLS/$CMDLINE_TOOLS_ZIP" "https://dl.google.com/android/repository/$CMDLINE_TOOLS_ZIP"
            echo "$CMDLINE_TOOLS_SHA1  $TOOLS/$CMDLINE_TOOLS_ZIP" | sha1sum -c -
            rm -rf "$TOOLS/cmdline-tools.tmp"
            unzip -q "$TOOLS/$CMDLINE_TOOLS_ZIP" -d "$TOOLS/cmdline-tools.tmp"
            mkdir -p "$sdk/cmdline-tools"
            mv "$TOOLS/cmdline-tools.tmp/cmdline-tools" "$sdk/cmdline-tools/latest"
            rm -rf "$TOOLS/cmdline-tools.tmp" "$TOOLS/$CMDLINE_TOOLS_ZIP"
        fi
        echo ">> Installing Android SDK packages: ${needed[*]} (accept the licences when asked)"
        JAVA_HOME="$jdk" "$sdkmanager" --sdk_root="$sdk" "${needed[@]}"
    else
        echo ">> Android SDK packages already installed"
    fi

    # ------------------------------------------------------------ wire it up
    echo "sdk.dir=$sdk" > "$HERE/android/local.properties"
    cat > "$TOOLS/android-env.sh" <<EOF
# Written by setup.sh; sourced by build.sh for Android builds.
export JAVA_HOME="$jdk"
export ANDROID_HOME="$sdk"
export PATH="\$JAVA_HOME/bin:\$ANDROID_HOME/platform-tools:\$PATH"
EOF
}

if ((WANT_FIRMWARE)); then setup_firmware; fi
if ((WANT_ANDROID)); then setup_android; fi

echo
echo "Done. Next steps:"
if ((WANT_FIRMWARE)); then
    echo "  ./build.sh flash          # compile + flash firmware to the ESP32"
    echo "  ./host/wiimote_tester.py  # run the tester UI on this computer"
fi
if ((WANT_ANDROID)); then
    echo "  ./build.sh apk            # build the Android app (android/app/build/outputs/apk/)"
    echo "  ./build.sh install        # build and install it on a phone connected with adb"
fi
