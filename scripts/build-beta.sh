#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
APP_DIR="$PROJECT_ROOT/app"
OUTPUT_DIR="$PROJECT_ROOT/distribution/beta"
PUBLIC_APPLICATION_ID="com.phatskin.lorekeeper"
EXPECTED_CERTIFICATE="49:63:0F:40:27:0F:30:30:C1:E5:80:A9:AB:17:0E:5A:56:30:A4:7E:25:05:16:23:0C:6E:CF:8D:7D:46:BB:DB"
FEEDBACK_API_BASE_URL="${FEEDBACK_API_BASE_URL:-}"
INITIAL_PUBLIC_RELEASE="${INITIAL_PUBLIC_RELEASE:-false}"
PREVIOUS_RELEASE_METADATA_FILE="${PREVIOUS_RELEASE_METADATA_FILE:-$PROJECT_ROOT/distribution/previous-release-metadata.json}"

if [[ -z "$FEEDBACK_API_BASE_URL" || "$FEEDBACK_API_BASE_URL" != https://* ]]; then
    echo "ERROR: FEEDBACK_API_BASE_URL must be an approved HTTPS Apps Script endpoint." >&2
    exit 1
fi
if [[ "$FEEDBACK_API_BASE_URL" =~ (token|secret|password|private[_-]?key|credential) ]]; then
    echo "ERROR: FEEDBACK_API_BASE_URL contains a credential-like value." >&2
    exit 1
fi

if [[ -n "$(git -C "$PROJECT_ROOT" status --porcelain)" && "${ALLOW_DIRTY_WORKTREE:-false}" != "true" ]]; then
    echo "ERROR: refusing to build a distributable candidate from a dirty working tree." >&2
    echo "Review or isolate all changes first. Set ALLOW_DIRTY_WORKTREE=true only for a" >&2
    echo "non-publishable diagnostic build; its metadata will mark it non-reproducible." >&2
    exit 1
fi

KEYSTORE_PATH="${KEYSTORE_FILE:-${HOME}/.config/lorekeeper/lorekeeper-distribution.jks}"
KEY_ALIAS="${KEY_ALIAS:-lorekeeper-distribution}"
KEYSTORE_TYPE="${KEYSTORE_TYPE:-PKCS12}"
export KEYSTORE_FILE="$KEYSTORE_PATH"

prompt_secret() {
    local variable_name="$1"
    local prompt_text="$2"
    local value=""
    if [[ -z "${!variable_name:-}" ]]; then
        if [[ ! -t 0 ]]; then
            echo "ERROR: $variable_name is not set and no interactive terminal is available." >&2
            exit 1
        fi
        read -r -s -p "$prompt_text" value
        printf '\n' >&2
        export "$variable_name=$value"
    fi
}

prompt_secret KEYSTORE_PASSWORD "Keystore password: "
prompt_secret KEY_PASSWORD "Key password: "

for required_signing_variable in KEYSTORE_FILE KEYSTORE_PASSWORD KEY_ALIAS KEY_PASSWORD KEYSTORE_TYPE; do
    if [[ -z "${!required_signing_variable:-}" ]]; then
        echo "ERROR: $required_signing_variable is required for distributable signing." >&2
        exit 1
    fi
done

if [[ ! -f "$KEYSTORE_PATH" ]]; then
    echo "ERROR: signing keystore does not exist: $KEYSTORE_PATH" >&2
    exit 1
fi

SDK_ROOT="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
if [[ -z "$SDK_ROOT" && -f "$PROJECT_ROOT/local.properties" ]]; then
    SDK_ROOT="$(awk -F= '$1 == "sdk.dir" {sub(/^[^=]*=/, ""); print; exit}' "$PROJECT_ROOT/local.properties")"
    SDK_ROOT="${SDK_ROOT//\\:/:}"
fi
if [[ -z "$SDK_ROOT" || ! -d "$SDK_ROOT/build-tools" ]]; then
    echo "ERROR: ANDROID_SDK_ROOT or ANDROID_HOME must point to an Android SDK." >&2
    exit 1
fi

BUILD_TOOLS_DIR="$(find "$SDK_ROOT/build-tools" -mindepth 1 -maxdepth 1 -type d -print | sort -V | tail -n 1)"
APKSIGNER="$BUILD_TOOLS_DIR/apksigner"
APKANALYZER="$(find "$SDK_ROOT/cmdline-tools" -path '*/bin/apkanalyzer' -type f -print 2>/dev/null | sort -V | tail -n 1)"
KEYTOOL="$(command -v keytool || true)"
if [[ ! -x "$APKSIGNER" || -z "$APKANALYZER" || ! -x "$APKANALYZER" || -z "$KEYTOOL" ]]; then
    echo "ERROR: apksigner, apkanalyzer, and keytool are required." >&2
    exit 1
fi

export KEYSTORE_FILE="$KEYSTORE_PATH"
export KEY_ALIAS KEYSTORE_TYPE
if ! KEYTOOL_OUTPUT="$(LC_ALL=C LANG=C "$KEYTOOL" -list -v -keystore "$KEYSTORE_PATH" -storetype "$KEYSTORE_TYPE" -alias "$KEY_ALIAS" -storepass:env KEYSTORE_PASSWORD 2>/dev/null)"; then
    echo "ERROR: keytool could not inspect the signing keystore or alias." >&2
    exit 1
fi
CERTIFICATE="$(printf '%s\n' "$KEYTOOL_OUTPUT" | awk -F':' '
    /^[[:space:]]*SHA256[[:space:]]*:/ {
        value = $2
        for (i = 3; i <= NF; i++) value = value ":" $i
        gsub(/[[:space:]]/, "", value)
        print value
        exit
    }
')"
if [[ -z "$CERTIFICATE" ]]; then
    echo "ERROR: keytool output did not contain a SHA-256 certificate fingerprint." >&2
    exit 1
fi
normalize_fingerprint() {
    printf '%s' "$1" | tr -d '[:space:]:\r' | tr '[:lower:]' '[:upper:]'
}
NORMALIZED_CERTIFICATE="$(normalize_fingerprint "$CERTIFICATE")"
NORMALIZED_EXPECTED="$(normalize_fingerprint "$EXPECTED_CERTIFICATE")"
if [[ "$NORMALIZED_CERTIFICATE" != "$NORMALIZED_EXPECTED" ]]; then
    echo "ERROR: keystore certificate does not match the approved Lorekeeper fingerprint." >&2
    exit 1
fi

BASE_VERSION_CODE="$(sed -n 's/.*versionCode = \([0-9][0-9]*\).*/\1/p' "$APP_DIR/build.gradle.kts" | head -n 1)"
BASE_VERSION_NAME="$(sed -n 's/.*versionName = "\([^"]*\)".*/\1/p' "$APP_DIR/build.gradle.kts" | head -n 1)"
if [[ -z "$BASE_VERSION_CODE" || -z "$BASE_VERSION_NAME" ]]; then
    echo "ERROR: could not read versionCode/versionName from app/build.gradle.kts." >&2
    exit 1
fi

if [[ -f "$PREVIOUS_RELEASE_METADATA_FILE" ]]; then
    PREVIOUS_VERSION_CODE="$(sed -n 's/.*"versionCode"[[:space:]]*:[[:space:]]*\([0-9][0-9]*\).*/\1/p' "$PREVIOUS_RELEASE_METADATA_FILE" | head -n 1)"
    [[ -n "$PREVIOUS_VERSION_CODE" ]] || { echo "ERROR: previous release metadata has no versionCode." >&2; exit 1; }
    (( BASE_VERSION_CODE > PREVIOUS_VERSION_CODE )) || {
        echo "ERROR: versionCode $BASE_VERSION_CODE is not greater than previous versionCode $PREVIOUS_VERSION_CODE." >&2
        exit 1
    }
elif [[ "$INITIAL_PUBLIC_RELEASE" != "true" ]]; then
    echo "ERROR: previous release metadata is unavailable." >&2
    echo "Set INITIAL_PUBLIC_RELEASE=true only for the first public Lorekeeper release." >&2
    exit 1
fi

echo "Building signed Lorekeeper beta APK (version $BASE_VERSION_NAME, code $BASE_VERSION_CODE)..."
cd "$PROJECT_ROOT"
./gradlew :app:assembleBeta \
    -PdistributionApplicationId="$PUBLIC_APPLICATION_ID" \
    -PfeedbackApiBaseUrl="$FEEDBACK_API_BASE_URL" \
    --no-daemon --max-workers=2 --console=plain

BUILT_APK="$APP_DIR/build/outputs/apk/beta/app-beta.apk"
if [[ ! -f "$BUILT_APK" ]]; then
    echo "ERROR: expected beta APK was not produced: $BUILT_APK" >&2
    exit 1
fi

EXPECTED_VERSION_NAME="$BASE_VERSION_NAME"
"$PROJECT_ROOT/scripts/verify-distributable-apk.sh" \
    "$BUILT_APK" \
    "$PUBLIC_APPLICATION_ID" \
    "$FEEDBACK_API_BASE_URL" \
    "$EXPECTED_CERTIFICATE" \
    "$EXPECTED_VERSION_NAME" \
    "$BASE_VERSION_CODE"

mkdir -p "$OUTPUT_DIR"
FINAL_APK="$OUTPUT_DIR/Lorekeeper-${BASE_VERSION_NAME}-beta.apk"
CHECKSUM_FILE="$FINAL_APK.sha256"
METADATA_FILE="${FINAL_APK%.apk}.json"
cp "$BUILT_APK" "$FINAL_APK"
(cd "$OUTPUT_DIR" && shasum -a 256 "$(basename "$FINAL_APK")" > "$(basename "$CHECKSUM_FILE")")

APK_SHA256="$(awk '{print $1}' "$CHECKSUM_FILE")"
APK_SIZE="$(wc -c < "$FINAL_APK" | tr -d ' ')"
MIN_SDK="$($APKANALYZER manifest min-sdk "$FINAL_APK")"
SOURCE_REVISION="$(git rev-parse HEAD)"
DIRTY_WORKTREE=false
[[ -n "$(git -C "$PROJECT_ROOT" status --porcelain)" ]] && DIRTY_WORKTREE=true
BUILD_TIMESTAMP="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
REPRODUCIBLE=true
[[ "$DIRTY_WORKTREE" == true ]] && REPRODUCIBLE=false

printf '%s\n' \
    '{' \
    "  \"version\": \"$BASE_VERSION_NAME\"," \
    "  \"versionCode\": $BASE_VERSION_CODE," \
    '  "releaseChannel": "BETA",' \
    "  \"packageId\": \"$PUBLIC_APPLICATION_ID\"," \
    "  \"apkFilename\": \"$(basename "$FINAL_APK")\"," \
    "  \"apkSizeBytes\": $APK_SIZE," \
    "  \"apkSha256\": \"$APK_SHA256\"," \
    "  \"signingCertificateSha256\": \"$EXPECTED_CERTIFICATE\"," \
    "  \"minSupportedAndroid\": $MIN_SDK," \
    "  \"buildTimestamp\": \"$BUILD_TIMESTAMP\"," \
    "  \"sourceRevision\": \"$SOURCE_REVISION\"," \
    "  \"dirtyWorkingTree\": $DIRTY_WORKTREE," \
    "  \"reproducible\": $REPRODUCIBLE" \
    '}' > "$METADATA_FILE"

echo "Beta APK: $FINAL_APK"
echo "SHA-256: $APK_SHA256"
echo "Metadata: $METADATA_FILE"
