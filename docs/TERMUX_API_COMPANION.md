# Termux:API for Termux Fold

Android commands such as `termux-battery-status` and `termux-clipboard-get` need both the CLI and a separately installed companion APK:

1. Fresh Fold prefixes include the `termux-api` package. On existing prefixes, run `pkg install termux-api` if it is missing.
2. Install the Fold-signed `com.termux.api` APK and grant the Android permissions needed by the commands you use. The companion and `com.termux` must share the **same signing certificate** and `sharedUserId="com.termux"`. A stock F-Droid or GitHub plugin cannot be mixed with Termux Fold.

`$PREFIX/libexec/termux-api` sends `api_method` to the non-exported `com.termux.api.TermuxApiReceiver`. The companion also retains the upstream same-UID socket listener and CLI result protocol.

Notification reply actions bind reply text to the `REPLY` shell parameter via argv (`sh -c 'REPLY=$1; shift; <action>' _ <reply>`) instead of interpolating into the shell string. This is an intentional breaking change from upstream: quote `"$REPLY"` in reply templates (for example, `send-msg "$REPLY"`) so multiword replies and wildcards (`*`, `?`, `[...]`) arrive as a single literal argument rather than undergoing word splitting and globbing.

## Build and verify

The in-tree `:termux-api` module is based on [termux/termux-api v0.54.1](https://github.com/termux/termux-api/tree/7d907a41dc4812a0177c0afa1afe2263c7bd165c) (GPLv3). Fold version `0.54.1-fold.5` uses version code `1009` (upstream `1004`). It uses this checkout's `:termux-shared` directly, with the same Java 25 LTS, Android SDK, and ARM64 [Fold profile](../FOLD_PROFILE.md) as `:app`. `:termux-api` keeps `targetSdk 28` because `sharedUserId="com.termux"` couples its SELinux domain with `com.termux` ([TARGET_SDK.md](TARGET_SDK.md)). R8 shrinks code and resources while retaining named notification icons. No JNI libraries are packaged.

```sh
./gradlew :termux-api:testDebugUnitTest :termux-api:assembleRelease
```

This produces `termux-api/build/outputs/apk/release/termux-api-release-unsigned.apk`. The **Termux API companion** workflow (`termux_api_companion.yml`) runs build and unit-test verification automatically on PRs and pushes to `main`, while signing remains manual: dispatch it on `main` with `sign_companion=true` for an installable artifact. The workflow checks the APK and passes it to the isolated `termux-fold-signing` job, which verifies its digest, signs it, and checks the Fold certificate. Download `termux-api-signed` from that run. The workflow does not publish a release, install an APK, or grant permissions.
