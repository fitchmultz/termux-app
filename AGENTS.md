# Fold Fork Maintenance

This fork adds native terminal splits, adaptive controls, per-session drafts and an offline tool bundle. Use `fold/main` for current behavior; a published APK corresponds to its release tag.

## Documentation map

1. Start with [FORK_CHANGES.md](FORK_CHANGES.md) for differences from upstream, [FOLD_PROFILE.md](FOLD_PROFILE.md) for device, build and signing constraints, and [docs/TARGET_SDK.md](docs/TARGET_SDK.md) for why `targetSdk 28` is retained. Match `gradle.properties` Fold profile fields to the literal check in `tools/ci/check-static-profile.sh`.
2. For user interactions, read [FOLD_WORKBENCH.md](FOLD_WORKBENCH.md). Trace splits and file staging in `app/src/main/java/com/termux/app/terminal/` (`TerminalPaneLayout.java`, `EvidenceDock.java`).
3. For session and resource lifetimes, read [docs/OWNERSHIP.md](docs/OWNERSHIP.md). For Android process limits, boot scripts and cleanup, see [docs/ANDROID_BACKGROUND.md](docs/ANDROID_BACKGROUND.md).
4. For offline packages, see [tools/bootstrap/README.md](tools/bootstrap/README.md). The separately signed Android companion is covered in [docs/TERMUX_API_COMPANION.md](docs/TERMUX_API_COMPANION.md).
5. For verification workflows and signed updates, see [docs/CI_RUNNER.md](docs/CI_RUNNER.md).

## Maintenance rules

- Target only Mitch's personal Samsung Z Fold 8 (`SM-F971U1`, Android 17 / API 37) without maintaining backwards compatibility for older Android versions or other devices ([FOLD_PROFILE.md](FOLD_PROFILE.md)). Adapt layouts to window geometry and font scale.
- Update [FORK_CHANGES.md](FORK_CHANGES.md) concisely in the same commit as every downstream fix, feature, default, release constraint, or policy change (distinguishing shipped `fold/main` behavior from unmerged candidates).
- Treat `upstream` (`termux/termux-app`) as a selective reference; never optimize for upstream PRs or run wholesale syncs/rebases unless explicitly instructed.
- Always pass `-R fitchmultz/termux-app` to repo-scoped `gh` commands (and use explicit `repos/fitchmultz/termux-app/...` paths for `gh api`) so commands never target `upstream`.
- Never commit APKs, signing material, credentials, device backups, screen recordings, or private host data.

## Fork Engineering Baseline

Follow the [Agentic Engineering Baseline](https://fitchhub.com/standards/agent-baseline.md) for fork-owned changes and the [ownership contracts](docs/OWNERSHIP.md) for shared resources.

For C/JNI or local-socket changes, run both checks on Linux. A macOS skip never satisfies this requirement.

```bash
python3 tools/ci/check-jni-cleanup.py --sanitizers require
python3 tools/ci/check-local-sockets.py
```

## Dependency & Release Boundaries

- Proactively maintain app dependencies, Gradle/AGP, Android SDK/NDK, locked bootstrap packages ([tools/bootstrap/README.md](tools/bootstrap/README.md)), and pinned GitHub Actions using verified stable releases (no unapproved prereleases or speculative churn).
- Preserve package ID `com.termux`, prefix `/data/data/com.termux/files/usr`, `minSdk 28`, [`targetSdk 28`](docs/TARGET_SDK.md), and `arm64-v8a`-only packaging unless explicitly authorized by the owner.
- Routine verification uses `tools/ci/local-verify.sh` on Apple Silicon macOS or Linux and automatic PR review. The Linux run includes both native checks above. On ARM64 Termux, never execute Linux `x86_64` SDK/NDK binaries.
- GitHub Actions workflows (`run_tests.yml`, `bootstrap_validation.yml`, `termux_api_companion.yml`, `signed_release.yml`) are manual `workflow_dispatch` gates ([docs/CI_RUNNER.md](docs/CI_RUNNER.md)). Maintenance authorization never authorizes automatic merging, release tagging/publication, or physical APK installation.
