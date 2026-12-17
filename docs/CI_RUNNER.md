# GitHub Actions & Release Workflow

All workflows (`run_tests.yml`, `bootstrap_validation.yml`, `termux_api_companion.yml`, `signed_release.yml`) are manual `workflow_dispatch` gates running on ephemeral GitHub-hosted `ubuntu-24.04` x64 VMs inside the digest-pinned `ubuntu:24.04` container declared in each workflow file.

## Verification Model

- **Routine PRs:** Run `tools/ci/local-verify.sh` locally on Apple Silicon macOS or Linux. It runs pure static profile and bootstrap unit checks (`tools/ci/check-static-profile.sh`), Linux-only C/JNI harnesses on Linux (dispatch `run_tests.yml` from macOS when touching C/JNI or socket code), and `testDebugUnitTest` without building the 96 MB bootstrap archive unless `--apk` or `--release` is passed.
- **Hosted `Fold checks` (`run_tests.yml`):** Fails fast on `gradle/actions/wrapper-validation`, static profile/bootstrap checks, and Linux ASan/UBSan socket & JNI harnesses before Android SDK/NDK setup, restores cached verified bootstrap and Android 17 Robolectric runtime seeds (`tools/ci/restore-robolectric-seed.sh`), runs the native A→B bootstrap incremental check, executes `testDebugUnitTest :app:assembleRelease`, verifies the unsigned `arm64-v8a` APK via `tools/ci/verify-release-apk.sh` (`com.termux`, `FOLD_PROFILE.md` parity, SDK `28`/`28`, 16 KiB zipalign, unsigned), attests build provenance via `actions/attest-build-provenance`, and uploads the unsigned APK.
- **Bootstrap & Companion gates:** `bootstrap_validation.yml` pre-restores snapshot inputs and verifies offline/negative/two-generation bootstrap reproducibility; `termux_api_companion.yml` verifies and optionally signs the pinned `com.termux.api` companion ([TERMUX_API_COMPANION.md](TERMUX_API_COMPANION.md)), reusing an already-green `fold/main` candidate matching the exact workflow commit and contract when `sign_companion=true` and `verify_reproducibility=false`.
- **Isolated signing:** Signer jobs run on separate VMs with no repo checkout, composite actions, or Gradle execution inside the `termux-fold-signing` environment, cleaning up temporary key material on exit.

## Creating a signed update

`signed_release.yml` verifies and signs an **exact annotated tag**. When `verify_reproducibility=false` (default) and a successful `run_tests.yml` run on `fold/main` matches the exact tagged commit, it verifies the unsigned APK's GitHub build-provenance attestation (`gh attestation verify --signer-workflow fitchmultz/termux-app/.github/workflows/run_tests.yml --signer-digest <commit> --source-ref refs/heads/fold/main --source-digest <commit> --deny-self-hosted-runners`), skips full SDK/NDK/Gradle rebuilds, and runs `tools/ci/verify-release-apk.sh` before isolated signing. Pass `verify_reproducibility=true` to force two byte-identical clean local rebuilds:

1. Bump `foldVersionName` (`0.119.0-fold.N`) and strictly higher `foldVersionCode` in `gradle.properties`, update `FOLD_PROFILE.md` and `FORK_CHANGES.md`, pass `tools/ci/local-verify.sh`, and merge to `fold/main`.
2. Push a new **annotated** tag `fold-v<versionName>` (optional `-rcN`) on the approved `fold/main` commit—never move or reuse tags.
3. Dispatch `signed_release.yml` on `fold/main` with `release_tag=fold-v<versionName>` and `publish_release=false` (or `true` only when publishing a public GitHub Release).
4. Download and verify the signed output (`SHA256SUMS`, `PROVENANCE`, package ID, version, and signing cert) before following the [installation boundary](../FOLD_PROFILE.md#installation-boundary):
   - **Private artifact mode (`publish_release=false`):**
     ```sh
     gh run download RUN_ID -R fitchmultz/termux-app --name termux-fold-signed-RUN_ID-ATTEMPT --dir DIR
     (cd DIR && sha256sum -c SHA256SUMS)
     ```
   - **Public GitHub Release mode (`publish_release=true`, which skips Actions artifact upload and attaches assets to the exact release tag):**
     ```sh
     RELEASE_TAG=fold-v0.119.0-fold.20 # set to the exact dispatched release_tag (including any -rcN suffix)
     gh release download "$RELEASE_TAG" -R fitchmultz/termux-app --dir DIR
     (cd DIR && sha256sum -c SHA256SUMS)
     ```

Expected Fold signing certificate SHA-256 (`termux-fold-release`, enforced by `signed_release.yml`): `22:1F:36:CC:A6:E3:2E:E1:66:6B:B2:10:04:66:54:B2:69:00:CD:9E:A9:8C:21:55:D0:CB:E6:61:02:06:04:37`. The offline encrypted PKCS12 keystore backup lives in Proton Pass.
