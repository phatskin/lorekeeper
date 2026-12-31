#!/usr/bin/env bash

# Lorekeeper launcher asset validator.
# This checks the current Lorekeeper resource layout; it does not inspect or
# recreate any application artwork.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
RES_DIR="$PROJECT_ROOT/app/src/main/res"

errors=0
warnings=0
passed=0

dimensions() {
  local file="$1"
  if command -v sips >/dev/null 2>&1; then
    local width height
    width="$(sips -g pixelWidth "$file" 2>/dev/null | awk '/pixelWidth:/ {print $2}')"
    height="$(sips -g pixelHeight "$file" 2>/dev/null | awk '/pixelHeight:/ {print $2}')"
    printf '%sx%s' "$width" "$height"
  elif command -v identify >/dev/null 2>&1; then
    identify -format '%wx%h' "$file" 2>/dev/null
  else
    printf 'unknown'
  fi
}

check_file() {
  local file="$1"
  local expected="$2"
  if [[ ! -f "$file" ]]; then
    printf '✗ missing %s\n' "${file#$PROJECT_ROOT/}"
    ((errors+=1))
    return
  fi
  local actual
  actual="$(dimensions "$file")"
  if [[ "$actual" == "$expected" || "$actual" == unknown ]]; then
    printf '✓ %s (%s)\n' "${file#$PROJECT_ROOT/}" "$actual"
    ((passed+=1))
  else
    printf '✗ %s is %s; expected %s\n' "${file#$PROJECT_ROOT/}" "$actual" "$expected"
    ((errors+=1))
  fi
}

printf 'Lorekeeper launcher resources\n'
printf '\nAdaptive XML:\n'
for xml in "$RES_DIR/mipmap-anydpi-v26/ic_launcher.xml" "$RES_DIR/mipmap-anydpi-v26/ic_launcher_round.xml"; do
  if [[ ! -f "$xml" ]]; then
    printf '✗ missing %s\n' "${xml#$PROJECT_ROOT/}"
    ((errors+=1))
  elif grep -q '@drawable/ic_lorekeeper_adaptive_foreground' "$xml" && \
       grep -q '@color/ic_launcher_background' "$xml"; then
    printf '✓ %s references Lorekeeper adaptive foreground and background\n' "${xml#$PROJECT_ROOT/}"
    ((passed+=1))
  else
    printf '✗ %s has unexpected launcher references\n' "${xml#$PROJECT_ROOT/}"
    ((errors+=1))
  fi
done

printf '\nAndroid 13 monochrome XML:\n'
for xml in "$RES_DIR/mipmap-anydpi-v33/ic_launcher.xml" "$RES_DIR/mipmap-anydpi-v33/ic_launcher_round.xml"; do
  if [[ ! -f "$xml" ]]; then
    printf '✗ missing %s\n' "${xml#$PROJECT_ROOT/}"
    ((errors+=1))
  elif grep -q '@drawable/ic_lorekeeper_monochrome_foreground' "$xml"; then
    printf '✓ %s references Lorekeeper monochrome foreground\n' "${xml#$PROJECT_ROOT/}"
    ((passed+=1))
  else
    printf '✗ %s is missing the Lorekeeper monochrome foreground\n' "${xml#$PROJECT_ROOT/}"
    ((errors+=1))
  fi
done

printf '\nLorekeeper foreground and splash artwork:\n'
for name in adaptive_foreground monochrome_foreground splash_foreground; do
  check_file "$RES_DIR/drawable-nodpi/ic_lorekeeper_${name}.png" 1080x1080
done

printf '\nLegacy launcher artwork:\n'
for density_size in mdpi:48 hdpi:72 xhdpi:96 xxhdpi:144 xxxhdpi:192; do
  density="${density_size%%:*}"
  size="${density_size##*:}"
  check_file "$RES_DIR/mipmap-${density}/ic_launcher.png" "${size}x${size}"
  check_file "$RES_DIR/mipmap-${density}/ic_launcher_round.png" "${size}x${size}"
done

printf '\nSummary: %s passed, %s warnings, %s errors\n' "$passed" "$warnings" "$errors"
if (( errors > 0 )); then
  exit 1
fi
