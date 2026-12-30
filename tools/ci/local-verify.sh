#!/usr/bin/env bash
set -euo pipefail

# Fast local verification for Termux Fold on macOS (Apple Silicon) and Linux.
# Usage:
#   tools/ci/local-verify.sh                     # full local gate (fails closed if Linux C/JNI harnesses cannot run)
#   tools/ci/local-verify.sh --host-only         # non-native host checks only (skips Linux-only C/JNI harnesses explicitly)
#   tools/ci/local-verify.sh --apk               # also assemble thin debug APK
#   tools/ci/local-verify.sh --release           # also assemble and verify thin unsigned release APK
#   tools/ci/local-verify.sh --rebuild-bootstrap # regenerate the standalone recovery archive

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$ROOT"

BUILD_DEBUG_APK=0
BUILD_RELEASE_APK=0
REBUILD_BOOTSTRAP=0
HOST_ONLY=0
GRADLE_ARGS=()

while [ "$#" -gt 0 ]; do
  case "$1" in
    --apk) BUILD_DEBUG_APK=1 ;;
    --release) BUILD_RELEASE_APK=1 ;;
    --rebuild-bootstrap) REBUILD_BOOTSTRAP=1 ;;
    --host-only) HOST_ONLY=1 ;;
    --) shift; GRADLE_ARGS+=("$@"); break ;;
    -h|--help)
      sed -n '4,10p' "$0"
      exit 0
      ;;
    *) GRADLE_ARGS+=("$1") ;;
  esac
  shift
done

if [ "$HOST_ONLY" -ne 1 ] && [ "$(uname -s)" != "Linux" ]; then
  echo "Required Linux C/JNI harnesses cannot run on $(uname -s). Run on Linux, dispatch run_tests.yml, or pass --host-only to run non-native host checks only." >&2
  exit 1
fi

TMP_FILES=()
CHILD_PID=""
cleanup() {
  trap - EXIT HUP INT TERM
  if [ -n "$CHILD_PID" ]; then
    kill "$CHILD_PID" 2>/dev/null || true
    wait "$CHILD_PID" 2>/dev/null || true
    CHILD_PID=""
  fi
  local f
  for f in ${TMP_FILES[@]+"${TMP_FILES[@]}"}; do
    rm -f -- "$f"
  done
}
trap cleanup EXIT
trap 'cleanup; exit 129' HUP
trap 'cleanup; exit 130' INT
trap 'cleanup; exit 143' TERM

run_tracked() {
  local rc=0
  "$@" &
  CHILD_PID=$!
  wait "$CHILD_PID" || rc=$?
  CHILD_PID=""
  return "$rc"
}

require_cmd() {
  local name="$1"
  if ! command -v "$name" >/dev/null 2>&1; then
    echo "Required tool not found on PATH: $name" >&2
    exit 1
  fi
}

# Gradle's client JVM must start before evaluating build.gradle toolchains; keg-only
# Homebrew openjdk@25 on macOS is not registered with /usr/libexec/java_home.
if [ -z "${JAVA_HOME:-}" ]; then
  if brew_jdk="$(brew --prefix openjdk@25 2>/dev/null)" && [ -d "$brew_jdk/libexec/openjdk.jdk/Contents/Home" ]; then
    JAVA_HOME="$brew_jdk/libexec/openjdk.jdk/Contents/Home"
    export JAVA_HOME
  elif temurin_jdk="$(mise where java@temurin-25 2>/dev/null)"; then
    JAVA_HOME="$temurin_jdk"
    export JAVA_HOME
  fi
fi

if [ -z "${ANDROID_HOME:-}" ]; then
  if [ -d "$HOME/Library/Android/sdk" ]; then
    export ANDROID_HOME="$HOME/Library/Android/sdk"
  elif [ -d "$HOME/Android/Sdk" ]; then
    export ANDROID_HOME="$HOME/Android/Sdk"
  fi
fi

echo "==> Verifying Gradle wrapper against official Gradle checksum"
verify_gradle_wrapper() {
  local props="gradle/wrapper/gradle-wrapper.properties"
  local jar="gradle/wrapper/gradle-wrapper.jar"
  local dist_url gradle_ver cache_dir cache_file expected actual tmp_file
  dist_url="$(awk '/^[[:space:]]*distributionUrl[[:space:]]*=/ {
    sub(/^[^=]*=[[:space:]]*/, "")
    sub(/[[:space:]]+$/, "")
    print
    exit
  }' "$props" | sed 's/\\:/:/g')"
  if [[ ! "$dist_url" =~ ^https://services\.gradle\.org/distributions/gradle-([0-9A-Za-z._-]+)-(bin|all)\.zip$ ]]; then
    echo "Unexpected Gradle distributionUrl in $props: $dist_url" >&2
    return 1
  fi
  gradle_ver="${BASH_REMATCH[1]}"
  cache_dir="${GRADLE_USER_HOME:-$HOME/.gradle}/wrapper/fold-verified-checksums"
  cache_file="$cache_dir/gradle-${gradle_ver}-wrapper.jar.sha256"
  if [ ! -s "$cache_file" ]; then
    mkdir -p "$cache_dir"
    tmp_file="$(mktemp "$cache_dir/gradle-${gradle_ver}-wrapper.jar.sha256.XXXXXXXX")"
    TMP_FILES+=("$tmp_file")
    run_tracked curl --disable --fail --silent --show-error --location --proto '=https' --proto-redir '=https' --retry 3 \
      --connect-timeout 15 --max-time 60 \
      "https://services.gradle.org/distributions/gradle-${gradle_ver}-wrapper.jar.sha256" --output "$tmp_file"
    expected="$(<"$tmp_file")"
    if [[ ! "$expected" =~ ^[0-9a-fA-F]{64}$ ]]; then
      echo "Invalid downloaded Gradle wrapper checksum for $gradle_ver" >&2
      return 1
    fi
    mv -- "$tmp_file" "$cache_file"
  fi
  expected="$(tr 'A-F' 'a-f' < "$cache_file")"
  if [[ ! "$expected" =~ ^[0-9a-f]{64}$ ]]; then
    rm -f -- "$cache_file"
    echo "Invalid official Gradle wrapper checksum for $gradle_ver" >&2
    return 1
  fi
  if command -v sha256sum >/dev/null 2>&1; then
    actual="$(sha256sum "$jar" | cut -d' ' -f1)"
  else
    actual="$(shasum -a 256 "$jar" | cut -d' ' -f1)"
  fi
  if [ "$actual" != "$expected" ]; then
    echo "gradle-wrapper.jar SHA-256 mismatch: expected $expected (Gradle $gradle_ver), got $actual" >&2
    return 1
  fi
}
verify_gradle_wrapper

echo "==> Python, JavaScript, Shell, Workflow, and C/C++ formatting checks"
require_cmd ruff
require_cmd ty
if ! command -v shellcheck >/dev/null; then
  echo "Required tool not found on PATH: shellcheck" >&2
  exit 1
fi
require_cmd actionlint
require_cmd node
require_cmd npm

require_version() {
  local name="$1" minimum="$2" actual="$3"
  if [[ ! "$actual" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] ||
    [ "$(printf '%s\n' "$minimum" "$actual" | LC_ALL=C sort -V | head -n 1)" != "$minimum" ]; then
    echo "$name >= $minimum is required (found ${actual:-unknown})." >&2
    exit 1
  fi
}

check_tool_version() {
  local name="$1" minimum="$2" output actual
  if ! output="$("$name" --version)"; then
    echo "$name --version failed." >&2
    exit 1
  fi
  case "$name" in
    ruff|ty) actual="$(awk 'NR == 1 {print $2}' <<<"$output")" ;;
    actionlint) actual="$(awk 'NR == 1 {print $1}' <<<"$output")" ;;
    shellcheck) actual="$(awk '$1 == "version:" {print $2}' <<<"$output")" ;;
    node) actual="${output#v}" ;;
  esac
  require_version "$name" "$minimum" "$actual"
}

check_tool_version ruff 0.17.8
check_tool_version ty 1.5.0
check_tool_version actionlint 1.7.12
check_tool_version shellcheck 0.12.0
check_tool_version node 26.0.0

CLANG_FORMAT_BIN=""
for candidate in clang-format-23 clang-format-22 clang-format-21 clang-format-20 clang-format; do
  if command -v "$candidate" >/dev/null 2>&1; then
    CLANG_FORMAT_BIN="$candidate"
    break
  fi
done
if [ -z "$CLANG_FORMAT_BIN" ]; then
  echo "Required tool not found on PATH: clang-format-23/22/21/20 or clang-format" >&2
  exit 1
fi

ruff check .
ruff format --check .
ty check --error-on-warning --output-format concise
git ls-files --deduplicate -z -- '*.sh' gradlew | xargs -0 shellcheck --
actionlint -config-file .github/actionlint.yaml -shellcheck "$(command -v shellcheck)" .github/workflows/*.yml
"$CLANG_FORMAT_BIN" --dry-run --Werror \
  terminal-emulator/src/main/jni/termux.c \
  terminal-emulator/src/main/jni/termux_jni.h \
  terminal-emulator/src/main/jni/compat_c23.h \
  termux-shared/src/main/cpp/local-socket.cpp \
  termux-shared/src/main/cpp/local-socket-core.cpp \
  termux-shared/src/main/cpp/local-socket-core.h \
  termux-shared/src/test/cpp/local-socket-test.cpp \
  termux-shared/src/test/cpp/android/log.h \
  tools/ci/jni_cleanup_harness_test.c

if command -v sha256sum >/dev/null 2>&1; then
  CI_LOCK_SHA="$(sha256sum "$ROOT/tools/ci/package-lock.json" | cut -d' ' -f1)"
else
  CI_LOCK_SHA="$(shasum -a 256 "$ROOT/tools/ci/package-lock.json" | cut -d' ' -f1)"
fi
CI_LOCK_STAMP="$ROOT/tools/ci/node_modules/.ci-lock.sha256"
if [ ! -x "$ROOT/tools/ci/node_modules/.bin/oxlint" ] \
  || [ ! -x "$ROOT/tools/ci/node_modules/.bin/oxfmt" ] \
  || [ ! -x "$ROOT/tools/ci/node_modules/.bin/tsrs" ] \
  || [ ! -x "$ROOT/tools/ci/node_modules/.bin/tsrs-lint" ] \
  || [ ! -x "$ROOT/tools/ci/node_modules/.bin/tsc" ] \
  || [ ! -f "$CI_LOCK_STAMP" ] \
  || [ "$(cat "$CI_LOCK_STAMP")" != "$CI_LOCK_SHA" ]; then
  echo "==> Reconciling Node CI quality dependencies in tools/ci"
  (cd "$ROOT/tools/ci" && npm ci --ignore-scripts)
  printf '%s\n' "$CI_LOCK_SHA" > "$CI_LOCK_STAMP"
fi
(cd "$ROOT/tools/ci" && npm run check)
sh tools/check-size.sh --root .
sh tools/ci/check-java-size.sh --root .
node tools/ci/check-waivers.mjs --root . --probe
python3 -I -B tools/ci/check_action_pins.py

echo "==> Static profile and bootstrap runner checks"
PROFILE_ENV="$(bash tools/ci/check-static-profile.sh --print-env)"
FOLD_CI_HOST_ONLY="$HOST_ONLY" python3 -B -W error -m unittest discover -s tools/ci -p 'test_*.py'
profile_val() {
  awk -F= -v key="$1" '$1 == key {print substr($0, index($0, "=") + 1); exit}' <<<"$PROFILE_ENV"
}
FOLD_VERSION_NAME="$(profile_val versionName)"
FOLD_VERSION_CODE="$(profile_val versionCode)"

if [ "$HOST_ONLY" -eq 1 ]; then
  echo "==> Host-only mode on $(uname -s): Linux-only C/JNI harnesses did NOT run (unverified). For C/JNI or local-socket changes, run on Linux or dispatch run_tests.yml."
elif [ "$(uname -s)" = "Linux" ]; then
  echo "==> Linux JNI cleanup checks"
  python3 tools/ci/check-jni-cleanup.py --sanitizers require
  echo "==> Linux AF_UNIX socket boundary checks"
  python3 tools/ci/check-local-sockets.py
else
  echo "Required Linux C/JNI harnesses cannot run on $(uname -s). Run on Linux, dispatch run_tests.yml, or pass --host-only to run non-native host checks only." >&2
  exit 1
fi

EXTRA_GRADLE_FLAGS=(--build-cache)
BOOTSTRAP_ZIP="app/build/generated/bootstrap-assets/bootstrap-aarch64.zip"
if [ "$REBUILD_BOOTSTRAP" -eq 1 ]; then
  rm -f "$BOOTSTRAP_ZIP"
fi

TASKS=(testDebugUnitTest lintDebug)
if [ "$REBUILD_BOOTSTRAP" -eq 1 ]; then
  TASKS+=(:app:generateBootstrap)
fi
if [ "$BUILD_DEBUG_APK" -eq 1 ]; then
  TASKS+=(:app:assembleDebug)
fi
if [ "$BUILD_RELEASE_APK" -eq 1 ]; then
  TASKS+=(:app:assembleRelease)
fi

echo "==> Running Gradle: ${TASKS[*]}"
./gradlew "${EXTRA_GRADLE_FLAGS[@]}" "${TASKS[@]}" ${GRADLE_ARGS[@]+"${GRADLE_ARGS[@]}"}

embedded_bootstrap_enabled() {
  local value="${ORG_GRADLE_PROJECT_foldEmbedBootstrap:-false}" property
  while [ "$#" -gt 0 ]; do
    case "$1" in
      -P|--project-prop)
        shift
        [ "$#" -gt 0 ] || break
        property="$1"
        ;;
      -P*) property="${1#-P}" ;;
      --project-prop=*) property="${1#--project-prop=}" ;;
      *) shift; continue ;;
    esac
    case "$property" in
      foldEmbedBootstrap=*) value="${property#*=}" ;;
      foldEmbedBootstrap) value="" ;;
    esac
    shift
  done
  # Match Groovy's String.toBoolean(), used by app/build.gradle.
  [[ "$value" =~ ^[[:space:]]*([Tt][Rr][Uu][Ee]|[Yy]|1)[[:space:]]*$ ]]
}

if [ "$BUILD_RELEASE_APK" -eq 1 ]; then
  echo "==> Verifying unsigned release APK"
  release_apks="$(find app/build/outputs/apk/release -type f -name '*.apk' | sort)"
  apk_count="$(printf '%s\n' "$release_apks" | sed '/^$/d' | wc -l | tr -d ' ')"
  if [ "$apk_count" -ne 1 ]; then
    echo "Expected 1 release APK under app/build/outputs/apk/release, found $apk_count" >&2
    exit 1
  fi
  verify_args=("$release_apks" "$FOLD_VERSION_NAME" "$FOLD_VERSION_CODE")
  if embedded_bootstrap_enabled ${GRADLE_ARGS[@]+"${GRADLE_ARGS[@]}"}; then
    verify_args=(--embedded-bootstrap "${verify_args[@]}")
  fi
  bash tools/ci/verify-release-apk.sh "${verify_args[@]}"
fi
