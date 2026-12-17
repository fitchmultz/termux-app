#!/usr/bin/env bash
set -euo pipefail

# Pure static verification for Termux Fold (no Gradle, Android SDK, or NDK).
# Validates Fold profile properties in gradle.properties, FOLD_PROFILE.md literal parity,
# and tools/bootstrap unit tests.
#
# Usage:
#   tools/ci/check-static-profile.sh [--print-env] [--skip-bootstrap-tests] [--repo <dir>]

PRINT_ENV=0
SKIP_BOOTSTRAP_TESTS=0
REPO_ROOT=""

while [ "$#" -gt 0 ]; do
  case "$1" in
    --print-env) PRINT_ENV=1 ;;
    --skip-bootstrap-tests) SKIP_BOOTSTRAP_TESTS=1 ;;
    --repo)
      shift
      [ "$#" -gt 0 ] || { echo "--repo requires a directory path" >&2; exit 2; }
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

if [ -z "$REPO_ROOT" ]; then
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
    key, value = line.split("=", 1)
    props[key.strip()] = value.strip()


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
    re.fullmatch(r"0\.119\.0-fold\.[1-9][0-9]*", version_name) is not None,
    f"Invalid foldVersionName: {version_name!r}",
)
require(
    re.fullmatch(r"[1-9][0-9]*", version_code) is not None,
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
lock = json.loads((repo / "tools/bootstrap/bootstrap.lock.json").read_text())
require(re.fullmatch(r"[0-9a-f]{64}", lock.get("archive_sha256", "")), "Invalid bootstrap archive_sha256")

fold_profile_path = repo / "FOLD_PROFILE.md"
require(fold_profile_path.is_file(), f"Missing {fold_profile_path}")
fold_profile_text = fold_profile_path.read_text(encoding="utf-8")
expected_profile_phrase = f"version `{version_name}` with monotonic version code `{version_code}`"
require(
    expected_profile_phrase in fold_profile_text,
    f"FOLD_PROFILE.md missing literal parity string: {expected_profile_phrase}",
)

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
