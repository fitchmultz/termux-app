#!/usr/bin/env python3
"""Validate Termux Fold static profile properties and bootstrap lock schema."""

from __future__ import annotations

import argparse
import json
import re
import sys
from dataclasses import dataclass
from pathlib import Path

VERSION_NAME_RE = re.compile(r"[0-9]+\.[0-9]+\.[0-9]+-fold\.[1-9][0-9]*")
POSITIVE_INT_RE = re.compile(r"[1-9][0-9]{0,9}")
NON_NEGATIVE_INT_RE = re.compile(r"0|[1-9][0-9]{0,9}")
SEMVER_RE = re.compile(r"[0-9]+\.[0-9]+\.[0-9]+")
MAX_INT32 = 2_147_483_647


@dataclass(frozen=True, slots=True)
class StaticProfile:
    version_name: str
    version_code: str
    application_label: str
    package_variant: str
    supported_abis: tuple[str, ...]


def _require(condition: object, message: str) -> None:
    if not condition:
        raise ValueError(message)


def parse_gradle_properties(props_path: Path) -> StaticProfile:
    _require(props_path.is_file(), f"Missing {props_path}")
    props: dict[str, str] = {}
    for raw_line in props_path.read_text(encoding="utf-8").splitlines():
        line = raw_line.strip()
        if not line or line.startswith(("#", "!")):
            continue
        _require("=" in line, f"Malformed gradle.properties line: {raw_line!r}")
        key, value = (part.strip() for part in line.split("=", 1))
        _require(bool(key), f"Empty gradle.properties key: {raw_line!r}")
        _require(key not in props, f"Duplicate gradle.properties key: {key}")
        props[key] = value

    def get_prop(name: str) -> str:
        value = props.get(name, "")
        _require(bool(value), f"Missing property {name} in gradle.properties")
        return value

    version_name = get_prop("foldVersionName")
    version_code = get_prop("foldVersionCode")
    application_label = get_prop("foldApplicationLabel")
    package_variant = get_prop("foldPackageVariant")
    supported_abis = tuple(
        item.strip()
        for item in get_prop("foldSupportedAbis").split(",")
        if item.strip()
    )

    _require(
        VERSION_NAME_RE.fullmatch(version_name) is not None,
        f"Invalid foldVersionName: {version_name!r}",
    )
    _require(
        POSITIVE_INT_RE.fullmatch(version_code) is not None
        and 1 <= int(version_code) <= MAX_INT32,
        f"Invalid foldVersionCode: {version_code!r}",
    )
    _require(
        application_label == "Termux Fold",
        f"Unexpected foldApplicationLabel: {application_label!r}",
    )
    _require(
        package_variant == "apt-android-7",
        f"Unexpected foldPackageVariant: {package_variant!r}",
    )
    _require(
        supported_abis == ("arm64-v8a",),
        f"Unexpected foldSupportedAbis: {list(supported_abis)!r}",
    )
    _require(get_prop("foldEmbedBootstrap") == "false", "Default APK must be thin")

    for key in ("minSdkVersion", "targetSdkVersion"):
        _require(get_prop(key) == "28", f"Unexpected {key}: expected '28'")
    for key, minimum in (("compileSdkVersion", 1), ("compileSdkMinorVersion", 0)):
        actual = get_prop(key)
        _require(
            NON_NEGATIVE_INT_RE.fullmatch(actual) is not None
            and minimum <= int(actual) <= MAX_INT32,
            f"Invalid {key}: {actual!r}",
        )
    for key in ("buildToolsVersion", "ndkVersion"):
        actual = get_prop(key)
        _require(
            SEMVER_RE.fullmatch(actual) is not None,
            f"Invalid {key}: {actual!r}",
        )

    return StaticProfile(
        version_name=version_name,
        version_code=version_code,
        application_label=application_label,
        package_variant=package_variant,
        supported_abis=supported_abis,
    )


def _ensure_bootstrap_importable(repo: Path) -> None:
    script_dir = Path(__file__).resolve().parent
    for candidate in (script_dir, script_dir.parent.parent, repo):
        if (candidate / "tools/bootstrap/bootstrap_metadata.py").is_file():
            candidate_str = str(candidate)
            if candidate_str not in sys.path:
                sys.path.insert(0, candidate_str)
            return
    raise ValueError(
        "Cannot locate tools/bootstrap/bootstrap_metadata.py from helper or repository"
    )


def validate_bootstrap_lock(repo: Path) -> None:
    _ensure_bootstrap_importable(repo)
    from tools.bootstrap.bootstrap_metadata import parse_lock_json

    lock_path = repo / "tools/bootstrap/bootstrap.lock.json"
    try:
        raw: object = json.loads(lock_path.read_text(encoding="utf-8"))
    except (OSError, ValueError) as error:
        raise ValueError(f"Cannot read {lock_path}: {error}") from error
    parse_lock_json(raw, require_archive_sha256=True)


def validate_repo(repo_path: Path) -> StaticProfile:
    repo = repo_path.resolve()
    profile = parse_gradle_properties(repo / "gradle.properties")
    validate_bootstrap_lock(repo)
    return profile


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("repo_root", type=Path, help="Repository root directory")
    args = parser.parse_args(argv)
    try:
        profile = validate_repo(args.repo_root)
    except (OSError, ValueError) as error:
        print(f"check-static-profile: {error}", file=sys.stderr)
        return 1
    print(f"versionName={profile.version_name}")
    print(f"versionCode={profile.version_code}")
    print(f"applicationLabel={profile.application_label}")
    print(f"packageVariant={profile.package_variant}")
    print(f"supportedAbis={','.join(profile.supported_abis)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
