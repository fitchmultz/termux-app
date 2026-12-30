#!/usr/bin/env python3
"""Verify AArch64 16 KiB ELF alignment and optional embedded bootstrap archive in a release APK."""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import struct
import sys
import zipfile
from dataclasses import dataclass
from pathlib import Path

ELF_HEADER = struct.Struct("<16sHHIQQQIHHHHHH")
PROGRAM_HEADER = struct.Struct("<IIQQQQQQ")
PAGE = 0x4000
REQUIRED = frozenset({"lib/arm64-v8a/libtermux.so", "lib/arm64-v8a/liblocal-socket.so"})
LIB_ENTRY_RE = re.compile(r"lib/arm64-v8a/[^/]+\.so")
SHA256_HEX_RE = re.compile(r"[0-9a-fA-F]{64}")


@dataclass(frozen=True, slots=True)
class BootstrapLockDigest:
    archive_sha256: str


def _parse_lock_digest(lock_path: Path) -> BootstrapLockDigest:
    try:
        raw: object = json.loads(lock_path.read_text(encoding="utf-8"))
    except (OSError, ValueError) as error:
        raise ValueError(f"Cannot read bootstrap lock {lock_path}: {error}") from error
    if not isinstance(raw, dict):
        raise ValueError(
            f"Invalid archive_sha256 in {lock_path}: expected 64 hexadecimal digits"
        )
    expected = raw.get("archive_sha256")
    if not isinstance(expected, str) or SHA256_HEX_RE.fullmatch(expected) is None:
        raise ValueError(
            f"Invalid archive_sha256 in {lock_path}: expected 64 hexadecimal digits"
        )
    return BootstrapLockDigest(archive_sha256=expected.lower())


def verify_libraries(apk: zipfile.ZipFile) -> None:
    found: set[str] = set()
    for entry in apk.infolist():
        name = entry.filename
        if LIB_ENTRY_RE.fullmatch(name) is None:
            continue
        if name in found or entry.compress_type != zipfile.ZIP_STORED:
            raise ValueError(f"Expected one uncompressed {name}")
        found.add(name)
        with apk.open(entry) as library:
            header = library.read(ELF_HEADER.size)
            if len(header) != ELF_HEADER.size:
                raise ValueError(f"{name} has a truncated ELF header")
            ident, _, machine, _, _, phoff, _, _, _, phsize, phnum, *_ = (
                ELF_HEADER.unpack(header)
            )
            if not ident.startswith(b"\x7fELF\x02\x01") or machine != 183:
                raise ValueError(f"{name} is not ELF64 little-endian AArch64")
            if (
                phsize != PROGRAM_HEADER.size
                or phoff + phnum * phsize > entry.file_size
            ):
                raise ValueError(f"{name} has an invalid ELF program header table")
            library.seek(phoff)
            load_segments = 0
            for _ in range(phnum):
                kind, _, offset, vaddr, _, _, _, align = PROGRAM_HEADER.unpack(
                    library.read(phsize)
                )
                if kind != 1:  # PT_LOAD
                    continue
                load_segments += 1
                if align < PAGE or offset % PAGE != vaddr % PAGE:
                    raise ValueError(
                        f"{name} has a PT_LOAD segment that is not 16 KiB aligned"
                    )
            if not load_segments:
                raise ValueError(f"{name} has no ELF PT_LOAD segments")
    if missing := REQUIRED - found:
        raise ValueError(
            f"APK is missing required native libraries: {', '.join(sorted(missing))}"
        )


def verify_bootstrap(apk: zipfile.ZipFile, lock_path: Path) -> None:
    lock_digest = _parse_lock_digest(lock_path)
    name = "assets/bootstrap-aarch64.zip"
    if (
        apk.namelist().count(name) != 1
        or apk.getinfo(name).compress_type != zipfile.ZIP_STORED
    ):
        raise ValueError(f"Expected one uncompressed {name}")
    with apk.open(name) as archive:
        hasher = hashlib.sha256()
        while chunk := archive.read(1024 * 1024):
            hasher.update(chunk)
        if hasher.hexdigest() != lock_digest.archive_sha256:
            raise ValueError(f"{name} differs from the locked recovery archive")


def verify_apk(apk_path: Path, *, embedded: bool, bootstrap_lock: Path | None) -> None:
    with zipfile.ZipFile(apk_path) as apk:
        verify_libraries(apk)
        if embedded:
            if bootstrap_lock is None:
                raise ValueError("Missing bootstrap lock path for embedded APK")
            verify_bootstrap(apk, bootstrap_lock)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path, help="Path to the candidate release APK")
    parser.add_argument(
        "embedded",
        choices=("0", "1"),
        help="'1' if APK embeds assets/bootstrap-aarch64.zip, else '0'",
    )
    parser.add_argument(
        "bootstrap_lock",
        nargs="?",
        default="",
        help="Path to bootstrap.lock.json when embedded=1",
    )
    args = parser.parse_args(argv)
    embedded = args.embedded == "1"
    lock_path = Path(args.bootstrap_lock) if args.bootstrap_lock else None
    try:
        verify_apk(args.apk, embedded=embedded, bootstrap_lock=lock_path)
    except (OSError, ValueError, struct.error, zipfile.BadZipFile) as error:
        print(f"verify-release-apk: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
