"""Disposable workspaces and subprocess helpers for bootstrap tests."""

from __future__ import annotations

import hashlib
import json
import tempfile
import unittest
import zipfile
from collections.abc import Sequence
from dataclasses import replace
from pathlib import Path
from types import MappingProxyType

import bootstrap_metadata as bm

RELEASE_API = "https://api.github.com/repos/fitchmultz/termux-app/releases/tags/fold-bootstrap-inputs"
ASSETS_API = "https://api.github.com/repos/fitchmultz/termux-app/releases/assets"


def assert_public_curl(
    case: unittest.TestCase, command: Sequence[str], *, check: bool, **kwargs: object
) -> None:
    case.assertEqual(list(command[:2]), ["curl", "--disable"])
    case.assertIn("--fail", command)
    case.assertIn("--location", command)
    for option in ("--proto", "--proto-redir"):
        case.assertEqual(command[command.index(option) + 1], "=https")
    for option, seconds in (("--connect-timeout", 30), ("--max-time", 300)):
        case.assertEqual(float(command[command.index(option) + 1]), seconds)
    case.assertTrue(check)
    case.assertNotIn("env", kwargs)
    case.assertFalse(any("authorization" in part.lower() for part in command))


class WorkspaceTest(unittest.TestCase):
    def setUp(self) -> None:
        self.work = Path(self.enterContext(tempfile.TemporaryDirectory()))


def write_lock(root: Path, lock: bm.LockData) -> Path:
    path = root / "bootstrap.lock.json"
    path.write_text(json.dumps(lock.to_dict()), encoding="utf-8")
    path.with_suffix(".InRelease").write_bytes(
        (bm.HERE / "bootstrap.lock.InRelease").read_bytes()
    )
    return path


def read_lock_fixture() -> bm.LockData:
    """Use the checked-in trust inputs without resolving all 122 packages for each fixture."""
    return bm.parse_lock_json(
        json.loads((bm.HERE / "bootstrap.lock.json").read_bytes())
    )


class PayloadWorkspace(WorkspaceTest):
    def setUp(self) -> None:
        super().setUp()
        self.source = b"fixture generator"
        self.package = b"fixture package"
        self.source_digest = hashlib.sha256(self.source).hexdigest()
        self.package_digest = hashlib.sha256(self.package).hexdigest()
        self.test_profile = replace(
            bm.default_profile(),
            sources=MappingProxyType(
                {"scripts/generate-bootstraps.sh": self.source_digest}
            ),
            base_packages=("fixture",),
            additional_packages=(),
            supplemental_packages=(),
            commands=(),
        )
        self.lock = replace(
            read_lock_fixture(),
            packages=(
                MappingProxyType(
                    {
                        "Package": "fixture",
                        "Version": "1",
                        "Architecture": "all",
                        "Filename": "pool/fixture.deb",
                        "Size": str(len(self.package)),
                        "SHA256": self.package_digest,
                    }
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

    def write_payload(self, entries: dict[str, bytes] | None = None) -> Path:
        with zipfile.ZipFile(self.output, "w") as archive:
            for name, data in (self.entries if entries is None else entries).items():
                info = zipfile.ZipInfo(name)
                if name == "bin/lsof":
                    info.external_attr = 0o100700 << 16
                archive.writestr(info, data)
        return self.output
