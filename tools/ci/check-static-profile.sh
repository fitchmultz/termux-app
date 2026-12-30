#!/usr/bin/env bash
set -euo pipefail

# Pure static verification for Termux Fold (no Gradle, Android SDK, or NDK).
# Validates Fold profile properties in gradle.properties, the bootstrap lock checksum,
# and tools/bootstrap unit tests.
#
# Usage:
#   tools/ci/check-static-profile.sh [--print-env] [--skip-bootstrap-tests] [--repo <dir>]

PRINT_ENV=0
SKIP_BOOTSTRAP_TESTS=0
REPO_SET=0
REPO_ROOT=""

while [ "$#" -gt 0 ]; do
  case "$1" in
    --print-env) PRINT_ENV=1 ;;
    --skip-bootstrap-tests) SKIP_BOOTSTRAP_TESTS=1 ;;
    --repo)
      shift
      [ -n "${1:-}" ] || { echo "--repo requires a directory path" >&2; exit 2; }
      REPO_SET=1
      REPO_ROOT="$1"
      ;;
    -h|--help)
      sed -n '4,10p' "$0"
      exit 0
      ;;
    *)
      echo "Unknown option: $1" >&2
      exit 2
      ;;
  esac
  shift
done

if [ "$REPO_SET" -eq 0 ]; then
  if [ -f "$PWD/gradle.properties" ]; then
    REPO_ROOT="$PWD"
  else
    REPO_ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
  fi
fi

# Prefer Homebrew GNU tools on macOS so bootstrap unit tests match Linux ar/tar/sed.
for dir in \
  /opt/homebrew/opt/binutils/bin \
  /opt/homebrew/opt/gnu-tar/libexec/gnubin \
  /opt/homebrew/opt/gnu-sed/libexec/gnubin; do
  if [ -d "$dir" ]; then
    export PATH="$dir:$PATH"
  fi
done

env_output="$(python3 -I - "$REPO_ROOT" <<'PY'
import json
import pathlib
import re
import sys

repo = pathlib.Path(sys.argv[1]).resolve()


def require(condition, message):
    if not condition:
        raise SystemExit(f"check-static-profile: {message}")


props_path = repo / "gradle.properties"
require(props_path.is_file(), f"Missing {props_path}")

props = {}
for raw_line in props_path.read_text(encoding="utf-8").splitlines():
    line = raw_line.strip()
    if not line or line.startswith("#") or line.startswith("!"):
        continue
    require("=" in line, f"Malformed gradle.properties line: {raw_line!r}")
    key, value = (part.strip() for part in line.split("=", 1))
    require(bool(key), f"Empty gradle.properties key: {raw_line!r}")
    require(key not in props, f"Duplicate gradle.properties key: {key}")
    props[key] = value


def get_prop(name):
    value = props.get(name, "")
    require(bool(value), f"Missing property {name} in gradle.properties")
    return value


version_name = get_prop("foldVersionName")
version_code = get_prop("foldVersionCode")
application_label = get_prop("foldApplicationLabel")
package_variant = get_prop("foldPackageVariant")
supported_abis = [item.strip() for item in get_prop("foldSupportedAbis").split(",") if item.strip()]

require(
    re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+-fold\.[1-9][0-9]*", version_name) is not None,
    f"Invalid foldVersionName: {version_name!r}",
)
require(
    re.fullmatch(r"[1-9][0-9]{0,9}", version_code) is not None
    and 1 <= int(version_code) <= 2_147_483_647,
    f"Invalid foldVersionCode: {version_code!r}",
)
require(
    application_label == "Termux Fold",
    f"Unexpected foldApplicationLabel: {application_label!r}",
)
require(
    package_variant == "apt-android-7",
    f"Unexpected foldPackageVariant: {package_variant!r}",
)
require(
    supported_abis == ["arm64-v8a"],
    f"Unexpected foldSupportedAbis: {supported_abis!r}",
)

require(get_prop("foldEmbedBootstrap") == "false", "Default APK must be thin")

for key in ("minSdkVersion", "targetSdkVersion"):
    require(get_prop(key) == "28", f"Unexpected {key}: expected '28'")
for key, minimum in (("compileSdkVersion", 1), ("compileSdkMinorVersion", 0)):
    actual = get_prop(key)
    require(
        re.fullmatch(r"0|[1-9][0-9]{0,9}", actual) is not None
        and minimum <= int(actual) <= 2_147_483_647,
        f"Invalid {key}: {actual!r}",
    )
for key in ("buildToolsVersion", "ndkVersion"):
    actual = get_prop(key)
    require(
        re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", actual) is not None,
        f"Invalid {key}: {actual!r}",
    )


def is_sha256(value):
    return isinstance(value, str) and re.fullmatch(r"[0-9a-f]{64}", value) is not None


lock_path = repo / "tools/bootstrap/bootstrap.lock.json"
try:
    lock = json.loads(lock_path.read_text(encoding="utf-8"))
except (OSError, ValueError) as error:
    raise SystemExit(f"check-static-profile: Cannot read {lock_path}: {error}") from None
require(isinstance(lock, dict), "Bootstrap lock must be a JSON object")
require(type(lock.get("schema")) is int and lock["schema"] == 1, "Invalid bootstrap lock schema")
for field in ("profile_sha256", "archive_sha256"):
    require(is_sha256(lock.get(field)), f"Invalid bootstrap {field}")
provenance = lock.get("provenance")
require(isinstance(provenance, dict), "Bootstrap lock provenance must be an object")
for field in ("repository", "date", "signer"):
    value = provenance.get(field)
    require(isinstance(value, str) and value.strip(), f"Invalid bootstrap provenance {field}")
for field in ("inrelease_sha256", "index_sha256"):
    require(is_sha256(provenance.get(field)), f"Invalid bootstrap provenance {field}")
packages = lock.get("packages")
require(isinstance(packages, list) and packages, "Bootstrap lock packages must be a nonempty list")
for index, package in enumerate(packages):
    label = f"bootstrap packages[{index}]"
    require(isinstance(package, dict), f"Invalid {label}: expected an object")
    for field in ("Package", "Version", "Architecture", "Filename", "Size"):
        value = package.get(field)
        require(isinstance(value, str) and value.strip(), f"Invalid {label}.{field}")
    require(is_sha256(package.get("SHA256")), f"Invalid {label}.SHA256")

print(f"versionName={version_name}")
print(f"versionCode={version_code}")
print(f"applicationLabel={application_label}")
print(f"packageVariant={package_variant}")
print(f"supportedAbis={','.join(supported_abis)}")
PY
)"

if [ "$SKIP_BOOTSTRAP_TESTS" -eq 0 ] && [ -d "$REPO_ROOT/tools/bootstrap" ]; then
  if [ "$PRINT_ENV" -eq 1 ]; then
    (cd "$REPO_ROOT" && python3 -B -m unittest discover -s tools/bootstrap -p 'test_*.py') >&2
  else
    (cd "$REPO_ROOT" && python3 -B -m unittest discover -s tools/bootstrap -p 'test_*.py')
  fi
fi

if [ "$PRINT_ENV" -eq 1 ]; then
  printf '%s\n' "$env_output"
else
  printf 'Static profile verified: %s\n' "$(printf '%s\n' "$env_output" | paste -sd ' ' -)"
fi
