"""Validate actual bootstrap payloads and ELF bytes."""

from __future__ import annotations

import struct
import unittest

import bootstrap_metadata as bm
import bootstrap_verify as bv
from bootstrap_test_support import PayloadWorkspace


def valid_elf():
    data = bytearray(384)
    data[:6] = b"\x7fELF\x02\x01"
    struct.pack_into(
        "<HHIQQQIHHHHHH", data, 16, 3, 183, 1, 0, 0, 64, 0, 64, 0, 0, 64, 4, 0
    )
    struct.pack_into("<IIQQQQIIQQ", data, 128, 0, 6, 0, 0, 320, 16, 2, 0, 8, 16)
    struct.pack_into("<IIQQQQIIQQ", data, 192, 0, 3, 0, 0, 336, 9, 0, 0, 1, 0)
    struct.pack_into("<IIQQQQIIQQ", data, 256, 0, 7, 0, 0, 352, 24, 0, 0, 4, 0)
    struct.pack_into("<qQ", data, 320, 1, 1)
    data[336:345] = b"\0libc.so\0"
    struct.pack_into("<III8sI", data, 352, 8, 4, 1, b"Android\0", 24)
    return data


class ElfValidationTests(unittest.TestCase):
    def test_elf_checks_bounds_and_section_types_before_reading(self):
        valid = valid_elf()
        self.assertEqual(bv.elf_contract(bytes(valid), "fixture"), (["libc.so"], [24]))
        for name, fmt, offset, value, error in (
            ("section table", "Q", 40, 385, "section table"),
            ("dynamic offset", "Q", 128 + 24, 380, "dynamic section"),
            ("dynamic length", "Q", 128 + 32, 15, "dynamic section"),
            ("link out of range", "I", 128 + 40, 4, "sh_link"),
            ("link wrong type", "I", 128 + 40, 3, "string table"),
            ("strtab range", "Q", 192 + 24, 380, "string table"),
            ("string offset", "Q", 328, 9, "DT_NEEDED string"),
            ("terminator outside strtab", "Q", 192 + 32, 8, "DT_NEEDED string"),
            ("note range", "Q", 256 + 24, 380, "note section"),
            ("note header", "Q", 256 + 32, 8, "note header"),
            ("note data", "I", 356, 100, "note data"),
        ):
            with self.subTest(name=name):
                malformed = bytearray(valid)
                struct.pack_into("<" + fmt, malformed, offset, value)
                with self.assertRaisesRegex(ValueError, error):
                    bv.elf_contract(bytes(malformed), "fixture")
        for size in (4, 63):
            with (
                self.subTest(size=size),
                self.assertRaisesRegex(ValueError, "Truncated ELF header"),
            ):
                bv.elf_contract(bytes(valid[:size]), "fixture")


class PayloadValidationTests(PayloadWorkspace):
    def verify(self, entries=None):
        bv.verify_payload(
            self.write_payload(entries), self.lock, profile=self.test_profile
        )

    def test_all_payload_symlinks_checked_including_unreferenced_links(self):
        safe = (
            "share←./alias\n../alias/item←./bin/relative\n"
            + bm.PREFIX
            + "alias/item←./bin/absolute\n"
        )
        self.verify(
            {
                **self.entries,
                "SYMLINKS.txt": safe.encode(),
                self.list_file: self.entries[self.list_file]
                + "".join(
                    f"{bm.PREFIX}{name}\n"
                    for name in ("alias", "bin/relative", "bin/absolute")
                ).encode(),
            }
        )
        for lines, error in (
            ("/etc/passwd←./unused", "outside prefix"),
            ("../../../../etc/passwd←./unused", "outside prefix"),
            ("b←./a\na←./b", "cycle"),
            ("a/end←./a", "cycle"),
            ("share←./a\na/../b←./b", "cycle"),
            (".←./a\na/../bin←./b", "outside prefix"),
            ("share←", "Unsafe/duplicate symlink"),
            ("←./unused", "Invalid symlink target"),
            ("share←./var/", "Unsafe/duplicate symlink"),
            ("share←./dir", "Unsafe/duplicate symlink"),
            ("share←./outer\nfile←./outer/inner", "Nested path under symlink"),
            ("share←./bin", "Nested path under symlink"),
        ):
            with self.subTest(lines=lines), self.assertRaisesRegex(ValueError, error):
                self.verify(
                    {**self.entries, "dir/": b"", "SYMLINKS.txt": lines.encode()}
                )

    def test_manifest_blank_lines_are_ignored(self):
        self.verify(
            {
                **self.entries,
                "EXECUTABLES.txt": b"\n  \nbin/lsof\n\n",
                "SYMLINKS.txt": b"\n\n",
            }
        )

    def test_required_metadata_and_rows_raise_value_errors(self):
        for name, payload, error in (
            (
                self.status_file,
                b"Package: fixture\nArchitecture: all",
                "missing required field: Version",
            ),
            (self.list_file, None, "Missing ZIP file"),
            (self.sums_file, b"malformed", "Invalid dpkg checksum row"),
            ("SYMLINKS.txt", b"no-delimiter", "Invalid symlink row"),
        ):
            with self.subTest(name=name), self.assertRaisesRegex(ValueError, error):
                entries = dict(self.entries)
                if payload is None:
                    del entries[name]
                else:
                    entries[name] = payload
                self.verify(entries)

    def test_regular_files_require_package_ownership(self):
        self.verify()
        for name in ("extras/tool", "var/lib/dpkg/info/not-delivered.postinst"):
            with (
                self.subTest(name=name),
                self.assertRaisesRegex(ValueError, "Unowned payload file"),
            ):
                self.verify({**self.entries, name: b"unlisted file"})

    def test_symlinks_require_package_ownership_without_a_checksum(self):
        entries = {**self.entries, "SYMLINKS.txt": "bin/lsof←./unlisted\n".encode()}
        with self.assertRaisesRegex(ValueError, "Unowned payload file: unlisted"):
            self.verify(entries)
        entries[self.list_file] += (bm.PREFIX + "unlisted\n").encode()
        self.verify(entries)

    def test_file_lists_cannot_reference_outside_prefix(self):
        for path in (
            "/etc/passwd",
            "/data/misc/",
            bm.PREFIX + "../outside",
            "/../",
            ".",
            "////",
        ):
            with (
                self.subTest(path=path),
                self.assertRaisesRegex(ValueError, "Invalid dpkg file-list path"),
            ):
                self.verify(
                    {
                        **self.entries,
                        self.list_file: self.entries[self.list_file]
                        + (path + "\n").encode(),
                    }
                )

    def test_owned_regular_files_even_conffiles_require_package_checksum(self):
        checks = self.entries[self.sums_file].splitlines(keepends=True)
        for line in checks[:2]:
            with (
                self.subTest(line=line),
                self.assertRaisesRegex(ValueError, "Missing dpkg checksum"),
            ):
                self.verify(
                    {
                        **self.entries,
                        self.sums_file: b"".join(x for x in checks if x != line),
                    }
                )
