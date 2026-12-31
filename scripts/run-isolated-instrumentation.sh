#!/usr/bin/env bash
set -euo pipefail

# Fail-closed launcher for emulator-only instrumentation.
# This script intentionally never invokes connectedDebugAndroidTest or any normal
# Lorekeeper package. It does not uninstall or clear application data.

if [[ $# -ne 1 || -z "$1" ]]; then
    echo "Usage: $0 <emulator-serial>" >&2
    exit 2
fi

SERIAL="$1"
PROJECT_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ADB_BIN="${ADB:-adb}"

if ! command -v "$ADB_BIN" >/dev/null 2>&1; then
    echo "ERROR: adb is required." >&2
    exit 1
fi

if [[ "$SERIAL" == *RFGL7300TCB* || "$SERIAL" == *SM-F976B* ]]; then
    echo "ERROR: the known personal Lorekeeper device is prohibited." >&2
    exit 1
fi

if [[ "$($ADB_BIN -s "$SERIAL" get-state 2>/dev/null || true)" != "device" ]]; then
    echo "ERROR: target is not an available adb device: $SERIAL" >&2
    exit 1
fi

QEMU="$($ADB_BIN -s "$SERIAL" shell getprop ro.kernel.qemu 2>/dev/null | tr -d '\r')"
BOOT_QEMU="$($ADB_BIN -s "$SERIAL" shell getprop ro.boot.qemu 2>/dev/null | tr -d '\r')"
HARDWARE="$($ADB_BIN -s "$SERIAL" shell getprop ro.hardware 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')"
MODEL="$($ADB_BIN -s "$SERIAL" shell getprop ro.product.model 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')"

if [[ "$QEMU" != "1" && "$BOOT_QEMU" != "1" && "$HARDWARE" != *goldfish* && "$HARDWARE" != *ranchu* && "$MODEL" != *sdk* && "$MODEL" != *emulator* ]]; then
    echo "ERROR: target does not identify as an Android emulator; refusing instrumentation." >&2
    exit 1
fi

cd "$PROJECT_ROOT"
./gradlew :app:connectedInstrumentationAndroidTest \
    -PallowIsolatedInstrumentation=true \
    -PlorekeeperInstrumentationTarget=emulator \
    -Pandroid.injected.testOnly=true
