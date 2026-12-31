"""Canonical recovery ZIP reproducibility and manifest contents."""

from __future__ import annotations

import zipfile

import bootstrap as b
from bootstrap_test_support import WorkspaceTest


class CanonicalArchiveTests(WorkspaceTest):
    def test_reproducible_archive_preserves_authoritative_links_and_execute_bits(self):
        for number, names in enumerate(
            (("bin/tool", "bin/plain"), ("SYMLINKS.txt", "bin/plain", "bin/tool"))
        ):
            source = self.work / f"input{number}.zip"
            with zipfile.ZipFile(source, "w") as archive:
                for name in names:
                    info = zipfile.ZipInfo(name, (2020 + number, 2, 3, 4, 5, 6))
                    info.external_attr = (
                        (0o100600 if name == "bin/plain" else 0o100700)
                        | (0o040 if number else 0)
                    ) << 16
                    # The generator may omit the manifest or lose TOOL on a case-insensitive filesystem.
                    archive.writestr(
                        info,
                        b"a\xe2\x86\x90./a\n" if name == "SYMLINKS.txt" else b"payload",
                    )
            b.canonicalize(
                source,
                self.work / f"output{number}.zip",
                ["b←./b", "tool←./bin/TOOL", "a←./a"],
            )
        output = self.work / "output0.zip"
        self.assertEqual(output.read_bytes(), (self.work / "output1.zip").read_bytes())
        with zipfile.ZipFile(output) as archive:
            self.assertEqual(archive.read("bin/tool"), b"payload")
            self.assertEqual(
                archive.read("SYMLINKS.txt").decode().splitlines(),
                ["a←./a", "b←./b", "tool←./bin/TOOL"],
            )
            self.assertEqual(
                archive.read("EXECUTABLES.txt").splitlines(), [b"bin/tool"]
            )
            self.assertTrue((archive.getinfo("bin/tool").external_attr >> 16) & 0o100)
            self.assertFalse((archive.getinfo("bin/plain").external_attr >> 16) & 0o111)

    def test_empty_manifests_have_no_records(self):
        source, output = self.work / "source.zip", self.work / "output.zip"
        with zipfile.ZipFile(source, "w") as archive:
            archive.writestr("target", b"regular file")
            archive.writestr("SYMLINKS.txt", b"")
        b.canonicalize(source, output, [])
        with zipfile.ZipFile(output) as archive:
            self.assertEqual(archive.read("SYMLINKS.txt").splitlines(), [])
            self.assertEqual(archive.read("EXECUTABLES.txt").splitlines(), [])
