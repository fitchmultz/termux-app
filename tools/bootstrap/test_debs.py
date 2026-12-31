"""Check real Debian package archives before extracting them."""

from __future__ import annotations

import hashlib
import io
import subprocess
import tarfile
from typing import ClassVar
from unittest import mock

import bootstrap_metadata as bm
import bootstrap_verify as bv
from bootstrap_test_support import WorkspaceTest


class DebValidationTests(WorkspaceTest):
    record: ClassVar = {"Package": "fixture", "Version": "1", "Architecture": "all"}

    def deb(
        self,
        *,
        entries=(),
        control_extra="",
        package="fixture",
        script=None,
        postinst_link=None,
    ):
        (self.work / "debian-binary").write_text("2.0\n", encoding="utf-8")
        with tarfile.open(self.work / "control.tar.gz", "w:gz") as archive:
            data = (
                f"Package: {package}\nVersion: 1\nArchitecture: all\n" + control_extra
            ).encode()
            control = tarfile.TarInfo("./control")
            control.size = len(data)
            archive.addfile(control, io.BytesIO(data))
            if script is not None:
                preinst = tarfile.TarInfo("./preinst")
                preinst.mode = 0o755
                preinst.size = len(script)
                archive.addfile(preinst, io.BytesIO(script))
            if postinst_link is not None:
                postinst = tarfile.TarInfo("./postinst")
                postinst.type = tarfile.SYMTYPE
                postinst.linkname = str(postinst_link)
                archive.addfile(postinst)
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

    def test_control_symlinks_cannot_read_host_files(self):
        host = self.work / "host-data"
        host.write_text("not package data", encoding="utf-8")
        deb = self.deb(postinst_link=host)
        with self.assertRaisesRegex(ValueError, "Unsafe control archive entry"):
            bv.check_debs([self.record], [deb])

    def test_preinst_requires_both_reviewed_package_and_script(self):
        preinst = b"#!/bin/sh\nexit 0\n"
        preinst_sha = hashlib.sha256(preinst).hexdigest()
        with mock.patch.dict(
            bv.ALLOWED_PREINST_SHA256, {"termux-tools": preinst_sha}, clear=True
        ):
            bv.check_debs(
                [{**self.record, "Package": "termux-tools"}],
                [self.deb(package="termux-tools", script=preinst)],
            )
            for name, suffix in (("fixture", b""), ("termux-tools", b"# modified\n")):
                with self.subTest(package=name):
                    deb = self.deb(package=name, script=preinst + suffix)
                    with self.assertRaisesRegex(
                        ValueError, f"Unreviewed preinst script in {name}"
                    ):
                        bv.check_debs([{**self.record, "Package": name}], [deb])
