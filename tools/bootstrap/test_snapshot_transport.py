"""Snapshot download and cache failure boundaries."""

from __future__ import annotations

import json
import subprocess
from pathlib import Path

import snapshot as s
from bootstrap_test_support import ASSETS_API, RELEASE_API, assert_public_curl
from snapshot_test_support import SnapshotWorkspace


class SnapshotTransportTests(SnapshotWorkspace):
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
            assert_public_curl(self, command, check=kwargs["check"])
            url = command[-1]
            if url == f"{s.RELEASE}/{self.archive_name}":
                response = browser
            elif url == RELEASE_API:
                self.assertIn("Accept: application/vnd.github+json", command)
                self.assertTrue(kwargs["capture_output"])
                self.assertTrue(kwargs["text"])
                if isinstance(metadata, Exception):
                    raise metadata
                # Strings represent raw, malformed JSON responses.
                body = metadata if isinstance(metadata, str) else json.dumps(metadata)
                return subprocess.CompletedProcess(command, 0, stdout=body)
            elif url == f"{ASSETS_API}/694379797":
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
                RELEASE_API,
                f"{ASSETS_API}/694379797",
            ],
        )
        self.assert_restored()

    def test_untrusted_download_is_neither_retried_nor_published(self):
        for browser, requests in (
            (b"untrusted archive", 1),
            (subprocess.CalledProcessError(22, ["curl"]), 3),
        ):
            with self.subTest(requests=requests):
                self.run_mock.reset_mock()
                self.curl(browser=browser, asset=b"untrusted archive")
                with self.assertRaisesRegex(
                    ValueError, "Downloaded snapshot checksum mismatch"
                ):
                    self.restore()
                self.assertEqual(self.run_mock.call_count, requests)
                self.assert_unpublished()

    def test_metadata_requires_unique_exact_name_and_positive_integer_id(self):
        record = {"name": self.archive_name, "id": 694379797}
        invalid = [
            "not JSON",
            [],
            {"assets": None},
            {"assets": [{**record, "name": self.archive_name.upper()}]},
            {"assets": [record, record]},
        ]
        invalid.extend(
            {"assets": [{**record, "id": value}]}
            for value in (0, True, 1.5, "694379797")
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
