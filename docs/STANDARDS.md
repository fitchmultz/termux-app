# Engineering Standards

This repository is a personal single-owner fork of `termux/termux-app` (`main`) targeting Mitch's Samsung Z Fold 8 (`SM-F971U1`, Android 17 / API 37). Because upstream sync is retired (`upstream` is a selective reference only), active fork modules have graduated to Tier 2 ownership. Avoid gratuitous churn on untouched upstream files, but never let upstream alignment block deleting dead code or modernizing code we touch.

## Canonical Standards & Repository Record

- [Agentic Engineering Baseline](https://fitchhub.com/standards/agent-baseline.md)
- [Python Engineering Standard](https://fitchhub.com/standards/python.md)
- [Strict Oxlint and Oxfmt Engineering Standard](https://fitchhub.com/standards/oxlint-oxfmt.md)
- [ISO C23 Engineering Standard](https://fitchhub.com/standards/c23.md)

Pinned standard versions, any owner-approved standing waivers, and finite `sizeOverrides` live in [`.fitchhub/standards-record.json`](../.fitchhub/standards-record.json). Executable configs (`ruff.toml`, `ty.toml`, `tools/ci/.oxlintrc.json`, `tools/ci/.oxfmtrc.json`, `tools/ci/tsconfig.json`, `.clang-format`, `.github/actionlint.yaml`) own per-tool rules; do not duplicate rule lists in documentation.

## Active Quality Gates

- **Repository record, file sizes & supply-chain pins:** `tools/ci/check-waivers.mjs --probe` validates [`.fitchhub/standards-record.json`](../.fitchhub/standards-record.json), `tools/check-size.sh` enforces cross-language byte and line ceilings, including Java and Gradle (generated and vendored paths match `.gitattributes` and `.ignore`), and `tools/ci/check-action-pins.mjs` enforces commit-SHA action pins and digest-pinned container images in workflows and local action metadata, and checks heredocs in steps and shell scripts.
- **Python:** `ruff` (lint and format), `ty` (strict type checking), and standard-library `unittest` run with `-W error`, configured by `.python-version`, `ruff.toml`, and `ty.toml`.
- **JavaScript:** The `tools/ci/` package checks all maintained scripts with type-aware Oxlint, the compiler-comment plugin, Oxfmt, and strict TypeScript (`checkJs`, `skipLibCheck: false`). Connected CI also runs `npm audit`.
- **C23 & C++23:** Production C++23 builds with `-fno-exceptions -fno-rtti`, `clang-format` enforces `.clang-format` across tracked native C/C++ source and header files, and Linux native gates (`tools/ci/check-jni-cleanup.py` and `tools/ci/check-local-sockets.py`) run host and Android NDK Clang Static Analyzer with per-translation-unit compilation. Linux runs fatal ASan/LSan/UBSan, separate TSan, optimized harnesses, sanitizer fault controls, and libFuzzer on both JNI UTF converters.
- **Shell & GitHub Actions:** `tools/ci/check-sources.sh` runs ShellCheck on tracked scripts including `gradlew`, actionlint on workflows, and clang-format on the native sources.
- **Java & Android:** `javac -Xlint:all -Werror` for both production and tests (two framework annotations from Robolectric’s Android 17 runtime are compile-only test inputs) and full Android [`-PminSdkVersion=37 lintDebug`](TARGET_SDK.md) in a separate invocation from packaging (`abortOnError = true`, `warningsAsErrors = true`) across all modules, enforcing Baseline Axes 1 to 4 and [docs/OWNERSHIP.md](OWNERSHIP.md).

## Running Verification

Run `tools/ci/local-verify.sh` on Linux for the full local gate (or `tools/ci/local-verify.sh --host-only` on Apple Silicon macOS for non-native host checks; default fails closed when Linux C/JNI harnesses cannot run). CI gates are defined in `.github/workflows/` (`run_tests.yml`, `bootstrap_validation.yml`, and the `termux_api_companion.yml` build/test job run automatically on PRs and pushes; `signed_release.yml` and companion signing remain manual; see [docs/CI_RUNNER.md](CI_RUNNER.md)).
