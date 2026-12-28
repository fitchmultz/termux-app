# Engineering Standards Adoption Record

This repository is an upstream fork of `termux/termux-app` (`fold/main`) targeting Mitch's personal Samsung Z Fold 8 (`SM-F971U1`, Android 17 / API 37). It adopts the FitchHub three-tier upstream-fork ownership model so upstream sync diffs stay minimal while fork-owned code and fork-changed seams enforce strict machine-verifiable invariants.

## Pinned Standards Applied

- [Agentic Engineering Baseline v1.5](https://fitchhub.com/standards/agent-baseline/v1.5.md) (canonical: `https://fitchhub.com/standards/agent-baseline.md`)
- [Python Engineering Standard v1.4](https://fitchhub.com/standards/python/v1.4.md) (canonical: `https://fitchhub.com/standards/python.md`)
- [Strict Oxlint and Oxfmt Engineering Standard v6.2](https://fitchhub.com/standards/oxlint-oxfmt/v6.2.md) (canonical: `https://fitchhub.com/standards/oxlint-oxfmt.md`)
- [ISO C23 Engineering Standard v1.2](https://fitchhub.com/standards/c23/v1.2.md) (canonical: `https://fitchhub.com/standards/c23.md`)

## Three-Tier Ownership Model

### Tier 1: Untouched Upstream Files

All untouched upstream files (zero diff vs `upstream/master`) remain pristine and excluded from fork lint and format configurations (`ruff.toml`, `ty.toml`, `tools/ci/tsconfig.json`, `tools/ci/.oxlintrc.json`, `tools/ci/.oxfmtrc.json`, and explicit `clang-format` file lists). No reformatting or churn is permitted on Tier 1 files.

### Tier 2: New Fork-Owned Files

Full Baseline v1.5 and matching language standards apply to all fork-owned additions:

- **Python (`tools/bootstrap/*.py`, `tools/ci/*.py` — 10 files):**
  - Configs: `.python-version` (`3.15.3`, quality interpreter), `ruff.toml` (`target-version = "py312"` for Ubuntu 24.04 CI runtime compatibility), `ty.toml` (`python-version = "3.12"`, `respect-type-ignore-comments = false`, and all six v1.4 error rules).
  - Profile: standard-library-only repository scripts (`unittest` runner, no wheel build or lockfile boilerplate per Python v1.4 §6.3).
  - Verified tools: `ruff 0.17.8`, `ty 1.5.0`, `python3` (3.12+ runtime floor, 3.15.x quality interpreter).
- **JavaScript (`tools/ci/generate-pi-kitty-fixture.mjs` — 1 file):**
  - Configs: `tools/ci/package.json`, `tools/ci/package-lock.json`, `tools/ci/tsconfig.json` (`allowJs: true`, `checkJs: true`, full v6.2 strict flags), `tools/ci/.oxlintrc.json` (v6.2 Appendix A, zero overrides beyond Appendix A), `tools/ci/.oxfmtrc.json` (v6.2 §7.1).
  - Verified tools: Node.js 24, `oxlint 1.99.0`, `oxfmt 0.84.0`, `tsrs 7.1.0`, `typescript 7.1.2`, `@types/node 24.19.5`.
- **C/C++ Host Harnesses (`tools/ci/jni_cleanup_harness.c`, `termux-shared/src/test/cpp/local-socket-test.cpp`, `termux-shared/src/test/cpp/android/log.h` — 3 files):**
  - Configs: `.clang-format` (ISO C23 v1.2 Appendix A.2), `tools/ci/check-jni-cleanup.py`, `tools/ci/check-local-sockets.py`.
  - C23 harness (`check-jni-cleanup.py`): `-std=c23 -Wall -Wextra -Werror -Wpedantic -Wswitch-enum -Wformat=2 -Wconversion -Wsign-conversion -Wshadow`, Clang Static Analyzer (`--analyze -Xanalyzer -analyzer-output=text -Xanalyzer -analyzer-werror`), fail-closed fatal ASan/UBSan (`-fsanitize=address,undefined -fno-sanitize-recover=all -fno-omit-frame-pointer`, plus `-fsanitize=function` on Clang).
  - C++23 socket harness (`check-local-sockets.py`): `-std=c++23 -Wall -Wextra -Werror -Wshadow`, Clang++ Static Analyzer (`-analyzer-werror`), fatal ASan/UBSan (`-fno-sanitize-recover=all`), and separate fatal TSan (`-fsanitize=thread -fno-sanitize-recover=all`, `TSAN_OPTIONS=halt_on_error=1`).
- **Shell Scripts & GitHub Actions (5 fork-owned `.sh`, 3 fork-owned workflows, 1 composite action):**
  - Scripts: `tools/ci/check-static-profile.sh`, `tools/ci/local-verify.sh`, `tools/ci/restore-robolectric-seed.sh`, `tools/ci/verify-release-apk.sh`, `tools/bootstrap/lsof/build.sh` (plus `gradlew`).
  - Workflows & actions: `.github/workflows/bootstrap_validation.yml`, `.github/workflows/signed_release.yml`, `.github/workflows/termux_api_companion.yml`, `.github/actions/prepare-fold-container/action.yml`.
  - All external actions pinned to full 40-character commit SHAs; container images pinned to immutable SHA-256 digests; downloaded CI tools (`ruff`, `ty`, `actionlint`, `gh`) verified against pinned SHA-256 checksums; temporary files use `mktemp` with `EXIT`/`INT` (130)/`TERM` (143) cleanup traps and child PID reaping; required gates fail closed.
- **Fork-Owned Java & Documentation:**
  - All fork-added Java sources across `app/`, `terminal-emulator/`, `terminal-view/`, `termux-shared/`, and `termux-api/`, plus `AGENTS.md`, `FORK_CHANGES.md`, `FOLD_PROFILE.md`, `FOLD_WORKBENCH.md`, and `docs/*` enforce Axes 1 to 4 and [docs/OWNERSHIP.md](OWNERSHIP.md).

### Tier 3: Patched Upstream Files (Mixed Ownership)

Upstream formatting and lint profiles are preserved on untouched lines; Baseline v1.5 Axes 1 to 4 are enforced on fork-changed hunks and seams. Per Baseline v1.5 §1, no standing owner waiver is required for mixed-ownership targets.

#### Native & CI Mixed-Ownership Targets (3 files)

- `terminal-emulator/src/main/jni/termux.c` (fork seams enforce async-signal-safe post-`fork()` child setup, checked winsize clamping, `EINTR`-safe `waitpid`, and child `SIGKILL` + `waitpid` reaping if `SetIntArrayRegion` fails after `fork()`)
- `termux-shared/src/main/cpp/local-socket.cpp` (fork seams enforce strict UTF-16 `NewString`, `SOCK_CLOEXEC`, `ScopedFd` RAII ownership, preserved JNI exception propagation in `JniIds::ensure`, and `noexcept` C++ exception guards on all 10 `extern "C"` JNI entrypoints)
- `.github/workflows/run_tests.yml` (manual `workflow_dispatch` qualification gate running Python, JS, Shell, Workflow, C/C++ format, Linux C/C++ static analysis + fatal ASan/UBSan/TSan harnesses, unit tests, and release APK verification)

#### Build, Configuration, Manifest, and Resource Mixed-Ownership Targets (32 files)

- `.gitignore`, `README.md`, `build.gradle`, `gradle.properties`, `settings.gradle`, `gradlew`, `gradlew.bat`, `gradle/wrapper/gradle-wrapper.jar`, `gradle/wrapper/gradle-wrapper.properties`
- `app/build.gradle`, `app/proguard-rules.pro`, `app/src/main/AndroidManifest.xml`
- `terminal-emulator/build.gradle`, `terminal-emulator/src/main/jni/Android.mk`
- `terminal-view/build.gradle`
- `termux-shared/build.gradle`, `termux-shared/src/main/cpp/Android.mk`
- `app/src/main/res/layout/activity_termux.xml`, `app/src/main/res/layout/view_terminal_toolbar_extra_keys.xml`, `app/src/main/res/layout/view_terminal_toolbar_text_input.xml`, `app/src/main/res/values-night/themes.xml`, `app/src/main/res/values/colors.xml`, `app/src/main/res/values/strings.xml`, `app/src/main/res/values/themes.xml`, `app/src/main/res/xml/root_preferences.xml`, `app/src/main/res/xml/termux_preferences.xml`, `app/src/main/res/xml/termux_terminal_io_preferences.xml`
- `termux-shared/src/main/res/layout/dialog_show_message.xml`, `termux-shared/src/main/res/layout/partial_primary_toolbar.xml`, `termux-shared/src/main/res/values-night/themes.xml`, `termux-shared/src/main/res/values/strings.xml`, `termux-shared/src/main/res/values/themes.xml`

#### Java Mixed-Ownership Targets (121 files)

- **`app` (25 files):**
  `app/src/main/java/com/termux/app/RunCommandService.java`,
  `app/src/main/java/com/termux/app/TermuxActivity.java`,
  `app/src/main/java/com/termux/app/TermuxApplication.java`,
  `app/src/main/java/com/termux/app/TermuxInstaller.java`,
  `app/src/main/java/com/termux/app/TermuxOpenReceiver.java`,
  `app/src/main/java/com/termux/app/TermuxService.java`,
  `app/src/main/java/com/termux/app/activities/HelpActivity.java`,
  `app/src/main/java/com/termux/app/activities/SettingsActivity.java`,
  `app/src/main/java/com/termux/app/api/file/FileReceiverActivity.java`,
  `app/src/main/java/com/termux/app/event/SystemEventReceiver.java`,
  `app/src/main/java/com/termux/app/fragments/settings/TermuxAPIPreferencesFragment.java`,
  `app/src/main/java/com/termux/app/fragments/settings/TermuxPreferencesFragment.java`,
  `app/src/main/java/com/termux/app/fragments/settings/termux/DebuggingPreferencesFragment.java`,
  `app/src/main/java/com/termux/app/fragments/settings/termux/TerminalIOPreferencesFragment.java`,
  `app/src/main/java/com/termux/app/fragments/settings/termux_api/DebuggingPreferencesFragment.java`,
  `app/src/main/java/com/termux/app/terminal/TermuxActivityRootView.java`,
  `app/src/main/java/com/termux/app/terminal/TermuxSessionsListViewController.java`,
  `app/src/main/java/com/termux/app/terminal/TermuxTerminalSessionActivityClient.java`,
  `app/src/main/java/com/termux/app/terminal/TermuxTerminalSessionServiceClient.java`,
  `app/src/main/java/com/termux/app/terminal/TermuxTerminalViewClient.java`,
  `app/src/main/java/com/termux/app/terminal/io/TerminalToolbarViewPager.java`,
  `app/src/main/java/com/termux/app/terminal/io/TermuxTerminalExtraKeys.java`,
  `app/src/main/java/com/termux/filepicker/TermuxDocumentsProvider.java`,
  `app/src/test/java/com/termux/app/TermuxActivityTest.java`,
  `app/src/test/java/com/termux/app/api/file/FileReceiverActivityTest.java`
- **`terminal-emulator` (30 files):**
  `terminal-emulator/src/main/java/com/termux/terminal/ByteQueue.java`,
  `terminal-emulator/src/main/java/com/termux/terminal/KeyHandler.java`,
  `terminal-emulator/src/main/java/com/termux/terminal/Logger.java`,
  `terminal-emulator/src/main/java/com/termux/terminal/TerminalBuffer.java`,
  `terminal-emulator/src/main/java/com/termux/terminal/TerminalColors.java`,
  `terminal-emulator/src/main/java/com/termux/terminal/TerminalEmulator.java`,
  `terminal-emulator/src/main/java/com/termux/terminal/TerminalRow.java`,
  `terminal-emulator/src/main/java/com/termux/terminal/TerminalSession.java`,
  `terminal-emulator/src/main/java/com/termux/terminal/TerminalSessionClient.java`,
  `terminal-emulator/src/main/java/com/termux/terminal/TextStyle.java`,
  `terminal-emulator/src/main/java/com/termux/terminal/WcWidth.java`,
  and 19 modified test files under `terminal-emulator/src/test/java/com/termux/terminal/` (`ApcTest.java`, `ByteQueueTest.java`, `ControlSequenceIntroducerTest.java`, `CursorAndScreenTest.java`, `DecSetTest.java`, `DeviceControlStringTest.java`, `HistoryTest.java`, `KeyHandlerTest.java`, `OperatingSystemControlTest.java`, `RectangularAreasTest.java`, `ResizeTest.java`, `ScreenBufferTest.java`, `ScrollRegionTest.java`, `TerminalRowTest.java`, `TerminalTest.java`, `TerminalTestCase.java`, `TextStyleTest.java`, `UnicodeInputTest.java`, `WcWidthTest.java`)
- **`terminal-view` (6 files):**
  `terminal-view/src/main/java/com/termux/view/GestureAndScaleRecognizer.java`,
  `terminal-view/src/main/java/com/termux/view/TerminalRenderer.java`,
  `terminal-view/src/main/java/com/termux/view/TerminalView.java`,
  `terminal-view/src/main/java/com/termux/view/TerminalViewClient.java`,
  `terminal-view/src/main/java/com/termux/view/textselection/TextSelectionCursorController.java`,
  `terminal-view/src/main/java/com/termux/view/textselection/TextSelectionHandleView.java`
- **`termux-shared` (60 files):**
  `termux-shared/src/main/java/com/termux/shared/activities/ReportActivity.java`,
  `termux-shared/src/main/java/com/termux/shared/android/{AndroidUtils,PackageUtils,PermissionUtils}.java`,
  `termux-shared/src/main/java/com/termux/shared/data/DataUtils.java`,
  `termux-shared/src/main/java/com/termux/shared/file/{FileUtils,FileUtilsErrno,filesystem/FileTypes}.java`,
  `termux-shared/src/main/java/com/termux/shared/interact/{MessageDialogUtils,ShareUtils}.java`,
  `termux-shared/src/main/java/com/termux/shared/logger/Logger.java`,
  `termux-shared/src/main/java/com/termux/shared/models/ReportInfo.java`,
  `termux-shared/src/main/java/com/termux/shared/net/socket/local/{ILocalSocketManager,LocalClientSocket,LocalServerSocket,LocalSocketErrno,LocalSocketManager,LocalSocketManagerClientBase,LocalSocketRunConfig}.java`,
  `termux-shared/src/main/java/com/termux/shared/notification/NotificationUtils.java`,
  `termux-shared/src/main/java/com/termux/shared/reflection/ReflectionUtils.java`,
  `termux-shared/src/main/java/com/termux/shared/settings/preferences/{AppSharedPreferences,SharedPreferenceUtils}.java`,
  `termux-shared/src/main/java/com/termux/shared/settings/properties/{SharedProperties,SharedPropertiesParser}.java`,
  `termux-shared/src/main/java/com/termux/shared/shell/{ArgumentTokenizer,StreamGobbler,am/AmSocketServer,command/ExecutionCommand,command/result/ResultSender,command/runner/app/AppShell}.java`,
  `termux-shared/src/main/java/com/termux/shared/termux/{TermuxBootstrap,TermuxConstants,TermuxUtils}.java`,
  `termux-shared/src/main/java/com/termux/shared/termux/crash/TermuxCrashUtils.java`,
  `termux-shared/src/main/java/com/termux/shared/termux/extrakeys/{ExtraKeyButton,ExtraKeysConstants,ExtraKeysInfo,ExtraKeysView,SpecialButtonState}.java`,
  `termux-shared/src/main/java/com/termux/shared/termux/file/TermuxFileUtils.java`,
  `termux-shared/src/main/java/com/termux/shared/termux/interact/TextInputDialogUtils.java`,
  `termux-shared/src/main/java/com/termux/shared/termux/notification/TermuxNotificationUtils.java`,
  `termux-shared/src/main/java/com/termux/shared/termux/plugins/TermuxPluginUtils.java`,
  `termux-shared/src/main/java/com/termux/shared/termux/settings/preferences/{TermuxAPIAppSharedPreferences,TermuxAppSharedPreferences,TermuxPreferenceConstants}.java`,
  `termux-shared/src/main/java/com/termux/shared/termux/settings/properties/{TermuxPropertyConstants,TermuxSharedProperties}.java`,
  `termux-shared/src/main/java/com/termux/shared/termux/shell/{TermuxShellManager,TermuxShellUtils,am/TermuxAmSocketServer,command/environment/TermuxAppShellEnvironment,command/environment/TermuxShellEnvironment,command/runner/terminal/TermuxSession}.java`,
  `termux-shared/src/main/java/com/termux/shared/termux/terminal/{TermuxTerminalViewClientBase,io/BellHandler,io/TerminalExtraKeys}.java`,
  `termux-shared/src/main/java/com/termux/shared/view/{KeyboardUtils,ViewUtils}.java`

## Narrow Tool-Level Exceptions & Waivers

- **Standing baseline waivers:** None.
- **Narrow tool-level exceptions (per Baseline v1.5 §1 & Python v1.4 §4.1):**
  - `ruff.toml`: omits `PT` (`flake8-pytest-style`) because the repository uses only Python's standard-library `unittest` runner; exempts `S101` and `ANN` in `tools/bootstrap/test_*.py`; exempts `T20` (`print`) in CLI entry-point scripts under `tools/bootstrap/` and `tools/ci/`.
  - `tools/ci/local-verify.sh`: fails closed by default on non-Linux hosts so skipped Linux C/JNI harnesses never count as a pass; `--host-only` explicitly runs non-native host checks while reporting native checks as unverified.

## Manual `workflow_dispatch` CI Rationale

All four workflows (`run_tests.yml`, `bootstrap_validation.yml`, `termux_api_companion.yml`, `signed_release.yml`) intentionally use `workflow_dispatch` (see [docs/CI_RUNNER.md](CI_RUNNER.md)). Because this fork serves a single physical device with strict signing and release boundaries, routine iteration runs locally via `tools/ci/local-verify.sh` and full Linux + Android SDK/NDK qualification and isolated release signing are dispatched explicitly when qualifying changes or cutting a release.

## Verification Commands

### Static, Python, JavaScript, Shell, Workflow, and Format Gates (macOS & Linux)

```bash
ruff check .
ruff format --check .
ty check --error-on-warning --output-format concise
python3 -m unittest discover -s tools/bootstrap -p 'test_*.py'
(cd tools/ci && npm ci --ignore-scripts && npm run check)
shellcheck tools/ci/check-static-profile.sh tools/ci/local-verify.sh \
  tools/ci/restore-robolectric-seed.sh tools/ci/verify-release-apk.sh \
  tools/bootstrap/lsof/build.sh gradlew
actionlint -shellcheck "$(command -v shellcheck)" .github/workflows/*.yml
clang-format --dry-run --Werror tools/ci/jni_cleanup_harness.c \
  termux-shared/src/test/cpp/local-socket-test.cpp \
  termux-shared/src/test/cpp/android/log.h
bash tools/ci/check-static-profile.sh
```

### Linux Native C/C++ Static Analysis & Fatal Sanitizer Gates (Linux / `run_tests.yml`)

```bash
python3 tools/ci/check-jni-cleanup.py --sanitizers require
python3 tools/ci/check-local-sockets.py
```

### Combined Local Gate

```bash
# Full gate on Linux (includes Linux C/JNI + TSan harnesses and Gradle unit tests):
tools/ci/local-verify.sh

# Non-native host checks on Apple Silicon macOS (explicitly marks C/JNI harnesses unverified):
tools/ci/local-verify.sh --host-only
```
