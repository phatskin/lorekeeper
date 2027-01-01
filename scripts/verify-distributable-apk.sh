#!/usr/bin/env bash
set -euo pipefail

if [[ $# -ne 6 ]]; then
    echo "Usage: $0 <apk> <expected-package> <expected-feedback-endpoint> <expected-cert-sha256> <expected-version-name> <expected-version-code>" >&2
    exit 2
fi

APK="$1"
EXPECTED_PACKAGE="$2"
EXPECTED_ENDPOINT="$3"
EXPECTED_CERTIFICATE="$4"
EXPECTED_VERSION_NAME="$5"
EXPECTED_VERSION_CODE="$6"

[[ -f "$APK" ]] || { echo "ERROR: APK does not exist: $APK" >&2; exit 1; }
[[ "$EXPECTED_ENDPOINT" == https://* ]] || { echo "ERROR: feedback endpoint must use HTTPS." >&2; exit 1; }
if [[ "$EXPECTED_ENDPOINT" =~ (token|secret|password|private[_-]?key|credential) ]]; then
    echo "ERROR: feedback endpoint contains a credential-like value." >&2
    exit 1
fi
[[ "$EXPECTED_VERSION_CODE" =~ ^[0-9]+$ ]] || { echo "ERROR: expected version code is invalid." >&2; exit 1; }

SDK_ROOT="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
if [[ -z "$SDK_ROOT" && -f "local.properties" ]]; then
    SDK_ROOT="$(awk -F= '$1 == "sdk.dir" {sub(/^[^=]*=/, ""); print; exit}' local.properties)"
    SDK_ROOT="${SDK_ROOT//\\:/:}"
fi
[[ -n "$SDK_ROOT" ]] || { echo "ERROR: Android SDK location is required." >&2; exit 1; }

APKANALYZER="$(find "$SDK_ROOT/cmdline-tools" -path '*/bin/apkanalyzer' -type f -print 2>/dev/null | sort -V | tail -n 1)"
BUILD_TOOLS_DIR="$(find "$SDK_ROOT/build-tools" -mindepth 1 -maxdepth 1 -type d -print | sort -V | tail -n 1)"
APKSIGNER="$BUILD_TOOLS_DIR/apksigner"
[[ -x "$APKANALYZER" && -x "$APKSIGNER" ]] || { echo "ERROR: apkanalyzer and apksigner are required." >&2; exit 1; }

PACKAGE="$($APKANALYZER manifest application-id "$APK")"
VERSION_NAME="$($APKANALYZER manifest version-name "$APK")"
VERSION_CODE="$($APKANALYZER manifest version-code "$APK")"
DEBUGGABLE="$($APKANALYZER manifest debuggable "$APK" | tr '[:upper:]' '[:lower:]')"
[[ "$PACKAGE" == "$EXPECTED_PACKAGE" ]] || { echo "ERROR: unexpected APK package: $PACKAGE" >&2; exit 1; }
[[ "$VERSION_NAME" == "$EXPECTED_VERSION_NAME" ]] || { echo "ERROR: unexpected APK version name: $VERSION_NAME" >&2; exit 1; }
[[ "$VERSION_CODE" == "$EXPECTED_VERSION_CODE" ]] || { echo "ERROR: unexpected APK version code: $VERSION_CODE" >&2; exit 1; }
[[ "$DEBUGGABLE" == "false" ]] || { echo "ERROR: distributable APK is debuggable." >&2; exit 1; }

normalize_fingerprint() {
    printf '%s' "$1" | tr -d '[:space:]:\r' | tr '[:lower:]' '[:upper:]'
}

if ! APKSIGNER_OUTPUT="$("$APKSIGNER" verify --print-certs "$APK" 2>/dev/null)"; then
    echo "ERROR: apksigner could not inspect the APK certificate." >&2
    exit 1
fi
ACTUAL_CERTIFICATE="$(printf '%s\n' "$APKSIGNER_OUTPUT" | awk -F':' '
    /Signer #[0-9]+ certificate SHA-256 digest[[:space:]]*:/ {
        value = $0
        sub(/^.*SHA-256 digest[[:space:]]*:[[:space:]]*/, "", value)
        gsub(/[[:space:]]/, "", value)
        print value
        exit
    }
')"
[[ -n "$ACTUAL_CERTIFICATE" ]] || { echo "ERROR: apksigner output did not contain a certificate SHA-256 fingerprint." >&2; exit 1; }
[[ "$(normalize_fingerprint "$ACTUAL_CERTIFICATE")" == "$(normalize_fingerprint "$EXPECTED_CERTIFICATE")" ]] || {
    echo "ERROR: APK certificate does not match the approved fingerprint." >&2
    exit 1
}

found_endpoint=false
while IFS= read -r dex; do
    # Do not use grep -q here: with pipefail, early exit sends SIGPIPE to strings and
    # creates a false negative even when the endpoint is present in the DEX.
    if unzip -p "$APK" "$dex" | strings | grep -F -- "$EXPECTED_ENDPOINT" >/dev/null; then
        found_endpoint=true
        break
    fi
done < <(unzip -Z1 "$APK" | awk '/^classes[0-9]*\.dex$/')

[[ "$found_endpoint" == true ]] || { echo "ERROR: APK does not contain the configured feedback endpoint." >&2; exit 1; }
"$APKSIGNER" verify "$APK" >/dev/null
echo "Distributable APK preflight passed: package=$PACKAGE version=$VERSION_NAME code=$VERSION_CODE certificate=$ACTUAL_CERTIFICATE"
