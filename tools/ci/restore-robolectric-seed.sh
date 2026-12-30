#!/usr/bin/env bash
set -euo pipefail

: "${FOLD_CI_WORK:?FOLD_CI_WORK is required}" "${GITHUB_ENV:?GITHUB_ENV is required}"
repository=""
child_pid=""
keep_repository=false
cleanup() {
    trap - EXIT HUP INT TERM
    if [[ -n "$child_pid" ]]; then
        kill "$child_pid" 2>/dev/null || true
        wait "$child_pid" 2>/dev/null || true
        child_pid=""
    fi
    if [[ "$keep_repository" != true && -n "$repository" ]]; then
        rm -rf -- "$repository"
    fi
}
trap cleanup EXIT
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM
repository="$(mktemp -d "$FOLD_CI_WORK/robolectric-repository.XXXXXXXX")"

base='https://github.com/fitchmultz/termux-app/releases/download/ci-robolectric-cache-1.0.20'
curl_args=(--disable --fail --silent --show-error --location --proto '=https' --proto-redir '=https' --retry 3
    --connect-timeout 15 --max-time 180)

run_tracked() {
    "$@" &
    child_pid=$!
    local rc=0
    wait "$child_pid" || rc=$?
    child_pid=""
    return "$rc"
}

fetch_verified() {
    local filename="$1" checksum="$2" directory="$3"
    mkdir -p "$directory" || exit 1
    if ! run_tracked curl "${curl_args[@]}" "$base/$filename" --output "$directory/$filename"; then
        rm -f -- "$directory/$filename" || exit 1
        echo "::warning::$filename unavailable; normal dependency resolution remains enabled."
        return 1
    fi
    if ! (cd "$directory" && printf '%s  %s\n' "$checksum" "$filename" | sha256sum -c -); then
        echo "::error::$filename checksum verification failed." >&2
        exit 1
    fi
}

gradle_ready=false
gradle_dir="$repository/org/robolectric/nativeruntime-dist-compat/1.0.20"
if fetch_verified 'nativeruntime-dist-compat-1.0.20.pom' \
    '6ed047e73f94de759b41f00a731f3f21a627881561262f74110a59273b238362' "$gradle_dir" &&
   fetch_verified 'nativeruntime-dist-compat-1.0.20.jar' \
    'f25c88ce3a02c5f88cf2fb474c2e9c220ec5fa7ba3ac3deeef3d6d26d7861385' "$gradle_dir"; then
    gradle_ready=true
else
    rm -rf -- "$gradle_dir"
fi

runtime_ready=false
while read -r version checksum extra; do
    if [[ -z "$version" || "$version" == \#* ]]; then
        continue
    fi
    if [[ ! "$checksum" =~ ^[0-9a-fA-F]{64}$ || -n "$extra" ]]; then
        echo "::error::Invalid Robolectric runtime seed checksum for $version." >&2
        exit 1
    fi
    filename="android-all-instrumented-$version.jar"
    directory="$repository/org/robolectric/android-all-instrumented/$version"
    if fetch_verified "$filename" "$checksum" "$directory"; then
        runtime_ready=true
    fi
done <<'RUNTIME_SEEDS'
17-robolectric-16653203-i7 a0536dd688c5bd92c78f55c6f6e4e7565ada75534b196a62d9d3668485cdc4e9
RUNTIME_SEEDS

if [[ "$gradle_ready" == true || "$runtime_ready" == true ]]; then
    entries=()
    if [[ "$gradle_ready" == true ]]; then
        entries+=("FOLD_CI_ROBOLECTRIC_REPOSITORY=$repository")
    fi
    if [[ "$runtime_ready" == true ]]; then
        entries+=("FOLD_CI_ROBOLECTRIC_MAVEN_REPOSITORY=$repository")
    fi
    {
        # Once the environment file is open, keep paths valid even on an interrupted write.
        keep_repository=true
        printf '%s\n' "${entries[@]}"
    } >> "$GITHUB_ENV"
fi
