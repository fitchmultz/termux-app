"""Host regressions for the Fold verification gates (no Android SDK or network)."""

from __future__ import annotations

import hashlib
import json
import os
import re
import shutil
import struct
import subprocess
import sys
import unittest
import warnings
import zipfile
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import patch

from native_gate_common import (
    check_sanitizer_runtime,
    find_executable,
    is_clang,
    sanitizer_env,
)

CI = Path(__file__).resolve().parent
ROOT = CI.parents[1]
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


class HostTest(unittest.TestCase):
    def setUp(self) -> None:
        work = self.enterContext(TemporaryDirectory(prefix="fold-ci-test-"))
        self.work = Path(work)
        self.bin = self.work / "bin"
        self.bin.mkdir()
        self.env = dict(os.environ, PATH=f"{self.bin}:{os.environ['PATH']}")

    def write(self, relative: str, content: str, *, executable: bool = False) -> Path:
        target = self.work / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(content, encoding="utf-8")
        if executable:
            target.chmod(0o755)
        return target

    def command(self, *args: str | Path) -> subprocess.CompletedProcess[str]:
        return subprocess.run(
            args,
            cwd=self.work,
            env=self.env,
            capture_output=True,
            check=False,
            text=True,
            timeout=20,
        )

    def reject(self, result: subprocess.CompletedProcess[str], diagnostic: str) -> None:
        self.assertNotEqual(0, result.returncode, result.stdout)
        self.assertIn(diagnostic, result.stderr)
        self.assertNotIn("Traceback", result.stderr)

    def succeeds(self, result: subprocess.CompletedProcess[str]) -> None:
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)


class NativeGateTest(HostTest):
    def test_ambient_sanitizer_settings_do_not_disable_checks(self) -> None:
        with patch.dict(
            os.environ,
            ASAN_OPTIONS="detect_stack_use_after_return=0",
            LSAN_OPTIONS="detect_leaks=0",
            UBSAN_OPTIONS="halt_on_error=0",
            TSAN_OPTIONS="halt_on_error=0",
        ):
            asan = sanitizer_env()
            tsan = sanitizer_env(thread=True)
        self.assertIn("detect_stack_use_after_return=1", asan["ASAN_OPTIONS"])
        self.assertIn("strict_string_checks=1", asan["ASAN_OPTIONS"])
        self.assertEqual(
            "detect_leaks=1:exitcode=1:halt_on_error=1", asan["LSAN_OPTIONS"]
        )
        self.assertIn("halt_on_error=1", asan["UBSAN_OPTIONS"])
        self.assertEqual("halt_on_error=1", tsan["TSAN_OPTIONS"])
        for name in ("ASAN_OPTIONS", "LSAN_OPTIONS", "UBSAN_OPTIONS"):
            self.assertNotIn(name, tsan)

    def test_clang_detection_uses_predefined_macro_not_banner(self) -> None:
        compiler = shutil.which("clang")
        if compiler is None:
            self.skipTest("requires host Clang")
        self.assertTrue(is_clang(compiler))
        imposter = self.write(
            "bin/clang-imposter",
            "#!/bin/bash\n"
            'echo "clang compatibility wrapper" >&2\n'
            'exec "$TEST_CLANG" -U__clang__ "$@"\n',
            executable=True,
        )
        with patch.dict(os.environ, TEST_CLANG=compiler):
            self.assertFalse(is_clang(str(imposter)))
        broken = self.write(
            "bin/broken-compiler", "#!/bin/bash\nexit 37\n", executable=True
        )
        with self.assertRaises(subprocess.CalledProcessError) as error:
            is_clang(str(broken))
        self.assertEqual(37, error.exception.returncode)

    def test_runtime_probe_rejects_a_real_compiler_without_instrumentation(
        self,
    ) -> None:
        compiler = shutil.which("cc")
        if compiler is None:
            self.skipTest("requires a host C compiler")
        with self.assertRaisesRegex(SystemExit, "expected fatal uaf"):
            check_sanitizer_runtime(
                [compiler, "-O1"], self.work, language="c", env=sanitizer_env()
            )

    @unittest.skipUnless(
        sys.platform.startswith("linux"), "socket sanitizer gate runs on Linux"
    )
    @unittest.skipIf(
        os.environ.get("FOLD_CI_HOST_ONLY") == "1",
        "native sanitizer gate test skipped in --host-only mode",
    )
    def test_socket_build_keeps_library_and_optimized_assertions_enabled(self) -> None:
        compiler = find_executable(
            None, ("clang++-22", "clang++-21", "clang++-20", "clang++")
        )
        if compiler is None:
            self.skipTest("requires Clang++")
        # Use the gate's real build and execution path. This fixture fails to
        # compile if the ASan pass loses library checks, and aborts only in the
        # unsanitized optimized pass with assertions enabled.
        self.write(
            "termux-shared/src/test/cpp/local-socket-test.cpp",
            """\
#include <cassert>

#if __has_feature(address_sanitizer) && !defined(_GLIBCXX_ASSERTIONS)
#error ASan build disabled libstdc++ assertions
#endif

int main() {
#if defined(__OPTIMIZE__) && !__has_feature(address_sanitizer) && !__has_feature(thread_sanitizer)
    assert(false && "optimized socket assertions remain active");
#endif
}
""",
        )
        source = self.write("local-socket.cpp", "")
        self.env["JAVA_HOME"] = str(self.work / "jdk")
        self.write("jdk/include/jni.h", "")
        self.write("jdk/include/linux/jni_md.h", "")
        (self.work / "tools/ci").mkdir(parents=True)
        for name in ("check-local-sockets.py", "native_gate_common.py"):
            shutil.copyfile(CI / name, self.work / "tools/ci" / name)
        result = self.command(
            sys.executable,
            "-B",
            "tools/ci/check-local-sockets.py",
            "--cxx",
            compiler,
            "--analyzer",
            compiler,
            "--source",
            source,
        )
        self.assertNotEqual(0, result.returncode, result.stdout)
        self.assertIn("optimized socket assertions remain active", result.stderr)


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
        with warnings.catch_warnings(), zipfile.ZipFile(self.apk, "w") as archive:
            warnings.filterwarnings(
                "ignore", message="Duplicate name:", category=UserWarning
            )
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
                self.reject(self.verify(), diagnostic)
        self.create_apk(self.libraries[0])
        self.reject(
            self.verify(), "Expected one uncompressed lib/arm64-v8a/libtermux.so"
        )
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
        helper = self.work / "copy/ci-helper/verify-release-apk.sh"
        helper.parent.mkdir(parents=True)
        shutil.copyfile(CI / helper.name, helper)
        self.write("tools/bootstrap/bootstrap.lock.json", lock_text)
        self.succeeds(self.verify("--embedded-bootstrap", script=helper))
        self.write("copy/bootstrap/bootstrap.lock.json", lock_text)
        self.write("tools/bootstrap/bootstrap.lock.json", "[]")
        self.succeeds(self.verify("--embedded-bootstrap", script=helper))
        for data in ("[]", '{"archive_sha256": null}', '{"archive_sha256": "short"}'):
            with self.subTest(data=data):
                self.write("explicit.json", data)
                self.reject(
                    self.verify("--embedded-bootstrap", "--bootstrap-lock", explicit),
                    "Invalid archive_sha256",
                )
        self.write("explicit.json", "{")
        self.reject(
            self.verify("--embedded-bootstrap", "--bootstrap-lock", explicit),
            "Cannot read bootstrap lock",
        )


class StaticProfileTest(HostTest):
    def test_repo_option_is_not_an_implicit_fallback(self) -> None:
        self.reject(
            self.command(
                CI / "check-static-profile.sh", "--repo", "", "--skip-bootstrap-tests"
            ),
            "--repo requires a directory path",
        )

    def test_property_ranges_sdk_pins_duplicate_keys_and_lock_shape(self) -> None:
        lock_name = "tools/bootstrap/bootstrap.lock.json"
        lock = (ROOT / lock_name).read_text(encoding="utf-8")
        self.write(lock_name, lock)
        props = (ROOT / "gradle.properties").read_text(encoding="utf-8")
        script = CI / "check-static-profile.sh"
        self.write("gradle.properties", props)
        self.succeeds(
            self.command(script, "--repo", self.work, "--skip-bootstrap-tests")
        )
        self.write("gradle.properties", props + "\n minSdkVersion = 28\n")
        self.reject(
            self.command(script, "--skip-bootstrap-tests"),
            "Duplicate gradle.properties key",
        )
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
                self.reject(self.command(script, "--skip-bootstrap-tests"), key)
        self.write(
            "gradle.properties",
            re.sub(r"(?m)^foldVersionCode=.*$", "foldVersionCode=2147483647", props),
        )
        self.succeeds(self.command(script, "--skip-bootstrap-tests"))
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
                self.reject(self.command(script, "--skip-bootstrap-tests"), diagnostic)


class LocalVerifyTest(HostTest):
    def setUp(self) -> None:
        super().setUp()
        self.script = self.work / "tools/ci/local-verify.sh"
        self.script.parent.mkdir(parents=True)
        shutil.copyfile(CI / self.script.name, self.script)
        wrapper = self.write("gradle/wrapper/gradle-wrapper.jar", "wrapper fixture")
        self.digest = hashlib.sha256(wrapper.read_bytes()).hexdigest()
        self.write(
            "gradle/wrapper/gradle-wrapper.properties",
            "  distributionUrl \t= https\\://services.gradle.org/distributions/gradle-9.9-bin.zip \r\n",
        )
        self.env.pop("ORG_GRADLE_PROJECT_foldEmbedBootstrap", None)
        self.env.update(
            GRADLE_USER_HOME=str(self.work / "gradle-home"),
            JAVA_HOME=str(self.work / "jdk"),
            TEST_WORK=str(self.work),
            BASH_ENV=str(
                self.write(
                    "bash-env",
                    'kill() { printf "%s\\n" "$*" >> "$TEST_WORK/kills"; builtin kill "$@"; }\n',
                )
            ),
        )
        self.write("tools/ci/package-lock.json", "{}")
        (self.work / "tools/ci/node_modules").mkdir()
        self.write(
            "tools/ci/check-static-profile.sh",
            'printf "versionName=0.1.0-fold.1\\nversionCode=42\\n"\n',
        )
        self.write(
            "tools/ci/verify-release-apk.sh",
            'printf "%s\\n" "$@" > "$TEST_WORK/verify-args"\n',
        )
        self.write(
            "gradlew",
            "#!/bin/bash\nmkdir -p app/build/outputs/apk/release\n"
            "touch app/build/outputs/apk/release/candidate.apk\n",
            executable=True,
        )
        for name, version in (
            ("ruff", "ruff 0.17.8"),
            ("ty", "ty 1.5.0"),
            ("actionlint", "1.7.12"),
            ("shellcheck", "version: 0.12.0"),
            ("node", "v26.0.0"),
        ):
            self.write(
                f"bin/{name}",
                f"#!/bin/bash\nprintf '%s\\n' '{version}'\n",
                executable=True,
            )
        for name in ("npm", "python3", "clang-format-23"):
            self.write(f"bin/{name}", "#!/bin/bash\nexit 0\n", executable=True)
        self.write(
            "bin/clang-format-22",
            '#!/bin/bash\ntouch "$TEST_WORK/clang-format-22-used"\n',
            executable=True,
        )
        self.write(
            "bin/curl",
            '#!/bin/bash\nprintf "%s\\n" "$@" > "$TEST_WORK/curl-args"\n'
            "while [[ $1 != --output ]]; do shift; done\n"
            'printf "%s\\n" "$TEST_CHECKSUM" > "$2"\n',
            executable=True,
        )
        self.env["TEST_CHECKSUM"] = self.digest

    def local(self, *args: str) -> subprocess.CompletedProcess[str]:
        return self.command("bash", self.script, "--host-only", *args)

    def test_gradle_options_are_last_wins_and_emit_at_most_one_flag(self) -> None:
        for ambient, switches, expected in (
            ("true", (), 1),
            ("true", ("-PfoldEmbedBootstrap=false",), 0),
            (
                "false",
                ("-PfoldEmbedBootstrap=true", "-P", "foldEmbedBootstrap=true"),
                1,
            ),
            ("false", ("--project-prop", "foldEmbedBootstrap=true"), 1),
            ("false", ("--project-prop=foldEmbedBootstrap=true",), 1),
            (
                "true",
                (
                    "--project-prop=foldEmbedBootstrap=false",
                    "-PfoldEmbedBootstrap=true",
                ),
                1,
            ),
            (
                "true",
                (
                    "-PfoldEmbedBootstrap=true",
                    "--project-prop",
                    "foldEmbedBootstrap=false",
                ),
                0,
            ),
            ("true", ("--project-prop=foldEmbedBootstrap=no",), 0),
        ):
            with self.subTest(ambient=ambient, switches=switches):
                self.env["ORG_GRADLE_PROJECT_foldEmbedBootstrap"] = ambient
                self.succeeds(self.local("--release", *switches))
                flags = (self.work / "verify-args").read_text().splitlines()
                self.assertEqual(expected, flags.count("--embedded-bootstrap"))

    def test_wrapper_url_whitespace_and_curl_deadlines(self) -> None:
        self.succeeds(self.local())
        args = (self.work / "curl-args").read_text().splitlines()
        for flag, value in (("--connect-timeout", "15"), ("--max-time", "60")):
            self.assertEqual(value, args[args.index(flag) + 1])
        self.assertIn(
            "https://services.gradle.org/distributions/gradle-9.9-wrapper.jar.sha256",
            args,
        )
        self.assertTrue((self.work / "clang-format-22-used").is_file())

    def test_malformed_download_is_not_moved_into_cache(self) -> None:
        self.env["TEST_CHECKSUM"] = "a" * 32 + " " + "a" * 32
        self.write(
            "bin/mv",
            '#!/bin/bash\ntouch "$TEST_WORK/moved"\nexec /bin/mv "$@"\n',
            executable=True,
        )
        self.reject(self.local(), "Invalid downloaded Gradle wrapper checksum")
        self.assertFalse((self.work / "moved").exists())
        self.assertEqual(
            [],
            list((self.work / "gradle-home/wrapper/fold-verified-checksums").iterdir()),
        )

    def test_exit_after_failed_wait_does_not_kill_reaped_child(self) -> None:
        self.write("bin/curl", "#!/bin/bash\nexit 37\n", executable=True)
        self.assertEqual(37, self.local().returncode)
        self.assertFalse((self.work / "kills").exists())

    def test_hangup_removes_partial_wrapper_download(self) -> None:
        self.write(
            "bin/curl",
            '#!/bin/bash\nkill -HUP "$PPID"\nexec sleep 30\n',
            executable=True,
        )
        self.assertEqual(129, self.local().returncode)
        self.assertEqual(
            [],
            list((self.work / "gradle-home/wrapper/fold-verified-checksums").iterdir()),
        )

    def test_tool_output_does_not_mask_failing_version_command(self) -> None:
        self.write(
            "bin/ruff", "#!/bin/bash\necho 'ruff 0.17.8'\nexit 39\n", executable=True
        )
        self.reject(self.local(), "ruff --version failed")


class RobolectricSeedTest(HostTest):
    def setUp(self) -> None:
        super().setUp()
        self.env.update(
            FOLD_CI_WORK=str(self.work),
            GITHUB_ENV=str(self.write("github-env", "")),
            TEST_LOG=str(self.work / "curl-log"),
        )
        self.write(
            "bin/curl",
            '#!/bin/bash\nprintf "%s\\n" "$*" >> "$TEST_LOG"\nexit 22\n',
            executable=True,
        )
        self.script = CI / "restore-robolectric-seed.sh"

    def test_unset_environment_fails_before_workspace_or_download(self) -> None:
        for variable in ("FOLD_CI_WORK", "GITHUB_ENV"):
            with self.subTest(variable=variable):
                previous = self.env.pop(variable)
                self.reject(
                    self.command("bash", self.script), f"{variable} is required"
                )
                self.env[variable] = previous
        self.assertFalse((self.work / "curl-log").exists())
        self.assertEqual([], list(self.work.glob("robolectric-repository.*")))

    def test_comments_blanks_timeouts_and_checksum_validation(self) -> None:
        source = self.script.read_text(encoding="utf-8")
        seed = "17-robolectric-16653203-i7"
        changed = source.replace(seed, f"  # deliberately ignored\n\n{seed}")
        script = self.write("modified-seed.sh", changed)
        self.succeeds(self.command("bash", script))
        log = self.work / "curl-log"
        calls = log.read_text().splitlines()
        self.assertEqual(2, len(calls))
        self.assertIn(f"android-all-instrumented-{seed}.jar", calls[1])
        for call in calls:
            self.assertIn("--connect-timeout 15 --max-time 180", call)
        log.unlink()
        self.write(
            "modified-seed.sh", re.sub(rf"{seed} .+", f"{seed} not-hex", changed)
        )
        self.reject(
            self.command("bash", script), "Invalid Robolectric runtime seed checksum"
        )
        self.assertNotIn(seed, log.read_text())

    def test_hangup_removes_partial_seed_repository(self) -> None:
        self.write(
            "bin/curl",
            '#!/bin/bash\nkill -HUP "$PPID"\nexec sleep 30\n',
            executable=True,
        )
        self.assertEqual(129, self.command("bash", self.script).returncode)
        self.assertEqual([], list(self.work.glob("robolectric-repository.*")))


class FixturePublicationTest(HostTest):
    def publish(self, output: Path, proof: Path) -> subprocess.CompletedProcess[str]:
        node = shutil.which("node")
        if node is None:
            self.skipTest("requires Node.js")
        # The emitter itself needs an external pinned Pi checkout. Exercise the
        # actual publisher with a filesystem error, independently of that input.
        generator = (CI / "generate-pi-kitty-fixture.mjs").read_text(encoding="utf-8")
        start = generator.index("const proofContents =")
        end = generator.index("\nconsole.log(", start)
        script = """\
import { randomUUID } from "node:crypto";
import { link, rename, rm, writeFile } from "node:fs/promises";
const output = Buffer.from("new bytes");
const proof = { generatorSha256: "test digest" };
const [outputPath, proofPath] = process.argv.slice(1);
""" + generator[start:end]
        return self.command(node, "--input-type=module", "-e", script, output, proof)

    def test_stages_both_outputs_and_cleans_up_a_failed_publication(self) -> None:
        output = self.write("stream.ansi", "old bytes")
        missing_proof = self.work / "absent/proof.json"
        self.reject(self.publish(output, missing_proof), "ENOENT")
        self.assertEqual("old bytes", output.read_text())
        self.assertEqual([], list(self.work.glob("*.tmp")))
        proof = self.write("proof.json", "old proof")
        self.succeeds(self.publish(output, proof))
        self.assertEqual("new bytes", output.read_text())
        self.assertEqual(
            {"generatorSha256": "test digest"}, json.loads(proof.read_text())
        )
        self.assertEqual([], list(self.work.glob("*.tmp")))

    def test_rolls_back_the_fixture_when_the_proof_rename_fails(self) -> None:
        proof = self.work / "proof.json"
        proof.mkdir()
        original = b"\x1b_Gold fixture bytes\x1b\\"
        for had_fixture in (True, False):
            with self.subTest(had_fixture=had_fixture):
                output = self.work / f"stream-{had_fixture}.ansi"
                if had_fixture:
                    output.write_bytes(original)
                entries = sorted(self.work.iterdir())
                self.reject(self.publish(output, proof), "EISDIR")
                if had_fixture:
                    self.assertEqual(original, output.read_bytes())
                else:
                    self.assertFalse(output.exists())
                self.assertEqual(entries, sorted(self.work.iterdir()))


if __name__ == "__main__":
    unittest.main()
