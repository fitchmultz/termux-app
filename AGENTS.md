# Fold Fork Maintenance

- Target the Samsung Z Fold 8 (`SM-F971U1`, Android 17) as daily driver and Z Fold 8 Ultra (`SM-F976U1`) as regression target without model-name gating ([FOLD_PROFILE.md](FOLD_PROFILE.md)). Adapt layouts to window geometry and font scale.
- Update [FORK_CHANGES.md](FORK_CHANGES.md) concisely in the same commit as every downstream fix, feature, default, release constraint, or policy change (distinguishing shipped `fold/main` behavior from unmerged candidates).
- Treat `upstream` (`termux/termux-app`) as a selective reference; never optimize for upstream PRs or run wholesale syncs/rebases unless explicitly instructed.
- Always pass `-R fitchmultz/termux-app` to repo-scoped `gh` commands (and use explicit `repos/fitchmultz/termux-app/...` paths for `gh api`) so commands never target `upstream`.
- Never commit APKs, signing material, credentials, device backups, screen recordings, or private host data.

## Dependency & Release Boundaries

- Proactively maintain app dependencies, Gradle/AGP, Android SDK/NDK, locked bootstrap packages ([tools/bootstrap/README.md](tools/bootstrap/README.md)), and pinned GitHub Actions using verified stable releases (no unapproved prereleases or speculative churn).
- Preserve package ID `com.termux`, prefix `/data/data/com.termux/files/usr`, `minSdk 24`, `targetSdk 28`, and `arm64-v8a`-only packaging unless explicitly authorized by the owner.
- Routine verification uses `tools/ci/local-verify.sh` on Apple Silicon macOS or Linux (plus Linux runs of `tools/ci/check-jni-cleanup.py` and `tools/ci/check-local-sockets.py` when C/JNI or socket code changes) and automatic PR review. On ARM64 Termux, never execute Linux `x86_64` SDK/NDK binaries.
- GitHub Actions workflows (`run_tests.yml`, `bootstrap_validation.yml`, `termux_api_companion.yml`, `signed_release.yml`) are manual `workflow_dispatch` gates ([docs/CI_RUNNER.md](docs/CI_RUNNER.md)). Maintenance authorization never authorizes automatic merging, release tagging/publication, or physical APK installation.
