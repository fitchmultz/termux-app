#!/usr/bin/env bash
set -euo pipefail

# Fast local verification for Termux Fold on macOS (Apple Silicon) and Linux.
# Usage:
#   tools/ci/local-verify.sh                     # static profile + host JNI check + unit tests
#   tools/ci/local-verify.sh --apk               # also assemble debug APK
#   tools/ci/local-verify.sh --release           # also assemble and verify unsigned release APK
#   tools/ci/local-verify.sh --rebuild-bootstrap # force bootstrap regeneration

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$ROOT"

BUILD_DEBUG_APK=0
BUILD_RELEASE_APK=0
REBUILD_BOOTSTRAP=0
GRADLE_ARGS=()

while [ "$#" -gt 0 ]; do
  case "$1" in
    --apk) BUILD_DEBUG_APK=1 ;;
    --release) BUILD_RELEASE_APK=1 ;;
    --rebuild-bootstrap) REBUILD_BOOTSTRAP=1 ;;
    --) shift; GRADLE_ARGS+=("$@"); break ;;
    -h|--help)
      sed -n '4,9p' "$0"
      exit 0
      ;;
    *) GRADLE_ARGS+=("$1") ;;
  esac
  shift
done

# Gradle's client JVM must start before evaluating build.gradle toolchains; keg-only
# Homebrew openjdk@21 on macOS is not registered with /usr/libexec/java_home.
if [ -z "${JAVA_HOME:-}" ]; then
  if command -v brew >/dev/null 2>&1 && [ -d "$(brew --prefix openjdk@21 2>/dev/null)/libexec/openjdk.jdk/Contents/Home" ]; then
    JAVA_HOME="$(brew --prefix openjdk@21)/libexec/openjdk.jdk/Contents/Home"
    export JAVA_HOME
  elif command -v mise >/dev/null 2>&1 && mise where java@temurin-21 >/dev/null 2>&1; then
    JAVA_HOME="$(mise where java@temurin-21)"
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

for dir in \
  /opt/homebrew/opt/binutils/bin \
  /opt/homebrew/opt/gnu-tar/libexec/gnubin \
  /opt/homebrew/opt/gnu-sed/libexec/gnubin; do
  if [ -d "$dir" ]; then
    export PATH="$dir:$PATH"
  fi
done

echo "==> Static profile, wrapper, and bootstrap runner checks"
PROFILE_ENV="$(bash tools/ci/check-static-profile.sh --print-env)"
profile_val() {
  awk -F= -v key="$1" '$1 == key {print substr($0, index($0, "=") + 1); exit}' <<<"$PROFILE_ENV"
}
FOLD_VERSION_NAME="$(profile_val versionName)"
FOLD_VERSION_CODE="$(profile_val versionCode)"

if [ "$(uname -s)" = "Linux" ]; then
  echo "==> Linux JNI cleanup checks"
  python3 tools/ci/check-jni-cleanup.py
  echo "==> Linux AF_UNIX socket boundary checks"
  python3 tools/ci/check-local-sockets.py
else
  echo "==> Skipping Linux-only C/JNI harnesses on $(uname -s) (check-local-sockets.py needs Linux SO_PEERCRED; check-jni-cleanup.py requires a Linux host; run on Linux or dispatch run_tests.yml when touching JNI/socket C code)"
fi

EXTRA_GRADLE_FLAGS=(--build-cache)
BOOTSTRAP_ZIP="app/build/bootstrap/bootstrap-aarch64.zip"
if [ "$REBUILD_BOOTSTRAP" -eq 1 ]; then
  rm -f "$BOOTSTRAP_ZIP"
fi

TASKS=(testDebugUnitTest)
if [ "$REBUILD_BOOTSTRAP" -eq 1 ] && [ "$BUILD_DEBUG_APK" -eq 0 ] && [ "$BUILD_RELEASE_APK" -eq 0 ]; then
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

if [ "$BUILD_RELEASE_APK" -eq 1 ]; then
  echo "==> Verifying unsigned release APK"
  release_apks="$(find app/build/outputs/apk/release -type f -name '*.apk' | sort)"
  apk_count="$(printf '%s\n' "$release_apks" | sed '/^$/d' | wc -l | tr -d ' ')"
  if [ "$apk_count" -ne 1 ]; then
    echo "Expected 1 release APK under app/build/outputs/apk/release, found $apk_count" >&2
    exit 1
  fi
  bash tools/ci/verify-release-apk.sh "$release_apks" "$FOLD_VERSION_NAME" "$FOLD_VERSION_CODE"
fi
