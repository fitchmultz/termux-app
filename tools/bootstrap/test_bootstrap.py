"""Runner/security contracts; the real two-build payload gate lives in Fold checks."""

import argparse
import copy
import hashlib
import io
import json
import subprocess
import tarfile
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest import mock

import bootstrap as b


class BootstrapRunnerTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.work = Path.cwd() / "build/bootstrap-tests"
        cls.work.mkdir(parents=True, exist_ok=True)
        cls.lock = b.load_lock(b.HERE / "bootstrap.lock.json")
        cls._source_cache = None

    @classmethod
    def source_cache(cls):
        if cls._source_cache is None:
            downloads = tempfile.TemporaryDirectory(dir=cls.work)
            cls.addClassCleanup(downloads.cleanup)
            cache = Path(downloads.name)
            b.source_files(cache, recover=lambda: cls.restore_snapshot(cache))
            cls._source_cache = cache
        return cls._source_cache

    @classmethod
    def restore_snapshot(cls, cache: Path):
        return b.snapshot.restore(
            b.HERE / "bootstrap.lock.json",
            b.HERE / "profile.json",
            cache,
            cls.work / "snapshot-archives",
        )

    def test_missing_first_alternative_version_and_architecture_fail_closed(self):
        cases = [
            (
                "rsync",
                "Depends",
                "missing-package | openssh",
                "Missing dependency/package: missing-package",
            ),
            ("curl", "Depends", "libcurl (>= 9999)", "Unsatisfied dependency: curl"),
            ("git", "Depends", "libexpat [arm64]", "Unsupported dependency"),
            ("git", "Depends", "libexpat | bad [arm64]", "Unsupported dependency"),
            ("git", "Conflicts", "obsolete | bad [arm64]", "Unsupported dependency"),
            ("git", "Breaks", "obsolete | bad [arm64]", "Unsupported dependency"),
            ("git", "Conflicts", "obsolete | libexpat", None),
            ("git", "Breaks", "obsolete | libexpat", None),
            ("git", "Pre-Depends", "bash", "Unsupported Pre-Depends"),
            ("git", "Pre-Depends", "openssl", None),
            ("git", "Pre-Depends", "openssl (>= 2:0) | openssl", None),
            ("git", "Pre-Depends", "openssl |", "Unsupported dependency"),
            (
                "coreutils",
                "Pre-Depends",
                "openssl (>= 2:0)",
                "Unsatisfied Pre-Depends: coreutils",
            ),
            ("git", "Architecture", "x86_64", "Wrong architecture"),
        ]
        for name, field, value, message in cases:
            with self.subTest(name=name, field=field, value=value):
                records = copy.deepcopy(self.lock["packages"])
                next(r for r in records if r["Package"] == name)[field] = value
                if message is None:
                    self.assertEqual(b.closure(records), records)
                else:
                    with self.assertRaisesRegex(ValueError, message):
                        b.closure(records)
        records = [r for r in self.lock["packages"] if r["Package"] != "libexpat"]
        with self.assertRaisesRegex(ValueError, "Missing dependency/package: libexpat"):
            b.closure(records)

    def test_refreshed_lsof_requires_backport_review_before_build(self):
        with tempfile.TemporaryDirectory(dir=self.work) as directory:
            work = Path(directory)
            changed = copy.deepcopy(self.lock)
            next(r for r in changed["packages"] if r["Package"] == "lsof")[
                "Version"
            ] = "4.99.8"
            lock = work / "bootstrap.lock.json"
            lock.write_text(json.dumps(changed))
            lock.with_suffix(".InRelease").write_bytes(
                (b.HERE / "bootstrap.lock.InRelease").read_bytes()
            )
            output = work / "bootstrap.zip"
            output.write_bytes(b"previous verified artifact")
            result = subprocess.run(
                [
                    "python3",
                    str(b.HERE / "bootstrap.py"),
                    "build",
                    "--offline",
                    "--lock",
                    str(lock),
                    "--cache",
                    str(work / "cache"),
                    "--output",
                    str(output),
                ],
                check=False,
                capture_output=True,
                text=True,
            )
            self.assertNotEqual(result.returncode, 0)
            self.assertIn(
                "Review the lsof backport against the refreshed official package",
                result.stderr,
            )
            self.assertEqual(output.read_bytes(), b"previous verified artifact")

    def test_bad_cached_source_or_package_and_missing_offline_input_preserve_output(
        self,
    ):
        for corrupt in (None, "scripts/generate-bootstraps.sh", "apt"):
            with (
                self.subTest(corrupt=corrupt),
                tempfile.TemporaryDirectory(dir=self.work) as directory,
            ):
                work = Path(directory)
                cache = work / "cache"
                cache.mkdir()
                if corrupt:
                    sources = self.source_cache()
                    for digest in b.PROFILE["sources"].values():
                        (cache / digest).write_bytes((sources / digest).read_bytes())
                    digest = (
                        b.PROFILE["sources"][corrupt]
                        if corrupt != "apt"
                        else next(
                            r for r in self.lock["packages"] if r["Package"] == "apt"
                        )["SHA256"]
                    )
                    (cache / digest).write_bytes(b"untrusted bytes")
                output = work / "bootstrap.zip"
                output.write_bytes(b"previous verified artifact")
                result = subprocess.run(
                    [
                        "python3",
                        str(b.HERE / "bootstrap.py"),
                        "build",
                        "--offline",
                        "--cache",
                        str(cache),
                        "--output",
                        str(output),
                    ],
                    check=False,
                    capture_output=True,
                    text=True,
                )
                self.assertNotEqual(result.returncode, 0)
                self.assertIn(
                    "Checksum mismatch in cache"
                    if corrupt
                    else "Missing offline input",
                    result.stderr,
                )
                self.assertEqual(output.read_bytes(), b"previous verified artifact")
                self.assertFalse(list(work.glob("generate-*")))

    def test_repository_signature_and_index_hash_are_required_before_lock_publication(
        self,
    ):
        original = (b.HERE / "bootstrap.lock.InRelease").read_text()
        for corrupt_release in (True, False):
            with (
                self.subTest(corrupt_release=corrupt_release),
                tempfile.TemporaryDirectory(dir=self.work) as directory,
            ):
                work = Path(directory)
                release = (
                    original.replace("Origin: termux-main", "Origin: forged-main")
                    if corrupt_release
                    else original
                )
                (work / "InRelease").write_text(release)
                (work / "Packages").write_text("Package: injected\nVersion: 1\n")
                lock = work / "lock.json"
                lock.write_text("previous lock")
                args = argparse.Namespace(
                    metadata=work, cache=self.source_cache(), lock=lock
                )
                if corrupt_release:
                    with self.assertRaises(subprocess.CalledProcessError) as error:
                        b.refresh(args)
                    self.assertIn("[GNUPG:] BADSIG", error.exception.stdout)
                else:
                    with self.assertRaisesRegex(
                        ValueError, "Unauthenticated Packages index"
                    ):
                        b.refresh(args)
                self.assertEqual(lock.read_text(), "previous lock")

    def test_canonical_archive_normalizes_order_time_and_modes_but_preserves_execute(
        self,
    ):
        with tempfile.TemporaryDirectory(dir=self.work) as directory:
            work = Path(directory)
            for number, names in enumerate(
                (
                    ("bin/tool", "bin/plain", "SYMLINKS.txt"),
                    ("SYMLINKS.txt", "bin/plain", "bin/tool"),
                )
            ):
                with zipfile.ZipFile(work / f"input{number}.zip", "w") as archive:
                    for name in names:
                        info = zipfile.ZipInfo(name, (2020 + number, 2, 3, 4, 5, 6))
                        info.external_attr = (
                            (0o100600 if name == "bin/plain" else 0o100700)
                            | (0o040 if number else 0)
                        ) << 16
                        # A case-insensitive staging filesystem may have lost the TOOL link.
                        links = (
                            "b←./b\na←./a\n"
                            if number == 0
                            else "a←./a\nb←./b\ntool←./bin/TOOL\n"
                        )
                        data = links.encode() if name == "SYMLINKS.txt" else b"payload"
                        archive.writestr(info, data)
                b.canonicalize(
                    work / f"input{number}.zip",
                    work / f"output{number}.zip",
                    ["b←./b", "tool←./bin/TOOL", "a←./a"],
                )
            self.assertEqual(
                (work / "output0.zip").read_bytes(), (work / "output1.zip").read_bytes()
            )
            with zipfile.ZipFile(work / "output0.zip") as archive:
                self.assertEqual(archive.read("bin/tool"), b"payload")
                self.assertEqual(
                    archive.read("SYMLINKS.txt").decode(),
                    "a←./a\nb←./b\ntool←./bin/TOOL\n",
                )
                self.assertEqual(archive.read("EXECUTABLES.txt").decode(), "bin/tool\n")
                self.assertEqual(
                    (archive.getinfo("bin/tool").external_attr >> 16) & 0o777, 0o700
                )
                self.assertEqual(
                    (archive.getinfo("bin/plain").external_attr >> 16) & 0o777, 0o600
                )

    def test_control_symlinks_cannot_read_host_files(self):
        with tempfile.TemporaryDirectory(dir=self.work) as directory:
            work = Path(directory)
            (work / "debian-binary").write_text("2.0\n")
            with tarfile.open(work / "control.tar.gz", "w:gz") as archive:
                data = b"Package: fixture\nVersion: 1\nArchitecture: all\n"
                member = tarfile.TarInfo("control")
                member.size = len(data)
                archive.addfile(member, io.BytesIO(data))
                member = tarfile.TarInfo("postinst")
                member.type = tarfile.SYMTYPE
                member.linkname = str(work / "host-data")
                archive.addfile(member)
            (work / "host-data").write_text("not package data")
            with tarfile.open(work / "data.tar.gz", "w:gz"):
                pass
            # Omit the symbol table: dpkg-deb requires debian-binary to be the first member.
            subprocess.run(
                [
                    "ar",
                    "rcS",
                    "fixture.deb",
                    "debian-binary",
                    "control.tar.gz",
                    "data.tar.gz",
                ],
                cwd=work,
                check=True,
            )
            with self.assertRaisesRegex(ValueError, "Unsafe control archive entry"):
                b.check_debs(
                    [{"Package": "fixture", "Version": "1", "Architecture": "all"}],
                    [work / "fixture.deb"],
                )

    def test_preinst_requires_both_reviewed_package_and_script(self):
        preinst = b"#!/bin/sh\nexit 0\n"
        preinst_sha = hashlib.sha256(preinst).hexdigest()
        with (
            tempfile.TemporaryDirectory(dir=self.work) as directory,
            mock.patch.dict(
                b.ALLOWED_PREINST_SHA256, {"termux-tools": preinst_sha}, clear=True
            ),
        ):
            work = Path(directory)
            package = work / "package"
            control = package / "DEBIAN"
            control.mkdir(parents=True)
            deb = work / "fixture.deb"

            def build_deb(name: str, script_bytes: bytes) -> dict[str, str]:
                (control / "control").write_text(
                    f"Package: {name}\nVersion: 1\nArchitecture: all\n"
                    "Maintainer: test\nDescription: fixture\n",
                    encoding="utf-8",
                )
                script = control / "preinst"
                script.write_bytes(script_bytes)
                script.chmod(0o755)
                subprocess.run(
                    ["dpkg-deb", "--build", "--root-owner-group", package, deb],
                    check=True,
                    stdout=subprocess.DEVNULL,
                )
                return {"Package": name, "Version": "1", "Architecture": "all"}

            b.check_debs([build_deb("termux-tools", preinst)], [deb])
            for name, suffix in (("fixture", b""), ("termux-tools", b"# modified\n")):
                with self.subTest(package=name):
                    record = build_deb(name, preinst + suffix)
                    with self.assertRaisesRegex(
                        ValueError, f"Unreviewed preinst script in {name}"
                    ):
                        b.check_debs([record], [deb])

    def test_output_pin_preserves_input_snapshot_and_rejects_changed_bytes(self):
        lock = b.HERE / "bootstrap.lock.json"
        package_lock = {k: v for k, v in self.lock.items() if k != "archive_sha256"}
        self.assertEqual(
            b.snapshot.input_lock(lock),
            (json.dumps(package_lock, indent=2) + "\n").encode(),
        )
        with self.assertRaisesRegex(ValueError, "archive SHA-256 differs"):
            b.verify(lock, self.lock)

    def test_reuse_verified_skips_rebuild_only_when_existing_archive_passes_verify(
        self,
    ):
        with tempfile.TemporaryDirectory(dir=self.work) as directory:
            work = Path(directory)
            output = work / "bootstrap.zip"
            output.write_bytes(b"verified-placeholder")
            args = argparse.Namespace(
                lock=b.HERE / "bootstrap.lock.json",
                cache=work / "empty-cache",
                output=output,
                offline=True,
                reuse_verified=True,
            )
            with (
                mock.patch.object(b, "verify") as verify_mock,
                mock.patch.object(
                    b, "source_files", side_effect=AssertionError("should not rebuild")
                ),
            ):
                b.build(args)
            verify_mock.assert_called_once()
            with (
                mock.patch.object(b, "verify", side_effect=ValueError("corrupt")),
                self.assertRaisesRegex(ValueError, "Missing offline input"),
            ):
                b.build(args)

    def test_load_lock_validates_provenance_package_fields_and_archive_digest(self):
        inrelease = (b.HERE / "bootstrap.lock.InRelease").read_bytes()
        cases = [
            (
                "empty_date",
                lambda d: d["provenance"].__setitem__("date", "  "),
                "provenance",
            ),
            (
                "empty_signer",
                lambda d: d["provenance"].__setitem__("signer", ""),
                "provenance",
            ),
            (
                "untrusted_signer",
                lambda d: d["provenance"].__setitem__("signer", "A" * 40),
                "provenance",
            ),
            (
                "bad_index_sha256",
                lambda d: d["provenance"].__setitem__("index_sha256", "not-hex"),
                "provenance",
            ),
            (
                "bad_archive_sha256",
                lambda d: d.__setitem__("archive_sha256", "A" * 64),
                "archive_sha256",
            ),
            (
                "missing_package_name",
                lambda d: d["packages"][0].pop("Package"),
                "missing required field: Package",
            ),
            (
                "missing_version",
                lambda d: d["packages"][0].pop("Version"),
                "missing required field: Version",
            ),
            (
                "missing_architecture",
                lambda d: d["packages"][0].pop("Architecture"),
                "missing required field: Architecture",
            ),
            (
                "missing_filename",
                lambda d: d["packages"][0].pop("Filename"),
                "missing required field: Filename",
            ),
            (
                "missing_size",
                lambda d: d["packages"][0].pop("Size"),
                "missing required field: Size",
            ),
            (
                "zero_size",
                lambda d: d["packages"][0].__setitem__("Size", "0"),
                "Invalid package size",
            ),
            (
                "missing_sha256",
                lambda d: d["packages"][0].pop("SHA256"),
                "missing required field: SHA256",
            ),
            (
                "bad_package_sha256",
                lambda d: d["packages"][0].__setitem__("SHA256", "xyz"),
                "Invalid package SHA-256",
            ),
        ]
        for label, mutate, pattern in cases:
            with (
                self.subTest(case=label),
                tempfile.TemporaryDirectory(dir=self.work) as directory,
            ):
                lock_path = Path(directory) / "bootstrap.lock.json"
                data = copy.deepcopy(self.lock)
                mutate(data)
                lock_path.write_text(json.dumps(data))
                lock_path.with_suffix(".InRelease").write_bytes(inrelease)
                with self.assertRaisesRegex(ValueError, pattern):
                    b.load_lock(lock_path)


if __name__ == "__main__":
    unittest.main()
