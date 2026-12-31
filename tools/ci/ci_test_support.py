"""Shared temporary-workspace fixtures for tools/ci host gate tests."""

from __future__ import annotations

import os
import subprocess
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory

CI = Path(__file__).resolve().parent
ROOT = CI.parents[1]

_GIT_ISOLATION_VARS = (
    "GIT_DIR",
    "GIT_WORK_TREE",
    "GIT_INDEX_FILE",
    "GIT_OBJECT_DIRECTORY",
    "GIT_ALTERNATE_OBJECT_DIRECTORIES",
    "GIT_COMMON_DIR",
)


class HostTest(unittest.TestCase):
    work: Path
    bin: Path
    env: dict[str, str]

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
        return subprocess.run(  # noqa: S603 -- local fixture tool and argument list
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


class GitTest(HostTest):
    def setUp(self) -> None:
        super().setUp()
        for name in _GIT_ISOLATION_VARS:
            self.env.pop(name, None)
        self.succeeds(self.command("git", "init", "--quiet"))
