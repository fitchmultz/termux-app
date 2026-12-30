#!/bin/sh
set -eu
LC_ALL=C
export LC_ALL

usage() {
  printf '%s\n' 'Usage: check-java-size.sh [--root <dir>] [--record <path>]' >&2
}

root=
record=
while [ "$#" -gt 0 ]; do
  case "$1" in
    -h|--help) usage; exit 0 ;;
    --root|--record)
      if [ "$#" -lt 2 ] || [ -z "$2" ]; then
        printf 'Option %s requires a value.\n' "$1" >&2
        exit 1
      fi
      case "$1" in
        --root) root=$2 ;;
        --record) record=$2 ;;
      esac
      shift 2
      ;;
    *) printf 'Unknown argument: %s\n' "$1" >&2; usage; exit 1 ;;
  esac
done

case "$record" in
  ''|/*) ;;
  *) record="$(pwd -P)/$record" ;;
esac
if [ -z "$root" ]; then root=$(git rev-parse --show-toplevel); fi
cd "$root"
record=${record:-.fitchhub/standards-record.json}

tmp=
cleanup() {
  trap - EXIT INT TERM
  if [ -n "$tmp" ]; then rm -rf -- "$tmp"; fi
}
trap cleanup EXIT
trap 'cleanup; exit 130' INT
trap 'cleanup; exit 143' TERM
tmp=$(mktemp -d)

git ls-files -z --cached --others --exclude-standard --deduplicate -- '*.java' > "$tmp/paths"
[ -s "$tmp/paths" ] || exit 0
if ! command -v node >/dev/null; then
  printf 'check-java-size.sh: Node.js is required to check Java file sizes and overrides.\n' >&2
  exit 1
fi

if stat -c %s . >/dev/null 2>&1; then
  set -- -c %s
else
  set -- -f %z
fi

# Inspect each path and its parents before attribute lookup or stat. Git quotes
# filenames containing newlines in the attribute report and preserves order.
xargs -0 -n 64 sh -eu -c '
  stat_flag=$1 stat_format=$2
  shift 2
  count=$#
  for f do
    p="./$f"
    while [ "$p" != . ] && [ ! -L "$p" ]; do p=${p%/*}; done
    if [ "$p" = . ] && [ -f "./$f" ]; then
      set -- "$@" "$f"
    fi
  done
  shift "$count"
  [ "$#" -gt 0 ] || exit 0

  attrs=$(git check-attr linguist-generated linguist-vendored size-exempt -- "$@")
  for f do
    exempt=0
    for _ in 1 2 3; do
      IFS= read -r attr
      case "${attr##*: }" in
        set|true|TRUE|True|yes|YES|Yes|1|table|TABLE|Table) exempt=1 ;;
      esac
    done
    [ "$exempt" -eq 0 ] || continue
    case "/$f" in
      */test/*|*/androidTest/*|*Test.java|*Tests.java) limit=81920 ;;
      *) limit=49152 ;;
    esac
    size=$(stat "$stat_flag" "$stat_format" "./$f")
    printf "%s\000%s\000%s\000" "$f" "$size" "$limit"
  done <<EOF
$attrs
EOF
' sh "$@" < "$tmp/paths" > "$tmp/stats"

# Keep the Git paths byte-exact, and build the override lookup only once.
node -e '
  const fs = require("node:fs");
  const [record, stats] = process.argv.slice(1);
  const overrides = new Map();
  if (fs.existsSync(record)) {
    const entries = JSON.parse(fs.readFileSync(record, "utf8")).sizeOverrides;
    if (Array.isArray(entries)) {
      for (const item of entries) {
        if (typeof item?.path === "string" && Number.isSafeInteger(item.maxBytes) && item.maxBytes > 0) {
          overrides.set(Buffer.from(item.path).toString("latin1"), item.maxBytes);
        }
      }
    }
  }
  const fields = fs.readFileSync(stats, "latin1").split("\0");
  for (let i = 0; i + 2 < fields.length; i += 3) {
    const [file, size, ceiling] = fields.slice(i, i + 3);
    const limit = overrides.get(file) ?? Number(ceiling);
    if (Number(size) > limit) {
      const label = JSON.stringify(Buffer.from(file, "latin1").toString());
      process.stderr.write(label + ": " + size + " bytes (limit " + limit + ")\n");
      process.exitCode = 1;
    }
  }
' -- "$record" "$tmp/stats"
