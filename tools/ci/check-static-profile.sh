#!/usr/bin/env bash
set -euo pipefail

# Pure static verification for Termux Fold (no Gradle, Android SDK, or NDK).
# Validates root build.gradle foldProfile, FOLD_PROFILE.md literal parity,
# pinned gradle-wrapper.jar SHA-256, and tools/bootstrap unit tests.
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
  if [ -f "$PWD/build.gradle" ]; then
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

PINNED_WRAPPER_SHA256='621008afc4f5d59357fcf06ffa644dd5aade5e091bdc363742710445f73cdaf8'

env_output="$(python3 -I - "$REPO_ROOT" "$PINNED_WRAPPER_SHA256" <<'PY'
import hashlib
import pathlib
import re
import sys

repo = pathlib.Path(sys.argv[1]).resolve()
expected_wrapper_sha256 = sys.argv[2]


def require(condition, message):
    if not condition:
        raise SystemExit(f"check-static-profile: {message}")


def sha256_file(path):
    h = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


build_gradle_path = repo / "build.gradle"
require(build_gradle_path.is_file(), f"Missing {build_gradle_path}")
build_gradle = build_gradle_path.read_text(encoding="utf-8")

start_match = re.search(r"ext\.foldProfile\s*=\s*\[", build_gradle)
require(start_match is not None, "Could not locate ext.foldProfile block in build.gradle")
depth = 0
body_start = start_match.end()
body_end = None
for idx in range(start_match.end() - 1, len(build_gradle)):
    ch = build_gradle[idx]
    if ch == "[":
        depth += 1
    elif ch == "]":
        depth -= 1
        if depth == 0:
            body_end = idx
            break
require(body_end is not None, "Unterminated ext.foldProfile block in build.gradle")
body = build_gradle[body_start:body_end]


def extract_str(field):
    m = re.search(rf'\b{field}\s*:\s*"([^"\n]+)"', body)
    require(m is not None, f"Missing string field foldProfile.{field} in build.gradle")
    return m.group(1)


version_name = extract_str("versionName")
application_label = extract_str("applicationLabel")
package_variant = extract_str("packageVariant")

vc_match = re.search(r"\bversionCode\s*:\s*([0-9]+)\b", body)
require(vc_match is not None, "Missing integer field foldProfile.versionCode in build.gradle")
version_code = vc_match.group(1)

abis_match = re.search(r"\bsupportedAbis\s*:\s*\[([^\]]*)\]", body, re.DOTALL)
require(abis_match is not None, "Missing list field foldProfile.supportedAbis in build.gradle")
supported_abis = re.findall(r'"([^"\n]+)"', abis_match.group(1))

require(
    re.fullmatch(r"0\.119\.0-fold\.[1-9][0-9]*", version_name) is not None,
    f"Invalid versionName: {version_name!r}",
)
require(
    re.fullmatch(r"[1-9][0-9]*", version_code) is not None,
    f"Invalid versionCode: {version_code!r}",
)
require(
    application_label == "Termux Fold",
    f"Unexpected applicationLabel: {application_label!r}",
)
require(
    package_variant == "apt-android-7",
    f"Unexpected packageVariant: {package_variant!r}",
)
require(
    supported_abis == ["arm64-v8a"],
    f"Unexpected supportedAbis: {supported_abis!r}",
)

fold_profile_path = repo / "FOLD_PROFILE.md"
require(fold_profile_path.is_file(), f"Missing {fold_profile_path}")
fold_profile_text = fold_profile_path.read_text(encoding="utf-8")
expected_profile_phrase = f"version `{version_name}` with monotonic version code `{version_code}`"
require(
    expected_profile_phrase in fold_profile_text,
    f"FOLD_PROFILE.md missing literal parity string: {expected_profile_phrase}",
)

wrapper_path = repo / "gradle/wrapper/gradle-wrapper.jar"
require(wrapper_path.is_file(), f"Missing {wrapper_path}")
wrapper_sha256 = sha256_file(wrapper_path)
require(
    wrapper_sha256 == expected_wrapper_sha256,
    f"gradle-wrapper.jar SHA-256 mismatch: expected {expected_wrapper_sha256}, got {wrapper_sha256}",
)

lock_path = repo / "tools/bootstrap/bootstrap.lock.json"
bootstrap_lock_sha256 = sha256_file(lock_path) if lock_path.is_file() else ""

print(f"versionName={version_name}")
print(f"versionCode={version_code}")
print(f"applicationLabel={application_label}")
print(f"packageVariant={package_variant}")
print(f"supportedAbis={','.join(supported_abis)}")
print(f"wrapperSha256={wrapper_sha256}")
print(f"bootstrapLockSha256={bootstrap_lock_sha256}")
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
