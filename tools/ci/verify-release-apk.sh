#!/usr/bin/env bash
set -euo pipefail

# Canonical unsigned release APK verifier for Termux Fold (Fold 8 / Android 17).
#
# Usage:
#   tools/ci/verify-release-apk.sh [--embedded-bootstrap] [--bootstrap-lock <path>] <apk> <version_name> <version_code>

EMBEDDED=0
BOOTSTRAP_LOCK=""
while [ "$#" -gt 0 ]; do
  case "$1" in
    --embedded-bootstrap) EMBEDDED=1 ;;
    --bootstrap-lock)
      shift
      [ -n "${1:-}" ] || { echo "--bootstrap-lock requires a path" >&2; exit 2; }
      BOOTSTRAP_LOCK="$1"
      ;;
    *) break ;;
  esac
  shift
done

if [ "$#" -ne 3 ]; then
  echo "Usage: $0 [--embedded-bootstrap] [--bootstrap-lock <path>] <apk> <version_name> <version_code>" >&2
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
if [ -z "$ZIPALIGN" ]; then
  echo "zipalign not found under ANDROID_HOME/build-tools or PATH" >&2
  exit 1
fi

badging="$("$AAPT" dump badging "$APK")"
package_header="$(grep '^package: ' <<<"$badging" || true)"
expected_package="package: name='com.termux' versionCode='$VERSION_CODE' versionName='$VERSION_NAME'"
if [[ "$package_header" != "$expected_package" && "$package_header" != "$expected_package "* ]]; then
  echo "APK badging package/version mismatch (expected com.termux versionCode=$VERSION_CODE versionName=$VERSION_NAME)" >&2
  exit 1
fi
grep -Fxq "application-label:'Termux Fold'" <<<"$badging" || {
  echo "APK badging application-label mismatch (expected 'Termux Fold')" >&2
  exit 1
}
grep -Fxq "targetSdkVersion:'28'" <<<"$badging" || {
  echo "APK badging targetSdkVersion mismatch (expected '28')" >&2
  exit 1
}
grep -Fxq "sdkVersion:'28'" <<<"$badging" || {
  echo "APK badging sdkVersion mismatch (expected '28')" >&2
  exit 1
}
if grep -Eq '^application-debuggable([[:space:]]|$)' <<<"$badging"; then
  echo "Release APK must not be application-debuggable" >&2
  exit 1
fi
grep -Fxq "native-code: 'arm64-v8a'" <<<"$badging" || {
  echo "APK badging native-code mismatch (expected 'arm64-v8a')" >&2
  exit 1
}

apk_entries="$(unzip -Z1 "$APK")"
packaged_abis="$(awk -F/ '$1 == "lib" && $2 != "" {print $2}' <<<"$apk_entries" | sort -u)"
if [ "$packaged_abis" != 'arm64-v8a' ]; then
  echo "APK packaged ABIs mismatch: expected only 'arm64-v8a', got: $packaged_abis" >&2
  exit 1
fi

if [ "$EMBEDDED" -eq 1 ] && [ -z "$BOOTSTRAP_LOCK" ]; then
  BOOTSTRAP_LOCK="$(dirname "$0")/../bootstrap/bootstrap.lock.json"
  if [ ! -f "$BOOTSTRAP_LOCK" ]; then
    BOOTSTRAP_LOCK="$PWD/tools/bootstrap/bootstrap.lock.json"
  fi
fi

python3 -I - "$APK" "$EMBEDDED" "$BOOTSTRAP_LOCK" <<'PY'
import hashlib
import json
import re
import struct
import sys
import zipfile

ELF_HEADER = struct.Struct("<16sHHIQQQIHHHHHH")
PROGRAM_HEADER = struct.Struct("<IIQQQQQQ")
PAGE = 0x4000
REQUIRED = {"lib/arm64-v8a/libtermux.so", "lib/arm64-v8a/liblocal-socket.so"}


def verify_libraries(apk):
    found = set()
    for entry in apk.infolist():
        name = entry.filename
        if not re.fullmatch(r"lib/arm64-v8a/[^/]+\.so", name):
            continue
        if name in found or entry.compress_type != zipfile.ZIP_STORED:
            raise ValueError(f"Expected one uncompressed {name}")
        found.add(name)
        with apk.open(entry) as library:
            header = library.read(ELF_HEADER.size)
            if len(header) != ELF_HEADER.size:
                raise ValueError(f"{name} has a truncated ELF header")
            ident, _, machine, _, _, phoff, _, _, _, phsize, phnum, *_ = ELF_HEADER.unpack(header)
            if not ident.startswith(b"\x7fELF\x02\x01") or machine != 183:
                raise ValueError(f"{name} is not ELF64 little-endian AArch64")
            if phsize != PROGRAM_HEADER.size or phoff + phnum * phsize > entry.file_size:
                raise ValueError(f"{name} has an invalid ELF program header table")
            library.seek(phoff)
            load_segments = 0
            for _ in range(phnum):
                kind, _, offset, vaddr, _, _, _, align = PROGRAM_HEADER.unpack(library.read(phsize))
                if kind != 1:  # PT_LOAD
                    continue
                load_segments += 1
                if align < PAGE or offset % PAGE != vaddr % PAGE:
                    raise ValueError(f"{name} has a PT_LOAD segment that is not 16 KiB aligned")
            if not load_segments:
                raise ValueError(f"{name} has no ELF PT_LOAD segments")
    if missing := REQUIRED - found:
        raise ValueError(f"APK is missing required native libraries: {', '.join(sorted(missing))}")


def verify_bootstrap(apk, lock_path):
    try:
        with open(lock_path, encoding="utf-8") as lock_file:
            lock = json.load(lock_file)
    except (OSError, ValueError) as error:
        raise ValueError(f"Cannot read bootstrap lock {lock_path}: {error}") from error
    expected = lock.get("archive_sha256") if isinstance(lock, dict) else None
    if not isinstance(expected, str) or not re.fullmatch(r"[0-9a-fA-F]{64}", expected):
        raise ValueError(f"Invalid archive_sha256 in {lock_path}: expected 64 hexadecimal digits")
    name = "assets/bootstrap-aarch64.zip"
    if apk.namelist().count(name) != 1 or apk.getinfo(name).compress_type != zipfile.ZIP_STORED:
        raise ValueError(f"Expected one uncompressed {name}")
    with apk.open(name) as archive:
        if hashlib.file_digest(archive, "sha256").hexdigest() != expected.lower():
            raise ValueError(f"{name} differs from the locked recovery archive")


try:
    with zipfile.ZipFile(sys.argv[1]) as apk:
        verify_libraries(apk)
        if sys.argv[2] == "1":
            verify_bootstrap(apk, sys.argv[3])
except (OSError, ValueError, struct.error, zipfile.BadZipFile) as error:
    sys.exit(f"verify-release-apk: {error}")
PY

if [ "$EMBEDDED" -eq 0 ]; then
  if grep -Fxq 'assets/bootstrap-aarch64.zip' <<<"$apk_entries"; then
    echo "Thin APK unexpectedly contains assets/bootstrap-aarch64.zip" >&2
    exit 1
  fi
  if [ "$(wc -c < "$APK")" -ge 6000000 ]; then
    echo "Thin APK must be under 6,000,000 bytes" >&2
    exit 1
  fi
fi

"$ZIPALIGN" -c -P 16 4 "$APK" >/dev/null || {
  echo "APK failed 16 KiB zipalign check (-c -P 16 4)" >&2
  exit 1
}

"$APKSIGNER" --version >/dev/null || {
  echo "apksigner failed to execute" >&2
  exit 1
}

if grep -Eiq '^META-INF/([^/]+\.(RSA|DSA|EC|SF)|MANIFEST\.MF|SIG-[^/]+)$' <<<"$apk_entries"; then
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
