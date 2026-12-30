#!/usr/bin/env bash
set -euo pipefail

# Pure static verification for Termux Fold (no Gradle, Android SDK, or NDK).
# Validates Fold profile properties in gradle.properties, the bootstrap lock checksum,
# and tools/bootstrap unit tests.
#
# Usage:
#   tools/ci/check-static-profile.sh [--print-env] [--skip-bootstrap-tests] [--repo <dir>]

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"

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
    REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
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

env_output="$(python3 -I -B "$SCRIPT_DIR/check_static_profile.py" "$REPO_ROOT")"

if [ "$SKIP_BOOTSTRAP_TESTS" -eq 0 ] && [ -d "$REPO_ROOT/tools/bootstrap" ]; then
  if [ "$PRINT_ENV" -eq 1 ]; then
    (cd "$REPO_ROOT" && python3 -B -W error -m unittest discover -s tools/bootstrap -p 'test_*.py') >&2
  else
    (cd "$REPO_ROOT" && python3 -B -W error -m unittest discover -s tools/bootstrap -p 'test_*.py')
  fi
fi

if [ "$PRINT_ENV" -eq 1 ]; then
  printf '%s\n' "$env_output"
else
  printf 'Static profile verified: %s\n' "$(printf '%s\n' "$env_output" | paste -sd ' ' -)"
fi
