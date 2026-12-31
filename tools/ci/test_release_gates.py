"""Host regressions for release APK verification and static Fold profile gates."""

from __future__ import annotations

import hashlib
import json
import re
import shutil
import struct
import subprocess
import unittest
import zipfile
from pathlib import Path

from check_static_profile import validate_repo
from ci_test_support import CI, ROOT, HostTest
from verify_release_apk import verify_apk

BADGING = """\
package: name='com.termux' versionCode='42' versionName='0.1.0-fold.1' platformBuildVersionCode='37'
sdkVersion:'28'
targetSdkVersion:'28'
application-label:'Termux Fold'
native-code: 'arm64-v8a'
"""
ELF_HEADER = struct.Struct("<16sHHIQQQIHHHHHH")
PROGRAM_HEADER = struct.Struct("<IIQQQQQQ")
LIB_DIR = "lib/arm64-v8a/"


def elf(
    *,
    machine: int = 183,
    ident: bytes = b"\x7fELF\x02\x01\x01",
    align: int = 16384,
    offset: int = 64,
    address: int = 16448,
) -> bytes:
    # The first LOAD segment is always valid. The second can inject a defect.
    return (
        ELF_HEADER.pack(
            ident,
            3,
            machine,
            1,
            0,
            ELF_HEADER.size,
            0,
            0,
            ELF_HEADER.size,
            PROGRAM_HEADER.size,
            2,
            0,
            0,
            0,
        )
        + PROGRAM_HEADER.pack(1, 5, 0, 0, 0, 0, 0, 16384)
        + PROGRAM_HEADER.pack(1, 6, offset, address, 0, 0, 0, align)
    )


class ReleaseApkTest(HostTest):
    def setUp(self) -> None:
        super().setUp()
        self.env["ANDROID_BUILD_TOOLS"] = str(self.bin)
        self.env["BADGING_FILE"] = str(self.write("badging", BADGING))
        self.write(
            "bin/aapt", '#!/bin/bash\nexec /bin/cat "$BADGING_FILE"\n', executable=True
        )
        self.write("bin/zipalign", "#!/bin/bash\nexit 0\n", executable=True)
        self.write(
            "bin/apksigner",
            "#!/bin/bash\n"
            "if [[ $1 == --version ]]; then exit 0; fi\n"
            'printf "%s\\n" "DOES NOT VERIFY" "ERROR: Missing META-INF/MANIFEST.MF" >&2\n'
            "exit 1\n",
            executable=True,
        )
        self.apk = self.work / "candidate.apk"
        self.libraries = [
            (LIB_DIR + name, elf(), zipfile.ZIP_STORED)
            for name in ("libtermux.so", "liblocal-socket.so")
        ]

    def create_apk(self, *extra: tuple[str, bytes, int], omit: str = "") -> None:
        with zipfile.ZipFile(self.apk, "w") as archive:
            for name, contents, compression in (*self.libraries, *extra):
                if name != omit:
                    archive.writestr(name, contents, compress_type=compression)

    def verify(
        self, *flags: str | Path, script: Path = CI / "verify-release-apk.sh"
    ) -> subprocess.CompletedProcess[str]:
        return self.command("bash", script, *flags, self.apk, "0.1.0-fold.1", "42")

    def test_all_libraries_must_be_stored_unique_aarch64_and_16k_aligned(self) -> None:
        third = LIB_DIR + "libthird.so"
        self.create_apk((third, elf(), zipfile.ZIP_STORED))
        self.succeeds(self.verify())
        for blob, method, diagnostic in (
            (elf(), zipfile.ZIP_DEFLATED, "Expected one uncompressed"),
            (elf(machine=62), zipfile.ZIP_STORED, "not ELF64 little-endian AArch64"),
            (
                elf(ident=b"\x7fELF\x01\x01"),
                zipfile.ZIP_STORED,
                "not ELF64 little-endian AArch64",
            ),
            (
                elf(ident=b"\x7fELF\x02\x02"),
                zipfile.ZIP_STORED,
                "not ELF64 little-endian AArch64",
            ),
            (elf(align=4096), zipfile.ZIP_STORED, "not 16 KiB aligned"),
            (elf(address=0), zipfile.ZIP_STORED, "not 16 KiB aligned"),
            (elf()[:-1], zipfile.ZIP_STORED, "invalid ELF program header table"),
        ):
            with self.subTest(diagnostic=diagnostic, blob=blob[:20]):
                self.create_apk((third, blob, method))
                with self.assertRaisesRegex(ValueError, re.escape(diagnostic)):
                    verify_apk(self.apk, embedded=False, bootstrap_lock=None)
        with self.assertWarnsRegex(UserWarning, "Duplicate name:"):
            self.create_apk(self.libraries[0])
        with self.assertRaisesRegex(
            ValueError,
            re.escape("Expected one uncompressed lib/arm64-v8a/libtermux.so"),
        ):
            verify_apk(self.apk, embedded=False, bootstrap_lock=None)
        self.create_apk(omit=LIB_DIR + "liblocal-socket.so")
        self.reject(self.verify(), "missing required native libraries")

    def test_jar_signatures_rejected_case_insensitively_including_sig_prefix(
        self,
    ) -> None:
        for entry in (
            "meta-inf/signer.rSa",
            "META-INF/sig-custom",
            "meta-INF/manifest.mf",
        ):
            with self.subTest(entry=entry):
                self.create_apk((entry, b"", zipfile.ZIP_STORED))
                self.reject(self.verify(), "contains JAR signature entries")

    def test_sdk_debuggable_and_anchored_package_header(self) -> None:
        self.create_apk()
        for badging, diagnostic in (
            (
                BADGING.replace("sdkVersion:'28'", "sdkVersion:'27'"),
                "sdkVersion mismatch",
            ),
            (
                BADGING + "application-debuggable\n",
                "must not be application-debuggable",
            ),
            (
                BADGING.replace("package: ", "other: package: "),
                "package/version mismatch",
            ),
        ):
            with self.subTest(diagnostic=diagnostic):
                self.write("badging", badging)
                self.reject(self.verify(), diagnostic)

    def test_embedded_lock_explicit_and_copied_helper_fallback(self) -> None:
        asset = b"embedded recovery bytes"
        self.create_apk(("assets/bootstrap-aarch64.zip", asset, zipfile.ZIP_STORED))
        digest = hashlib.sha256(asset).hexdigest()
        lock_text = json.dumps({"archive_sha256": digest})
        explicit = self.write("explicit.json", lock_text)
        self.succeeds(self.verify("--bootstrap-lock", explicit, "--embedded-bootstrap"))
        helper_dir = self.work / "copy/ci-helper"
        helper_dir.mkdir(parents=True)
        for name in ("verify-release-apk.sh", "verify_release_apk.py"):
            shutil.copyfile(CI / name, helper_dir / name)
        helper = helper_dir / "verify-release-apk.sh"
        self.write("tools/bootstrap/bootstrap.lock.json", lock_text)
        self.succeeds(self.verify("--embedded-bootstrap", script=helper))
        self.write("copy/bootstrap/bootstrap.lock.json", lock_text)
        self.write("tools/bootstrap/bootstrap.lock.json", "[]")
        self.succeeds(self.verify("--embedded-bootstrap", script=helper))
        for data in ("[]", '{"archive_sha256": null}', '{"archive_sha256": "short"}'):
            with self.subTest(data=data):
                self.write("explicit.json", data)
                with self.assertRaisesRegex(ValueError, "Invalid archive_sha256"):
                    verify_apk(self.apk, embedded=True, bootstrap_lock=explicit)
        self.write("explicit.json", "{")
        self.reject(
            self.verify("--embedded-bootstrap", "--bootstrap-lock", explicit),
            "Cannot read bootstrap lock",
        )


class StaticProfileTest(HostTest):
    def test_repo_option_is_not_an_implicit_fallback(self) -> None:
        script = CI / "check-static-profile.sh"
        self.reject(
            self.command(script, "--repo", "", "--skip-bootstrap-tests"),
            "--repo requires a directory path",
        )
        lock_name = "tools/bootstrap/bootstrap.lock.json"
        self.write(lock_name, (ROOT / lock_name).read_text(encoding="utf-8"))
        props = (ROOT / "gradle.properties").read_text(encoding="utf-8")
        self.write("gradle.properties", props)
        self.succeeds(
            self.command(script, "--repo", self.work, "--skip-bootstrap-tests")
        )
        self.write("gradle.properties", props + "\n minSdkVersion = 28\n")
        self.reject(
            self.command(script, "--skip-bootstrap-tests"),
            "Duplicate gradle.properties key",
        )

    def test_property_ranges_sdk_pins_duplicate_keys_and_lock_shape(self) -> None:
        lock_name = "tools/bootstrap/bootstrap.lock.json"
        lock = (ROOT / lock_name).read_text(encoding="utf-8")
        self.write(lock_name, lock)
        props = (ROOT / "gradle.properties").read_text(encoding="utf-8")
        self.write("gradle.properties", props + "\n minSdkVersion = 28\n")
        with self.assertRaisesRegex(ValueError, "Duplicate gradle.properties key"):
            validate_repo(self.work)
        for key, bad_value in (
            ("foldVersionCode", "2147483648"),
            ("foldVersionCode", "0"),
            ("minSdkVersion", "27"),
            ("targetSdkVersion", "29"),
            ("compileSdkVersion", "37.2"),
            ("compileSdkMinorVersion", "-1"),
            ("buildToolsVersion", "37.0"),
            ("ndkVersion", "30.0.16248370-rc1"),
        ):
            with self.subTest(key=key, bad_value=bad_value):
                self.write(
                    "gradle.properties",
                    re.sub(rf"(?m)^{key}=.*$", f"{key}={bad_value}", props),
                )
                with self.assertRaisesRegex(ValueError, re.escape(key)):
                    validate_repo(self.work)
        self.write(
            "gradle.properties",
            re.sub(r"(?m)^foldVersionCode=.*$", "foldVersionCode=2147483647", props),
        )
        self.assertEqual("2147483647", validate_repo(self.work).version_code)
        for data, diagnostic in (
            ("{", "Cannot read"),
            ("[]", "must be a JSON object"),
            (
                json.dumps({**json.loads(lock), "schema": True}),
                "Invalid bootstrap lock schema",
            ),
            (
                json.dumps({**json.loads(lock), "archive_sha256": []}),
                "Invalid bootstrap archive_sha256",
            ),
            (
                json.dumps({**json.loads(lock), "provenance": []}),
                "provenance must be an object",
            ),
            (
                json.dumps({**json.loads(lock), "packages": [None]}),
                "Invalid bootstrap packages[0]",
            ),
        ):
            with self.subTest(diagnostic=diagnostic):
                self.write(lock_name, data)
                with self.assertRaisesRegex(ValueError, re.escape(diagnostic)):
                    validate_repo(self.work)


if __name__ == "__main__":
    unittest.main()
