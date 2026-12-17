#!/usr/bin/env bash
set -euo pipefail

# Canonical unsigned release APK verifier for Termux Fold (Fold 8 / Android 17).
#
# Usage:
#   tools/ci/verify-release-apk.sh [--embedded-bootstrap] <apk> <version_name> <version_code>

EMBEDDED=0
if [ "${1:-}" = "--embedded-bootstrap" ]; then
  EMBEDDED=1
  shift
fi

if [ "$#" -ne 3 ]; then
  echo "Usage: $0 [--embedded-bootstrap] <apk> <version_name> <version_code>" >&2
  exit 2
fi

APK="$1"
VERSION_NAME="$2"
VERSION_CODE="$3"

if [ ! -f "$APK" ]; then
  echo "APK not found: $APK" >&2
  exit 1
fi

BUILD_TOOLS="${ANDROID_BUILD_TOOLS:-}"
if [ -z "$BUILD_TOOLS" ] && [ -n "${ANDROID_HOME:-}" ]; then
  if [ -d "$ANDROID_HOME/build-tools/37.0.0" ]; then
    BUILD_TOOLS="$ANDROID_HOME/build-tools/37.0.0"
  elif [ -d "$ANDROID_HOME/build-tools" ]; then
    latest_bt="$(find "$ANDROID_HOME/build-tools" -mindepth 1 -maxdepth 1 -type d -exec basename {} \; | sort -V | tail -n 1)"
    if [ -n "$latest_bt" ]; then
      BUILD_TOOLS="$ANDROID_HOME/build-tools/$latest_bt"
    fi
  fi
fi

resolve_tool() {
  local name="$1"
  if [ -n "$BUILD_TOOLS" ] && [ -x "$BUILD_TOOLS/$name" ]; then
    printf '%s\n' "$BUILD_TOOLS/$name"
    return 0
  fi
  if command -v "$name" >/dev/null 2>&1; then
    command -v "$name"
    return 0
  fi
  return 1
}

AAPT="$(resolve_tool aapt || true)"
APKSIGNER="$(resolve_tool apksigner || true)"
ZIPALIGN="$(resolve_tool zipalign || true)"

if [ -z "$AAPT" ]; then
  echo "aapt not found under ANDROID_HOME/build-tools or PATH" >&2
  exit 1
fi
if [ -z "$APKSIGNER" ]; then
  echo "apksigner not found under ANDROID_HOME/build-tools or PATH" >&2
  exit 1
fi

badging="$("$AAPT" dump badging "$APK")"
grep -Fq "package: name='com.termux' versionCode='$VERSION_CODE' versionName='$VERSION_NAME'" <<<"$badging" || {
  echo "APK badging package/version mismatch (expected com.termux versionCode=$VERSION_CODE versionName=$VERSION_NAME)" >&2
  exit 1
}
grep -Fxq "application-label:'Termux Fold'" <<<"$badging" || {
  echo "APK badging application-label mismatch (expected 'Termux Fold')" >&2
  exit 1
}
grep -Fxq "sdkVersion:'28'" <<<"$badging" || {
  echo "APK badging sdkVersion mismatch (expected '28')" >&2
  exit 1
}
grep -Fxq "targetSdkVersion:'28'" <<<"$badging" || {
  echo "APK badging targetSdkVersion mismatch (expected '28')" >&2
  exit 1
}
grep -Fxq "native-code: 'arm64-v8a'" <<<"$badging" || {
  echo "APK badging native-code mismatch (expected 'arm64-v8a')" >&2
  exit 1
}

apk_entries="$(unzip -Z1 "$APK")"
packaged_abis="$(awk -F/ '/^lib\// {print $2}' <<<"$apk_entries" | sort -u)"
if [ "$packaged_abis" != 'arm64-v8a' ]; then
  echo "APK packaged ABIs mismatch: expected only 'arm64-v8a', got: $packaged_abis" >&2
  exit 1
fi

if [ "$EMBEDDED" -eq 1 ]; then
  python3 -I - "$APK" "$(dirname "$0")/../bootstrap/bootstrap.lock.json" <<'PY'
import hashlib
import json
import sys
import zipfile

with open(sys.argv[2]) as lock:
    expected = json.load(lock)["archive_sha256"]
with zipfile.ZipFile(sys.argv[1]) as apk:
    name = "assets/bootstrap-aarch64.zip"
    if apk.namelist().count(name) != 1 or apk.getinfo(name).compress_type != zipfile.ZIP_STORED:
        sys.exit(f"Expected one uncompressed {name}")
    with apk.open(name) as archive:
        if hashlib.file_digest(archive, "sha256").hexdigest() != expected:
            sys.exit(f"{name} differs from the locked recovery archive")
PY
else
  if grep -Fxq 'assets/bootstrap-aarch64.zip' <<<"$apk_entries"; then
    echo "Thin APK unexpectedly contains assets/bootstrap-aarch64.zip" >&2
    exit 1
  fi
  if [ "$(wc -c < "$APK")" -ge 6000000 ]; then
    echo "Thin APK must be under 6,000,000 bytes" >&2
    exit 1
  fi
fi
if grep -Fxq 'lib/arm64-v8a/libtermux-bootstrap.so' <<<"$apk_entries"; then
  echo "APK unexpectedly contains legacy lib/arm64-v8a/libtermux-bootstrap.so" >&2
  exit 1
fi
for required_so in lib/arm64-v8a/libtermux.so lib/arm64-v8a/liblocal-socket.so; do
  if ! grep -Fxq "$required_so" <<<"$apk_entries"; then
    echo "APK is missing required native library: $required_so" >&2
    exit 1
  fi
done

if [ -n "$ZIPALIGN" ]; then
  "$ZIPALIGN" -c -P 16 4 "$APK" >/dev/null || {
    echo "APK failed 16 KiB zipalign check (-c -P 16 4)" >&2
    exit 1
  }
elif [ -n "${CI:-}" ]; then
  echo "zipalign not found in CI environment" >&2
  exit 1
else
  echo "Warning: zipalign not found; skipping 16 KiB alignment check" >&2
fi

"$APKSIGNER" --version >/dev/null || {
  echo "apksigner failed to execute" >&2
  exit 1
}

if grep -Eq '^META-INF/(.+\.(RSA|DSA|EC|SF)|MANIFEST\.MF)$' <<<"$apk_entries"; then
  echo "Release APK unexpectedly contains JAR signature entries under META-INF/" >&2
  exit 1
fi

set +e
verify_out="$("$APKSIGNER" verify "$APK" 2>&1)"
verify_status=$?
set -e
if [ "$verify_status" -eq 0 ]; then
  echo "Release APK unexpectedly contains a signing certificate" >&2
  exit 1
fi
if ! grep -Fq 'DOES NOT VERIFY' <<<"$verify_out" || ! grep -Eiq 'Missing META-INF/MANIFEST\.MF|No JAR signatures' <<<"$verify_out"; then
  echo "apksigner verify failed unexpectedly (expected unsigned APK):" >&2
  printf '%s\n' "$verify_out" >&2
  exit 1
fi

if command -v sha256sum >/dev/null 2>&1; then
  sha256sum "$APK"
else
  shasum -a 256 "$APK"
fi
