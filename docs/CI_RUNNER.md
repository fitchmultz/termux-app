# GitHub Actions & Release Workflow

Workflows run on ephemeral GitHub-hosted `ubuntu-26.04` x64 VMs inside the digest-pinned `ubuntu:26.04` container declared in each workflow file. Because this repository is public, GitHub-hosted Linux runner minutes are free.

The container toolchain pins Python `3.15.3` (matching `.python-version`), Clang 22, checksum-pinned ShellCheck `0.12.0`, Android `cmdline-tools 24.0`, and `gh v2.108.0` alongside checksum-verified `ruff`, `ty`, and `actionlint`. `actions/setup-java` selects Eclipse Temurin JDK 25 LTS with `check-latest: true`, so each run resolves the current patch within JDK 25. The exact version is logged in the setup step. Because `actionlint` 1.7.12 predates built-in support for the GitHub-hosted `ubuntu-26.04` runner label, `.github/actionlint.yaml` lists `ubuntu-26.04` under `self-hosted-runner.labels` solely so `actionlint` validates the workflow files; jobs still execute on GitHub-hosted `ubuntu-26.04` VMs.

## Trigger & Verification Model

- **Automatic PR & push gates:** `run_tests.yml` runs automatically on pull requests and pushes to `main`, while `bootstrap_validation.yml` and the build/test job of `termux_api_companion.yml` run automatically on path-filtered pull requests and pushes to `main` (all three also remain manually dispatchable via `workflow_dispatch`).
- **Dispatched signing, release publication & Fold 8 installation:** `signed_release.yml` (`publish_release=true` for `:app` updates on a new annotated tag) and `termux_api_companion.yml` (`sign_companion=true` on `main` for `:termux-api` artifact signing without an `:app` tag or GitHub Release) are `workflow_dispatch` jobs; when a new `:app` or `:termux-api` APK is built for Fold 8, agents dispatch the applicable signing workflow, verify the signed artifact(s), and install them in place on Mitch's Fold 8 over ADB (`adb install -r`) per [AGENTS.md](../AGENTS.md).
- **Local verification:** Run `tools/ci/local-verify.sh` on Linux for the full local gate (Gradle wrapper verification, static profile checks, cross-language file sizes via `tools/check-size.sh`, waiver enforcement via `tools/ci/check-waivers.mjs --probe`, action-pin checks via `tools/ci/check-action-pins.mjs`, Python `ruff`/`ty`/`unittest -W error`, JS `oxlint`/`oxfmt`/`tsrs`/`tsc` (CI also runs `npm audit`), ShellCheck, `actionlint`, C/C++ `clang-format`, Linux C/JNI static analysis and fatal ASan/LSan/UBSan/TSan harnesses, plus Gradle `testDebugUnitTest` and `lintDebug`), or `tools/ci/local-verify.sh --host-only` on Apple Silicon macOS for non-native host checks. Default runs fail closed if Linux C/JNI harnesses cannot execute, and routine runs skip building the bootstrap archive even with `--apk` or `--release`. Use `--rebuild-bootstrap` for a standalone archive.
- **Hosted `Fold checks` (`run_tests.yml`):** Fails fast on `gradle/actions/wrapper-validation`, static profile, file-size, waiver (`--probe`), and workflow action-pin checks, bootstrap/CI helper `unittest -W error` suites, Python/JS/Shell/Workflow/`clang-format` gates, before Android SDK/NDK setup. After SDK/NDK setup, it compiles and analyzes the JNI sources with both host and NDK Clang, runs the Linux ASan/LSan/UBSan, TSan, release, and UTF codec fuzz harnesses, restores Android 17 Robolectric runtime seeds (`tools/ci/restore-robolectric-seed.sh`), runs `-PminSdkVersion=37 lintDebug` with warnings as errors, then executes `testDebugUnitTest` and `:app:assembleRelease` with the original install settings, verifies the unsigned `arm64-v8a` APK via `tools/ci/verify-release-apk.sh` (`com.termux`, `gradle.properties` metadata parity, minimum and target SDK 28, non-debuggable, uncompressed AArch64 libraries with 16 KiB ELF and ZIP alignment, no bootstrap asset, under 6,000,000 bytes, unsigned), attests build provenance via `actions/attest-build-provenance`, and uploads the unsigned APK.
- **Bootstrap & Companion gates:** `bootstrap_validation.yml` pre-restores snapshot inputs and verifies offline, negative, and two-generation bootstrap reproducibility; `termux_api_companion.yml` tests and builds the in-tree [Termux:API companion](TERMUX_API_COMPANION.md) automatically on PRs/pushes, with optional isolated signing on `main` when manually dispatched with `sign_companion=true`.
- **Isolated signing:** Signer jobs run on separate VMs in `termux-fold-signing`. They check out the workflow commit without persisting credentials, run no Gradle build, and clean up temporary key material on exit.

### JVM test workers

Gradle distributes test classes across separate JVMs for `:app`, `:termux-api`, `:termux-shared`, and `:terminal-view` inside the existing jobs. Each module uses up to two workers by default, or one if fewer than four processors are available. Set `-PfoldTestForks=1` to use one test worker per module when debugging. Gradle's worker limit still applies across modules. The fast, pure-JVM `:terminal-emulator` suite uses one worker.

Tests run sequentially inside each worker. Give each test its own writable files with `TemporaryFolder` or `Files.createTempDirectory`, and restore any JVM-wide state in teardown so classes can safely share a worker.

## Creating a signed update

`signed_release.yml` requires an **annotated tag on the workflow commit**. Dispatch from `main` while it still points at the qualified revision. When `verify_reproducibility=false` (default) and a successful `run_tests.yml` run on `main` matches the exact tagged commit, it verifies the unsigned APK's GitHub build-provenance attestation (`gh attestation verify --signer-workflow fitchmultz/termux-app/.github/workflows/run_tests.yml --signer-digest <commit> --source-ref refs/heads/main --source-digest <commit> --deny-self-hosted-runners`), skips full SDK/NDK/Gradle rebuilds, and runs `tools/ci/verify-release-apk.sh` before isolated signing. Both paths build or verify the standalone recovery ZIP against the tagged lock and include it with the signed APK in `SHA256SUMS`. Pass `verify_reproducibility=true` to require two byte-identical builds of each artifact:

1. Bump `foldVersionName` and a strictly higher `foldVersionCode` in `gradle.properties`, update `FORK_CHANGES.md` (and `FOLD_PROFILE.md` if defaults changed), pass CI (or `tools/ci/local-verify.sh` on Linux; `tools/ci/local-verify.sh --host-only` on macOS runs non-native host checks only and never replaces the required Linux C/JNI harnesses via `check-jni-cleanup.py` and `check-local-sockets.py` locally on Linux or via `run_tests.yml` on PRs), and merge to `main`.
2. Push a new **annotated** tag `fold-v<versionName>` (optional `-rcN`) on the approved `main` commit; never move or reuse tags.
3. Dispatch `signed_release.yml` on `main` with `release_tag=fold-v<versionName>` and `publish_release=false` (or `true` only when publishing a public GitHub Release).
4. Download and verify the signed output (`SHA256SUMS`, `PROVENANCE`, package ID, version, and signing cert) before following the [installation boundary](../FOLD_PROFILE.md#installation-boundary):
   - **Workflow artifact mode (`publish_release=false`, uploads a GitHub Actions artifact on this public repo without creating a GitHub Release):**
     ```sh
     gh run download RUN_ID -R fitchmultz/termux-app --name termux-fold-signed-RUN_ID-ATTEMPT --dir DIR
     (cd DIR && sha256sum -c SHA256SUMS)
     ```
   - **Public GitHub Release mode (`publish_release=true`, which skips Actions artifact upload and attaches assets to the exact release tag):**
     ```sh
     RELEASE_TAG='fold-v<versionName>' # set to the exact dispatched release_tag (including any -rcN suffix)
     gh release download "$RELEASE_TAG" -R fitchmultz/termux-app --dir DIR
     (cd DIR && sha256sum -c SHA256SUMS)
     ```
5. For each published release bump, update the published APK link and version in `README.md` to the verified release tag.

Expected Fold signing certificate SHA-256 (`termux-fold-release`, enforced by `signed_release.yml`): `22:1F:36:CC:A6:E3:2E:E1:66:6B:B2:10:04:66:54:B2:69:00:CD:9E:A9:8C:21:55:D0:CB:E6:61:02:06:04:37`. The offline encrypted PKCS12 keystore backup lives in Proton Pass.
