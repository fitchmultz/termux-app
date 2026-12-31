"""Recovery snapshot creation, compatibility, and metadata validation."""

from __future__ import annotations

import json
import shutil
import sys
import tarfile
from pathlib import Path
from unittest import mock

import snapshot as s
from snapshot_test_support import SnapshotWorkspace


class SnapshotRecoveryTests(SnapshotWorkspace):
    def test_create_and_restore_only_need_the_delivered_lsof_after_zip_is_pinned(self):
        metadata = self.root / "metadata"
        metadata.mkdir()
        for name in ("InRelease", "Packages"):
            (metadata / name).write_bytes(self.members[f"metadata/{name}"])
        self.cache.mkdir()
        (self.cache / self.source_hash).write_bytes(self.source)
        (self.cache / self.package_hash).write_bytes(self.package)
        output = self.root / "created.tar"
        package_lock = self.lock.read_bytes()

        def regenerate(command, *, check):
            lock = Path(command[command.index("--lock") + 1])
            lock.write_bytes(package_lock)
            lock.with_suffix(".InRelease").write_bytes(
                self.members["metadata/InRelease"]
            )

        self.run_mock.side_effect = regenerate
        s.create(self.lock, self.profile, metadata, self.cache, output)
        self.archives.mkdir()
        recorded = s.sha(output)
        (self.root / "snapshots.json").write_text(
            json.dumps({s.sha(self.lock): recorded}), encoding="utf-8"
        )
        output.rename(self.archives / f"bootstrap-inputs-{recorded}.tar")
        (self.cache / self.package_hash).unlink()
        self.lock.write_text(
            json.dumps(
                {**json.loads(package_lock), "archive_sha256": "f" * 64},
                indent=2,
            )
            + "\n",
            encoding="utf-8",
        )
        self.assertEqual(s.input_lock(self.lock), package_lock)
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
            env={"PATH": str(helper), "PYTHONDONTWRITEBYTECODE": "1"},
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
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

    def test_write_archive_verifies_before_replacing_previous_output(self):
        source = self.root / "input"
        source.write_bytes(self.source)
        output = self.root / "output.tar"
        output.write_bytes(b"previous archive")
        before = set(self.root.iterdir())
        with self.assertRaisesRegex(ValueError, "Snapshot member checksum mismatch"):
            s.write_archive(output, {"input": source}, {"input": self.package_hash})
        self.assertEqual(output.read_bytes(), b"previous archive")
        self.assertEqual(set(self.root.iterdir()), before)
        s.write_archive(output, {"input": source}, {"input": self.source_hash})
        with tarfile.open(output) as archive:
            self.assertEqual([member.name for member in archive], ["input"])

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
