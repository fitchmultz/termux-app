"""Host regressions for local-verify.sh and check-sources.sh orchestration."""

from __future__ import annotations

import hashlib
import shutil
import subprocess
import unittest

from ci_test_support import CI, ROOT, GitTest


class LocalVerifyTest(GitTest):
    def setUp(self) -> None:
        super().setUp()
        self.script = self.work / "tools/ci/local-verify.sh"
        self.script.parent.mkdir(parents=True)
        shutil.copy(CI / "check-sources.sh", self.script.parent)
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
        self.write(
            "tools/ci/node_modules/.ci-lock.sha256",
            hashlib.sha256(b"{}").hexdigest() + "\n",
        )
        for name in ("oxlint", "oxfmt", "tsc", "tsrs", "tsrs-lint"):
            self.write(f"tools/ci/node_modules/.bin/{name}", "", executable=True)
        self.write(
            "tools/check-size.sh",
            'printf "%s\\n" "$0 $*" >> "$TEST_WORK/standards-args"\n',
        )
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
            '#!/bin/bash\nprintf "%s\\n" "$*" >> "$TEST_WORK/gradle-args"\n'
            "mkdir -p app/build/outputs/apk/release\n"
            "touch app/build/outputs/apk/release/candidate.apk\n",
            executable=True,
        )
        extra_script = self.write("scripts/extra check.sh", "#!/bin/sh\n")
        self.write("scripts/untracked.sh", "#!/bin/sh\n")
        native = self.write("tools/codec.c", "int decode(void);\n")
        self.succeeds(self.command("git", "add", "--", "gradlew", extra_script, native))
        for name, version in (
            ("ruff", "ruff 0.17.8"),
            ("ty", "ty 1.5.0"),
            ("actionlint", "1.7.12"),
        ):
            self.write(
                f"bin/{name}",
                f"#!/bin/bash\nprintf '%s\\n' '{version}'\n",
                executable=True,
            )
        self.write(
            "bin/shellcheck",
            '#!/bin/bash\nif [[ $1 == --version ]]; then echo "version: 0.12.0"; '
            'else printf "%s\\n" "$@" > "$TEST_WORK/shellcheck-args"; fi\n',
            executable=True,
        )
        node = shutil.which("node")
        if node is None:
            self.fail("Node.js is required")
        self.env["TEST_NODE"] = node
        self.write(
            "bin/node",
            '#!/bin/bash\ncase "$1" in\n'
            "  --version) echo v26.0.0 ;;\n"
            '  -e) exec "$TEST_NODE" "$@" ;;\n'
            '  *) printf "%s\\n" "$*" >> "$TEST_WORK/standards-args" ;;\n'
            "esac\n",
            executable=True,
        )
        self.write(
            "bin/python3",
            '#!/bin/bash\nprintf "%s\\n" "$*" >> "$TEST_WORK/standards-args"\n',
            executable=True,
        )
        self.write(
            "bin/npm",
            '#!/bin/bash\nprintf "%s\\n" "$*" >> "$TEST_WORK/npm-args"\n',
            executable=True,
        )
        self.write(
            "bin/clang-format-23",
            '#!/bin/bash\ntouch "$TEST_WORK/clang-format-23-used"\n',
            executable=True,
        )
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
            (
                "false",
                ("-PfoldEmbedBootstrap=true", "-P", "foldEmbedBootstrap=true"),
                1,
            ),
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

    def test_wrapper_quality_gates_and_android_lint_split(self) -> None:
        self.succeeds(self.local())
        curl_args = (self.work / "curl-args").read_text().splitlines()
        for flag, value in (("--connect-timeout", "15"), ("--max-time", "60")):
            self.assertEqual(value, curl_args[curl_args.index(flag) + 1])
        self.assertIn(
            "https://services.gradle.org/distributions/gradle-9.9-wrapper.jar.sha256",
            curl_args,
        )
        self.assertTrue((self.work / "clang-format-23-used").is_file())
        self.assertFalse((self.work / "clang-format-22-used").exists())
        shellcheck_args = (self.work / "shellcheck-args").read_text().splitlines()
        self.assertEqual("--", shellcheck_args[0])
        self.assertEqual(
            {"gradlew", "scripts/extra check.sh"}, set(shellcheck_args[1:])
        )
        self.assertEqual(
            {
                "tools/check-size.sh --root .",
                "tools/ci/check-waivers.mjs --root . --probe",
                "tools/ci/check-action-pins.mjs",
                "-B -W error -m unittest discover -s tools/ci -p test_*.py",
            },
            set((self.work / "standards-args").read_text().splitlines()),
        )
        gradle_calls = (self.work / "gradle-args").read_text().splitlines()
        lint_calls = [call for call in gradle_calls if "lintDebug" in call]
        test_calls = [call for call in gradle_calls if "testDebugUnitTest" in call]
        self.assertEqual(2, len(gradle_calls))
        self.assertEqual(1, len(lint_calls))
        self.assertEqual(1, len(test_calls))
        self.assertIn("-PminSdkVersion=37", lint_calls[0])
        self.assertNotIn("minSdkVersion", test_calls[0])
        self.assertEqual(
            ["run check"], (self.work / "npm-args").read_text().splitlines()
        )

        shutil.copyfile(ROOT / "tools/check-size.sh", self.work / "tools/check-size.sh")
        self.write("Oversize.java", "x" * 49153)
        (self.work / "gradle-args").unlink()
        self.reject(self.local(), "Oversize.java: 49153 bytes (limit 49152)")
        self.assertFalse((self.work / "gradle-args").exists())

    def test_missing_native_typescript_tools_trigger_dependency_reconciliation(
        self,
    ) -> None:
        for name in ("tsrs", "tsrs-lint"):
            with self.subTest(name=name):
                binary = self.work / "tools/ci/node_modules/.bin" / name
                binary.unlink()
                self.succeeds(self.local())
                self.assertEqual(
                    ["ci --ignore-scripts", "run check"],
                    (self.work / "npm-args").read_text().splitlines(),
                )
                (self.work / "npm-args").unlink()
                binary.touch(mode=0o755)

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


if __name__ == "__main__":
    unittest.main()
