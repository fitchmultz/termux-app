#!/usr/bin/env bash
set -euo pipefail

if command -v git >/dev/null 2>&1; then
  printf 'git_present_before=true\n' >> "$GITHUB_OUTPUT"
else
  printf 'git_present_before=false\n' >> "$GITHUB_OUTPUT"
fi
work="$(mktemp -d "$RUNNER_TEMP/fold-ci.XXXXXXXX")"
printf 'FOLD_CI_WORK=%s\n' "$work" >> "$GITHUB_ENV"
printf 'work_dir=%s\n' "$work" >> "$GITHUB_OUTPUT"
read -r -a pkgs <<<"$APT_PACKAGES"
apt-get update
DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends -- "${pkgs[@]}"
