"""Signed snapshot layout fixtures in disposable directories."""

from __future__ import annotations

import hashlib
import io
import json
import subprocess
import tarfile
from unittest import mock

import snapshot as s
from bootstrap_test_support import WorkspaceTest


class SnapshotWorkspace(WorkspaceTest):
    def setUp(self) -> None:
        super().setUp()
        self.root = self.work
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
                },
                indent=2,
            )
            + "\n",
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
        self.enterContext(mock.patch.object(s, "HERE", self.root))
        # An omitted or newly introduced subprocess path must not make a live request.
        self.run_process = subprocess.run
        self.run_mock = self.enterContext(
            mock.patch.object(
                s.subprocess,
                "run",
                side_effect=AssertionError("unexpected curl invocation"),
            )
        )

    def set_archive(self, members: dict[str, bytes]) -> None:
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

    def restore(self) -> bool:
        return s.restore(self.lock, self.profile, self.cache, self.archives)

    def assert_restored(self) -> None:
        self.assertEqual((self.cache / self.source_hash).read_bytes(), self.source)
        self.assertEqual((self.cache / self.package_hash).read_bytes(), self.package)
        self.assertEqual((self.archives / self.archive_name).read_bytes(), self.payload)
