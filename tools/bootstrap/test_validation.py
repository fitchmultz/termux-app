"""Exercise bootstrap validation with real archive bytes and controlled input races."""

from __future__ import annotations

import argparse
import hashlib
import io
import json
import struct
import subprocess
import sys
import tarfile
import tempfile
import unittest
import zipfile
from compression.zstd import ZstdError
from dataclasses import replace
from pathlib import Path
from types import MappingProxyType
from typing import ClassVar
from unittest import mock

import bootstrap as b
import bootstrap_metadata as bm
import bootstrap_verify as bv


def _run_bootstrap_verify(output: Path, lock: Path) -> subprocess.CompletedProcess[str]:
    return subprocess.run(  # noqa: S603 -- invokes local bootstrap.py verify on temp test fixture
        [
            sys.executable,
            str(bm.HERE / "bootstrap.py"),
            "verify",
            "--output",
            str(output),
            "--lock",
            str(lock),
        ],
        capture_output=True,
        text=True,
        check=False,
    )


class WorkspaceTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.work = Path(directory.name)


class RefreshTests(WorkspaceTest):
    package = (
        b"Package: fixture\nVersion: 1\nArchitecture: all\nFilename: pool/fixture.deb\nSize: 1\nSHA256: "
        + b"a" * 64
        + b"\n"
    )

    def setUp(self):
        super().setUp()
        self.args = argparse.Namespace(
            metadata=self.work, cache=self.work, lock=self.work / "lock.json"
        )
        self.release = self.work / "InRelease"
        self.index = self.work / "Packages"
        self.test_profile = replace(
            bm.default_profile(),
            base_packages=("fixture",),
            additional_packages=(),
            supplemental_packages=(),
        )
        self.profile = mock.patch.object(
            bm, "default_profile", return_value=self.test_profile
        )
        self.profile.start()
        self.addCleanup(self.profile.stop)
        self.sources = mock.patch.object(
            b,
            "source_files",
            return_value={
                "packages/termux-keyring/termux-autobuilds.gpg": self.work / "keyring"
            },
        )
        self.sources.start()
        self.addCleanup(self.sources.stop)

    def prepare(self, index, release_mutation=lambda body: body):
        self.index.write_bytes(index)
        row = f"{hashlib.sha256(index).hexdigest()} {len(index)} main/binary-aarch64/Packages"
        body = release_mutation(f"Date: today\nSHA256:\n {row}\n")
        self.signed = f"-----BEGIN PGP SIGNED MESSAGE-----\nHash: SHA256\n\n{body}-----BEGIN PGP SIGNATURE-----\nfixture\n".encode()
        self.release.write_bytes(self.signed)

    def gpg(self, command, **kwargs):
        return subprocess.CompletedProcess(
            command, 0, stdout=f"[GNUPG:] VALIDSIG {self.test_profile.signer} 0\n"
        )

    def test_refresh_only_publishes_the_inrelease_bytes_seen_by_gpgv(self):
        self.prepare(self.package)
        copies = []

        def replace_release(command, **kwargs):
            verified_path = Path(command[-1])
            self.assertEqual(verified_path.read_bytes(), self.signed)
            copies.append((verified_path, verified_path.stat().st_mode & 0o777))
            self.release.write_bytes(self.signed.replace(b"today", b"forged"))
            return self.gpg(command, **kwargs)

        with mock.patch.object(subprocess, "run", side_effect=replace_release):
            b.refresh(self.args)
        lock = json.loads(self.args.lock.read_bytes())
        self.assertEqual(lock["provenance"]["date"], "today")
        self.assertEqual(
            lock["provenance"]["inrelease_sha256"],
            hashlib.sha256(self.signed).hexdigest(),
        )
        self.assertEqual(
            self.args.lock.with_suffix(".InRelease").read_bytes(), self.signed
        )
        self.assertNotEqual(self.release.read_bytes(), self.signed)
        self.assertEqual(len(copies), 1)
        self.assertNotEqual(copies[0][0], self.release)
        self.assertEqual(copies[0][1], 0o400)
        self.assertFalse(copies[0][0].exists())

    def test_packages_replacement_after_open_cannot_change_verified_records(self):
        self.prepare(self.package)
        poisoned = self.work / "poisoned"
        poisoned.write_bytes(self.package.replace(b"Version: 1", b"Version: 9"))
        original_open = Path.open
        index_opens = 0

        def replace_after_open(path, *args, **kwargs):
            nonlocal index_opens
            stream = original_open(path, *args, **kwargs)
            if path == self.index:
                index_opens += 1
                if index_opens == 1:
                    poisoned.replace(path)
            return stream

        with (
            mock.patch.object(subprocess, "run", side_effect=self.gpg),
            mock.patch.object(
                Path, "open", autospec=True, side_effect=replace_after_open
            ),
        ):
            b.refresh(self.args)
        lock = json.loads(self.args.lock.read_bytes())
        self.assertEqual(lock["packages"][0]["Version"], "1")
        self.assertEqual(index_opens, 1)
        self.assertEqual(
            lock["provenance"]["index_sha256"], hashlib.sha256(self.package).hexdigest()
        )

    def test_malformed_signed_rows_and_index_records_are_value_errors(self):
        for index, mutate, expected in (
            (
                self.package,
                lambda _: "Date: today\nSHA256:\n two columns\n",
                "Invalid InRelease SHA256 row",
            ),
            (
                self.package,
                lambda body: body.removeprefix("Date: today\n"),
                "missing required field: Date",
            ),
            (
                self.package,
                lambda body: body.replace(f" {len(self.package)} ", " 1 "),
                "Unauthenticated Packages index",
            ),
            (
                self.package.replace(b"Version: 1\n", b""),
                lambda body: body,
                "missing required field: Version",
            ),
        ):
            with self.subTest(error=expected):
                self.prepare(index, mutate)
                with (
                    mock.patch.object(subprocess, "run", side_effect=self.gpg),
                    self.assertRaisesRegex(ValueError, expected),
                ):
                    b.refresh(self.args)
                self.assertFalse(self.args.lock.exists())


class DebValidationTests(WorkspaceTest):
    record: ClassVar = {"Package": "fixture", "Version": "1", "Architecture": "all"}

    def deb(self, *, entries=(), control_extra=""):
        (self.work / "debian-binary").write_text("2.0\n", encoding="utf-8")
        with tarfile.open(self.work / "control.tar.gz", "w:gz") as archive:
            data = (
                "Package: fixture\nVersion: 1\nArchitecture: all\n" + control_extra
            ).encode()
            control = tarfile.TarInfo("./control")
            control.size = len(data)
            archive.addfile(control, io.BytesIO(data))
        with tarfile.open(self.work / "data.tar.gz", "w:gz") as archive:
            for name, kind, target in entries:
                member = tarfile.TarInfo("." + bm.PREFIX + name)
                member.type = kind
                member.linkname = target
                archive.addfile(member)
        deb = self.work / "fixture.deb"
        deb.unlink(missing_ok=True)
        subprocess.run(
            [
                "ar",
                "rcS",
                "fixture.deb",
                "debian-binary",
                "control.tar.gz",
                "data.tar.gz",
            ],
            cwd=self.work,
            check=True,
        )
        return deb

    def test_deb_symlink_targets_and_cycles_checked_before_extraction(self):
        safe = [
            ("bin/relative", tarfile.SYMTYPE, "../share/actual"),
            ("bin/absolute", tarfile.SYMTYPE, bm.PREFIX + "bin/relative"),
            ("share/actual", tarfile.REGTYPE, ""),
        ]
        result = bv.check_debs([self.record], [self.deb(entries=safe)])
        self.assertCountEqual(
            result,
            [
                "../share/actual←./bin/relative",
                bm.PREFIX + "bin/relative←./bin/absolute",
            ],
        )
        for target in ("/etc/passwd", "../../../../etc/passwd", "..", "bin/../loop"):
            with self.subTest(target=target):
                deb = self.deb(entries=[("loop", tarfile.SYMTYPE, target)])
                with self.assertRaisesRegex(
                    ValueError, "Symlink (outside prefix|cycle)"
                ):
                    bv.check_debs([self.record], [deb])

    def test_deb_hardlink_cannot_follow_target_parent_even_if_target_is_unlisted(self):
        deb = self.deb(
            entries=[
                ("share/alias", tarfile.SYMTYPE, "real"),
                ("share/real/file", tarfile.REGTYPE, ""),
                ("bin/hardlink", tarfile.LNKTYPE, "." + bm.PREFIX + "share/alias/file"),
            ]
        )
        with self.assertRaisesRegex(
            ValueError, "Hardlink target would traverse a symlink"
        ):
            bv.check_debs([self.record], [deb])

    def test_conflicts_and_breaks_in_deb_must_match_lock(self):
        deb = self.deb(control_extra="Conflicts: obsolete\nBreaks: old (<< 1)\n")
        record = {**self.record, "Conflicts": "obsolete", "Breaks": "old (<< 1)"}
        bv.check_debs([record], [deb])
        for field in ("Conflicts", "Breaks"):
            with (
                self.subTest(field=field),
                self.assertRaisesRegex(
                    ValueError, f"metadata mismatch: fixture {field}"
                ),
            ):
                bv.check_debs([{**record, field: "changed"}], [deb])


def valid_elf():
    data = bytearray(384)
    data[:6] = b"\x7fELF\x02\x01"
    struct.pack_into(
        "<HHIQQQIHHHHHH", data, 16, 3, 183, 1, 0, 0, 64, 0, 64, 0, 0, 64, 4, 0
    )
    struct.pack_into("<IIQQQQIIQQ", data, 128, 0, 6, 0, 0, 320, 16, 2, 0, 8, 16)
    struct.pack_into("<IIQQQQIIQQ", data, 192, 0, 3, 0, 0, 336, 9, 0, 0, 1, 0)
    struct.pack_into("<IIQQQQIIQQ", data, 256, 0, 7, 0, 0, 352, 24, 0, 0, 4, 0)
    struct.pack_into("<qQ", data, 320, 1, 1)
    data[336:345] = b"\0libc.so\0"
    struct.pack_into("<III8sI", data, 352, 8, 4, 1, b"Android\0", 24)
    return data


class ElfValidationTests(unittest.TestCase):
    def test_elf_checks_bounds_and_section_types_before_reading(self):
        valid = valid_elf()
        self.assertEqual(bv.elf_contract(bytes(valid), "fixture"), (["libc.so"], [24]))
        for name, fmt, offset, value, error in (
            ("section table", "Q", 40, 385, "section table"),
            ("dynamic offset", "Q", 128 + 24, 380, "dynamic section"),
            ("dynamic length", "Q", 128 + 32, 15, "dynamic section"),
            ("link out of range", "I", 128 + 40, 4, "sh_link"),
            ("link wrong type", "I", 128 + 40, 3, "string table"),
            ("strtab range", "Q", 192 + 24, 380, "string table"),
            ("string offset", "Q", 328, 9, "DT_NEEDED string"),
            ("terminator outside strtab", "Q", 192 + 32, 8, "DT_NEEDED string"),
            ("note range", "Q", 256 + 24, 380, "note section"),
            ("note header", "Q", 256 + 32, 8, "note header"),
            ("note data", "I", 356, 100, "note data"),
        ):
            with self.subTest(name=name):
                malformed = bytearray(valid)
                struct.pack_into("<" + fmt, malformed, offset, value)
                with self.assertRaisesRegex(ValueError, error):
                    bv.elf_contract(bytes(malformed), "fixture")
        for size in (4, 63):
            with (
                self.subTest(size=size),
                self.assertRaisesRegex(ValueError, "Truncated ELF header"),
            ):
                bv.elf_contract(bytes(valid[:size]), "fixture")


class PayloadValidationTests(WorkspaceTest):
    def setUp(self):
        super().setUp()
        self.test_profile = replace(
            bm.default_profile(),
            base_packages=("fixture",),
            additional_packages=(),
            supplemental_packages=(),
            commands=(),
        )
        profile = mock.patch.object(
            bm, "default_profile", return_value=self.test_profile
        )
        profile.start()
        self.addCleanup(profile.stop)
        self.lock = bm.LockData(
            schema=1,
            profile_sha256="0" * 64,
            provenance=bm.LockProvenance(
                repository=self.test_profile.repository,
                date="today",
                signer=self.test_profile.signer,
                inrelease_sha256="0" * 64,
                index_sha256="0" * 64,
            ),
            packages=(
                MappingProxyType(
                    {"Package": "fixture", "Version": "1", "Architecture": "all"}
                ),
            ),
        )
        self.list_file = "var/lib/dpkg/info/fixture.list"
        self.sums_file = "var/lib/dpkg/info/fixture.md5sums"
        self.status_file = "var/lib/dpkg/status"
        self.entries = {
            "EXECUTABLES.txt": b"bin/lsof\n",
            "SYMLINKS.txt": b"",
            "bin/lsof": b"fixture executable",
            "var/service/sshd/down": b"",
            "var/service/ssh-agent/down": b"",
            "var/lib/dpkg/info/fixture.conffiles": (
                bm.PREFIX + "var/service/sshd/down\n"
            ).encode(),
            self.status_file: b"Package: fixture\nVersion: 1\nArchitecture: all\nStatus: install ok installed\n",
        }
        paths = ["bin/lsof", "var/service/sshd/down", "var/service/ssh-agent/down"]
        self.entries[self.list_file] = (
            "/.\n/data/data/\n"
            + bm.PREFIX
            + "\n"
            + "".join(bm.PREFIX + path + "\n" for path in paths)
        ).encode()
        self.entries[self.sums_file] = "".join(
            f"{hashlib.md5(self.entries[path], usedforsecurity=False).hexdigest()}  {bm.PREFIX.lstrip('/')}{path}\n"
            for path in paths
        ).encode()
        self.output = self.work / "output.zip"

    def verify(self, entries=None):
        with zipfile.ZipFile(self.output, "w") as archive:
            for name, data in (self.entries if entries is None else entries).items():
                info = zipfile.ZipInfo(name)
                if name == "bin/lsof":
                    info.external_attr = 0o100700 << 16
                archive.writestr(info, data)
        bv.verify_payload(self.output, self.lock)

    def test_all_payload_symlinks_checked_including_unreferenced_links(self):
        safe = (
            "share←./alias\n../alias/item←./bin/relative\n"
            + bm.PREFIX
            + "alias/item←./bin/absolute\n"
        )
        self.verify(
            {
                **self.entries,
                "SYMLINKS.txt": safe.encode(),
                self.list_file: self.entries[self.list_file]
                + "".join(
                    f"{bm.PREFIX}{name}\n"
                    for name in ("alias", "bin/relative", "bin/absolute")
                ).encode(),
            }
        )
        for lines, error in (
            ("/etc/passwd←./unused", "outside prefix"),
            ("../../../../etc/passwd←./unused", "outside prefix"),
            ("b←./a\na←./b", "cycle"),
            ("a/end←./a", "cycle"),
            ("share←./a\na/../b←./b", "cycle"),
            (".←./a\na/../bin←./b", "outside prefix"),
            ("share←", "Unsafe/duplicate symlink"),
            ("←./unused", "Invalid symlink target"),
            ("share←./var/", "Unsafe/duplicate symlink"),
            ("share←./dir", "Unsafe/duplicate symlink"),
            ("share←./outer\nfile←./outer/inner", "Nested path under symlink"),
            ("share←./bin", "Nested path under symlink"),
        ):
            with self.subTest(lines=lines), self.assertRaisesRegex(ValueError, error):
                self.verify(
                    {**self.entries, "dir/": b"", "SYMLINKS.txt": lines.encode()}
                )

    def test_manifest_blank_lines_are_ignored(self):
        self.verify(
            {
                **self.entries,
                "EXECUTABLES.txt": b"\n  \nbin/lsof\n\n",
                "SYMLINKS.txt": b"\n\n",
            }
        )

    def test_required_metadata_and_rows_raise_value_errors(self):
        for name, payload, error in (
            (
                self.status_file,
                b"Package: fixture\nArchitecture: all",
                "missing required field: Version",
            ),
            (self.list_file, None, "Missing ZIP file"),
            (self.sums_file, b"malformed", "Invalid dpkg checksum row"),
            ("SYMLINKS.txt", b"no-delimiter", "Invalid symlink row"),
        ):
            with self.subTest(name=name), self.assertRaisesRegex(ValueError, error):
                entries = dict(self.entries)
                if payload is None:
                    del entries[name]
                else:
                    entries[name] = payload
                self.verify(entries)

    def test_regular_files_require_package_ownership(self):
        self.verify()
        for name in ("extras/tool", "var/lib/dpkg/info/not-delivered.postinst"):
            with (
                self.subTest(name=name),
                self.assertRaisesRegex(ValueError, "Unowned payload file"),
            ):
                self.verify({**self.entries, name: b"unlisted file"})

    def test_symlinks_require_package_ownership_without_a_checksum(self):
        entries = {**self.entries, "SYMLINKS.txt": "bin/lsof←./unlisted\n".encode()}
        with self.assertRaisesRegex(ValueError, "Unowned payload file: unlisted"):
            self.verify(entries)
        entries[self.list_file] += (bm.PREFIX + "unlisted\n").encode()
        self.verify(entries)

    def test_file_lists_cannot_reference_outside_prefix(self):
        for path in (
            "/etc/passwd",
            "/data/misc/",
            bm.PREFIX + "../outside",
            "/../",
            ".",
            "////",
        ):
            with (
                self.subTest(path=path),
                self.assertRaisesRegex(ValueError, "Invalid dpkg file-list path"),
            ):
                self.verify(
                    {
                        **self.entries,
                        self.list_file: self.entries[self.list_file]
                        + (path + "\n").encode(),
                    }
                )

    def test_owned_regular_files_even_conffiles_require_package_checksum(self):
        checks = self.entries[self.sums_file].splitlines(keepends=True)
        for line in checks[:2]:
            with (
                self.subTest(line=line),
                self.assertRaisesRegex(ValueError, "Missing dpkg checksum"),
            ):
                self.verify(
                    {
                        **self.entries,
                        self.sums_file: b"".join(x for x in checks if x != line),
                    }
                )


class ArchiveValidationTests(WorkspaceTest):
    def test_canonical_manifest_is_never_lost_when_source_has_no_symlink_member(self):
        source, output = self.work / "source.zip", self.work / "output.zip"
        with zipfile.ZipFile(source, "w") as archive:
            archive.writestr("target", b"regular file")
        b.canonicalize(source, output, ["target←./link"])
        with zipfile.ZipFile(output) as archive:
            self.assertEqual(archive.read("SYMLINKS.txt"), "target←./link\n".encode())

    def test_canonical_empty_manifests_have_no_lines(self):
        source, output = self.work / "source.zip", self.work / "output.zip"
        with zipfile.ZipFile(source, "w") as archive:
            archive.writestr("target", b"regular file")
            archive.writestr("SYMLINKS.txt", b"")
        b.canonicalize(source, output, [])
        with zipfile.ZipFile(output) as archive:
            self.assertEqual(archive.read("SYMLINKS.txt"), b"")
            self.assertEqual(archive.read("EXECUTABLES.txt"), b"")

    def pinned_lock(self, output):
        path = self.work / "bootstrap.lock.json"
        original = bm.HERE / path.name
        path.with_suffix(".InRelease").write_bytes(
            original.with_suffix(".InRelease").read_bytes()
        )
        lock = replace(bm.load_lock(original), archive_sha256=bm.sha(output))
        path.write_text(json.dumps(lock.to_dict()), encoding="utf-8")
        return path

    def test_malformed_archive_cli_reports_clean_diagnostic(self):
        output = self.work / "invalid.zip"
        with zipfile.ZipFile(output, "w"):
            pass
        result = _run_bootstrap_verify(output, self.pinned_lock(output))
        self.assertEqual(result.returncode, 1)
        self.assertEqual(
            result.stderr, "bootstrap: Missing ZIP file: EXECUTABLES.txt\n"
        )

    def test_reuse_rebuilds_if_pinned_zip_member_requires_password(self):
        output = self.work / "unreadable.zip"
        with zipfile.ZipFile(output, "w") as archive:
            archive.writestr("EXECUTABLES.txt", b"")
        data = bytearray(output.read_bytes())
        struct.pack_into("<H", data, 6, 1)
        struct.pack_into("<H", data, data.index(b"PK\x01\x02") + 8, 1)
        output.write_bytes(data)
        args = argparse.Namespace(
            lock=self.pinned_lock(output),
            output=output,
            cache=self.work / "empty-cache",
            offline=True,
            reuse_verified=True,
        )
        with self.assertRaisesRegex(RuntimeError, "encrypted"):
            bv.verify(output, bm.load_lock(args.lock))
        with self.assertRaisesRegex(ValueError, "Missing offline input"):
            b.build(args)
        self.assertEqual(output.read_bytes(), bytes(data))

    def test_corrupt_zstd_member_rebuilds_or_fails_cleanly(self):
        output = self.work / "corrupt-zstd.zip"
        name = "EXECUTABLES.txt"
        with zipfile.ZipFile(output, "w", compression=zipfile.ZIP_ZSTANDARD) as archive:
            archive.writestr(name, b"bin/lsof\n")
        data = bytearray(output.read_bytes())
        name_length, extra_length = struct.unpack_from("<HH", data, 26)
        data[30 + name_length + extra_length] ^= 1  # Corrupt the Zstandard frame magic.
        output.write_bytes(data)
        lock = self.pinned_lock(output)
        with self.assertRaises(ZstdError):
            bv.verify(output, bm.load_lock(lock))
        args = argparse.Namespace(
            lock=lock,
            output=output,
            cache=self.work / "empty-cache",
            offline=True,
            reuse_verified=True,
        )
        with self.assertRaisesRegex(ValueError, "Missing offline input"):
            b.build(args)
        self.assertEqual(output.read_bytes(), bytes(data))
        result = _run_bootstrap_verify(output, lock)
        self.assertEqual(result.returncode, 1)
        self.assertTrue(result.stderr.startswith("bootstrap: "), result.stderr)
        self.assertNotIn("Traceback", result.stderr)
