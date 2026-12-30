# Engineering Standards

This repository is a personal single-owner fork of `termux/termux-app` (`main`) targeting Mitch's Samsung Z Fold 8 (`SM-F971U1`, Android 17 / API 37). Because upstream sync is retired (`upstream` is a selective reference only), active fork modules have graduated to Tier 2 ownership. Avoid gratuitous churn on untouched upstream files, but never let upstream alignment block deleting dead code or modernizing code we touch.

## Canonical Standards & Repository Record

- [Agentic Engineering Baseline](https://fitchhub.com/standards/agent-baseline.md)
- [Python Engineering Standard](https://fitchhub.com/standards/python.md)
- [Strict Oxlint and Oxfmt Engineering Standard](https://fitchhub.com/standards/oxlint-oxfmt.md)
- [ISO C23 Engineering Standard](https://fitchhub.com/standards/c23.md)

Pinned standard versions, owner-approved standing waivers (including the Fold 8 `targetSdkVersion=28` / `NewApi` / `InlinedApi` waiver), and any finite `sizeOverrides` live in [`.fitchhub/standards-record.json`](../.fitchhub/standards-record.json). Executable configs (`ruff.toml`, `ty.toml`, `tools/ci/.oxlintrc.json`, `tools/ci/.oxfmtrc.json`, `tools/ci/tsconfig.json`, `.clang-format`, `.github/actionlint.yaml`) own per-tool rules; do not duplicate rule lists in documentation.

## Active Quality Gates

- **Repository record, file sizes & supply-chain pins:** `tools/ci/check-waivers.mjs --probe` validates [`.fitchhub/standards-record.json`](../.fitchhub/standards-record.json), `tools/check-size.sh` enforces cross-language byte and line ceilings (synchronized with `.gitattributes` and `.ignore`), `tools/ci/check-java-size.sh` enforces Java module file-size ceilings, and `tools/ci/check_action_pins.py` enforces commit-SHA action pins and digest-pinned container images in `.github/workflows/`.
- **Python (v1.6):** `ruff` (lint and format), `ty` (strict type checking), and standard-library `unittest` run with `-W error`, configured by `.python-version`, `ruff.toml`, and `ty.toml`.
- **JavaScript (Oxlint/Oxfmt v6.4):** `oxlint`, `oxfmt`, `tsrs`, `tsc`, and `npm audit` configured under `tools/ci/`.
- **C23 (v1.4) & C++23:** Production C++23 builds with `-fno-exceptions -fno-rtti`, `clang-format` enforces `.clang-format` across all 9 native C/C++ source and header files, and Linux native gates (`tools/ci/check-jni-cleanup.py` and `tools/ci/check-local-sockets.py`) run host and Android NDK Clang Static Analyzer plus fatal ASan/LSan/UBSan/TSan and `-O2` harnesses with upfront fault-injection sanitizer probes.
- **Shell & GitHub Actions:** Checksum-pinned ShellCheck on tracked shell scripts and `gradlew`, plus `actionlint` (with `.github/actionlint.yaml`) on `.github/workflows/*.yml`.
- **Java & Android:** `javac -Xlint:all -Werror` and full Android `lintDebug` (`abortOnError = true`, `warningsAsErrors = true`) across all modules, enforcing Baseline Axes 1 to 4 and [docs/OWNERSHIP.md](OWNERSHIP.md).

## Running Verification

Run `tools/ci/local-verify.sh` on Linux for the full local gate (or `tools/ci/local-verify.sh --host-only` on Apple Silicon macOS for non-native host checks; default fails closed when Linux C/JNI harnesses cannot run). CI gates are defined in `.github/workflows/` (`run_tests.yml`, `bootstrap_validation.yml`, and the `termux_api_companion.yml` build/test job run automatically on PRs and pushes; `signed_release.yml` and companion signing remain manual; see [docs/CI_RUNNER.md](CI_RUNNER.md)).
