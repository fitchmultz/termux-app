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
        self.work = Path(directory.name).resolve()
        self.bin = self.work / "bin"
        self.bin.mkdir()
        self.source = self.work / "source.tgz"
        self.official = self.work / "official.deb"
        self.source.touch()
        self.official.touch()
        for tool in ("realpath", "ln"):
            binary = shutil.which("g" + tool) or shutil.which(tool)
            self.assertIsNotNone(binary, f"Missing GNU {tool}")
            (self.bin / tool).symlink_to(str(binary))
        self.stub("uname", "echo aarch64")
        self.stub(
            "sha256sum",
            """
if [ "$#" -eq 2 ] && [ "$1" = -c ] && [ "$2" = - ]; then
    cat >/dev/null
fi
""",
        )
        for tool in ("patch", "sed", "llvm-strip"):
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

    def build(self, work, *, tmpdir, race="none", cdpath=""):
        (work / "tmp").mkdir()
        output = work / "output.deb"
        return subprocess.run(  # noqa: S603 -- runs local lsof/build.sh with disposable test fixtures
            [
                "bash",
                bm.HERE / "lsof/build.sh",
                self.source,
                self.official,
                output,
            ],
            cwd=work,
            env={
                **os.environ,
                "PREFIX": bm.PREFIX_ROOT,
                "PATH": f"{self.bin}{os.pathsep}{os.environ['PATH']}",
                "TMPDIR": tmpdir,
                "CDPATH": cdpath,
                "LC_ALL": "C",
                "RACE": race,
                "OUTPUT": str(output),
            },
            capture_output=True,
            text=True,
            check=False,
        )

    def assert_clean(self, work):
        self.assertEqual(list((work / "tmp").iterdir()), [])
        self.assertEqual(list(work.glob(".lsof.deb.*")), [])

    def test_relative_tmpdir_is_cleaned_after_build_changes_directory(self):
        result = self.build(self.work, tmpdir="tmp", cdpath=".:/nonexistent")
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual((self.work / "output.deb").read_bytes(), b"staged build\n")
        self.assert_clean(self.work)

    def test_concurrent_publish_entries_are_never_replaced_or_written_into(self):
        for race in ("file", "directory", "symlink"):
            with self.subTest(race=race):
                work = self.work / race
                work.mkdir()
                output = work / "output.deb"
                result = self.build(work, tmpdir=str(work / "tmp"), race=race)
                diagnostic = f"exit={result.returncode}\n{result.stdout}{result.stderr}"
                self.assertNotEqual(result.returncode, 0, diagnostic)
                self.assertIn("failed to create hard link", result.stderr, diagnostic)
                self.assertIn(str(output), result.stderr, diagnostic)
                self.assertIn("File exists", result.stderr, diagnostic)
                if race == "file":
                    self.assertEqual(output.read_bytes(), b"concurrent build\n")
                elif race == "directory":
                    self.assertEqual(list(output.iterdir()), [])
                else:
                    self.assertEqual(output.readlink(), Path("missing.deb"))
                    self.assertFalse((work / "missing.deb").exists())
                self.assert_clean(work)
