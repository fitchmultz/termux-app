# Engineering Standards

This repository is a personal single-owner fork of `termux/termux-app` (`main`) targeting Mitch's Samsung Z Fold 8 (`SM-F971U1`, Android 17 / API 37). Apply these standards to all fork-owned and modified code; avoid gratuitous churn on untouched upstream files, but never let upstream alignment block deleting dead code or modernizing code we touch.

## Canonical Standards

- [Agentic Engineering Baseline](https://fitchhub.com/standards/agent-baseline.md)
- [Python Engineering Standard](https://fitchhub.com/standards/python.md)
- [Strict Oxlint and Oxfmt Engineering Standard](https://fitchhub.com/standards/oxlint-oxfmt.md)
- [ISO C23 Engineering Standard](https://fitchhub.com/standards/c23.md)

## Active Quality Gates

- **Python (`tools/bootstrap/*.py`, `tools/ci/*.py`):** Python `3.15.3` (`.python-version`), `ruff` (`py315` target in `ruff.toml`), `ty` (`ty.toml`, `respect-type-ignore-comments = false` with strict error rules), and standard-library `unittest` tests. Narrow `ruff.toml` exemptions: omits `PT` (`unittest`-only repo), exempts `S101` and `ANN` in `tools/bootstrap/test_*.py`, and exempts `T20` (`print`) in CLI scripts.
- **JavaScript (`tools/ci/generate-pi-kitty-fixture.mjs`):** Node.js 26 with `oxlint`, `oxfmt`, and `tsc` (`allowJs` + `checkJs`) configured under `tools/ci/`.
- **C and C++ (production JNI + host harnesses):** `.clang-format`, ISO C23 for `tools/ci/jni_cleanup_harness.c`, and ISO C++23 for `local-socket.cpp` and `termux-shared/src/test/cpp/local-socket-test.cpp`. Both Linux gates use Clang static analysis, fatal ASan/LSan/UBSan, and an `-O2` runtime pass. JNI also enables Clang's function sanitizer; sockets run a separate fatal TSan pass. Before running sanitized harnesses, the gates verify that each runtime detects its injected fault and exits nonzero.
- **Shell & GitHub Actions:** Checksum-pinned ShellCheck `0.12.0` on fork-owned `.sh` scripts and `gradlew`, plus `actionlint` on `.github/workflows/*.yml`. External actions use 40-character commit SHAs, container images use SHA-256 digests, manually downloaded quality tools (`ruff`, `ty`, `actionlint`, `shellcheck`) and `gh` CLI verify pinned SHA-256 checksums, and Android command-line tools are fetched by pinned archive ID (`17093898`) via `android-actions/setup-android`.
- **Java & Documentation:** Fork-owned and modified Java code across `app/`, `terminal-emulator/`, `terminal-view/`, `termux-shared/`, and `termux-api/` enforces Baseline Axes 1 to 4 and [docs/OWNERSHIP.md](OWNERSHIP.md).

## Running Verification

Run `tools/ci/local-verify.sh` on Linux for the full local gate (or `tools/ci/local-verify.sh --host-only` on Apple Silicon macOS for non-native host checks; default fails closed when Linux C/JNI harnesses cannot run). CI gates are defined in `.github/workflows/` (`run_tests.yml`, `bootstrap_validation.yml`, and the `termux_api_companion.yml` build/test job run automatically on PRs and pushes; `signed_release.yml` and companion signing remain manual; see [docs/CI_RUNNER.md](CI_RUNNER.md)).
