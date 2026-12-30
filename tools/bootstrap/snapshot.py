#!/usr/bin/env python3
"""Archive or restore authenticated, content-addressed bootstrap inputs."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import subprocess
import sys
import tarfile
import tempfile
from pathlib import Path
from typing import TYPE_CHECKING

if TYPE_CHECKING:
    from bootstrap import LockData

HERE = Path(__file__).resolve().parent
RELEASE = (
    "https://github.com/fitchmultz/termux-app/releases/download/fold-bootstrap-inputs"
)
RELEASE_API = "https://api.github.com/repos/fitchmultz/termux-app/releases/tags/fold-bootstrap-inputs"
ASSETS_API = "https://api.github.com/repos/fitchmultz/termux-app/releases/assets"
# Constrain redirects to HTTPS too; never load the caller's curlrc.
CURL_OPTIONS = (
    "curl",
    "--disable",
    "--fail",
    "--location",
    "--silent",
    "--show-error",
    "--proto",
    "=https",
    "--proto-redir",
    "=https",
    "--connect-timeout",
    "30",
    "--max-time",
    "300",
)


def require(condition: object, message: str) -> None:
    if not condition:
        raise ValueError(message)


def sha(path: Path) -> str:
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def input_lock(lock_path: Path) -> bytes:
    # Input snapshots predate the output ZIP pin. Reproduce the exact package-only
    # lock emitted by refresh so a new output digest never invalidates its inputs.
    data = lock_path.read_bytes()
    lock = json.loads(data)
    if "archive_sha256" not in lock:
        return data
    del lock["archive_sha256"]
    return (json.dumps(lock, indent=2) + "\n").encode()


def expected_members(
    lock_path: Path, profile_path: Path
) -> tuple[list[dict[str, str]], str, dict[str, str]]:
    from bootstrap import delivered_packages

    lock: LockData = json.loads(lock_path.read_text())
    sources: dict[str, str] = json.loads(profile_path.read_text())["sources"]
    lock_hash = hashlib.sha256(input_lock(lock_path)).hexdigest()
    release = lock_path.with_suffix(".InRelease")
    require(
        sha(profile_path) == lock["profile_sha256"],
        "Snapshot profile differs from lock",
    )
    require(
        sha(release) == lock["provenance"]["inrelease_sha256"],
        "Snapshot InRelease differs from lock",
    )
    packages = delivered_packages(lock)
    inputs = set(sources.values()) | {record["SHA256"] for record in packages}
    require(
        all(re.fullmatch(r"[0-9a-f]{64}", digest) for digest in inputs),
        "Invalid input SHA-256",
    )
    members = {"inputs/" + digest: digest for digest in inputs}
    members.update(
        {
            "metadata/bootstrap.lock.json": lock_hash,
            "metadata/profile.json": lock["profile_sha256"],
            "metadata/InRelease": lock["provenance"]["inrelease_sha256"],
            "metadata/Packages": lock["provenance"]["index_sha256"],
        }
    )
    return packages, lock_hash, members


def verify_archive(
    archive_path: Path,
    expected: dict[str, str],
    stage: Path | None = None,
    legacy: dict[str, str] | None = None,
) -> bool:
    with tarfile.open(archive_path, "r:") as archive:
        members = archive.getmembers()
        names = {member.name for member in members}
        legacy_layout = legacy is not None and names == legacy.keys()
        checksums = legacy if legacy_layout and legacy is not None else expected
        require(
            len(names) == len(members) and names == checksums.keys(),
            "Snapshot members differ from lock",
        )
        for member in members:
            require(
                member.isfile(), f"Snapshot member is not a regular file: {member.name}"
            )
            digest = hashlib.sha256()
            destination = (
                stage / member.name.removeprefix("inputs/")
                if stage
                and member.name.startswith("inputs/")
                and member.name in expected
                else None
            )
            source = archive.extractfile(member)
            if source is None:
                raise ValueError(f"Unreadable snapshot member: {member.name}")
            with source:
                if destination:
                    with destination.open("wb") as target:
                        while chunk := source.read(1024 * 1024):
                            digest.update(chunk)
                            target.write(chunk)
                else:
                    while chunk := source.read(1024 * 1024):
                        digest.update(chunk)
            require(
                digest.hexdigest() == checksums[member.name],
                f"Snapshot member checksum mismatch: {member.name}",
            )
        return legacy_layout


def download_public_asset(filename: str, temporary: Path) -> None:
    """Download only through the fixed public API; the caller must verify the bytes."""
    response = subprocess.run(
        [*CURL_OPTIONS, "--header", "Accept: application/vnd.github+json", RELEASE_API],
        check=True,
        capture_output=True,
        text=True,
    )
    release = json.loads(response.stdout)
    require(
        isinstance(release, dict) and isinstance(release.get("assets"), list),
        "Invalid snapshot release assets",
    )
    matches = [
        asset
        for asset in release["assets"]
        if isinstance(asset, dict) and asset.get("name") == filename
    ]
    require(
        len(matches) == 1, "Snapshot release must contain exactly one matching asset"
    )
    asset_id = matches[0].get("id")
    require(type(asset_id) is int and asset_id > 0, "Invalid snapshot release asset ID")
    # Metadata selects an ID, never a URL/host. This public endpoint needs no token.
    subprocess.run(
        [
            *CURL_OPTIONS,
            "--header",
            "Accept: application/octet-stream",
            "--output",
            str(temporary),
            f"{ASSETS_API}/{asset_id}",
        ],
        check=True,
    )


def download_archive(archive: Path, temporary: Path) -> None:
    try:
        subprocess.run(
            [*CURL_OPTIONS, "--output", str(temporary), f"{RELEASE}/{archive.name}"],
            check=True,
        )
    except subprocess.CalledProcessError:
        # Only a failed browser download changes transport. Checksums remain outside this
        # handler: successfully downloaded but untrusted bytes must never cause a retry.
        download_public_asset(archive.name, temporary)


def restore(lock_path: Path, profile_path: Path, cache: Path, archives: Path) -> bool:
    from bootstrap import LSOF_BACKPORT, fetch

    _, lock_hash, expected = expected_members(lock_path, profile_path)
    snapshots = json.loads((HERE / "snapshots.json").read_text())
    require(isinstance(snapshots, dict), "Invalid snapshot manifest")
    recorded = snapshots.get(lock_hash)
    if recorded is None:
        return False
    require(
        isinstance(recorded, str)
        and re.fullmatch(r"[0-9a-f]{64}", recorded) is not None,
        "Invalid snapshot SHA-256",
    )
    archives.mkdir(parents=True, exist_ok=True)
    archive = archives / f"bootstrap-inputs-{recorded}.tar"
    if not archive.exists() and not archive.is_symlink():
        with tempfile.TemporaryDirectory(
            prefix="snapshot-download-", dir=archives
        ) as directory:
            temporary = Path(directory) / "archive.tar"
            download_archive(archive, temporary)
            require(sha(temporary) == recorded, "Downloaded snapshot checksum mismatch")
            os.replace(temporary, archive)
    require(
        archive.is_file() and sha(archive) == recorded,
        "Snapshot archive cache checksum mismatch; remove it explicitly",
    )

    cache.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="snapshot-inputs-", dir=cache) as directory:
        stage = Path(directory)
        # Published snapshots predate delivery of the lsof backport in the tar.
        # Verify their original layout, then cache only delivered inputs.
        backport = LSOF_BACKPORT["sha256"]
        legacy = None
        if f"inputs/{backport}" in expected:
            base = LSOF_BACKPORT["base_sha256"]
            legacy = dict(expected)
            del legacy[f"inputs/{backport}"]
            legacy[f"inputs/{base}"] = base
        legacy_layout = verify_archive(archive, expected, stage, legacy)
        inputs = [
            name.removeprefix("inputs/")
            for name in expected
            if name.startswith("inputs/")
        ]
        for digest in inputs:
            target = cache / digest
            if target.exists() or target.is_symlink():
                require(
                    target.is_file() and sha(target) == digest,
                    f"Checksum mismatch in cache: {target}; remove it explicitly",
                )
        if legacy_layout and not (cache / backport).exists():
            fetch(LSOF_BACKPORT["url"], backport, stage)
        for digest in inputs:
            target = cache / digest
            if not target.exists():
                os.replace(stage / digest, target)
    print(f"Restored {len(inputs)} verified bootstrap inputs from snapshot {recorded}")
    return True


def create(
    lock_path: Path, profile_path: Path, metadata: Path, cache: Path, output: Path
) -> None:
    packages, _, expected = expected_members(lock_path, profile_path)
    files = {
        "metadata/profile.json": profile_path,
        "metadata/InRelease": metadata / "InRelease",
        "metadata/Packages": metadata / "Packages",
    }
    files.update(
        {
            name: cache / digest
            for name, digest in expected.items()
            if name.startswith("inputs/")
        }
    )
    for name, path in files.items():
        require(
            path.is_file() and sha(path) == expected[name],
            f"Snapshot input missing or changed: {name}",
        )
    for record in packages:
        require(
            (cache / record["SHA256"]).stat().st_size == int(record["Size"]),
            f"Snapshot package size mismatch: {record['Package']}",
        )
    with tempfile.TemporaryDirectory(prefix="snapshot-authenticate-") as directory:
        regenerated = Path(directory) / "bootstrap.lock.json"
        subprocess.run(
            [
                sys.executable,
                str(profile_path.parent / "bootstrap.py"),
                "refresh",
                "--metadata",
                str(metadata),
                "--cache",
                str(cache),
                "--lock",
                str(regenerated),
            ],
            check=True,
        )
        require(
            regenerated.read_bytes() == input_lock(lock_path)
            and regenerated.with_suffix(".InRelease").read_bytes()
            == lock_path.with_suffix(".InRelease").read_bytes(),
            "Signed metadata does not reproduce the lock",
        )

        files["metadata/bootstrap.lock.json"] = regenerated
        write_archive(output, files, expected)


def write_archive(
    output: Path, files: dict[str, Path], expected: dict[str, str]
) -> None:
    with tempfile.NamedTemporaryFile(dir=output.parent, delete=False) as stream:
        temporary = Path(stream.name)
        try:
            with tarfile.open(
                fileobj=stream, mode="w", format=tarfile.USTAR_FORMAT
            ) as archive:
                for name, path in sorted(files.items()):
                    member = tarfile.TarInfo(name)
                    member.size = path.stat().st_size
                    member.mode, member.uid, member.gid, member.mtime = 0o644, 0, 0, 0
                    with path.open("rb") as source:
                        archive.addfile(member, source)
            stream.close()
            verify_archive(temporary, expected)
            os.replace(temporary, output)
        finally:
            temporary.unlink(missing_ok=True)
    print(f"Snapshot SHA-256: {sha(output)}")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    for command in ("create", "restore"):
        child = sub.add_parser(command)
        child.add_argument("--lock", type=Path, default=HERE / "bootstrap.lock.json")
        child.add_argument("--profile", type=Path, default=HERE / "profile.json")
        child.add_argument("--cache", type=Path, required=True)
        if command == "create":
            child.add_argument("--metadata", type=Path, required=True)
            child.add_argument("--output", type=Path, required=True)
        else:
            child.add_argument("--archives", type=Path, required=True)
    args = parser.parse_args()
    if args.command == "create":
        create(args.lock, args.profile, args.metadata, args.cache, args.output)
    elif not restore(args.lock, args.profile, args.cache, args.archives):
        print(
            "No archived snapshot for this lock; the original download path remains available"
        )


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError, subprocess.SubprocessError, tarfile.TarError) as error:
        sys.exit(f"snapshot: {error}")
