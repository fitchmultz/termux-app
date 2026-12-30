"""Snapshot transport regressions; every curl invocation is mocked, never live."""

from __future__ import annotations

import hashlib
import io
import json
import os
import shutil
import subprocess
import sys
import tarfile
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import snapshot as s


class SnapshotTransportTests(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)
        self.lock = self.root / "bootstrap.lock.json"
        self.profile = self.root / "profile.json"
        self.cache = self.root / "cache"
        self.archives = self.root / "archives"
        self.source = b"pinned generator source\n"
        self.package = b"pinned package bytes\n"
        self.base = b"unused official package bytes\n"
        self.source_hash = hashlib.sha256(self.source).hexdigest()
        self.package_hash = hashlib.sha256(self.package).hexdigest()
        self.base_hash = hashlib.sha256(self.base).hexdigest()
        self.backport = {
            "base_version": "4.99.7",
            "base_sha256": self.base_hash,
            "version": "4.99.7-0fold1",
            "filename": "pool/lsof_4.99.7-0fold1_aarch64.deb",
            "sha256": self.package_hash,
            "size": str(len(self.package)),
            "url": f"{s.RELEASE}/lsof_4.99.7-0fold1_aarch64.deb",
        }
        self.backport_path = self.root / "lsof/backport.json"
        self.backport_path.parent.mkdir()
        self.backport_path.write_text(json.dumps(self.backport), encoding="utf-8")
        release = b"fixture signed-index envelope\n"
        packages = b"fixture Packages index\n"
        self.profile.write_text(
            json.dumps({"sources": {"generator": self.source_hash}}), encoding="utf-8"
        )
        self.lock.with_suffix(".InRelease").write_bytes(release)
        self.lock.write_text(
            json.dumps(
                {
                    "profile_sha256": s.sha(self.profile),
                    "packages": [
                        {
                            "Package": "lsof",
                            "Version": self.backport["base_version"],
                            "Architecture": "aarch64",
                            "SHA256": self.base_hash,
                            "Size": str(len(self.base)),
                        }
                    ],
                    "provenance": {
                        "inrelease_sha256": hashlib.sha256(release).hexdigest(),
                        "index_sha256": hashlib.sha256(packages).hexdigest(),
                    },
                }
            ),
            encoding="utf-8",
        )
        self.members = {
            "inputs/" + self.source_hash: self.source,
            "inputs/" + self.package_hash: self.package,
            "metadata/bootstrap.lock.json": self.lock.read_bytes(),
            "metadata/profile.json": self.profile.read_bytes(),
            "metadata/InRelease": release,
            "metadata/Packages": packages,
        }
        self.set_archive(self.members)
        here = mock.patch.object(s, "HERE", self.root)
        here.start()
        self.addCleanup(here.stop)
        # An omitted or newly introduced subprocess path must not make a live request.
        self.run_process = subprocess.run
        run = mock.patch.object(
            s.subprocess,
            "run",
            side_effect=AssertionError("Unexpected curl invocation"),
        )
        self.run_mock = run.start()
        self.addCleanup(run.stop)

    def set_archive(self, members):
        stream = io.BytesIO()
        with tarfile.open(fileobj=stream, mode="w") as archive:
            for name, payload in sorted(members.items()):
                member = tarfile.TarInfo(name)
                member.size = len(payload)
                archive.addfile(member, io.BytesIO(payload))
        self.payload = stream.getvalue()
        self.digest = hashlib.sha256(self.payload).hexdigest()
        self.archive_name = f"bootstrap-inputs-{self.digest}.tar"
        (self.root / "snapshots.json").write_text(
            json.dumps({s.sha(self.lock): self.digest}), encoding="utf-8"
        )

    def metadata(self):
        return {
            "assets": [
                {"name": "unrelated.tar", "id": 1},
                {
                    "name": self.archive_name,
                    "id": 694379797,
                    "url": "https://untrusted.invalid/asset",
                    "browser_download_url": "http://untrusted.invalid/asset",
                },
            ]
        }

    def curl(self, *, browser=None, metadata=None, asset=None):
        browser = self.payload if browser is None else browser
        metadata = self.metadata() if metadata is None else metadata
        asset = self.payload if asset is None else asset

        def run(command, **kwargs):
            self.assertEqual(command[:2], ["curl", "--disable"])
            for option in ("--fail", "--location", "--silent", "--show-error"):
                self.assertIn(option, command)
            for option in ("--proto", "--proto-redir"):
                self.assertEqual(command[command.index(option) + 1], "=https")
            for option, seconds in (("--connect-timeout", "30"), ("--max-time", "300")):
                self.assertEqual(command[command.index(option) + 1], seconds)
            self.assertTrue(kwargs["check"])
            self.assertNotIn("env", kwargs)
            self.assertFalse(any("authorization" in part.lower() for part in command))
            url = command[-1]
            if url == f"{s.RELEASE}/{self.archive_name}":
                response = browser
            elif url == s.RELEASE_API:
                self.assertIn("Accept: application/vnd.github+json", command)
                self.assertTrue(kwargs["capture_output"])
                self.assertTrue(kwargs["text"])
                if isinstance(metadata, Exception):
                    raise metadata
                # Strings represent raw, malformed JSON responses.
                body = metadata if isinstance(metadata, str) else json.dumps(metadata)
                return subprocess.CompletedProcess(command, 0, stdout=body)
            elif url == f"{s.ASSETS_API}/694379797":
                self.assertIn("Accept: application/octet-stream", command)
                response = asset
            else:
                self.fail(f"Unexpected download URL: {url}")
            output = Path(command[command.index("--output") + 1])
            # A failed download may leave a partial file; fallback must overwrite it.
            output.write_bytes(
                b"partial download" if isinstance(response, Exception) else response
            )
            if isinstance(response, Exception):
                raise response
            return subprocess.CompletedProcess(command, 0)

        self.run_mock.side_effect = run

    def restore(self):
        return s.restore(self.lock, self.profile, self.cache, self.archives)

    def assert_restored(self):
        self.assertEqual((self.cache / self.source_hash).read_bytes(), self.source)
        self.assertEqual((self.cache / self.package_hash).read_bytes(), self.package)
        self.assertEqual((self.archives / self.archive_name).read_bytes(), self.payload)

    def assert_unpublished(self):
        self.assertFalse((self.archives / self.archive_name).exists())
        self.assertFalse((self.cache / self.source_hash).exists())
        self.assertFalse((self.cache / self.package_hash).exists())
        self.assertFalse(list(self.archives.glob("snapshot-download-*")))

    def test_browser_success_keeps_original_transport(self):
        self.curl()
        self.assertTrue(self.restore())
        self.assertEqual(self.run_mock.call_count, 1)
        self.assert_restored()

    def test_browser_failure_uses_fixed_public_api_and_overwrites_partial(self):
        self.curl(
            browser=subprocess.CalledProcessError(22, ["curl"], stderr="HTTP 504")
        )
        self.assertTrue(self.restore())
        self.assertEqual(
            [call.args[0][-1] for call in self.run_mock.call_args_list],
            [
                f"{s.RELEASE}/{self.archive_name}",
                s.RELEASE_API,
                f"{s.ASSETS_API}/694379797",
            ],
        )
        self.assert_restored()

    def test_successful_browser_with_bad_hash_never_tries_api(self):
        self.curl(browser=b"untrusted archive")
        with self.assertRaisesRegex(
            ValueError, "Downloaded snapshot checksum mismatch"
        ):
            self.restore()
        self.assertEqual(self.run_mock.call_count, 1)
        self.assert_unpublished()

    def test_api_bad_hash_never_retries_or_publishes(self):
        self.curl(
            browser=subprocess.CalledProcessError(22, ["curl"]),
            asset=b"untrusted archive",
        )
        with self.assertRaisesRegex(
            ValueError, "Downloaded snapshot checksum mismatch"
        ):
            self.restore()
        self.assertEqual(self.run_mock.call_count, 3)
        self.assert_unpublished()

    def test_metadata_requires_unique_exact_name_and_positive_integer_id(self):
        record = {"name": self.archive_name, "id": 694379797}
        invalid = [
            "not JSON",
            [],
            {"assets": None},
            {"assets": []},
            {"assets": [{**record, "name": self.archive_name.upper()}]},
            {"assets": [record, record]},
        ]
        invalid.extend(
            {"assets": [{**record, "id": value}]}
            for value in (None, 0, -1, True, 1.5, "694379797")
        )
        for metadata in invalid:
            with self.subTest(metadata=metadata):
                self.run_mock.reset_mock()
                self.curl(
                    browser=subprocess.CalledProcessError(22, ["curl"]),
                    metadata=metadata,
                )
                with self.assertRaises(ValueError):
                    self.restore()
                self.assertEqual(self.run_mock.call_count, 2)
                self.assert_unpublished()

    def test_api_transport_failures_stop_without_publication(self):
        for failing in ("metadata", "asset"):
            with self.subTest(failing=failing):
                self.run_mock.reset_mock()
                self.curl(
                    browser=subprocess.CalledProcessError(22, ["curl"]),
                    **{failing: subprocess.CalledProcessError(28, ["curl"])},
                )
                with self.assertRaises(subprocess.CalledProcessError):
                    self.restore()
                self.assertEqual(
                    self.run_mock.call_count, 2 if failing == "metadata" else 3
                )
                self.assert_unpublished()

    def test_browser_os_error_does_not_start_api_fallback(self):
        self.run_mock.side_effect = OSError("cannot execute curl")
        with self.assertRaises(OSError):
            self.restore()
        self.assertEqual(self.run_mock.call_count, 1)
        self.assert_unpublished()

    def test_valid_cached_archive_is_verified_without_network(self):
        self.archives.mkdir()
        (self.archives / self.archive_name).write_bytes(self.payload)
        self.assertTrue(self.restore())
        self.run_mock.assert_not_called()
        self.assert_restored()

    def test_bad_cached_archive_is_not_retried_or_replaced(self):
        self.archives.mkdir()
        archive = self.archives / self.archive_name
        archive.write_bytes(b"corrupt cached archive")
        with self.assertRaisesRegex(
            ValueError, "Snapshot archive cache checksum mismatch"
        ):
            self.restore()
        self.run_mock.assert_not_called()
        self.assertEqual(archive.read_bytes(), b"corrupt cached archive")
        self.assertFalse(self.cache.exists())

    def test_member_verification_still_prevents_input_publication(self):
        changed = dict(self.members)
        changed["inputs/" + self.package_hash] = (
            b"wrong member despite matching outer archive hash"
        )
        self.set_archive(changed)
        self.curl(browser=subprocess.CalledProcessError(22, ["curl"]))
        with self.assertRaisesRegex(ValueError, "Snapshot member checksum mismatch"):
            self.restore()
        self.assertEqual(self.run_mock.call_count, 3)
        self.assertFalse((self.cache / self.source_hash).exists())
        self.assertFalse((self.cache / self.package_hash).exists())
        self.assertFalse(list(self.cache.glob("snapshot-inputs-*")))

    def test_bad_cached_input_is_not_replaced(self):
        self.cache.mkdir()
        target = self.cache / self.package_hash
        target.write_bytes(b"corrupt cached input")
        self.curl(browser=subprocess.CalledProcessError(22, ["curl"]))
        with self.assertRaisesRegex(ValueError, "Checksum mismatch in cache"):
            self.restore()
        self.assertEqual(self.run_mock.call_count, 3)
        self.assertEqual(target.read_bytes(), b"corrupt cached input")
        self.assertFalse((self.cache / self.source_hash).exists())

    def test_create_and_restore_only_need_the_delivered_lsof(self):
        metadata = self.root / "metadata"
        metadata.mkdir()
        for name in ("InRelease", "Packages"):
            (metadata / name).write_bytes(self.members[f"metadata/{name}"])
        self.cache.mkdir()
        (self.cache / self.source_hash).write_bytes(self.source)
        (self.cache / self.package_hash).write_bytes(self.package)
        output = self.root / "created.tar"

        def regenerate(command, *, check):
            self.assertEqual(command[2], "refresh")
            self.assertTrue(check)
            lock = Path(command[command.index("--lock") + 1])
            lock.write_bytes(self.lock.read_bytes())
            lock.with_suffix(".InRelease").write_bytes(
                self.members["metadata/InRelease"]
            )

        self.run_mock.side_effect = regenerate
        s.create(self.lock, self.profile, metadata, self.cache, output)
        with tarfile.open(output) as archive:
            self.assertEqual(set(archive.getnames()), self.members.keys())
        self.archives.mkdir()
        recorded = s.sha(output)
        (self.root / "snapshots.json").write_text(
            json.dumps({s.sha(self.lock): recorded}), encoding="utf-8"
        )
        output.rename(self.archives / f"bootstrap-inputs-{recorded}.tar")
        (self.cache / self.package_hash).unlink()
        self.assertTrue(self.restore())
        self.assertEqual((self.cache / self.package_hash).read_bytes(), self.package)
        self.assertFalse((self.cache / self.base_hash).exists())
        self.run_mock.assert_called_once()

    def test_published_base_layout_restores_backport_without_caching_base(self):
        legacy = dict(self.members)
        del legacy["inputs/" + self.package_hash]
        legacy["inputs/" + self.base_hash] = self.base
        self.set_archive(legacy)
        self.archives.mkdir()
        (self.archives / self.archive_name).write_bytes(self.payload)

        def curl(command, *, check):
            self.assertTrue(check)
            self.assertEqual(command[-1], self.backport["url"])
            Path(command[command.index("--output") + 1]).write_bytes(self.package)

        self.run_mock.side_effect = curl
        self.assertTrue(self.restore())
        self.assert_restored()
        self.assertFalse((self.cache / self.base_hash).exists())
        self.run_mock.assert_called_once()

    def test_copied_release_helper_runs_without_bootstrap_on_pythonpath(self):
        helper = self.root / "snapshot-helper"
        helper.mkdir()
        script = helper / "snapshot.py"
        shutil.copyfile(s.__file__, script)
        shutil.copyfile(self.root / "snapshots.json", helper / "snapshots.json")
        self.archives.mkdir()
        (self.archives / self.archive_name).write_bytes(self.payload)
        result = self.run_process(
            [
                sys.executable,
                script,
                "restore",
                "--lock",
                self.lock,
                "--profile",
                self.profile,
                "--cache",
                self.cache,
                "--archives",
                self.archives,
            ],
            cwd=helper,
            env={**os.environ, "PYTHONPATH": "", "PYTHONDONTWRITEBYTECODE": "1"},
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("Restored 2 verified bootstrap inputs", result.stdout)
        self.assert_restored()
        self.assertFalse((self.cache / self.base_hash).exists())

    def test_profile_without_backport_restores_its_official_package(self):
        self.backport_path.unlink()
        old = dict(self.members)
        del old["inputs/" + self.package_hash]
        old["inputs/" + self.base_hash] = self.base
        self.set_archive(old)
        self.archives.mkdir()
        (self.archives / self.archive_name).write_bytes(self.payload)
        self.assertTrue(self.restore())
        self.assertEqual((self.cache / self.base_hash).read_bytes(), self.base)
        self.assertFalse((self.cache / self.package_hash).exists())
        self.run_mock.assert_not_called()

    def test_write_archive_publishes_only_after_verification(self):
        source = self.root / "input"
        source.write_bytes(self.source)
        output = self.root / "output.tar"
        output.write_bytes(b"previous archive")
        actual_verify = s.verify_archive

        def verify(temporary, expected):
            self.assertEqual(temporary.parent, output.parent)
            self.assertNotEqual(temporary, output)
            self.assertEqual(output.read_bytes(), b"previous archive")
            actual_verify(temporary, expected)

        with mock.patch.object(s, "verify_archive", side_effect=verify):
            s.write_archive(output, {"input": source}, {"input": self.source_hash})
        actual_verify(output, {"input": self.source_hash})

    def test_write_archive_removes_staged_file_even_if_interrupted(self):
        source = self.root / "input"
        source.write_bytes(self.source)
        output = self.root / "output.tar"
        before = set(self.root.iterdir())
        with (
            mock.patch.object(s, "verify_archive", side_effect=KeyboardInterrupt),
            self.assertRaises(KeyboardInterrupt),
        ):
            s.write_archive(output, {"input": source}, {"input": self.source_hash})
        self.assertEqual(set(self.root.iterdir()), before)

    def test_ingress_parsers_reject_malformed_snapshot_json(self):
        valid_lock = json.loads(self.lock.read_text(encoding="utf-8"))
        for label, bad_raw, pattern in (
            ("not_dict", [], "JSON object"),
            (
                "bad_profile_sha",
                {**valid_lock, "profile_sha256": "short"},
                "profile_sha256",
            ),
            ("bad_provenance", {**valid_lock, "provenance": []}, "provenance"),
            ("empty_packages", {**valid_lock, "packages": []}, "nonempty list"),
            ("non_dict_pkg", {**valid_lock, "packages": [123]}, "must be an object"),
            (
                "bad_pkg_size",
                {
                    **valid_lock,
                    "packages": [{**valid_lock["packages"][0], "Size": "0"}],
                },
                "Size",
            ),
            (
                "bad_pkg_sha",
                {
                    **valid_lock,
                    "packages": [{**valid_lock["packages"][0], "SHA256": "xyz"}],
                },
                "SHA-256",
            ),
        ):
            with (
                self.subTest(lock_case=label),
                self.assertRaisesRegex(ValueError, pattern),
            ):
                s.parse_snapshot_lock(bad_raw)

        for label, bad_raw, pattern in (
            ("profile_not_dict", [], "JSON object"),
            ("profile_empty_sources", {"sources": {}}, "nonempty"),
            ("profile_bad_digest", {"sources": {"a": "bad"}}, "SHA-256"),
        ):
            with (
                self.subTest(profile_case=label),
                self.assertRaisesRegex(ValueError, pattern),
            ):
                s.parse_snapshot_profile(bad_raw)

        for label, bad_raw, pattern in (
            ("backport_not_dict", [], "JSON object"),
            (
                "backport_bad_url",
                {**self.backport, "url": "http://example.invalid/a.deb"},
                "url",
            ),
            (
                "backport_bad_filename",
                {**self.backport, "filename": "pool/../evil.deb"},
                "filename",
            ),
            ("backport_bad_size", {**self.backport, "size": "0"}, "size"),
        ):
            with (
                self.subTest(backport_case=label),
                self.assertRaisesRegex(ValueError, pattern),
            ):
                s.parse_snapshot_backport(bad_raw)

        for label, bad_raw, pattern in (
            ("manifest_not_dict", [], "Invalid snapshot manifest"),
            ("manifest_bad_key", {"not-a-sha": "a" * 64}, "key SHA-256"),
            ("manifest_bad_val", {"a" * 64: "not-a-sha"}, "Invalid snapshot SHA-256"),
        ):
            with (
                self.subTest(manifest_case=label),
                self.assertRaisesRegex(ValueError, pattern),
            ):
                s.parse_snapshot_manifest(bad_raw)


if __name__ == "__main__":
    unittest.main()
