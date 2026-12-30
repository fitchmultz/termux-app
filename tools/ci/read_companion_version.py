#!/usr/bin/env python3
"""Read and validate Termux:API companion version metadata from termux-api/build.gradle."""

from __future__ import annotations

import argparse
import re
import sys
from dataclasses import dataclass
from pathlib import Path

VERSION_CODE_RE = re.compile(r"[1-9][0-9]{0,9}")
VERSION_NAME_RE = re.compile(r"""(['"])([0-9]+\.[0-9]+\.[0-9]+-fold\.[1-9][0-9]*)\1""")
MAX_INT32 = 2_147_483_647


@dataclass(frozen=True, slots=True)
class CompanionVersion:
    version_code: int
    version_name: str
    signed_apk: str


def _extract_assignment(source: str, key: str, source_label: str) -> str:
    pattern = re.compile(rf"^[ \t]*{re.escape(key)}[ \t]*=[ \t]*(.*)$", re.MULTILINE)
    matches = [str(match.group(1)).strip() for match in pattern.finditer(source)]
    if len(matches) != 1:
        raise ValueError(f"Expected one {key} assignment in {source_label}")
    return matches[0]


def parse_companion_version(
    source: str, source_label: str = "termux-api/build.gradle"
) -> CompanionVersion:
    code_raw = _extract_assignment(source, "versionCode", source_label)
    if VERSION_CODE_RE.fullmatch(code_raw) is None or int(code_raw) > MAX_INT32:
        raise ValueError(f"Invalid companion versionCode: {code_raw!r}")
    name_raw = _extract_assignment(source, "versionName", source_label)
    name_match = VERSION_NAME_RE.fullmatch(name_raw)
    if name_match is None:
        raise ValueError("Invalid companion versionName")
    version_name = name_match.group(2)
    return CompanionVersion(
        version_code=int(code_raw),
        version_name=version_name,
        signed_apk=f"Termux-API-{version_name}.apk",
    )


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "gradle_file",
        nargs="?",
        type=Path,
        default=Path("termux-api/build.gradle"),
        help="Path to termux-api/build.gradle (default: termux-api/build.gradle)",
    )
    args = parser.parse_args(argv)
    try:
        source = args.gradle_file.read_text(encoding="utf-8")
        version = parse_companion_version(source, str(args.gradle_file))
    except (OSError, ValueError) as error:
        print(f"read-companion-version: {error}", file=sys.stderr)
        return 2
    print(f"version_code={version.version_code}")
    print(f"version_name={version.version_name}")
    print(f"signed_apk={version.signed_apk}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
