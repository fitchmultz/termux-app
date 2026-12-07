# Fold-Compatible Termux:API Companion

`.github/workflows/termux_api_companion.yml` builds (and optionally Fold-signs) a compatible `com.termux.api` APK. Android API access (e.g. `termux-clipboard-get`/`set` without the OSC 52 shim) requires **both**:
1. The `termux-api` CLI package inside `$PREFIX` (included in fresh Fold bootstraps; install via `pkg install termux-api` on existing prefixes).
2. The `com.termux.api` Android APK signed with the **exact same Fold certificate** as `com.termux` (`sharedUserId="com.termux"` + unexported broadcast receiver). Never mix stock F-Droid/GitHub plugin APKs with Termux Fold.

## Pinned Source & Exact-Source Library Chain

Audited upstream `termux/termux-api` `v0.53.0` (`6c8eaa223bcc387e6b28146d340acb20712aa3e7`, tree `f7262e96f32bb63c654396a1adc370c89395bec8`, `versionCode 1002`, SDK `24`/`28`/`35`, Java 11 bytecode on Java 21, AGP `8.7.3` / Gradle `8.9`).

Because upstream's `com.termux.termux-app:termux-shared:7bceab88e2` JitPack artifact returns 404, the workflow builds the exact pinned upstream producer sources into an isolated job-local Maven repo across two independent clean rounds (requiring byte-identical unsigned APKs before optional signing in `termux-fold-signing` on `fold/main`).

## Boundary

Workflow dispatch does not auto-publish a GitHub Release, install `com.termux.api`, or grant Android runtime permissions; install the verified signed artifact explicitly and grant only the Android permissions required by the APIs you use.
