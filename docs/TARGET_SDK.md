# Android Target SDK Decision (`targetSdk 28`)

Termux Fold compiles against modern Android APIs (`compileSdk 37.2`, `minSdk 28`) for Android 17 (API 37) on Fold 8 while deliberately retaining **`targetSdk 28`** (`untrusted_app_27` SELinux domain on Android 17).

## Why `targetSdk 28` Is Required

Android 10 (API 29+) enforces W^X, blocking direct `execve()` from writable app data (`/data/data/com.termux/files/usr`)—see [Android 10 execute-permission changes](https://developer.android.com/about/versions/10/behavior-changes-10#execute-permission).

The [Termux Play variant](https://github.com/termux-play-store/termux-exec/blob/master/site/pages/en/projects/docs/technical/index.md) works around API 29+ via `termux-exec` `LD_PRELOAD`, rewriting launches to `/system/bin/linker64 /data/data/com.termux/files/usr/bin/...`, which breaks `/proc/<pid>/exe`, static binaries, direct `execve` syscalls, and unpatched tools. Empirical forced-linker testing on Z Fold 8 broke Node 26 test workers via shifted `process.execPath` and broke `age-keygen`.

## Tradeoffs & Revisit Criteria

- Sideloading a `targetSdk 28` APK on Android 17 triggers an expected **Install anyway** / Play Protect prompt; verify the APK SHA-256, strictly higher `versionCode`, and Fold signing certificate ([CI_RUNNER.md](CI_RUNNER.md#creating-a-signed-update)) rather than disabling Play Protect globally.
- Modernize all target-independent layers normally (`compileSdk`, explicit `PendingIntent` flags, dependencies, 16 KiB page alignment, signed reproducible builds). Revisit `targetSdk >= 29` only if the full Node / Pi / `age` / Go / SSH / plugin stack passes under system-linker execution without regressions.
