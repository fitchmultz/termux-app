"""Run the lsof build shell script with disposable build tools and a real publish."""

from __future__ import annotations

import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

import bootstrap_metadata as bm


class LsofBuildTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.work = Path(directory.name)
        self.bin = self.work / "bin"
        self.bin.mkdir()
        self.tmp = self.work / "tmp"
        self.tmp.mkdir()
        self.output = self.work / "output.deb"
        self.source = self.work / "source.tgz"
        self.official = self.work / "official.deb"
        self.source.touch()
        self.official.touch()
        for tool in ("realpath", "ln"):
            binary = shutil.which("g" + tool) or shutil.which(tool)
            self.assertIsNotNone(binary, f"Missing GNU {tool}")
            (self.bin / tool).symlink_to(str(binary))
        self.stub("uname", "echo aarch64")
        for tool in ("sha256sum", "patch", "sed", "llvm-strip"):
            self.stub(tool, ":")
        self.stub(
            "tar",
            """
cd -- "$4"
mkdir lsof-4.99.7
printf '%s\\n' 'exit 0' > lsof-4.99.7/configure
""",
        )
        self.stub(
            "make",
            """
mkdir .libs
printf '%s\\n' binary > lsof
printf '%s\\n' library > .libs/liblsof.so
""",
        )
        self.stub(
            "dpkg-deb",
            """
case "$1" in
    -R)
        mkdir -p "$3/DEBIAN"
        for directory in bin lib share/doc/lsof; do
            mkdir -p "$3/data/data/com.termux/files/usr/$directory"
        done
        ;;
    --root-owner-group)
        printf 'staged build\\n' > "$4"
        case "$RACE" in
            file) printf 'concurrent build\\n' > "$OUTPUT" ;;
            directory) mkdir -- "$OUTPUT" ;;
            symlink) ln -s -- missing.deb "$OUTPUT" ;;
        esac
        ;;
    *) exit 1 ;;
esac
""",
        )

    def stub(self, name, body):
        script = self.bin / name
        script.write_text("#!/bin/sh\nset -eu\n" + body + "\n", encoding="utf-8")
        script.chmod(0o700)

    def build(self, *, tmpdir, race="none", cdpath=""):
        return subprocess.run(  # noqa: S603 -- runs local lsof/build.sh with disposable test fixtures
            [
                "bash",
                bm.HERE / "lsof/build.sh",
                self.source,
                self.official,
                self.output,
            ],
            cwd=self.work,
            env={
                **os.environ,
                "PREFIX": bm.PREFIX_ROOT,
                "PATH": f"{self.bin}{os.pathsep}{os.environ['PATH']}",
                "TMPDIR": tmpdir,
                "CDPATH": cdpath,
                "RACE": race,
                "OUTPUT": str(self.output),
            },
            capture_output=True,
            text=True,
            check=False,
        )

    def assert_clean(self):
        self.assertEqual(list(self.tmp.iterdir()), [])
        self.assertEqual(list(self.work.glob(".lsof.deb.*")), [])

    def test_relative_tmpdir_is_cleaned_after_build_changes_directory(self):
        result = self.build(tmpdir="tmp", cdpath=".:/nonexistent")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.output.read_bytes(), b"staged build\n")
        self.assert_clean()

    def test_concurrent_publish_entries_are_never_replaced_or_written_into(self):
        for race in ("file", "directory", "symlink"):
            with self.subTest(race=race):
                result = self.build(tmpdir=str(self.tmp), race=race)
                self.assertNotEqual(result.returncode, 0, result.stdout)
                if race == "file":
                    self.assertEqual(self.output.read_bytes(), b"concurrent build\n")
                    self.output.unlink()
                elif race == "directory":
                    self.assertEqual(list(self.output.iterdir()), [])
                    self.output.rmdir()
                else:
                    self.assertEqual(self.output.readlink(), Path("missing.deb"))
                    self.assertFalse((self.work / "missing.deb").exists())
                    self.output.unlink()
                self.assert_clean()
