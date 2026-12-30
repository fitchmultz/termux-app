# Fold Fork Maintenance

This fork adds native terminal splits, adaptive controls, per-session drafts, and an offline tool bundle. Use `main` for current behavior; a published APK corresponds to its release tag.

## Documentation map

1. Start with [FORK_CHANGES.md](FORK_CHANGES.md) for differences from upstream, [FOLD_PROFILE.md](FOLD_PROFILE.md) for device, build, and signing constraints, and [docs/TARGET_SDK.md](docs/TARGET_SDK.md) for why `targetSdk 28` is retained. `gradle.properties` is the single source of truth for Fold profile metadata.
2. For user interactions, read [FOLD_WORKBENCH.md](FOLD_WORKBENCH.md). Trace splits and file staging in `app/src/main/java/com/termux/app/terminal/` (`TerminalPaneLayout.java`, `EvidenceDock.java`).
3. For session and resource lifetimes, read [docs/OWNERSHIP.md](docs/OWNERSHIP.md). For Android process limits, boot scripts, and cleanup, see [docs/ANDROID_BACKGROUND.md](docs/ANDROID_BACKGROUND.md).
4. For offline packages, see [tools/bootstrap/README.md](tools/bootstrap/README.md). The separately signed Android companion is covered in [docs/TERMUX_API_COMPANION.md](docs/TERMUX_API_COMPANION.md).
5. For verification workflows and signed updates, see [docs/CI_RUNNER.md](docs/CI_RUNNER.md). For active engineering standards, pinned versions, and standing waivers, see [docs/STANDARDS.md](docs/STANDARDS.md) and [.fitchhub/standards-record.json](.fitchhub/standards-record.json).

## Maintenance rules

- Target only Mitch's personal Samsung Z Fold 8 (`SM-F971U1`, Android 17 / API 37) without maintaining backwards compatibility for older Android versions or other devices ([FOLD_PROFILE.md](FOLD_PROFILE.md)). Adapt layouts to window geometry and font scale.
- Update [FORK_CHANGES.md](FORK_CHANGES.md) concisely on releases or major behavior changes (not on every routine commit).
- Treat `upstream` (`termux/termux-app`) as a selective reference; never optimize for upstream PRs or run wholesale syncs/rebases unless explicitly instructed.
- Always pass `-R fitchmultz/termux-app` to repo-scoped `gh` commands (and use explicit `repos/fitchmultz/termux-app/...` paths for `gh api`) so commands never target `upstream`.
- Never commit APKs, signing material, credentials, device backups, screen recordings, or private host data.

## Fork Engineering Baseline

Because upstream sync is retired (`upstream` is a selective reference only), active fork modules have graduated to Tier 2 ownership under the [Agentic Engineering Baseline](https://fitchhub.com/standards/agent-baseline.md) (Axes 1 to 4) and linked language standards ([Python](https://fitchhub.com/standards/python.md), [Oxlint/Oxfmt](https://fitchhub.com/standards/oxlint-oxfmt.md), [ISO C23](https://fitchhub.com/standards/c23.md)), plus [ownership contracts](docs/OWNERSHIP.md) ([docs/STANDARDS.md](docs/STANDARDS.md)). Pinned standard versions, owner-approved standing waivers, and any per-file size overrides live in [.fitchhub/standards-record.json](.fitchhub/standards-record.json); do not duplicate standard rule sets here. Avoid gratuitous churn on untouched upstream files, but never let upstream alignment block deleting dead code or modernizing code we touch.

Before writing new code, search the repository for existing functions that already do what you need, and call them instead of writing your own.

**No pointless tests:** Never add or keep tautological, always-passing, constant-echo, mock-echo, or ceremonial tests. Every test must falsifiably fail on a realistic Fold 8, Android 17, VT, native, lifecycle, or bootstrap defect.

For C/JNI or local-socket changes, run both checks on Linux (either locally or via `run_tests.yml`, which now runs automatically on PRs and pushes on GitHub's free public Linux runners). A macOS `--host-only` run never satisfies this requirement.

```bash
python3 tools/ci/check-jni-cleanup.py --sanitizers require
python3 tools/ci/check-local-sockets.py
```

## Dependency & Release Boundaries

- Proactively maintain app dependencies, Gradle/AGP, Android SDK/NDK, locked bootstrap packages ([tools/bootstrap/README.md](tools/bootstrap/README.md)), and pinned GitHub Actions using verified stable releases (no unapproved prereleases or speculative churn).
- Preserve package ID `com.termux`, prefix `/data/data/com.termux/files/usr`, [`targetSdk 28`](docs/TARGET_SDK.md), and `arm64-v8a`-only packaging unless explicitly authorized by the owner.
- Routine local verification uses `tools/ci/local-verify.sh` on Linux (or `tools/ci/local-verify.sh --host-only` on Apple Silicon macOS for non-native host checks; default fails closed if Linux C/JNI harnesses cannot run). On ARM64 Termux, never execute Linux `x86_64` SDK/NDK binaries.
- Maintenance PRs may merge once required checks, reviews, and branch protections are satisfied.
- **Automatic Fold 8 release & APK installation:** Whenever a new `:app` or `:termux-api` APK is built for deployment (or after merging `:app` / `:termux-api` changes to `main` for a new Fold update), bump only the affected module's monotonic version metadata without reusing tags:
  - For `:app` updates, push a new annotated `fold-v<versionName>` tag, dispatch `signed_release.yml` (`publish_release=true`) to sign and publish the GitHub Release, and verify `SHA256SUMS` from the release.
  - For `:termux-api` updates (without requiring an `:app` tag or GitHub Release when updating the companion alone), dispatch `termux_api_companion.yml` (`sign_companion=true`) on `main` and match the downloaded `termux-api-signed` APK's SHA-256 against the signed verification step's digest from that run.
  - For every APK being installed, verify `apksigner verify` (expected Fold signing cert SHA-256 `221f36cca6e32ee1666bb210046654b26900cd9ea98c2155d0cbe66102060437`) and confirm a strictly higher `versionCode`. Before replacing `com.termux` (which restarts the app process and kills live terminal sessions), check `ssh fold8` for active uncheckpointed jobs/sessions and defer replacement if active work cannot be confirmed safe (unless Mitch explicitly requested an immediate install). Connect to Mitch's Fold 8 (`SM-F971U1`) over ADB (discovering wireless ADB `_adb-tls-connect._tcp` and connecting over the phone's Tailscale address when not already attached) and install in place with `adb install -r` (install `com.termux.api` before `com.termux` when updating both; never uninstall, which wipes `/data/data/com.termux`). Confirm the updated `versionCode`/`versionName` via `dumpsys package`, run a live smoke check over `ssh fold8` (`TERMUX_VERSION` and `termux-battery-status` when updating the companion), and clean up temporary downloaded APK files. If ADB is unreachable, report the blocker clearly rather than skipping silently.
- `run_tests.yml`, `bootstrap_validation.yml`, and the `termux_api_companion.yml` build/test job run automatically on PRs and pushes; `signed_release.yml` (`publish_release=true`) and companion signing (`sign_companion=true`) are dispatched via `workflow_dispatch` ([docs/CI_RUNNER.md](docs/CI_RUNNER.md)).
