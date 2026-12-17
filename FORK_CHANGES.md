# Downstream Changes

Canonical concise inventory of intentional differences from the audited `termux/termux-app` base (`3df69d1`). Update in the same commit whenever downstream behavior, defaults, build/release constraints, or policy change.

## Release Profile & Scope

- Targets Samsung Z Fold 8 (`SM-F971U1`, Android 17) and Z Fold 8 Ultra (`SM-F976U1`) via geometry/font-scale adaptation without model allowlists ([FOLD_PROFILE.md](FOLD_PROFILE.md)).
- Preserves package ID `com.termux` and `/data/data/com.termux/files/usr`; ships `Termux Fold` `0.119.0-fold.20` (`2026113020`), `arm64-v8a` only, `apt-android-7` bootstrap, `minSdk 24`, [`targetSdk 28`](docs/TARGET_SDK.md) (required for direct prefix `execve()`), `compileSdk 37.2`, Java 17 bytecode on Java 21 toolchains, AGP `9.5.1`, Gradle `9.9.1`, build-tools `37.0.0`, NDK `r30`, CLT `23.0`, Guava `33.8.0-jre`, and Robolectric `4.18`.
- Removes upstream JitPack/library-publishing and auto-release workflows; uses `fold/main` as default branch, manual `workflow_dispatch` verification/release workflows in digest-pinned Ubuntu 24.04 x64 containers ([docs/CI_RUNNER.md](docs/CI_RUNNER.md)), `tools/ci/local-verify.sh` for fast local verification, and isolated Fold-key release signing (plus a pinned-source `com.termux.api` `v0.53.0` companion workflow in [docs/TERMUX_API_COMPANION.md](docs/TERMUX_API_COMPANION.md)).

## Foldable UI, Controls & Evidence Dock

- **Native split panes ([FOLD_WORKBENCH.md](FOLD_WORKBENCH.md)):** Dual independent `TerminalView` panes (side-by-side / stacked, 25%–75% divider, maximize/restore, auto-collapse below `600dp` width or tight stacked height, DayNight headers/drawer, density-aware header/button sizing).
- **Window insets & logical `sp` font zoom (`TFD-205`):** Unified `WindowInsetsCompat` (`systemBars | displayCutout | ime`) handling across `TermuxActivity` and `ExtraKeysActivity` (retiring API 30+ `FullScreenWorkAround` margin hacks while preserving `SOFT_INPUT_ADJUST_RESIZE`) and `sp`-persisted font scaling (`KEY_FONT_SIZE_SP`) with independent per-pane pinch zoom.
- **Adaptive extra keys & Control Editor (`TFD-203`, `TFD-204`):** Right-aligned two-row Fold layout (`>= 48dp` targets, vector icons, TalkBack swipe-up actions, upward-slop popup detection) that compacts into one scrollable `48dp` row below `336dp` usable height; in-app Control Editor for drag/reorder, custom text/macro keys, and reset; closing Compose restores saved toolbar visibility.
- **Evidence Dock & context menu:** Per-session `16,384`-char multiline draft composer above extra keys with background `content://` staging into `~/.local/share/termux/evidence/` (`<= 32 MiB`/file, `<= 8` files/draft), atomic `tryPaste` **Insert** / confirmed **Send ↵** (requiring bracketed paste for multiline), **Stage selection in Dock**, terminal context-menu **Paste**, and saved-draft recovery.
- **Opinionated defaults:** Logical-`end` (right) session drawer; character-based Samsung input; soft keyboard suppressed on app return / session navigation (`show-soft-keyboard-on-navigation = false`); automatic DayNight terminal palette (Catppuccin Latte light / Termux dark) with live DECSET 2031 / indexed-color updates unless `~/.termux/colors.properties` exists; `TERMUX_HUSHLOGIN=1` default; built-in `~/.termux/boot` execution after boot and APK updates ([docs/ANDROID_BACKGROUND.md](docs/ANDROID_BACKGROUND.md)).

## Terminal Protocols, Input & Graphics

- **Synchronized output (DEC mode 2026):** Immutable completed-frame snapshots owning visible rows, palette, deferred cursor state, and OSC 8 URI tables with a session watchdog.
- **Inline graphics:** Sixel DCS, iTerm OSC 1337 single/multipart (including narrow classic uncompressed RGBA8 TIFF fallback for `chafa --format iterm`), and direct Kitty graphics (`t=d`, `a=t/T/p/q/d`, `f=100/24/32`, unsigned IDs, crops, `C=1`) sharing checked `TerminalBitmap` geometry/byte bounds.
- **Negotiated Kitty keyboard & mouse:** Per-screen 32-entry Kitty keyboard mode stacks (flags `1|2|4`) with atomic `ByteQueue` release-capacity reservations on physical `DOWN` events and literal IME C0 separation; `DECSET 1003` any-event mouse tracking, axis-locked horizontal touch-wheel reporting (`66`/`67`), and no synthetic post-release kinetic wheel events under mouse tracking.
- **OSC 52, OSC 8 & VT correctness:** 512 KiB OSC 52 clipboard bound (~384 KiB text; 8 KiB cap retained on other control strings); OSC 8 labeled hyperlinks (1024-URI table with sweep/reuse); `VARIATION_SELECTOR-16` (`U+FE0F`) wide-emoji presentation across buffer/reflow/renderer; opt-in **IME Composing Preview** (default OFF) for single-line CJK preedit; connection-scoped Honeyboard virtual `x|x` arrow context; atomic 4 MiB per-session FIFO input admission (`ByteQueue.tryWrite`); and selective upstream VT/JNI/UTF-8 fixes (`ESC F`, `DECCARA`/`DECRARA`, `OSC 104`, `SU`/origin-mode/LR-margin scroll bounds, `DEL`/`CAN`/`SUB`, wrapped-word selection, UTF-8 byte-budget truncation).

## Resource Ownership, Lifecycles & Native Safety

Documented in [docs/OWNERSHIP.md](docs/OWNERSHIP.md) and enforced by unit + Linux ASan/UBSan & JNI fault-injection harnesses:
- Explicit state machines across `TerminalSession` (`CREATED`..`CANCELLED`, `ParcelFileDescriptor` PTY ownership, non-blocking post-exit tail drain without pid-`0` `SIGKILL`), `TermuxActivity`/`TermuxService` (identity-guarded client detach, service-owned session completion & pending-command tracking, service shutdown killing sessions and pending-result plugin tasks while untracking other background tasks), `ExtraKeysView`, `ImeConnection`, `TextSelectionCursorController`, `Utf8Decoder`/OSC/DCS/APC parsers, and `ByteQueue` capacity reservations.
- `AppShell` closes stdin unconditionally and closes owned stdout/stderr on cancellation/failure before joining readers so descendants cannot block cancellation delivery.
- `LocalSocketManager` shuts down sockets to wake blocked `accept()`, retains listener FDs until final native return, and bounds fragmented JNI bulk reads by remaining buffer capacity (`tools/ci/check-local-sockets.py`).
- Fragment-scoped Settings preference stores, WebView teardown in `HelpActivity`, single-intent stream ownership in `FileReceiverActivity`, config-recreation retention in `ReportActivity`, `RunCommandService` `stopSelf` retirement, and application-owned `TermuxInstaller` jobs.

## Locked Offline Bootstrap

- Embeds a reproducible 121-package Android-7 ARM64 snapshot (`tools/bootstrap/bootstrap.lock.json`, PGP-verified against Termux Releases, with content-addressed public archive fallback and `lsof` eventpoll crash backport) for fresh offline installs while leaving existing nonempty prefixes untouched ([tools/bootstrap/README.md](tools/bootstrap/README.md)). Preserves exact package owner-execute bits via manifest and tracks the bootstrap ZIP as a native NDK dependency.
