#!/usr/bin/env python3
"""Negative controls against a real generated payload (no target execution)."""

from __future__ import annotations

import argparse
import copy
import sys
import tempfile
import zipfile
from pathlib import Path

import bootstrap_metadata as bm
import bootstrap_verify as bv


def run_negative_controls(archive_path: Path) -> None:
    lock = bm.load_lock(bm.HERE / "bootstrap.lock.json")
    bv.verify(archive_path, lock)
    # Mutations reach independent artifact contracts, not mock implementations.
    cases = (
        ("bin/jq", None, "Missing command: jq"),
        ("bin/lsof", None, "Missing command: lsof"),
        ("lib/libmount.so", None, "Missing shared library"),
        ("bin/git", "wrong-arch", "Not little-endian ARM64 ELF"),
        (
            "var/lib/dpkg/status",
            "wrong-version",
            "Installed package database differs from delivery manifest",
        ),
    )
    with (
        tempfile.TemporaryDirectory(dir=archive_path.parent) as directory,
        zipfile.ZipFile(archive_path) as source,
    ):
        for name, mutation, expected in cases:
            bm.require(
                name in source.namelist(), f"Negative-control input not present: {name}"
            )
            destination = Path(directory) / "mutated.zip"
            with zipfile.ZipFile(destination, "w") as output:
                for entry in source.infolist():
                    if entry.filename == name and mutation is None:
                        continue
                    data = source.read(entry)
                    if entry.filename == "EXECUTABLES.txt" and mutation is None:
                        data = (
                            "\n".join(
                                line
                                for line in data.decode().splitlines()
                                if line != name
                            )
                            + "\n"
                        ).encode()
                    if entry.filename == name and mutation == "wrong-arch":
                        data = data[:18] + b"\x3e\x00" + data[20:]  # EM_X86_64
                    elif entry.filename == name and mutation == "wrong-version":
                        data = data.replace(b"Version: ", b"Version: 9999.", 1)
                    metadata = copy.copy(entry)
                    metadata.compress_type = zipfile.ZIP_STORED
                    output.writestr(metadata, data)
            try:
                bv.verify_payload(destination, lock)
            except ValueError as error:
                bm.require(
                    expected in str(error),
                    f"Negative control failed for wrong reason: {error}",
                )
            else:
                raise ValueError(f"Negative control unexpectedly passed: {name}")
            print(f"Rejected {name}: {expected}")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "archive", type=Path, help="Path to the bootstrap-aarch64.zip archive to test"
    )
    args = parser.parse_args(argv)
    try:
        run_negative_controls(args.archive)
    except bv.PAYLOAD_ERRORS as error:
        print(f"check_payload: {error}", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
