"""Host regressions for repository policy gates (action pins, heredocs, file sizes)."""

from __future__ import annotations

import json
import subprocess
import unittest

from ci_test_support import CI, ROOT, GitTest


class ActionPinTest(GitTest):
    def setUp(self) -> None:
        super().setUp()
        checker = self.write(
            "tools/ci/check-action-pins.mjs",
            (CI / "check-action-pins.mjs").read_text(encoding="utf-8"),
        )
        self.write(".gitignore", "/tools/ci/node_modules/\n")
        node_modules = checker.parent / "node_modules"
        node_modules.mkdir()
        (node_modules / "yaml").symlink_to(
            CI / "node_modules/yaml", target_is_directory=True
        )
        self.checker = checker

    def run_checker(self) -> subprocess.CompletedProcess[str]:
        return self.command("node", self.checker)

    def check(
        self, action: str, container: str, lines: int
    ) -> subprocess.CompletedProcess[str]:
        self.write(
            ".github/workflows/checks.yml",
            "on: push\njobs:\n  check:\n    runs-on: ubuntu-26.04\n"
            f"    container: {container}\n    steps:\n      - uses: {action}\n"
            "      - run: |\n          cat <<'EOF'\n"
            + "          message\n" * lines
            + "          EOF\n",
        )
        return self.run_checker()

    def test_rejects_unpinned_steps_images_and_long_heredocs(self) -> None:
        action = "actions/checkout@3d3c42e5aac5ba805825da76410c181273ba90b1"
        image = "ubuntu:26.04@sha256:" + "a" * 64
        for step, container, lines, diagnostic in (
            ("actions/checkout@v7", image, 15, "full 40-hex commit SHA"),
            (f"docker://{image}", image, 15, "full 40-hex commit SHA"),
            (action, "ubuntu:26.04", 15, "@sha256:<64-hex> digest"),
            (action, image, 16, "max 15"),
        ):
            with self.subTest(diagnostic=diagnostic):
                self.reject(self.check(step, container, lines), diagnostic)
        self.succeeds(self.check(action, image, 15))

    def test_ignores_action_inputs_and_other_non_execution_fields(self) -> None:
        digest = "a" * 64
        workflow = self.write(
            ".github/workflows/checks.yml",
            "name: Check\non: push\nenv: {image: app}\njobs:\n  image:\n"
            "    runs-on: ubuntu-latest\n"
            f"    container: &base {{image: 'ubuntu:26.04@sha256:{digest}'}}\n"
            "    services:\n      db: *base\n"
            f"      cache: 'redis:7@sha256:{digest}'\n"
            "    steps:\n"
            "      - uses: actions/checkout@3d3c42e5aac5ba805825da76410c181273ba90b1\n"
            "      - uses: ./.github/actions/local\n"
            "        with:\n          image: app\n"
            "          run: |\n            cats are not shell: <<NOT_A_HEREDOC\n",
        )
        self.write(
            ".github/actions/local/action.yml",
            "name: Local\ndescription: Local check\n"
            "inputs:\n  image: {description: Image}\n  run: {description: Text}\n"
            "runs:\n  using: composite\n  steps:\n    - {shell: bash, run: 'true'}\n",
        )
        self.succeeds(self.command("actionlint", workflow))
        self.succeeds(self.run_checker())

    def test_checks_reusable_workflows_services_and_composite_step_aliases(
        self,
    ) -> None:
        self.write(
            ".github/workflows/checks.yml",
            "on: push\njobs:\n"
            "  call: {uses: owner/ci/.github/workflows/test.yml@main}\n"
            "  test:\n    runs-on: ubuntu-latest\n    container:\n"
            '      "i\\x6dage": ubuntu:26.04\n'
            "    services: {db: {image: 'postgres:17'}, cache: 'redis:7'}\n"
            "    steps: [{run: 'true'}]\n",
        )
        self.write(
            ".github/actions/local/action.yml",
            "name: Local\ndescription: Local check\n"
            "runs:\n  using: composite\n  steps:\n"
            '    - &checkout {"u\\x73es": actions/checkout@v7}\n    - *checkout\n',
        )
        result = self.run_checker()
        self.reject(
            result,
            ".github/actions/local/action.yml:6: pin action 'actions/checkout@v7'",
        )
        for diagnostic in (
            ":3: pin action 'owner/ci/.github/workflows/test.yml@main'",
            ":7: pin image 'ubuntu:26.04'",
            ":8: pin image 'postgres:17'",
            ":8: pin image 'redis:7'",
        ):
            self.assertIn(f".github/workflows/checks.yml{diagnostic}", result.stderr)

    def test_docker_action_checks_registry_images_but_allows_dockerfile(self) -> None:
        for image, passes in (
            ("containers/Dockerfile.fold", True),
            ("docker://alpine:3.23@sha256:" + "b" * 64, True),
            ("docker://alpine:3.23", False),
            ("docker://dockerfile", False),
        ):
            with self.subTest(image=image):
                self.write(
                    ".github/actions/docker/action.yml",
                    f"name: Docker\ndescription: Docker check\nruns:\n  using: docker\n  image: {image}\n",
                )
                result = self.run_checker()
                if passes:
                    self.succeeds(result)
                else:
                    self.reject(
                        result,
                        f".github/actions/docker/action.yml:5: pin image '{image}'",
                    )

    def test_counts_aliased_heredoc_at_its_physical_source_line(self) -> None:
        for count in (15, 16):
            with self.subTest(count=count):
                self.write(
                    ".github/workflows/checks.yml",
                    "on: push\nenv:\n  SCRIPT: &script >2-\n"
                    "    cat <<-'E'\"O\"\\F \\\n      >/dev/null\n"
                    + "    \tmessage\n"
                    * count
                    + "    \tEOF\n"
                    "jobs:\n  test:\n    runs-on: ubuntu-latest\n"
                    "    steps: [{run: *script}]\n",
                )
                result = self.run_checker()
                if count == 15:
                    self.succeeds(result)
                else:
                    self.reject(
                        result,
                        ".github/workflows/checks.yml:4: heredoc 'EOF' has 16 body lines (max 15)",
                    )

    def test_discovers_yaml_actions_and_shell_scripts_in_the_worktree(self) -> None:
        workflow = self.write(
            ".github/workflows/checks.yaml",
            "on: push\njobs:\n  check:\n    runs-on: ubuntu-26.04\n"
            "    steps:\n      - uses: actions/checkout@v7\n",
        )
        heredoc = [
            "echo '<<QUOTED'",
            "echo $((1 << 2))",
            "cat <<<word # <<COMMENT",
            "python3 - <<'PY'",
            *("print('hello')" for _ in range(16)),
            "PY",
        ]
        actions = [
            self.write(
                name,
                "name: Run check\n"
                "description: Run a host check\n"
                "runs:\n  using: composite\n  steps:\n"
                "    - shell: bash\n      run: |\n"
                + "".join(f"        {line}\n" for line in heredoc),
            )
            for name in (
                ".github/actions/setup/action.yaml",
                ".github/actions/run/action.yml",
            )
        ]
        script = self.write("tools/check.bash", "\n".join(heredoc) + "\n")
        launcher = self.write(
            "tools/check script",
            "#!/usr/bin/env -S bash -e\n" + "\n".join(heredoc) + "\n",
        )
        self.succeeds(self.command("git", "add", "--", launcher))

        result = self.run_checker()
        self.reject(result, f"{workflow.relative_to(self.work)}:6: pin action")
        self.assertEqual(len(result.stderr.splitlines()), 5)
        for source, line in zip(
            (*actions, script, launcher), (11, 11, 4, 5), strict=True
        ):
            self.assertIn(
                f"{source.relative_to(self.work)}:{line}: heredoc 'PY' has 16 body lines (max 15)",
                result.stderr,
            )

        for source in (workflow, *actions, script, launcher):
            source.unlink()
        # Links are not worktree scripts, even when their targets contain shell text.
        target = self.write("fixture.txt", "\n".join(heredoc) + "\n")
        launcher.symlink_to(target)
        script.symlink_to(target)
        self.succeeds(self.run_checker())


class FileSizeTest(GitTest):
    def check(self, *options: str) -> subprocess.CompletedProcess[str]:
        return self.command("sh", ROOT / "tools/check-size.sh", "--root", ".", *options)

    def test_production_and_test_byte_ceilings(self) -> None:
        self.write("src/main/Production.java", "x" * 49152)
        for name in (
            "test/Fixture.java",
            "src/androidTest/java/Fixture.java",
            "src/main/ExampleTest.java",
            "src/main/ExampleTests.java",
        ):
            self.write(name, "x" * 81920)
        self.succeeds(self.check())
        # UTF-8 characters occupy two bytes, even when the character count fits.
        self.write("src/main/Production.java", "é" * 24577)
        self.write("src/main/ExampleTests.java", "x" * 81921)
        result = self.check()
        self.reject(result, "src/main/Production.java: 49154 bytes (limit 49152)")
        self.assertIn(
            "src/main/ExampleTests.java: 81921 bytes (limit 81920)", result.stderr
        )

    def test_unbound_stacks_count_the_final_unterminated_line(self) -> None:
        names = (
            "src/main/Production.java",
            "src/test/java/Fixture.java",
            "src/main/Production.kt",
            "build.gradle",
            "settings.gradle.kts",
            "Android.mk",
            "AndroidManifest.xml",
            "proguard-rules.pro",
            ".github/workflows/check.yml",
            ".github/actions/sample/action.yaml",
        )
        for name in names:
            self.write(name, "\n" * 1999 + "// final line")
        self.succeeds(self.check())
        for name in names:
            self.write(name, "\n" * 2000 + "// final line")
        result = self.check()
        self.assertEqual(1, result.returncode, result.stdout + result.stderr)
        self.assertEqual(
            {
                f"{name}: 2013 bytes (limit {81920 if '/test/' in name else 49152}), "
                "2001 lines (limit 2000)"
                for name in names
            },
            set(result.stderr.splitlines()),
        )

    def test_override_is_finite_and_only_applies_to_the_exact_path(self) -> None:
        name = "subdir/White space\nLarge\t.java"
        literal = "subdir/White space%0ALarge%09.java"
        self.write(name, "x" * 49998 + "\nx")
        self.write(literal, "x" * 50000)
        record = self.write(
            "custom.json",
            json.dumps(
                {
                    "sizeOverrides": [
                        {"path": name, "maxBytes": 50000, "maxLines": 2},
                        {"path": literal, "maxBytes": 2**53},
                    ]
                }
            ),
        )
        result = self.check("--record", str(record))
        self.reject(result, f"{literal}: 50000 bytes (limit 49152)")
        self.assertNotIn(name, result.stderr)
        self.write(literal, "")
        self.succeeds(self.check("--record", str(record)))
        self.reject(self.check(), f"{name}: 50000 bytes (limit 49152)")
        self.write(name, "x" * 49997 + "\nx\nx")
        self.reject(self.check("--record", str(record)), "3 lines (limit 2)")
        self.write(name, "x" * 50001)
        self.reject(self.check("--record", str(record)), "50001 bytes (limit 50000)")

    def test_attributes_and_symlinked_files_or_parents_are_excluded(self) -> None:
        self.write(
            ".gitattributes",
            "Generated.java linguist-generated=tRuE\n"
            "Vendor.java linguist-vendored=yEs\nExempt.java size-exempt=tAbLe\n"
            "NotExempt.java size-exempt=false\n",
        )
        for name in ("Generated", "Vendor", "Exempt", "NotExempt"):
            self.write(f"{name}.java", "x" * 50000)
        target = self.write("outside/Leaf.java", "x" * 50000)
        self.write(".gitignore", "/outside/\n")
        (self.work / "Link.java").symlink_to(target)
        indexed = self.write("indexed/Leaf.java", "")
        self.succeeds(self.command("git", "add", "--", indexed))
        indexed.unlink()
        indexed.parent.rmdir()
        indexed.parent.symlink_to(target.parent, target_is_directory=True)
        self.reject(self.check(), "NotExempt.java: 50000 bytes (limit 49152)")
        self.write("NotExempt.java", "")
        self.succeeds(self.check())


if __name__ == "__main__":
    unittest.main()
