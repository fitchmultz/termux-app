# Fold Fork Maintenance

This fork adds native terminal splits, adaptive controls, per-session drafts and an offline tool bundle. Use `fold/main` for current behavior; a published APK corresponds to its release tag.

## Documentation map

1. Start with [FORK_CHANGES.md](FORK_CHANGES.md) for differences from upstream, [FOLD_PROFILE.md](FOLD_PROFILE.md) for device, build and signing constraints, and [docs/TARGET_SDK.md](docs/TARGET_SDK.md) for why `targetSdk 28` is retained. Match `gradle.properties` Fold profile fields to the literal check in `tools/ci/check-static-profile.sh`.
2. For user interactions, read [FOLD_WORKBENCH.md](FOLD_WORKBENCH.md). Trace splits and file staging in `app/src/main/java/com/termux/app/terminal/` (`TerminalPaneLayout.java`, `EvidenceDock.java`).
3. For session and resource lifetimes, read [docs/OWNERSHIP.md](docs/OWNERSHIP.md). For Android process limits, boot scripts and cleanup, see [docs/ANDROID_BACKGROUND.md](docs/ANDROID_BACKGROUND.md).
4. For offline packages, see [tools/bootstrap/README.md](tools/bootstrap/README.md). The separately signed Android companion is covered in [docs/TERMUX_API_COMPANION.md](docs/TERMUX_API_COMPANION.md).
5. For verification workflows and signed updates, see [docs/CI_RUNNER.md](docs/CI_RUNNER.md). For the three-tier standards adoption record and mixed-ownership inventory, see [docs/STANDARDS.md](docs/STANDARDS.md).

## Maintenance rules

- Target only Mitch's personal Samsung Z Fold 8 (`SM-F971U1`, Android 17 / API 37) without maintaining backwards compatibility for older Android versions or other devices ([FOLD_PROFILE.md](FOLD_PROFILE.md)). Adapt layouts to window geometry and font scale.
- Update [FORK_CHANGES.md](FORK_CHANGES.md) concisely in the same commit as every downstream fix, feature, default, release constraint, or policy change (distinguishing shipped `fold/main` behavior from unmerged candidates).
- Treat `upstream` (`termux/termux-app`) as a selective reference; never optimize for upstream PRs or run wholesale syncs/rebases unless explicitly instructed.
- Always pass `-R fitchmultz/termux-app` to repo-scoped `gh` commands (and use explicit `repos/fitchmultz/termux-app/...` paths for `gh api`) so commands never target `upstream`.
- Never commit APKs, signing material, credentials, device backups, screen recordings, or private host data.

## Fork Engineering Baseline

Follow the [Agentic Engineering Baseline](https://fitchhub.com/standards/agent-baseline.md), [Python Engineering Standard](https://fitchhub.com/standards/python.md), [Strict Oxlint and Oxfmt Engineering Standard](https://fitchhub.com/standards/oxlint-oxfmt.md), and [ISO C23 Engineering Standard](https://fitchhub.com/standards/c23.md) under the three-tier upstream-fork ownership model recorded in [docs/STANDARDS.md](docs/STANDARDS.md), alongside the [ownership contracts](docs/OWNERSHIP.md) for shared resources. Keep untouched upstream files pristine.

For C/JNI or local-socket changes, run both checks on Linux (or dispatch `run_tests.yml`). A macOS `--host-only` run never satisfies this requirement.

```bash
python3 tools/ci/check-jni-cleanup.py --sanitizers require
python3 tools/ci/check-local-sockets.py
```

## Dependency & Release Boundaries

- Proactively maintain app dependencies, Gradle/AGP, Android SDK/NDK, locked bootstrap packages ([tools/bootstrap/README.md](tools/bootstrap/README.md)), and pinned GitHub Actions using verified stable releases (no unapproved prereleases or speculative churn).
- Preserve package ID `com.termux`, prefix `/data/data/com.termux/files/usr`, `minSdk 28`, [`targetSdk 28`](docs/TARGET_SDK.md), and `arm64-v8a`-only packaging unless explicitly authorized by the owner.
- Routine verification uses `tools/ci/local-verify.sh` on Linux (or `tools/ci/local-verify.sh --host-only` on Apple Silicon macOS for non-native host checks; default fails closed if Linux C/JNI harnesses cannot run) and automatic PR review. On ARM64 Termux, never execute Linux `x86_64` SDK/NDK binaries.
- Maintenance PRs may merge once required checks, reviews, and branch protections are satisfied. Release tagging, publication, and physical APK installation still require separate authorization.
- GitHub Actions workflows (`run_tests.yml`, `bootstrap_validation.yml`, `termux_api_companion.yml`, `signed_release.yml`) are manual `workflow_dispatch` gates ([docs/CI_RUNNER.md](docs/CI_RUNNER.md)).
