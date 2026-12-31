"""Bootstrap build rejection, reuse, and diagnostics."""

from __future__ import annotations

import argparse
import io
import runpy
import struct
import sys
import zipfile
from compression.zstd import ZstdError
from dataclasses import replace
from types import MappingProxyType
from unittest import mock

import bootstrap as b
import bootstrap_metadata as bm
import bootstrap_verify as bv
import check_payload
import smoke_android
from bootstrap_test_support import (
    PayloadWorkspace,
    WorkspaceTest,
    read_lock_fixture,
    write_lock,
)


class CachedInputsTests(PayloadWorkspace):
    def setUp(self):
        super().setUp()
        self.cache = self.work / "cache"
        self.cache.mkdir()
        self.enterContext(
            mock.patch.object(bm, "default_profile", return_value=self.test_profile)
        )

    def test_missing_or_corrupt_offline_inputs_leave_previous_zip(self):
        self.output.write_bytes(b"previous verified artifact")
        lock = write_lock(self.work, self.lock)
        for source_bytes, package_bytes, expected in (
            (None, None, "Missing offline input"),
            (b"bad source", None, "Checksum mismatch in cache"),
            (self.source, b"bad package", "Checksum mismatch in cache"),
        ):
            with self.subTest(source=source_bytes, package=package_bytes):
                for digest, content in (
                    (self.source_digest, source_bytes),
                    (self.package_digest, package_bytes),
                ):
                    if content is not None:
                        (self.cache / digest).write_bytes(content)
                with self.assertRaisesRegex(ValueError, expected):
                    b.build(
                        argparse.Namespace(
                            lock=lock,
                            cache=self.cache,
                            output=self.output,
                            offline=True,
                        )
                    )
                self.assertEqual(
                    self.output.read_bytes(), b"previous verified artifact"
                )
                self.assertFalse(list(self.work.glob("generate-*")))

    def test_verified_output_is_reused_without_build_inputs(self):
        output = self.write_payload()
        original = output.read_bytes()
        lock = write_lock(self.work, replace(self.lock, archive_sha256=bm.sha(output)))
        b.build(
            argparse.Namespace(
                lock=lock,
                cache=self.cache,
                output=output,
                offline=True,
                reuse_verified=True,
            )
        )
        self.assertEqual(output.read_bytes(), original)
        self.assertEqual(list(self.cache.iterdir()), [])

    def test_pinned_but_unreadable_zip_is_not_reused_or_destroyed(self):
        for compression, failure, message in (
            (zipfile.ZIP_STORED, RuntimeError, "encrypted"),
            (zipfile.ZIP_ZSTANDARD, ZstdError, "Zstandard"),
        ):
            with self.subTest(message=message):
                with zipfile.ZipFile(
                    self.output, "w", compression=compression
                ) as archive:
                    archive.writestr("EXECUTABLES.txt", b"bin/lsof\n")
                data = bytearray(self.output.read_bytes())
                if compression == zipfile.ZIP_STORED:
                    struct.pack_into("<H", data, 6, 1)
                    struct.pack_into("<H", data, data.index(b"PK\x01\x02") + 8, 1)
                else:
                    name_length, extra_length = struct.unpack_from("<HH", data, 26)
                    data[30 + name_length + extra_length] ^= (
                        1  # Corrupt the Zstandard frame magic.
                    )
                self.output.write_bytes(data)
                pinned = replace(self.lock, archive_sha256=bm.sha(self.output))
                with self.assertRaises(failure):
                    bv.verify(self.output, pinned, profile=self.test_profile)
                lock = write_lock(self.work, pinned)
                with self.assertRaisesRegex(ValueError, "Missing offline input"):
                    b.build(
                        argparse.Namespace(
                            lock=lock,
                            cache=self.work / "empty-cache",
                            output=self.output,
                            offline=True,
                            reuse_verified=True,
                        )
                    )
                self.assertEqual(self.output.read_bytes(), data)
                script = str(bm.HERE / "bootstrap.py")
                argv = [
                    script,
                    "verify",
                    "--output",
                    str(self.output),
                    "--lock",
                    str(lock),
                ]
                with (
                    mock.patch.object(sys, "argv", argv),
                    self.assertRaises(SystemExit) as raised,
                ):
                    runpy.run_path(script, run_name="__main__")
                self.assertTrue(str(raised.exception.code).startswith("bootstrap: "))


class BootstrapBuildTests(WorkspaceTest):
    def test_refreshed_lsof_requires_backport_review_before_build(self):
        lock = read_lock_fixture()
        record = next(r for r in lock.packages if r["Package"] == "lsof")
        refreshed = {**record, "Version": record["Version"] + "+refresh"}
        refreshed.pop("Depends", None)
        lock_path = write_lock(
            self.work, replace(lock, packages=(MappingProxyType(refreshed),))
        )
        profile = replace(
            bm.default_profile(),
            base_packages=("lsof",),
            additional_packages=(),
            supplemental_packages=(),
        )
        output = self.work / "bootstrap.zip"
        output.write_bytes(b"previous verified artifact")
        with (
            mock.patch.object(bm, "default_profile", return_value=profile),
            self.assertRaisesRegex(
                ValueError,
                "Review the lsof backport against the refreshed official package",
            ),
        ):
            b.build(
                argparse.Namespace(
                    lock=lock_path,
                    output=output,
                    cache=self.work / "cache",
                    offline=True,
                )
            )
        self.assertEqual(output.read_bytes(), b"previous verified artifact")

    def test_archive_digest_is_checked_before_decoding(self):
        output = self.work / "bootstrap.zip"
        output.write_bytes(b"changed bytes")
        with self.assertRaisesRegex(ValueError, "archive SHA-256 differs"):
            bv.verify(output, read_lock_fixture())

    def test_payload_and_android_checks_report_clean_diagnostics(self):
        missing = self.work / "missing.zip"
        with mock.patch.object(bm, "load_lock", return_value=read_lock_fixture()):
            for check, args in (
                (check_payload, []),
                (smoke_android, ["--work", str(self.work / "work")]),
            ):
                with (
                    self.subTest(check=check.__name__),
                    mock.patch.object(sys, "stderr", io.StringIO()) as stderr,
                ):
                    self.assertEqual(check.main([str(missing), *args]), 2)
                    self.assertTrue(stderr.getvalue().startswith(f"{check.__name__}: "))
                    self.assertNotIn("Traceback", stderr.getvalue())
