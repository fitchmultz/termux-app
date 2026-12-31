"""Host regressions for CI cache restoration and atomic fixture publication."""

from __future__ import annotations

import json
import re
import shutil
import subprocess
import unittest
from pathlib import Path

from ci_test_support import CI, HostTest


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
        self.assertTrue(
            any(f"android-all-instrumented-{seed}.jar" in call for call in calls),
            calls,
        )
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
            self.fail("Node.js is required")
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
