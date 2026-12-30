"""Fetch transport regressions; all subprocesses are mocked, never live."""

from __future__ import annotations

import hashlib
import json
import subprocess
import tempfile
import unittest
from dataclasses import replace
from pathlib import Path
from unittest import mock

import bootstrap as b
import bootstrap_metadata as bm
import snapshot


class FetchTransportTests(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.cache = Path(self.directory.name) / "cache"
        self.payload = b"pinned lsof package fixture\n"
        self.digest = hashlib.sha256(self.payload).hexdigest()
        base_backport = bm.default_lsof_backport()
        self.url = base_backport.url
        self.filename = Path(base_backport.filename).name
        self.backport = replace(base_backport, sha256=self.digest)
        # Use a tiny fixture pin, not a downloaded package; SHA-256 validation stays real.
        pin = mock.patch.object(bm, "default_lsof_backport", return_value=self.backport)
        pin.start()
        self.addCleanup(pin.stop)
        # bootstrap and snapshot share subprocess: any unhandled request fails this test.
        run = mock.patch.object(
            subprocess,
            "run",
            side_effect=AssertionError("Unexpected curl invocation"),
        )
        self.run_mock = run.start()
        self.addCleanup(run.stop)
        self.recover = mock.Mock(
            side_effect=AssertionError("Unexpected snapshot recovery")
        )

    def metadata(self):
        return {
            "assets": [
                {"name": "unrelated.deb", "id": 1},
                {
                    "name": self.filename,
                    "id": 694379798,
                    "url": "https://untrusted.invalid/asset",
                    "browser_download_url": "http://untrusted.invalid/asset",
                },
            ]
        }

    def curl(self, *, browser=None, metadata=None, asset=None, url=None):
        browser = self.payload if browser is None else browser
        metadata = self.metadata() if metadata is None else metadata
        asset = self.payload if asset is None else asset
        url = self.url if url is None else url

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
            request = command[-1]
            if request == url:
                response = browser
            elif request == snapshot.RELEASE_API:
                self.assertIn("Accept: application/vnd.github+json", command)
                self.assertTrue(kwargs["capture_output"])
                self.assertTrue(kwargs["text"])
                if isinstance(metadata, Exception):
                    raise metadata
                return subprocess.CompletedProcess(
                    command, 0, stdout=json.dumps(metadata)
                )
            elif request == f"{snapshot.ASSETS_API}/694379798":
                self.assertIn("Accept: application/octet-stream", command)
                response = asset
            else:
                self.fail(f"Unexpected download URL: {request}")
            self.assertFalse((self.cache / self.digest).exists())
            output = Path(command[command.index("--output") + 1])
            output.write_bytes(
                b"partial download" if isinstance(response, Exception) else response
            )
            if isinstance(response, Exception):
                raise response
            return subprocess.CompletedProcess(command, 0)

        self.run_mock.side_effect = run

    def fetch(self):
        return b.fetch(self.url, self.digest, self.cache, recover=self.recover)

    def assert_unpublished(self):
        self.assertFalse((self.cache / self.digest).exists())
        self.assertFalse(list(self.cache.glob("download-*")))
        self.recover.assert_not_called()

    def test_browser_success_keeps_original_transport(self):
        self.curl()
        self.assertEqual(self.fetch().read_bytes(), self.payload)
        self.assertEqual(self.run_mock.call_count, 1)
        self.recover.assert_not_called()

    def test_exact_lsof_browser_failure_uses_api_once_and_overwrites_partial(self):
        self.curl(
            browser=subprocess.CalledProcessError(22, ["curl"], stderr="HTTP 504")
        )
        self.assertEqual(self.fetch().read_bytes(), self.payload)
        self.assertEqual(
            [call.args[0][-1] for call in self.run_mock.call_args_list],
            [self.url, snapshot.RELEASE_API, f"{snapshot.ASSETS_API}/694379798"],
        )
        self.recover.assert_not_called()
        self.assertFalse(list(self.cache.glob("download-*")))

    def test_only_exact_lsof_url_and_pin_are_api_eligible(self):
        other_digest = hashlib.sha256(b"different pin").hexdigest()
        for url, digest in (
            (self.url + "?download=1", self.digest),
            (self.url + "/", self.digest),
            (self.url.replace("github.com", "untrusted.invalid"), self.digest),
            (self.url.replace(self.filename, "other.deb"), self.digest),
            (self.url, other_digest),
        ):
            with self.subTest(url=url, digest=digest):
                self.run_mock.reset_mock()
                error = subprocess.CalledProcessError(22, ["curl"])
                self.curl(browser=error, url=url)
                with self.assertRaises(subprocess.CalledProcessError) as raised:
                    b.fetch(url, digest, self.cache)
                self.assertIs(raised.exception, error)
                self.assertEqual(self.run_mock.call_count, 1)
                self.assertFalse((self.cache / digest).exists())
                self.assert_unpublished()

    def test_successful_browser_bad_hash_never_tries_api_or_recovery(self):
        self.curl(browser=b"untrusted package")
        with self.assertRaisesRegex(ValueError, "Checksum mismatch:"):
            self.fetch()
        self.assertEqual(self.run_mock.call_count, 1)
        self.assert_unpublished()

    def test_api_bad_hash_never_retries_or_publishes(self):
        self.curl(
            browser=subprocess.CalledProcessError(22, ["curl"]),
            asset=b"untrusted package",
        )
        with self.assertRaisesRegex(ValueError, "Checksum mismatch:"):
            self.fetch()
        self.assertEqual(self.run_mock.call_count, 3)
        self.assert_unpublished()

    def test_lsof_fallback_rejects_repository_path_instead_of_basename(self):
        metadata = {"assets": [{"name": self.backport.filename, "id": 694379798}]}
        self.curl(
            browser=subprocess.CalledProcessError(22, ["curl"]), metadata=metadata
        )
        with self.assertRaisesRegex(ValueError, "exactly one matching asset"):
            self.fetch()
        self.assertEqual(self.run_mock.call_count, 2)
        self.assert_unpublished()

    def test_api_transport_failures_stop_without_recovery_or_publication(self):
        error = subprocess.CalledProcessError(28, ["curl"])
        self.curl(browser=subprocess.CalledProcessError(22, ["curl"]), asset=error)
        with self.assertRaises(subprocess.CalledProcessError) as raised:
            self.fetch()
        self.assertIs(raised.exception, error)
        self.assertEqual(self.run_mock.call_count, 3)
        self.assert_unpublished()

    def test_browser_os_error_does_not_start_api_or_recovery(self):
        self.run_mock.side_effect = OSError("cannot execute curl")
        with self.assertRaises(OSError):
            self.fetch()
        self.assertEqual(self.run_mock.call_count, 1)
        self.assert_unpublished()

    def test_valid_cache_is_used_without_network_even_offline(self):
        self.cache.mkdir()
        destination = self.cache / self.digest
        destination.write_bytes(self.payload)
        self.assertEqual(
            b.fetch(
                self.url, self.digest, self.cache, offline=True, recover=self.recover
            ),
            destination,
        )
        self.run_mock.assert_not_called()
        self.recover.assert_not_called()

    def test_bad_cache_is_not_retried_or_replaced(self):
        self.cache.mkdir()
        destination = self.cache / self.digest
        destination.write_bytes(b"corrupt cached package")
        with self.assertRaisesRegex(ValueError, "Checksum mismatch in cache"):
            self.fetch()
        self.run_mock.assert_not_called()
        self.recover.assert_not_called()
        self.assertEqual(destination.read_bytes(), b"corrupt cached package")

    def test_missing_offline_input_never_starts_network_or_recovery(self):
        with self.assertRaisesRegex(ValueError, "Missing offline input"):
            b.fetch(
                self.url, self.digest, self.cache, offline=True, recover=self.recover
            )
        self.run_mock.assert_not_called()
        self.assert_unpublished()
        self.assertFalse(self.cache.exists())

    def test_non_lsof_failure_keeps_existing_recovery_and_checksum(self):
        url = "https://packages.example.invalid/ordinary.deb"
        for payload in (self.payload, b"untrusted recovery"):
            with self.subTest(payload=payload):
                self.run_mock.reset_mock()
                self.curl(browser=subprocess.CalledProcessError(22, ["curl"]), url=url)
                destination = self.cache / self.digest

                def recover(dest: Path = destination, data: bytes = payload) -> bool:
                    dest.write_bytes(data)
                    return True

                recovery = mock.Mock(side_effect=recover)
                if payload == self.payload:
                    self.assertEqual(
                        b.fetch(url, self.digest, self.cache, recover=recovery),
                        destination,
                    )
                else:
                    with self.assertRaisesRegex(
                        ValueError, "Recovered input checksum mismatch"
                    ):
                        b.fetch(url, self.digest, self.cache, recover=recovery)
                self.assertEqual(self.run_mock.call_count, 1)
                recovery.assert_called_once_with()
                self.assertEqual(destination.read_bytes(), payload)
                destination.unlink()

    def test_non_lsof_unsuccessful_recovery_reraises_original_failure(self):
        url = "https://packages.example.invalid/ordinary.deb"
        error = subprocess.CalledProcessError(22, ["curl"])
        self.curl(browser=error, url=url)
        recovery = mock.Mock(return_value=False)
        with self.assertRaises(subprocess.CalledProcessError) as raised:
            b.fetch(url, self.digest, self.cache, recover=recovery)
        self.assertIs(raised.exception, error)
        recovery.assert_called_once_with()
        self.assertEqual(self.run_mock.call_count, 1)
        self.assert_unpublished()

    def test_invalid_digest_or_non_https_input_never_starts_network(self):
        for url, digest, message in (
            (self.url, "invalid", "Invalid SHA-256"),
            (
                self.url.replace("https://", "http://"),
                self.digest,
                "Not an HTTPS input",
            ),
        ):
            with self.subTest(url=url, digest=digest):
                with self.assertRaisesRegex(ValueError, message):
                    b.fetch(url, digest, self.cache, recover=self.recover)
                self.run_mock.assert_not_called()
                self.assert_unpublished()


if __name__ == "__main__":
    unittest.main()
