#!/usr/bin/env bash
set -euo pipefail
export LC_ALL=C

# Include shell launchers without extensions (including the Gradle wrapper).
command -v shellcheck >/dev/null
git ls-files --deduplicate -z | while IFS= read -r -d '' path; do
  [[ -f "$path" && ! -L "$path" ]] || continue
  case "$path" in
    *.sh|*.bash) ;;
    *)
      {
        IFS= read -r -n 2 magic || continue
        [[ "$magic" == '#!' ]] || continue
        IFS= read -r first || :
      } < "$path"
      [[ "$first" =~ ^[[:space:]]*([^[:space:]]*/)?(env([[:space:]]+-[A-Za-z]+)*[[:space:]]+)?(ba|da|k|a)?sh([[:space:]]|$) ]] || continue
      ;;
  esac
  printf '%s\0' "$path"
done | xargs -0 shellcheck --
actionlint -config-file .github/actionlint.yaml -shellcheck "$(command -v shellcheck)"
git ls-files --deduplicate -z -- '*.c' '*.cpp' '*.h' | xargs -0 "$1" --dry-run --Werror --
