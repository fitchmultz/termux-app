"""Repository provenance verified before refreshing a lock."""

from __future__ import annotations

import argparse
import base64
import hashlib
import json
import subprocess
from dataclasses import replace
from pathlib import Path
from unittest import mock

import bootstrap as b
import bootstrap_metadata as bm
import snapshot
from bootstrap_test_support import WorkspaceTest


class SignedRefreshTests(WorkspaceTest):
    def test_signature_signer_and_index_must_all_pass_before_lock_publication(self):
        profile = bm.default_profile()
        source = "packages/termux-keyring/termux-autobuilds.gpg"
        pin = profile.sources[source]
        profile = replace(profile, sources={source: pin})
        cache = self.work / "cache"
        cache.mkdir()
        # The upstream public verification key, checked by refresh against the profile pin.
        fixture = bm.HERE / "fixtures/termux-autobuilds.gpg.b64"
        (cache / pin).write_bytes(base64.b64decode(fixture.read_bytes()))
        self.enterContext(
            mock.patch.object(
                snapshot,
                "curl_download",
                side_effect=AssertionError("unexpected network request"),
            )
        )

        original = (bm.HERE / "bootstrap.lock.InRelease").read_bytes()
        release = self.work / "InRelease"
        (self.work / "Packages").write_bytes(b"Package: injected\nVersion: 1\n")
        lock = self.work / "bootstrap.lock.json"
        lock.write_bytes(b"previous lock")
        lock.with_suffix(".InRelease").write_bytes(b"previous signed snapshot")
        args = argparse.Namespace(metadata=self.work, cache=cache, lock=lock)
        for name, signed, signer, error in (
            (
                "tampered signature",
                original.replace(b"Origin: termux-main", b"Origin: forged-main"),
                profile.signer,
                "[GNUPG:] BADSIG",
            ),
            ("unexpected signer", original, "A" * 40, "Unexpected repository signer"),
            (
                "tampered index",
                original,
                profile.signer,
                "Unauthenticated Packages index",
            ),
        ):
            with (
                self.subTest(name=name),
                mock.patch.object(
                    bm, "default_profile", return_value=replace(profile, signer=signer)
                ),
            ):
                release.write_bytes(signed)
                if name == "tampered signature":
                    with self.assertRaises(subprocess.CalledProcessError) as raised:
                        b.refresh(args)
                    self.assertIn(error, raised.exception.stdout)
                else:
                    with self.assertRaisesRegex(ValueError, error):
                        b.refresh(args)
                self.assertEqual(lock.read_bytes(), b"previous lock")
                self.assertEqual(
                    lock.with_suffix(".InRelease").read_bytes(),
                    b"previous signed snapshot",
                )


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
        self.enterContext(
            mock.patch.object(bm, "default_profile", return_value=self.test_profile)
        )
        self.enterContext(
            mock.patch.object(
                b,
                "source_files",
                return_value={
                    "packages/termux-keyring/termux-autobuilds.gpg": self.work
                    / "keyring"
                },
            )
        )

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
            self.assertNotEqual(verified_path, self.release)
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
        for verified_path, mode in copies:
            self.assertEqual(mode & 0o222, 0)
            self.assertFalse(verified_path.exists())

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
        self.assertEqual(
            self.index.read_bytes(), self.package.replace(b"Version: 1", b"Version: 9")
        )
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
