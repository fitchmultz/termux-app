#!/usr/bin/env bash
set -euo pipefail

if [[ $# -ne 4 || ( "$4" != true && "$4" != false ) ]]; then
    printf 'Usage: %s <apk> <version-name> <version-code> <expect-signed:true|false>\n' "$0" >&2
    exit 2
fi

fail() {
    printf '%s\n' "$1" >&2
    exit 1
}

apk=$1
version_name=$2
version_code=$3
expect_signed=$4
[[ -f "$apk" ]] || fail "APK not found: $apk"
build_tools="${ANDROID_HOME:-}/build-tools/37.0.0"
zipalign="${ZIPALIGN:-$build_tools/zipalign}"
aapt="${AAPT:-$build_tools/aapt}"
apksigner="${APKSIGNER:-$build_tools/apksigner}"
fold_cert=221f36cca6e32ee1666bb210046654b26900cd9ea98c2155d0cbe66102060437

"$zipalign" -c -P 16 4 "$apk"
badging="$("$aapt" dump badging "$apk")"
package_header="$(grep '^package: ' <<<"$badging" || true)"
expected_package="package: name='com.termux.api' versionCode='$version_code' versionName='$version_name'"
if [[ "$package_header" != "$expected_package" && "$package_header" != "$expected_package "* ]]; then
    fail "Companion package/version mismatch: expected $expected_package"
fi
grep -Fxq "sdkVersion:'28'" <<<"$badging" || fail "Companion minSdkVersion must be 28"
if grep -Eq '^application-debuggable([[:space:]]|$)' <<<"$badging"; then
    fail "Companion APK must not be application-debuggable"
fi
grep -Fxq "targetSdkVersion:'28'" <<<"$badging" || fail "Companion targetSdkVersion must be 28"
manifest="$("$aapt" dump xmltree "$apk" AndroidManifest.xml)"
grep -Eq 'android:sharedUserId\([^)]+\)="com\.termux"' <<<"$manifest" ||
    fail "Companion sharedUserId must be com.termux"
grep -Eq 'android:extractNativeLibs\([^)]+\)=\(type 0x12\)0x0$' <<<"$manifest" ||
    fail "Companion extractNativeLibs must be false"
grep -Fq '="com.termux.api.TermuxApiReceiver"' <<<"$manifest" ||
    fail "Companion manifest is missing TermuxApiReceiver"

entries="$(unzip -Z1 "$apk")"
grep -Fxq classes.dex <<<"$entries" || fail "Companion APK is missing classes.dex"
if grep -Eq '\.so$' <<<"$entries"; then
    fail "Companion APK unexpectedly contains native libraries"
fi

if [[ "$expect_signed" == true ]]; then
    result="$("$apksigner" verify --verbose --print-certs --min-sdk-version 23 "$apk")"
    grep -Fxq 'Number of signers: 1' <<<"$result" || fail "Companion APK must have exactly one signer"
    grep -Fxiq "V3.0 Signer: certificate SHA-256 digest: $fold_cert" <<<"$result" ||
        fail "Companion APK does not match the Fold signing certificate"
    for scheme in 1 2 3; do
        grep -Eq "^Verified using v$scheme .*: true$" <<<"$result" ||
            fail "Companion APK must verify under signature scheme v$scheme"
    done
else
    if grep -Eiq '^META-INF/([^/]+\.(RSA|DSA|EC|SF)|MANIFEST\.MF|SIG-[^/]+)$' <<<"$entries"; then
        fail "Unsigned companion APK unexpectedly contains JAR signature entries"
    fi
    "$apksigner" --version >/dev/null
    if verify_err="$("$apksigner" verify "$apk" 2>&1 >/dev/null)"; then
        fail "Unsigned companion APK unexpectedly verifies as signed"
    fi
    if ! grep -Fq 'DOES NOT VERIFY' <<<"$verify_err" ||
       ! grep -Eiq 'Missing META-INF/MANIFEST\.MF|No JAR signatures' <<<"$verify_err"; then
        fail "apksigner verify failed unexpectedly (expected unsigned companion APK): $verify_err"
    fi
fi

sha256sum "$apk"
