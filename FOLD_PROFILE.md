# Fold Device Profile

Opinionated personal ARM64 fork of Termux targeting Mitch's Samsung Z Fold 8 exclusively:
- **Target device:** Samsung Z Fold 8 (`SM-F971U1`, Android 17 / API 37, 5.5" 10:16 cover + 7.6" 4:3 inner display)
- **Workflows:** Pi, `tmux`, Node.js, Git, SSH, localhost services, Samsung Keyboard, and split-screen / Pop-up View window transitions

Layouts adapt to actual window geometry and font scale with no device-model allowlists. See [FORK_CHANGES.md](FORK_CHANGES.md) for the canonical downstream change inventory and [FOLD_WORKBENCH.md](FOLD_WORKBENCH.md) for native split panes, adaptive extra keys, and Evidence Dock behavior.

## Defaults

The integrated Fold profile:
- identifies itself as `Termux Fold` version `0.119.0-fold.29` with monotonic version code `2026122929`;
- packages only `arm64-v8a` and pins a separate 122-package `apt-android-7` recovery ZIP (`compileSdk 37.2`, Java 25 LTS toolchain / Java 25 bytecode, [`targetSdk 28`](docs/TARGET_SDK.md) retained for direct prefix `execve()`, with `minSdk 28` kept purely as a warning-free AGP convention alongside `targetSdk 28` rather than an older-Android compatibility target);
- enables character-based terminal input for Samsung Keyboard while keeping the soft keyboard closed on app return or session switches (`show-soft-keyboard-on-navigation = true` restores automatic requests);
- follows Android DayNight mode (Catppuccin Latte in light mode, Termux dark in dark mode; `night-mode = system|true|false`) unless `~/.termux/colors.properties` overrides it (use Pi's `system` theme to follow);
- places the full-height session drawer at logical `end` (right), keeps compact right-aligned extra keys with an in-app control editor, and provides a collapsible multiline **Evidence Dock** above the toolbar;
- suppresses the default login banner via `TERMUX_HUSHLOGIN=1`, advertises DEC mode 2026 synchronized output, runs `~/.termux/boot` scripts after boot and APK updates without a separate Termux:Boot app ([docs/ANDROID_BACKGROUND.md](docs/ANDROID_BACKGROUND.md#start-programs-at-boot)), and renders Sixel, iTerm OSC 1337 (including narrow Chafa RGBA8 TIFF), and direct Kitty inline images.

Shared property keys/defaults (`TermuxPropertyConstants`/`TermuxSharedProperties`), `TerminalSessionDrawerPosition`, `ExtraKeysConstants`, and `gradle.properties` Fold profile metadata (`foldVersionName`, `foldVersionCode`, `foldApplicationLabel`, `foldPackageVariant`, `foldSupportedAbis`) are enforced by unit tests and `tools/ci/check-static-profile.sh`.

## Offline Shell Tools

Updates need only the thin APK. For fresh installs, save `termux-fold-bootstrap-aarch64.zip` from the same release and tap **Select Bootstrap ZIP** on first launch if it is not found automatically. Its SHA-256 must match the APK before extraction. Use `-PfoldEmbedBootstrap=true` for an all-in-one recovery APK.

The locked 122-package offline ARM64 bootstrap ([tools/bootstrap/README.md](tools/bootstrap/README.md)) adds `git`, `openssh`, `tmux`, `jq`, `ripgrep`, `fd`, `fzf`, `rsync`, `tree`, `zip`, `wget`, `zsh`, `zsh-completions`, `lsd`, `bat`, `git-delta`, `direnv`, `git-lfs`, `chezmoi`, `termux-api`, and the [lsof eventpoll backport](tools/bootstrap/README.md#lsof-eventpoll-backport). Nonempty existing prefixes are never overwritten or auto-upgraded by APK updates, no services auto-start, and clipboard/Android API calls still require the separately installed Fold-signed `com.termux.api` companion ([docs/TERMUX_API_COMPANION.md](docs/TERMUX_API_COMPANION.md)).

## Installation boundary

Signed APK creation, GitHub Release publication for `:app` ([docs/CI_RUNNER.md](docs/CI_RUNNER.md#creating-a-signed-update)), companion artifact signing for `:termux-api`, and in-place Fold 8 ADB installation (`adb install -r`) are handled automatically by agents when a new `:app` or `:termux-api` APK is built ([AGENTS.md](AGENTS.md)). Before installing an update, confirm active work is checkpointed (deferring `com.termux` replacement if live terminal jobs cannot be safely interrupted, since package replacement restarts the app), and verify signing certificate continuity, encrypted data backup readiness, and a strictly higher `versionCode`. Always update in place (`adb install -r` or **Update**, never uninstall, which deletes `/data/data/com.termux`); recovery from a bad release requires a higher-`versionCode` roll-forward or prepared backup restore.

After updating on Fold 8 (cover + unfolded), spot-check:
- Adaptive extra keys (2 rows normal, 1 compact scrollable row under tight landscape + IME height; `NEXT`, `DRAWER`, `KEYBOARD`, swipe-up `PGUP`/`PGDN`/`Compose`).
- Direct Samsung terminal typing + Evidence Dock multiline swipe composition, `Insert` vs `Send ↵`, and native `Paste`.
- Pi fullscreen streaming/scrolling, native split panes across fold/unfold, and `tmux` reattach.
