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
from collections.abc import Mapping
from dataclasses import dataclass
from pathlib import Path, PurePosixPath
from types import MappingProxyType

HERE = Path(__file__).resolve().parent
RELEASE = (
    "https://github.com/fitchmultz/termux-app/releases/download/fold-bootstrap-inputs"
)
RELEASE_API = "https://api.github.com/repos/fitchmultz/termux-app/releases/tags/fold-bootstrap-inputs"
ASSETS_API = "https://api.github.com/repos/fitchmultz/termux-app/releases/assets"
SHA256_RE = re.compile(r"[0-9a-f]{64}")
PACKAGE_FILENAME_RE = re.compile(r"pool/[a-zA-Z0-9_+.:/-]+\.deb")
POSITIVE_INT_RE = re.compile(r"[0-9]+")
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


@dataclass(frozen=True, slots=True)
class SnapshotProvenance:
    inrelease_sha256: str
    index_sha256: str


@dataclass(frozen=True, slots=True)
class SnapshotLock:
    profile_sha256: str
    provenance: SnapshotProvenance
    packages: tuple[Mapping[str, str], ...]

    def package_dicts(self) -> list[dict[str, str]]:
        return [dict(pkg) for pkg in self.packages]


@dataclass(frozen=True, slots=True)
class SnapshotProfile:
    sources: Mapping[str, str]


@dataclass(frozen=True, slots=True)
class SnapshotBackport:
    base_version: str
    base_sha256: str
    version: str
    filename: str
    size: str
    sha256: str
    url: str


@dataclass(frozen=True, slots=True)
class SnapshotManifest:
    entries: Mapping[str, str]


def require(condition: object, message: str) -> None:
    if not condition:
        raise ValueError(message)


def sha(path: Path) -> str:
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def fsync_file(path: Path) -> None:
    fd = os.open(path, os.O_RDONLY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def fsync_dir(directory: Path) -> None:
    fd = os.open(directory, os.O_RDONLY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def _as_str_dict(raw: object, message: str) -> dict[str, object]:
    if not isinstance(raw, dict):
        raise ValueError(message)
    result: dict[str, object] = {}
    for key, value in raw.items():
        if not isinstance(key, str):
            raise ValueError(message)
        result[key] = value
    return result


def _require_nonempty_str(value: object, message: str) -> str:
    if not isinstance(value, str) or not value.strip():
        raise ValueError(message)
    return value


def _require_sha256(value: object, message: str) -> str:
    if not isinstance(value, str) or SHA256_RE.fullmatch(value) is None:
        raise ValueError(message)
    return value


def _require_https_url(value: object, message: str) -> str:
    if not isinstance(value, str) or not value.startswith("https://"):
        raise ValueError(message)
    return value


def _require_positive_int_str(value: object, message: str) -> str:
    if (
        not isinstance(value, str)
        or POSITIVE_INT_RE.fullmatch(value) is None
        or int(value) <= 0
    ):
        raise ValueError(message)
    return value


def parse_snapshot_lock(raw: object) -> SnapshotLock:
    obj = _as_str_dict(raw, "Snapshot lock must be a JSON object")
    profile_sha256 = _require_sha256(
        obj.get("profile_sha256"), "Invalid snapshot lock profile_sha256"
    )
    prov_obj = _as_str_dict(
        obj.get("provenance"), "Snapshot lock provenance must be an object"
    )
    provenance = SnapshotProvenance(
        inrelease_sha256=_require_sha256(
            prov_obj.get("inrelease_sha256"),
            "Invalid snapshot lock inrelease_sha256",
        ),
        index_sha256=_require_sha256(
            prov_obj.get("index_sha256"), "Invalid snapshot lock index_sha256"
        ),
    )
    raw_packages = obj.get("packages")
    if not isinstance(raw_packages, list) or not raw_packages:
        raise ValueError("Snapshot lock packages must be a nonempty list")
    records: list[Mapping[str, str]] = []
    for raw_entry in raw_packages:
        if not isinstance(raw_entry, dict):
            raise ValueError("Snapshot lock package entry must be an object")
        entry: dict[str, str] = {}
        for key, value in raw_entry.items():
            if not isinstance(key, str) or not isinstance(value, str):
                raise ValueError("Snapshot lock package entry must be a string mapping")
            entry[key] = value
        for field in ("Package", "Version", "Architecture", "Size", "SHA256"):
            _require_nonempty_str(
                entry.get(field), f"Snapshot lock package missing {field}"
            )
        _require_positive_int_str(entry["Size"], "Invalid snapshot lock package Size")
        _require_sha256(entry["SHA256"], "Invalid input SHA-256")
        records.append(MappingProxyType(entry))
    return SnapshotLock(
        profile_sha256=profile_sha256,
        provenance=provenance,
        packages=tuple(records),
    )


def parse_snapshot_profile(raw: object) -> SnapshotProfile:
    obj = _as_str_dict(raw, "Snapshot profile must be a JSON object")
    raw_sources = _as_str_dict(
        obj.get("sources"), "Snapshot profile sources must be an object"
    )
    require(bool(raw_sources), "Snapshot profile sources must be nonempty")
    sources: dict[str, str] = {}
    for name, digest in raw_sources.items():
        _require_nonempty_str(name, "Invalid snapshot profile source name")
        sources[name] = _require_sha256(digest, "Invalid input SHA-256")
    return SnapshotProfile(sources=MappingProxyType(sources))


def parse_snapshot_backport(raw: object) -> SnapshotBackport:
    obj = _as_str_dict(raw, "Snapshot lsof backport must be a JSON object")
    filename = _require_nonempty_str(
        obj.get("filename"), "Invalid snapshot backport filename"
    )
    require(
        PACKAGE_FILENAME_RE.fullmatch(filename) is not None
        and ".." not in PurePosixPath(filename).parts,
        "Invalid snapshot backport filename",
    )
    return SnapshotBackport(
        base_version=_require_nonempty_str(
            obj.get("base_version"), "Invalid snapshot backport base_version"
        ),
        base_sha256=_require_sha256(
            obj.get("base_sha256"), "Invalid snapshot backport base_sha256"
        ),
        version=_require_nonempty_str(
            obj.get("version"), "Invalid snapshot backport version"
        ),
        filename=filename,
        size=_require_positive_int_str(
            obj.get("size"), "Invalid snapshot backport size"
        ),
        sha256=_require_sha256(obj.get("sha256"), "Invalid snapshot backport sha256"),
        url=_require_https_url(obj.get("url"), "Invalid snapshot backport url"),
    )


def parse_snapshot_manifest(raw: object) -> SnapshotManifest:
    obj = _as_str_dict(raw, "Invalid snapshot manifest")
    entries: dict[str, str] = {}
    for lock_hash, archive_hash in obj.items():
        _require_sha256(lock_hash, "Invalid snapshot manifest key SHA-256")
        entries[lock_hash] = _require_sha256(archive_hash, "Invalid snapshot SHA-256")
    return SnapshotManifest(entries=MappingProxyType(entries))


def _parse_release_asset_id(raw: object, filename: str) -> int:
    release = _as_str_dict(raw, "Invalid snapshot release assets")
    assets = release.get("assets")
    if not isinstance(assets, list):
        raise ValueError("Invalid snapshot release assets")
    matches = [
        _as_str_dict(item, "Invalid snapshot release assets")
        for item in assets
        if isinstance(item, dict) and item.get("name") == filename
    ]
    require(
        len(matches) == 1, "Snapshot release must contain exactly one matching asset"
    )
    asset_id = matches[0].get("id")
    if type(asset_id) is not int or asset_id <= 0:
        raise ValueError("Invalid snapshot release asset ID")
    return asset_id


def _curl_fetch_text(url: str, header: str) -> str:
    require(url.startswith("https://"), f"Not an HTTPS input: {url}")
    response = subprocess.run(  # noqa: S603 -- fixed HTTPS-only CURL_OPTIONS and validated HTTPS URL
        [*CURL_OPTIONS, "--header", header, url],
        check=True,
        capture_output=True,
        text=True,
    )
    return response.stdout


def curl_download(url: str, destination: Path, *, header: str | None = None) -> None:
    require(url.startswith("https://"), f"Not an HTTPS input: {url}")
    argv = [*CURL_OPTIONS]
    if header is not None:
        argv.extend(["--header", header])
    argv.extend(["--output", str(destination), url])
    subprocess.run(argv, check=True)  # noqa: S603 -- fixed HTTPS-only CURL_OPTIONS and validated HTTPS URL


def _refresh_lock(
    bootstrap_script: Path, metadata: Path, cache: Path, lock_output: Path
) -> None:
    subprocess.run(  # noqa: S603 -- invokes pinned local bootstrap.py refresh with explicit paths
        [
            sys.executable,
            str(bootstrap_script),
            "refresh",
            "--metadata",
            str(metadata),
            "--cache",
            str(cache),
            "--lock",
            str(lock_output),
        ],
        check=True,
    )


def input_lock(lock_path: Path) -> bytes:
    # Input snapshots predate the output ZIP pin. Reproduce the exact package-only
    # lock emitted by refresh so a new output digest never invalidates its inputs.
    data = lock_path.read_bytes()
    raw: object = json.loads(data)
    lock = _as_str_dict(raw, "Snapshot lock must be a JSON object")
    if "archive_sha256" not in lock:
        return data
    del lock["archive_sha256"]
    return (json.dumps(lock, indent=2) + "\n").encode()


def package_inputs(
    packages: list[dict[str, str]], backport: SnapshotBackport | None
) -> list[dict[str, str]]:
    if backport is None:
        return packages
    records: list[dict[str, str]] = []
    for record in packages:
        if record["Package"] == "lsof":
            require(
                record["Version"] == backport.base_version
                and record["SHA256"] == backport.base_sha256,
                "Review the lsof backport against the refreshed official package",
            )
            record = {
                **record,
                "Version": backport.version,
                "Filename": backport.filename,
                "Size": backport.size,
                "SHA256": backport.sha256,
            }
        records.append(record)
    return records


def expected_members(
    lock_path: Path, profile_path: Path
) -> tuple[list[dict[str, str]], str, dict[str, str], SnapshotBackport | None]:
    lock_bytes = input_lock(lock_path)
    lock_raw: object = json.loads(lock_bytes)
    lock = parse_snapshot_lock(lock_raw)
    profile_raw: object = json.loads(profile_path.read_text(encoding="utf-8"))
    profile = parse_snapshot_profile(profile_raw)
    lock_hash = hashlib.sha256(lock_bytes).hexdigest()
    release = lock_path.with_suffix(".InRelease")
    require(
        sha(profile_path) == lock.profile_sha256,
        "Snapshot profile differs from lock",
    )
    require(
        sha(release) == lock.provenance.inrelease_sha256,
        "Snapshot InRelease differs from lock",
    )
    locked_packages = lock.package_dicts()
    # Signed release builds copy only this helper and snapshots.json before
    # checking out a tag. Take the backport pin from that tag's profile directory.
    backport_path = profile_path.parent / "lsof/backport.json"
    backport: SnapshotBackport | None = None
    if backport_path.is_file() and any(r["Package"] == "lsof" for r in locked_packages):
        backport_raw: object = json.loads(backport_path.read_text(encoding="utf-8"))
        backport = parse_snapshot_backport(backport_raw)
    packages = package_inputs(locked_packages, backport)
    inputs = set(profile.sources.values()) | {record["SHA256"] for record in packages}
    require(
        all(SHA256_RE.fullmatch(digest) is not None for digest in inputs),
        "Invalid input SHA-256",
    )
    members = {"inputs/" + digest: digest for digest in inputs}
    members.update(
        {
            "metadata/bootstrap.lock.json": lock_hash,
            "metadata/profile.json": lock.profile_sha256,
            "metadata/InRelease": lock.provenance.inrelease_sha256,
            "metadata/Packages": lock.provenance.index_sha256,
        }
    )
    return packages, lock_hash, members, backport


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
                        target.flush()
                        os.fsync(target.fileno())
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
    body = _curl_fetch_text(RELEASE_API, "Accept: application/vnd.github+json")
    release_raw: object = json.loads(body)
    asset_id = _parse_release_asset_id(release_raw, filename)
    # Metadata selects an ID, never a URL/host. This public endpoint needs no token.
    curl_download(
        f"{ASSETS_API}/{asset_id}",
        temporary,
        header="Accept: application/octet-stream",
    )


def download_release_asset(url: str, filename: str, temporary: Path) -> None:
    require(url.startswith("https://"), f"Not an HTTPS input: {url}")
    try:
        curl_download(url, temporary)
    except subprocess.CalledProcessError:
        # Only a failed browser download changes transport. Checksums remain outside this
        # handler: successfully downloaded but untrusted bytes must never cause a retry.
        download_public_asset(filename, temporary)


def download_archive(archive: Path, temporary: Path) -> None:
    download_release_asset(f"{RELEASE}/{archive.name}", archive.name, temporary)


def restore(lock_path: Path, profile_path: Path, cache: Path, archives: Path) -> bool:
    _, lock_hash, expected, backport = expected_members(lock_path, profile_path)
    manifest_raw: object = json.loads((HERE / "snapshots.json").read_text("utf-8"))
    manifest = parse_snapshot_manifest(manifest_raw)
    recorded = manifest.entries.get(lock_hash)
    if recorded is None:
        return False
    archives.mkdir(parents=True, exist_ok=True)
    archive = archives / f"bootstrap-inputs-{recorded}.tar"
    if not archive.exists() and not archive.is_symlink():
        with tempfile.TemporaryDirectory(
            prefix="snapshot-download-", dir=archives
        ) as directory:
            temporary = Path(directory) / "archive.tar"
            download_archive(archive, temporary)
            require(sha(temporary) == recorded, "Downloaded snapshot checksum mismatch")
            fsync_file(temporary)
            os.replace(temporary, archive)
            fsync_dir(archives)
    require(
        archive.is_file() and sha(archive) == recorded,
        "Snapshot archive cache checksum mismatch; remove it explicitly",
    )

    cache.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="snapshot-inputs-", dir=cache) as directory:
        stage = Path(directory)
        # Published snapshots predate delivery of the lsof backport in the tar.
        # Verify their original layout, then cache only delivered inputs.
        legacy = None
        if backport is not None:
            base = backport.base_sha256
            legacy = dict(expected)
            del legacy[f"inputs/{backport.sha256}"]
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
        if legacy_layout and backport is not None:
            digest = backport.sha256
            if not (cache / digest).exists():
                temporary = stage / digest
                download_release_asset(
                    backport.url, Path(backport.filename).name, temporary
                )
                require(
                    sha(temporary) == digest,
                    "Downloaded lsof backport checksum mismatch",
                )
                fsync_file(temporary)
        published = False
        for digest in inputs:
            target = cache / digest
            if not target.exists():
                os.replace(stage / digest, target)
                published = True
        if published:
            fsync_dir(cache)
    print(f"Restored {len(inputs)} verified bootstrap inputs from snapshot {recorded}")
    return True


def create(
    lock_path: Path, profile_path: Path, metadata: Path, cache: Path, output: Path
) -> None:
    packages, _, expected, _ = expected_members(lock_path, profile_path)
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
        _refresh_lock(
            profile_path.parent / "bootstrap.py", metadata, cache, regenerated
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
    output.parent.mkdir(parents=True, exist_ok=True)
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
            stream.flush()
            os.fsync(stream.fileno())
            stream.close()
            verify_archive(temporary, expected)
            os.replace(temporary, output)
            fsync_dir(output.parent)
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
