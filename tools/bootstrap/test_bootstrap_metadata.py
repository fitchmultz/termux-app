"""Dependency closure and lock/profile provenance."""

from __future__ import annotations

import json
from dataclasses import replace

import bootstrap_metadata as bm
from bootstrap_test_support import WorkspaceTest, write_lock


class BootstrapMetadataTests(WorkspaceTest):
    def test_missing_first_alternative_version_and_architecture_fail_closed(self):
        profile = replace(
            bm.default_profile(),
            base_packages=("tool", "shell"),
            additional_packages=(),
            supplemental_packages=(),
        )
        cases = [
            (
                "Depends",
                "missing-package | library",
                "Missing dependency/package: missing-package",
            ),
            ("Depends", "library (>= 2)", "Unsatisfied dependency"),
            ("Depends", "library | bad [arm64]", "Unsupported dependency"),
            ("Conflicts", "obsolete | bad [arm64]", "Unsupported dependency"),
            ("Breaks", "obsolete | bad [arm64]", "Unsupported dependency"),
            ("Conflicts", "obsolete | library", None),
            ("Breaks", "obsolete | library", None),
            ("Pre-Depends", "shell", "Unsupported Pre-Depends"),
            ("Pre-Depends", "library (>= 2) | library", None),
            ("Pre-Depends", "library |", "Unsupported dependency"),
            ("Pre-Depends", "library (>= 2)", "Unsatisfied Pre-Depends"),
            ("Architecture", "x86_64", "Wrong architecture"),
        ]
        for field, value, message in cases:
            with self.subTest(field=field, value=value):
                records = [
                    {
                        "Package": "tool",
                        "Version": "1",
                        "Architecture": "aarch64",
                        "Depends": "library",
                        field: value,
                    },
                    {"Package": "library", "Version": "1", "Architecture": "aarch64"},
                    {"Package": "shell", "Version": "1", "Architecture": "aarch64"},
                ]
                if message is None:
                    self.assertEqual(
                        [record["Package"] for record in bm.closure(records, profile)],
                        ["library", "shell", "tool"],
                    )
                else:
                    with self.assertRaisesRegex(ValueError, message):
                        bm.closure(records, profile)

    def test_load_lock_validates_provenance_package_fields_and_archive_digest(self):
        lock = bm.load_lock(bm.HERE / "bootstrap.lock.json")
        lock_path = write_lock(self.work, lock)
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
            with self.subTest(case=label):
                data = lock.to_dict()
                mutate(data)
                lock_path.write_text(json.dumps(data), encoding="utf-8")
                with self.assertRaisesRegex(ValueError, pattern):
                    bm.load_lock(lock_path)

    def test_ingress_parsers_reject_malformed_profile_and_backport_json(self):
        valid_profile = json.loads((bm.HERE / "profile.json").read_text("utf-8"))
        for label, bad_raw, pattern in (
            ("not_dict", [], "Profile must be a JSON object"),
            (
                "http_repo",
                {**valid_profile, "repository": "http://example.invalid"},
                "repository",
            ),
            (
                "bad_commit",
                {**valid_profile, "upstream_commit": "not-a-sha"},
                "upstream_commit",
            ),
            ("empty_sources", {**valid_profile, "sources": {}}, "nonempty"),
            (
                "traversal_source",
                {**valid_profile, "sources": {"../escape": "a" * 64}},
                "source path",
            ),
            (
                "bad_source_digest",
                {**valid_profile, "sources": {"repo.json": "short"}},
                "source SHA-256",
            ),
            ("bad_signer", {**valid_profile, "signer": "lowercase"}, "signer"),
            (
                "empty_base_packages",
                {**valid_profile, "base_packages": []},
                "base_packages",
            ),
            (
                "non_string_command",
                {**valid_profile, "commands": [123]},
                "commands",
            ),
        ):
            with (
                self.subTest(profile_case=label),
                self.assertRaisesRegex(ValueError, pattern),
            ):
                bm.parse_profile(bad_raw)

        valid_backport = json.loads((bm.HERE / "lsof/backport.json").read_text("utf-8"))
        for label, bad_raw, pattern in (
            ("not_dict", [], "JSON object"),
            (
                "bad_base_sha256",
                {**valid_backport, "base_sha256": "Z" * 64},
                "base_sha256",
            ),
            (
                "traversal_filename",
                {**valid_backport, "filename": "pool/../evil.deb"},
                "filename",
            ),
            ("zero_size", {**valid_backport, "size": "0"}, "size"),
            ("bad_sha256", {**valid_backport, "sha256": "bad"}, "sha256"),
            (
                "http_url",
                {**valid_backport, "url": "http://example.invalid/a.deb"},
                "url",
            ),
        ):
            with (
                self.subTest(backport_case=label),
                self.assertRaisesRegex(ValueError, pattern),
            ):
                bm.parse_lsof_backport(bad_raw)
