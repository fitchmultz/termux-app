#!/usr/bin/env bash
set -euo pipefail

# Fast local verification for Termux Fold on macOS (Apple Silicon) and Linux.
# Usage:
#   tools/ci/local-verify.sh                # metadata + host JNI check + unit tests
#   tools/ci/local-verify.sh --apk          # also assemble debug APK
#   tools/ci/local-verify.sh --release      # also assemble unsigned release APK
#   tools/ci/local-verify.sh --rebuild-bootstrap  # force bootstrap regeneration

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

if [ -z "${JAVA_HOME:-}" ]; then
  if command -v brew >/dev/null 2>&1 && [ -d "$(brew --prefix openjdk@21 2>/dev/null)/libexec/openjdk.jdk/Contents/Home" ]; then
    export JAVA_HOME="$(brew --prefix openjdk@21)/libexec/openjdk.jdk/Contents/Home"
  elif command -v mise >/dev/null 2>&1 && mise where java@temurin-21 >/dev/null 2>&1; then
    export JAVA_HOME="$(mise where java@temurin-21)"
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

if [ "$(uname -s)" = "Linux" ]; then
  echo "==> Linux JNI cleanup checks"
  python3 tools/ci/check-jni-cleanup.py
  echo "==> Linux AF_UNIX socket boundary checks"
  python3 tools/ci/check-local-sockets.py
else
  echo "==> Skipping Linux-only C/JNI harnesses on $(uname -s) (run on Linux when touching JNI/socket C code)"
fi

EXTRA_GRADLE_FLAGS=(--build-cache)
BOOTSTRAP_ZIP="app/build/bootstrap/bootstrap-aarch64.zip"
if [ "$REBUILD_BOOTSTRAP" -eq 0 ] && [ -f "$BOOTSTRAP_ZIP" ]; then
  if python3 tools/bootstrap/bootstrap.py verify --output "$BOOTSTRAP_ZIP" >/dev/null 2>&1; then
    echo "==> Reusing verified bootstrap archive: $BOOTSTRAP_ZIP"
    EXTRA_GRADLE_FLAGS+=(-x generateBootstrap)
  fi
fi

TASKS=(:app:foldReleaseMetadata testDebugUnitTest)
if [ "$BUILD_DEBUG_APK" -eq 1 ]; then
  TASKS+=(:app:assembleDebug)
fi
if [ "$BUILD_RELEASE_APK" -eq 1 ]; then
  TASKS+=(:app:assembleRelease)
fi

echo "==> Running Gradle: ${TASKS[*]}"
./gradlew "${EXTRA_GRADLE_FLAGS[@]}" "${TASKS[@]}" "${GRADLE_ARGS[@]}"
