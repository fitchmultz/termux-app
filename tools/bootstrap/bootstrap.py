#!/usr/bin/env python3
"""Lock authenticated Android-7 packages; build offline with the pinned upstream generator."""

from __future__ import annotations

import argparse
import hashlib
import json
import lzma
import os
import re
import shutil
import struct
import subprocess
import sys
import tarfile
import tempfile
import zipfile
import zlib
from collections.abc import Callable
from pathlib import Path, PurePosixPath
from typing import NotRequired, TypedDict

import snapshot


class LockProvenance(TypedDict):
    repository: str
    date: str
    signer: str
    inrelease_sha256: str
    index_sha256: str


class LockData(TypedDict):
    schema: int
    profile_sha256: str
    provenance: LockProvenance
    packages: list[dict[str, str]]
    archive_sha256: NotRequired[str]


HERE = Path(__file__).resolve().parent
PROFILE = json.loads((HERE / "profile.json").read_text())
LSOF_BACKPORT = json.loads((HERE / "lsof/backport.json").read_text())
PREFIX = "/data/data/com.termux/files/usr/"
PREFIX_ROOT = PREFIX.rstrip("/")
PREFIX_ANCESTORS = {str(path) for path in PurePosixPath(PREFIX_ROOT).parents}
FIELDS = (
    "Package",
    "Version",
    "Architecture",
    "Filename",
    "Size",
    "SHA256",
    "Depends",
    "Pre-Depends",
    "Conflicts",
    "Breaks",
)
REQUIRED_PACKAGE_FIELDS = (
    "Package",
    "Version",
    "Architecture",
    "Filename",
    "Size",
    "SHA256",
)
SHA256_RE = re.compile(r"[0-9a-f]{64}")
DEPENDENCY_ATOM_RE = re.compile(
    r"([a-z0-9][a-z0-9+.-]*)(?:\s*\((<<|<=|=|>=|>>)\s*([^()\s]+)\))?"
)
# Upstream generate-bootstraps.sh copies maintainer scripts into dpkg metadata,
# but second-stage setup never runs preinst scripts. Allow only explicitly
# reviewed no-op preinst scripts pinned by package name and SHA-256.
ALLOWED_PREINST_SHA256: dict[str, str] = {
    # Deletes removed mirror files on upgrades; no-op in a fresh bootstrap.
    "termux-tools": (
        "16a5e3b67c5ba82998a8125991da922d2ce283bc139a41ca34815b9e371b3f9b"
    ),
}
# Public Android NDK libraries available on API 24 (not host/Termux libraries).
SYSTEM_LIBS = {
    "libc.so",
    "libm.so",
    "libdl.so",
    "liblog.so",
    "libandroid.so",
    "libz.so",
    "libjnigraphics.so",
    "libOpenSLES.so",
    "libEGL.so",
    "libGLESv1_CM.so",
    "libGLESv2.so",
    "libGLESv3.so",
    "libmediandk.so",
    "libvulkan.so",
    "libcamera2ndk.so",
    "libstdc++.so",
}
PAYLOAD_ERRORS = (
    ValueError,
    OSError,
    EOFError,
    KeyError,
    IndexError,
    RuntimeError,
    struct.error,
    zipfile.BadZipFile,
    lzma.LZMAError,
    zlib.error,
)


def require(condition: object, message: str) -> None:
    if not condition:
        raise ValueError(message)


def sha(path: Path) -> str:
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def atomic_write(path: Path, data: bytes) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as stream:
        temporary = Path(stream.name)
        try:
            stream.write(data)
            stream.close()
            os.replace(temporary, path)
        finally:
            temporary.unlink(missing_ok=True)


def fetch(
    url: str,
    digest: str,
    cache: Path,
    offline: bool = False,
    recover: Callable[[], bool] | None = None,
) -> Path:
    require(SHA256_RE.fullmatch(digest), "Invalid SHA-256")
    destination = cache / digest
    if destination.exists():
        require(
            destination.is_file() and sha(destination) == digest,
            f"Checksum mismatch in cache: {destination}; remove it explicitly",
        )
        return destination
    require(not offline, f"Missing offline input: {url} ({digest})")
    require(url.startswith("https://"), f"Not an HTTPS input: {url}")
    cache.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="download-", dir=cache) as work:
        temporary = Path(work) / "input"
        try:
            subprocess.run(
                [*snapshot.CURL_OPTIONS, "--output", str(temporary), url],
                check=True,
            )
        except subprocess.CalledProcessError:
            if url == LSOF_BACKPORT["url"] and digest == LSOF_BACKPORT["sha256"]:
                # The browser URL already failed; use only the fixed public API transport.
                snapshot.download_public_asset(
                    Path(LSOF_BACKPORT["filename"]).name, temporary
                )
            else:
                if recover is None or not recover():
                    raise
                require(
                    destination.is_file() and sha(destination) == digest,
                    f"Recovered input checksum mismatch: {destination}",
                )
                return destination
        require(sha(temporary) == digest, f"Checksum mismatch: {url}")
        os.replace(temporary, destination)
    return destination


def source_files(
    cache: Path,
    offline: bool = False,
    recover: Callable[[], bool] | None = None,
) -> dict[str, Path]:
    base = (
        "https://raw.githubusercontent.com/termux/termux-packages/"
        + PROFILE["upstream_commit"]
    )
    return {
        name: fetch(f"{base}/{name}", digest, cache, offline, recover)
        for name, digest in PROFILE["sources"].items()
    }


def paragraphs(text: str) -> list[dict[str, str]]:
    records: list[dict[str, str]] = []
    for stanza in re.split(r"\n\s*\n", text.strip()):
        record: dict[str, str] = {}
        key: str | None = None
        for line in stanza.splitlines():
            if line.startswith((" ", "\t")):
                if key is None:
                    raise ValueError("Invalid metadata continuation")
                record[key] += "\n" + line
            else:
                key, separator, value = line.partition(":")
                require(key and separator, f"Invalid metadata field: {line}")
                require(key not in record, f"Duplicate metadata field: {key}")
                record[key] = value.strip()
        if record:
            records.append(record)
    return records


def required_fields(
    record: dict[str, str], fields: tuple[str, ...], origin: str
) -> None:
    for field in fields:
        require(
            record.get(field, "").strip(), f"{origin} missing required field: {field}"
        )


def single_record(text: str, origin: str) -> dict[str, str]:
    records = paragraphs(text)
    if len(records) != 1:
        raise ValueError(f"Expected one {origin} record")
    return records[0]


def _dependency_atom(token: str, expression: str) -> tuple[str, str | None, str | None]:
    match = DEPENDENCY_ATOM_RE.fullmatch(token.strip())
    if match is None:
        raise ValueError(f"Unsupported dependency: {expression}")
    dep = str(match.group(1))
    op_raw = match.group(2)
    ver_raw = match.group(3)
    operator = str(op_raw) if op_raw is not None else None
    version = str(ver_raw) if ver_raw is not None else None
    return dep, operator, version


def dependency_alternatives(
    expression: str,
) -> list[tuple[str, str | None, str | None]]:
    return [_dependency_atom(branch, expression) for branch in expression.split("|")]


def version_matches(actual: str, operator: str, expected: str) -> bool:
    result = subprocess.run(
        ["dpkg", "--compare-versions", actual, operator, expected], check=False
    )
    require(result.returncode in (0, 1), "dpkg version comparison failed")
    return result.returncode == 0


def closure(records: list[dict[str, str]]) -> list[dict[str, str]]:
    packages: dict[str, dict[str, str]] = {}
    for record in records:
        required_fields(record, ("Package", "Version", "Architecture"), "Package")
        name = record["Package"]
        require(name not in packages, f"Duplicate package: {name}")
        packages[name] = record
    visited: set[str] = set()

    def visit(name: str) -> None:
        require(name in packages, f"Missing dependency/package: {name}")
        if name in visited:
            return
        visited.add(name)
        require(
            not re.fullmatch(
                r"(python.*|nodejs.*|perl|ruby.*|clang.*|gcc.*|rust.*|golang.*|openjdk.*|termux-services|runit)",
                name,
            ),
            f"Runtime/compiler/service manager outside APK baseline: {name}",
        )
        record = packages[name]
        require(
            record["Architecture"] in ("all", "aarch64"), f"Wrong architecture: {name}"
        )
        depends_names: set[str] = set()
        for expression in filter(None, record.get("Depends", "").split(",")):
            # Match the pinned generator: resolve only the first alternative.
            dep, operator, version = dependency_alternatives(expression)[0]
            depends_names.add(dep)
            visit(dep)
            require(
                not operator
                or (
                    version is not None
                    and version_matches(packages[dep]["Version"], operator, version)
                ),
                f"Unsatisfied dependency: {name} requires {expression}",
            )
        # Upstream generate-bootstraps.sh only traverses Depends:, not Pre-Depends:.
        # Allow Pre-Depends only when every alternative branch is well-formed and at
        # least one alternative is covered by Depends: with a satisfied version.
        for expression in (
            e.strip() for e in record.get("Pre-Depends", "").split(",") if e.strip()
        ):
            alternatives = dependency_alternatives(expression)
            covered = [
                (dep, operator, version)
                for dep, operator, version in alternatives
                if dep in depends_names and dep in packages
            ]
            require(
                covered,
                f"Unsupported Pre-Depends: {name} requires {expression}",
            )
            require(
                any(
                    not operator
                    or (
                        version is not None
                        and version_matches(packages[dep]["Version"], operator, version)
                    )
                    for dep, operator, version in covered
                ),
                f"Unsatisfied Pre-Depends: {name} requires {expression}",
            )

    for name in (
        PROFILE["base_packages"]
        + PROFILE["additional_packages"]
        + PROFILE["supplemental_packages"]
    ):
        visit(name)
    for name in visited:
        for field in ("Conflicts", "Breaks"):
            for expression in filter(None, packages[name].get(field, "").split(",")):
                other, operator, version = dependency_alternatives(expression)[0]
                if other in visited and other != name:
                    require(
                        bool(operator)
                        and version is not None
                        and not version_matches(
                            packages[other]["Version"], operator, version
                        ),
                        f"{name} {field}: {expression}",
                    )
    return [packages[name] for name in sorted(visited)]


def refresh(args: argparse.Namespace) -> None:
    sources = source_files(args.cache)
    release_bytes = (args.metadata / "InRelease").read_bytes()
    with tempfile.TemporaryDirectory(dir=args.cache, prefix="authenticate-") as work:
        work = Path(work)
        release = work / "InRelease"
        release.write_bytes(release_bytes)
        release.chmod(0o400)
        result = subprocess.run(
            [
                "gpgv",
                "--homedir",
                str(work),
                "--status-fd",
                "1",
                "--keyring",
                str(sources["packages/termux-keyring/termux-autobuilds.gpg"]),
                str(release),
            ],
            check=True,
            text=True,
            capture_output=True,
        )
        require(
            f"[GNUPG:] VALIDSIG {PROFILE['signer']} " in result.stdout,
            "Unexpected repository signer",
        )
        # gpgv verifies a clear signature but does not extract its plaintext.
        envelope = release_bytes.decode().replace("\r\n", "\n")
        armor, separator, message = envelope.partition("\n\n")
        body, signature, _ = message.partition("\n-----BEGIN PGP SIGNATURE-----\n")
        require(
            armor.startswith("-----BEGIN PGP SIGNED MESSAGE-----\n")
            and separator
            and signature,
            "Invalid InRelease clear-signature envelope",
        )
        text = "\n".join(line.removeprefix("- ") for line in body.splitlines())
        signed = single_record(text, "InRelease")
        required_fields(signed, ("SHA256", "Date"), "InRelease")
        entries = [
            line.split() for line in signed["SHA256"].splitlines() if line.strip()
        ]
        expected = []
        for row in entries:
            if (
                len(row) != 3
                or not SHA256_RE.fullmatch(row[0])
                or not re.fullmatch(r"[0-9]+", row[1])
            ):
                raise ValueError("Invalid InRelease SHA256 row")
            if row[2] == "main/binary-aarch64/Packages":
                expected.append((row[0], int(row[1])))
        index_bytes = (args.metadata / "Packages").read_bytes()
        index_digest = hashlib.sha256(index_bytes).hexdigest()
        require(
            expected == [(index_digest, len(index_bytes))],
            "Unauthenticated Packages index",
        )
        latest = {}
        for record in paragraphs(index_bytes.decode()):
            required_fields(record, REQUIRED_PACKAGE_FIELDS, "Packages index")
            name = record["Package"]
            if name not in latest or version_matches(
                record["Version"], ">>", latest[name]["Version"]
            ):
                latest[name] = record
        packages = closure(list(latest.values()))
        lock = {
            "schema": 1,
            "profile_sha256": sha(HERE / "profile.json"),
            "provenance": {
                "repository": PROFILE["repository"],
                "date": signed["Date"],
                "signer": PROFILE["signer"],
                "inrelease_sha256": hashlib.sha256(release_bytes).hexdigest(),
                "index_sha256": index_digest,
            },
            "packages": [
                {key: record[key] for key in FIELDS if key in record}
                for record in packages
            ],
        }
        atomic_write(args.lock, (json.dumps(lock, indent=2) + "\n").encode())
        atomic_write(args.lock.with_suffix(".InRelease"), release_bytes)
        print(
            f"Authenticated and locked {len(packages)} packages from {signed['Date']}"
        )


def load_lock(path: Path) -> LockData:
    raw = json.loads(path.read_text())
    require(isinstance(raw, dict), "Lock root must be a JSON object")
    schema = raw.get("schema")
    profile_sha256 = raw.get("profile_sha256")
    require(
        isinstance(schema, int)
        and not isinstance(schema, bool)
        and schema == 1
        and isinstance(profile_sha256, str)
        and profile_sha256 == sha(HERE / "profile.json"),
        "Stale lock/profile",
    )
    raw_provenance = raw.get("provenance")
    require(isinstance(raw_provenance, dict), "Lock provenance must be an object")
    repository = raw_provenance.get("repository")
    date = raw_provenance.get("date")
    signer = raw_provenance.get("signer")
    inrelease_sha256 = raw_provenance.get("inrelease_sha256")
    index_sha256 = raw_provenance.get("index_sha256")
    require(
        isinstance(repository, str)
        and isinstance(date, str)
        and bool(date.strip())
        and isinstance(signer, str)
        and signer == PROFILE["signer"]
        and isinstance(inrelease_sha256, str)
        and SHA256_RE.fullmatch(inrelease_sha256)
        and isinstance(index_sha256, str)
        and SHA256_RE.fullmatch(index_sha256)
        and repository == PROFILE["repository"]
        and sha(path.with_suffix(".InRelease")) == inrelease_sha256,
        "Lock provenance differs from saved signed snapshot",
    )
    raw_packages = raw.get("packages")
    require(isinstance(raw_packages, list), "Lock packages must be a list")
    records: list[dict[str, str]] = []
    for entry in raw_packages:
        require(
            isinstance(entry, dict)
            and all(
                isinstance(k, str) and isinstance(v, str) for k, v in entry.items()
            ),
            "Lock package entry must be a string mapping",
        )
        required_fields(entry, REQUIRED_PACKAGE_FIELDS, "Lock package")
        require(
            re.fullmatch(r"[0-9]+", entry["Size"]) and int(entry["Size"]) > 0,
            f"Invalid package size: {entry['Package']}",
        )
        require(
            SHA256_RE.fullmatch(entry["SHA256"]),
            f"Invalid package SHA-256: {entry['Package']}",
        )
        records.append(dict(entry))
    require(closure(records) == records, "Lock contains unused or unordered packages")
    for record in records:
        require(
            re.fullmatch(r"pool/[a-zA-Z0-9_+.:/-]+\.deb", record["Filename"])
            and ".." not in PurePosixPath(record["Filename"]).parts,
            "Unsafe package filename",
        )
    lock: LockData = {
        "schema": schema,
        "profile_sha256": profile_sha256,
        "provenance": {
            "repository": repository,
            "date": date,
            "signer": signer,
            "inrelease_sha256": inrelease_sha256,
            "index_sha256": index_sha256,
        },
        "packages": records,
    }
    if "archive_sha256" in raw:
        archive_sha256 = raw["archive_sha256"]
        require(
            isinstance(archive_sha256, str) and SHA256_RE.fullmatch(archive_sha256),
            "Lock archive_sha256 must be a lowercase 64-char hex SHA-256",
        )
        lock["archive_sha256"] = archive_sha256
    return lock


def delivered_packages(lock: LockData) -> list[dict[str, str]]:
    records: list[dict[str, str]] = []
    for record in lock["packages"]:
        if record["Package"] == "lsof":
            require(
                record["Version"] == LSOF_BACKPORT["base_version"]
                and record["SHA256"] == LSOF_BACKPORT["base_sha256"],
                "Review the lsof backport against the refreshed official package",
            )
            record = {
                **record,
                "Version": LSOF_BACKPORT["version"],
                "Filename": LSOF_BACKPORT["filename"],
                "Size": LSOF_BACKPORT["size"],
                "SHA256": LSOF_BACKPORT["sha256"],
            }
        records.append(record)
    require(
        closure(records) == records, "Delivered package closure differs from the lock"
    )
    return records


def relative_path(name: str) -> bool:
    path = PurePosixPath(name)
    return (
        name not in ("", ".")
        and "\0" not in name
        and not path.is_absolute()
        and ".." not in path.parts
        and str(path) == name
    )


def symlink_resolver(links: dict[str, str]) -> Callable[[str], str]:
    resolved: dict[str, list[str]] = {}
    active: set[str] = set()

    def walk(target: str, parent: list[str], origin: str) -> list[str]:
        parts = parent.copy()
        for component in target.split("/"):
            if component in ("", "."):
                continue
            if component == "..":
                require(parts, f"Symlink outside prefix: {origin}")
                parts.pop()
                continue
            parts.append(component)
            name = "/".join(parts)
            if name in links:
                # Resolve intermediate symlinks before processing any following "..".
                parts = follow(name).copy()
        return parts

    def follow(name: str) -> list[str]:
        if name in resolved:
            return resolved[name]
        require(name not in active, f"Symlink cycle: {name}")
        active.add(name)
        target = links[name]
        require(target and "\0" not in target, f"Invalid symlink target: {name}")
        if target.startswith("/"):
            require(
                target == PREFIX_ROOT or target.startswith(PREFIX),
                f"Symlink outside prefix: {name} -> {target}",
            )
            parent = []
            target = target[len(PREFIX) :]
        else:
            parent = name.split("/")[:-1]
        resolved[name] = walk(target, parent, name)
        active.remove(name)
        return resolved[name]

    for name in links:
        follow(name)
    return lambda name: "/".join(walk(name, [], name))


def has_link_parent(name: str, links: dict[str, str]) -> bool:
    return any(str(parent) in links for parent in PurePosixPath(name).parents)


def check_debs(packages: list[dict[str, str]], files: list[Path]) -> list[str]:
    """Check extraction paths before upstream tar runs; no target code is executed."""
    paths: set[str] = set()
    hardlinks: list[tuple[str, str]] = []
    links: dict[str, str] = {}
    for record, deb in zip(packages, files, strict=True):
        with subprocess.Popen(
            ["dpkg-deb", "--ctrl-tarfile", str(deb)], stdout=subprocess.PIPE
        ) as process:
            with tarfile.open(fileobj=process.stdout, mode="r|") as archive:
                for member in archive:
                    name = member.name.removeprefix("./")
                    require(
                        (member.isdir() and name in ("", "."))
                        or (
                            member.isfile()
                            and "/" not in name
                            and name not in ("", ".", "..")
                        ),
                        f"Unsafe control archive entry: {member.name}",
                    )
                    if name == "preinst":
                        stream = archive.extractfile(member)
                        if stream is None:
                            raise ValueError(
                                f"Unreadable preinst script: {record['Package']}"
                            )
                        hasher = hashlib.sha256()
                        with stream:
                            while chunk := stream.read(65536):
                                hasher.update(chunk)
                        digest = hasher.hexdigest()
                        expected = ALLOWED_PREINST_SHA256.get(record["Package"])
                        require(
                            expected is not None and digest == expected,
                            f"Unreviewed preinst script in {record['Package']} "
                            f"(sha256={digest}); second-stage bootstrap never runs preinst",
                        )
            require(process.wait() == 0, "dpkg-deb control inspection failed")
        metadata = subprocess.check_output(["dpkg-deb", "--field", str(deb)], text=True)
        actual = single_record(metadata, "package control")
        for field in (
            "Package",
            "Version",
            "Architecture",
            "Depends",
            "Pre-Depends",
            "Conflicts",
            "Breaks",
        ):
            require(
                actual.get(field) == record.get(field),
                f"Package metadata mismatch: {record['Package']} {field}",
            )
        with subprocess.Popen(
            ["dpkg-deb", "--fsys-tarfile", str(deb)], stdout=subprocess.PIPE
        ) as process:
            with tarfile.open(fileobj=process.stdout, mode="r|") as archive:
                for member in archive:
                    name = member.name.removeprefix("./").rstrip("/")
                    if name in ("", ".") and member.isdir():
                        continue
                    require(
                        relative_path(name),
                        f"Unsafe package path: {name}",
                    )
                    path = "/" + name
                    require(
                        path.startswith(PREFIX)
                        or (
                            member.isdir()
                            and (path == PREFIX_ROOT or path in PREFIX_ANCESTORS)
                        ),
                        f"Package writes outside prefix: {name}",
                    )
                    require(
                        member.isfile()
                        or member.isdir()
                        or member.issym()
                        or member.islnk(),
                        f"Unsupported package entry: {name}",
                    )
                    if member.issym():
                        # Do not let a later entry hide an earlier link's target.
                        relative = path.removeprefix(PREFIX)
                        require(
                            links.setdefault(relative, member.linkname)
                            == member.linkname,
                            f"Conflicting symlinks: {name}",
                        )
                    if member.islnk():
                        target = member.linkname.removeprefix("./")
                        require(
                            target.startswith(PREFIX.lstrip("/"))
                            and relative_path(target),
                            f"Unsafe hardlink: {name}",
                        )
                        hardlinks.append((name, ("/" + target).removeprefix(PREFIX)))
                    if path.startswith(PREFIX):
                        paths.add(path.removeprefix(PREFIX))
            require(process.wait() == 0, "dpkg-deb tar inspection failed")
    for name in paths:
        require(
            not has_link_parent(name, links),
            f"Package extraction would traverse a symlink: {name}",
        )
    for name, target in hardlinks:
        require(
            not has_link_parent(target, links),
            f"Hardlink target would traverse a symlink: {name} -> {target}",
        )
    symlink_resolver(links)
    # Preserve the package's case-sensitive names even on macOS, where e.g. a
    # man page named "window" overwrites a distinct "WINDOW" symlink during tar extraction.
    return [f"{target}←./{name}" for name, target in links.items()]


def manifest(lines: list[str] | set[str]) -> bytes:
    return "".join(line + "\n" for line in sorted(lines)).encode()


def canonicalize(source: Path, output: Path, links: list[str]) -> None:
    with (
        zipfile.ZipFile(source) as archive,
        zipfile.ZipFile(output, "w", zipfile.ZIP_DEFLATED, compresslevel=9) as result,
    ):
        require(
            "EXECUTABLES.txt" not in archive.namelist(),
            "Reserved executable manifest already exists",
        )
        executables = {
            entry.filename
            for entry in archive.infolist()
            if not entry.is_dir()
            and entry.filename != "SYMLINKS.txt"
            and (entry.external_attr >> 16) & 0o111
        }
        names = archive.namelist()
        if "SYMLINKS.txt" not in names:
            names.append("SYMLINKS.txt")
        for name in sorted([*names, "EXECUTABLES.txt"]):
            if name == "EXECUTABLES.txt":
                data = manifest(executables)
            elif name == "SYMLINKS.txt":
                data = manifest(links)
            else:
                data = archive.read(name)
                if name.startswith("var/lib/dpkg/info/") and name.endswith(".md5sums"):
                    data = (
                        "\n".join(sorted(data.decode().splitlines())) + "\n"
                    ).encode()
            info = zipfile.ZipInfo(name, (1980, 1, 1, 0, 0, 0))
            info.create_system = 3
            mode = (
                0o40700
                if name.endswith("/")
                else (0o100700 if name in executables else 0o100600)
            )
            info.external_attr = (mode << 16) | (0x10 if name.endswith("/") else 0)
            info.compress_type = zipfile.ZIP_DEFLATED
            result.writestr(info, data, compresslevel=9)


def elf_contract(data: bytes, name: str) -> tuple[list[str], list[int]]:
    require(len(data) >= 64, f"Truncated ELF header: {name}")
    require(
        data[:6] == b"\x7fELF\x02\x01" and struct.unpack_from("<H", data, 18)[0] == 183,
        f"Not little-endian ARM64 ELF: {name}",
    )
    header = struct.unpack_from("<HHIQQQIHHHHHH", data, 16)
    offset, size, count = header[5], header[10], header[11]
    require(
        count > 0 and size == 64 and 64 <= offset <= len(data) - size * count,
        f"Missing/invalid ELF section table: {name}",
    )
    sections = [
        struct.unpack_from("<IIQQQQIIQQ", data, offset + i * size) for i in range(count)
    ]
    needed: list[str] = []
    apis: list[int] = []
    for section in sections:
        kind, start, length = section[1], section[4], section[5]
        if kind == 6:  # SHT_DYNAMIC; sh_link identifies its string table.
            require(
                start + length <= len(data) and length % 16 == 0,
                f"Invalid ELF dynamic section: {name}",
            )
            require(section[6] < count, f"Invalid ELF dynamic sh_link: {name}")
            strings = sections[section[6]]
            string_start, string_size = strings[4], strings[5]
            string_end = string_start + string_size
            require(
                strings[1] == 3 and string_end <= len(data),  # SHT_STRTAB
                f"Invalid ELF dynamic string table: {name}",
            )
            for pos in range(start, start + length, 16):
                tag, value = struct.unpack_from("<qQ", data, pos)
                if tag == 1:
                    begin = string_start + value
                    end = data.find(b"\0", begin, string_end)
                    require(
                        begin < string_end and end > begin,
                        f"Invalid ELF DT_NEEDED string: {name}",
                    )
                    needed.append(data[begin:end].decode())
        if kind == 7:  # SHT_NOTE: Android ABI note, when supplied by the compiler.
            end = start + length
            require(end <= len(data), f"Invalid ELF note section: {name}")
            pos = start
            while pos < end:
                require(pos + 12 <= end, f"Truncated ELF note header: {name}")
                namesz, descsz, tag = struct.unpack_from("<III", data, pos)
                desc = pos + 12 + ((namesz + 3) & ~3)
                next_pos = desc + ((descsz + 3) & ~3)
                require(next_pos <= end, f"Truncated ELF note data: {name}")
                note_name = data[pos + 12 : pos + 12 + namesz].rstrip(b"\0")
                if note_name == b"Android" and tag == 1 and descsz >= 4:
                    apis.append(struct.unpack_from("<I", data, desc)[0])
                pos = next_pos
    return needed, apis


def verify(archive_path: Path, lock: LockData) -> None:
    require(
        sha(archive_path) == lock.get("archive_sha256"),
        "Bootstrap archive SHA-256 differs from lock",
    )
    verify_payload(archive_path, lock)


def archive_text(archive: zipfile.ZipFile, files: set[str], name: str) -> str:
    require(name in files, f"Missing ZIP file: {name}")
    return archive.read(name).decode()


def verify_dpkg_files(
    archive: zipfile.ZipFile,
    files: set[str],
    dirs: set[str],
    links: dict[str, str],
    packages: list[dict[str, str]],
) -> None:
    generated = {
        "EXECUTABLES.txt",
        "SYMLINKS.txt",
        "etc/profile.d/01-termux-bootstrap-second-stage-fallback.sh",
        "etc/termux/termux-bootstrap/second-stage/termux-bootstrap-second-stage.sh",
        "var/lib/dpkg/available",
        "var/lib/dpkg/status",
    }
    owned: set[str] = set()
    for record in packages:
        info = f"var/lib/dpkg/info/{record['Package']}"
        generated.update(
            f"{info}.{suffix}"
            for suffix in (
                "list",
                "md5sums",
                "conffiles",
                "preinst",
                "postinst",
                "prerm",
                "postrm",
            )
        )
        package_files: set[str] = set()
        for path in archive_text(archive, files, info + ".list").splitlines():
            # The pinned generator records tar's root "./" as "/.".
            if path in ("/", "/."):
                continue
            normalized = path.removesuffix("/")
            if normalized != "/" and (
                normalized == PREFIX_ROOT or normalized in PREFIX_ANCESTORS
            ):
                continue
            relative = normalized.removeprefix(PREFIX)
            require(
                normalized.startswith(PREFIX) and relative_path(relative),
                f"Invalid dpkg file-list path: {path}",
            )
            if path.endswith("/"):
                require(relative in dirs, f"Missing package-owned directory: {path}")
            else:
                require(
                    relative in files or relative in dirs or relative in links,
                    f"Missing package-owned path: {path}",
                )
                if relative in files:
                    package_files.add(relative)
                elif relative in links:
                    owned.add(relative)
        checksummed: set[str] = set()
        for line in archive_text(archive, files, info + ".md5sums").splitlines():
            if not line.strip():
                continue
            fields = line.split(None, 1)
            if len(fields) != 2 or not re.fullmatch(r"[0-9a-fA-F]{32}", fields[0]):
                raise ValueError(f"Invalid dpkg checksum row: {line}")
            digest, path = fields
            relative = path.removeprefix(PREFIX.lstrip("/"))
            require(
                path.startswith(PREFIX.lstrip("/")) and relative in package_files,
                f"Invalid dpkg checksum path: {path}",
            )
            require(
                hashlib.md5(archive.read(relative), usedforsecurity=False).hexdigest()
                == digest.lower(),
                f"dpkg checksum mismatch: {relative}",
            )
            checksummed.add(relative)
        # The generator hashes every extracted regular file, including conffiles.
        uncovered = package_files - checksummed
        require(not uncovered, f"Missing dpkg checksum: {min(uncovered, default='')}")
        owned.update(package_files)
    unowned = (files | links.keys()) - generated - owned
    require(not unowned, f"Unowned payload file: {min(unowned, default='')}")


def verify_payload(archive_path: Path, lock: LockData) -> None:
    packages = delivered_packages(lock)
    with zipfile.ZipFile(archive_path) as archive:
        names = archive.namelist()
        require(len(names) == len(set(names)), "Duplicate ZIP entries")
        files = {name for name in names if not name.endswith("/")}
        dirs = {name.removesuffix("/") for name in names if name.endswith("/")}
        require(files.isdisjoint(dirs), "ZIP file/directory collision")
        for name in names:
            require(relative_path(name.removesuffix("/")), f"Unsafe ZIP path: {name}")
        executable_lines = [
            line
            for line in archive_text(archive, files, "EXECUTABLES.txt").splitlines()
            if line.strip()
        ]
        executables = set(executable_lines)
        require(
            executable_lines == sorted(executables),
            "Invalid executable manifest order/duplicates",
        )
        require(
            executables <= files,
            "Missing executable file",
        )
        for entry in archive.infolist():
            if not entry.is_dir():
                require(
                    bool((entry.external_attr >> 16) & 0o111)
                    == (entry.filename in executables),
                    f"Executable metadata mismatch: {entry.filename}",
                )
        links: dict[str, str] = {}
        for line in archive_text(archive, files, "SYMLINKS.txt").splitlines():
            if not line.strip():
                continue
            target, separator, name = line.partition("←")
            require(separator and "←" not in name, f"Invalid symlink row: {line}")
            name = name.removeprefix("./")
            require(
                name not in links
                and name not in files
                and name not in dirs
                and relative_path(name),
                f"Unsafe/duplicate symlink: {name}",
            )
            links[name] = target
        for name in files | dirs | links.keys():
            require(
                not has_link_parent(name, links),
                f"Nested path under symlink: {name}",
            )
        resolve = symlink_resolver(links)
        for command in [*PROFILE["commands"], "lsof"]:
            target = resolve(f"bin/{command}")
            require(target in files, f"Missing command: {command}")
            require(
                target in executables,
                f"Command not executable: {command}",
            )
        status = paragraphs(archive_text(archive, files, "var/lib/dpkg/status"))
        for record in status:
            required_fields(
                record, ("Package", "Version", "Architecture", "Status"), "dpkg status"
            )
        require(
            len(status) == len(packages)
            and {
                r["Package"]: (r["Version"], r["Architecture"], r["Status"])
                for r in status
            }
            == {
                r["Package"]: (r["Version"], r["Architecture"], "install ok installed")
                for r in packages
            },
            "Installed package database differs from delivery manifest",
        )
        elf_count, fixtures = 0, []
        for name in names:
            data = archive.read(name)
            if data.startswith(b"\x7fELF"):
                elf_count += 1
                needed, apis = elf_contract(data, name)
                missing = [
                    lib
                    for lib in needed
                    if lib not in SYSTEM_LIBS and resolve(f"lib/{lib}") not in files
                ]
                if name.startswith("libexec/installed-tests/"):
                    fixtures.append(name)
                    if missing or any(api > 24 for api in apis):
                        print(
                            f"Optional installed-test fixture: {name}; API notes={apis}; missing={missing}"
                        )
                else:
                    require(
                        not any(api > 24 for api in apis),
                        f"ELF requires Android >24: {name}",
                    )
                    require(not missing, f"Missing shared library: {name} -> {missing}")
        verify_dpkg_files(archive, files, dirs, links, packages)
        for service in ("sshd", "ssh-agent"):
            require(
                f"var/service/{service}/down" in names,
                f"Service unexpectedly enabled: {service}",
            )
        print(
            f"Verified {len(status)} packages (file lists/checksums), {len(PROFILE['commands']) + 1} commands, {len(links)} symlinks, {elf_count} ARM64 ELFs"
        )
        print(
            f"Production ELF closure/API-24 notes checked; {len(fixtures)} optional installed-test ELFs inspected, not claimed runnable"
        )
        print(
            f"ZIP bytes={archive_path.stat().st_size}; expanded bytes={sum(i.file_size for i in archive.infolist())}"
        )


def build(args: argparse.Namespace) -> None:
    lock = load_lock(args.lock)
    if getattr(args, "reuse_verified", False) and args.output.is_file():
        try:
            verify(args.output, lock)
            print(f"Reused verified bootstrap sha256={sha(args.output)}")
            return
        except PAYLOAD_ERRORS as error:
            print(
                f"Existing bootstrap failed verification ({error}); rebuilding",
                file=sys.stderr,
            )
    packages = delivered_packages(lock)

    def recover() -> bool:
        return snapshot.restore(
            args.lock,
            HERE / "profile.json",
            args.cache,
            args.cache.parent / "snapshot-archives",
        )

    sources = source_files(args.cache, args.offline, recover)
    files = [
        fetch(
            LSOF_BACKPORT["url"]
            if r["Package"] == "lsof"
            else PROFILE["repository"] + "/" + r["Filename"],
            r["SHA256"],
            args.cache,
            args.offline,
            None if r["Package"] == "lsof" else recover,
        )
        for r in packages
    ]
    links = check_debs(packages, files)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(
        prefix="generate-", dir=args.output.parent
    ) as directory:
        work = Path(directory).resolve()
        for name, source in sources.items():
            destination = work / "upstream" / name
            destination.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(source, destination)
        repo = work / "repository"
        for record, source in zip(packages, files, strict=True):
            destination = repo / record["Filename"]
            destination.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(source, destination)
        index = repo / "dists/stable/main/binary-aarch64/Packages"
        index.parent.mkdir(parents=True)
        index.write_text(
            "\n\n".join(
                "\n".join(f"{key}: {value}" for key, value in r.items())
                for r in packages
            )
            + "\n\n"
        )
        all_index = repo / "dists/stable/main/binary-all/Packages"
        all_index.parent.mkdir(parents=True)
        all_index.write_text("")
        for name in ("home", "tmp"):
            (work / name).mkdir()
        environment = {
            "PATH": os.environ["PATH"],
            "HOME": str(work / "home"),
            "TMPDIR": str(work / "tmp"),
            "LC_ALL": "C",
            "TZ": "UTC",
        }
        if sys.platform == "darwin":
            # The upstream script needs GNU ar to unpack .debs, plus GNU sed and tar.
            environment["PATH"] = (
                "/opt/homebrew/opt/binutils/bin:/opt/homebrew/opt/gnu-sed/libexec/gnubin:"
                "/opt/homebrew/opt/gnu-tar/libexec/gnubin:" + environment["PATH"]
            )
        subprocess.run(
            [
                "bash",
                str(work / "upstream/scripts/generate-bootstraps.sh"),
                "--pm",
                "apt",
                "--architectures",
                "aarch64",
                "--add",
                ",".join(
                    PROFILE["additional_packages"] + PROFILE["supplemental_packages"]
                ),
                "--repository",
                repo.as_uri(),
            ],
            cwd=work,
            env=environment,
            umask=0o077,
            check=True,
        )
        canonical = work / "canonical.zip"
        canonicalize(work / "bootstrap-aarch64.zip", canonical, links)
        # Only a newly refreshed package lock lacks the output digest. Never repin a mismatch.
        if "archive_sha256" not in lock:
            verify_payload(canonical, lock)
            lock["archive_sha256"] = sha(canonical)
            atomic_write(args.lock, (json.dumps(lock, indent=2) + "\n").encode())
        else:
            verify(canonical, lock)
        os.replace(canonical, args.output)
    print(
        f"bootstrap sha256={sha(args.output)}; Python={sys.version.split()[0]}; zlib={zlib.ZLIB_RUNTIME_VERSION}"
    )


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    for command in ("refresh", "build", "verify"):
        child = sub.add_parser(command)
        child.add_argument("--lock", type=Path, default=HERE / "bootstrap.lock.json")
        if command != "verify":
            child.add_argument("--cache", type=Path, required=True)
        if command == "refresh":
            child.add_argument(
                "--metadata",
                type=Path,
                required=True,
                help="Directory containing InRelease and Packages",
            )
        else:
            child.add_argument("--output", type=Path, required=True)
        if command == "build":
            child.add_argument(
                "--offline",
                action="store_true",
                help="Reject every missing cached input",
            )
            child.add_argument(
                "--reuse-verified",
                action="store_true",
                help="Reuse an existing output archive if it passes full lock verification",
            )
    args = parser.parse_args()
    if args.command == "verify":
        verify(args.output, load_lock(args.lock))
    elif args.command == "build":
        build(args)
    else:
        refresh(args)


if __name__ == "__main__":
    try:
        main()
    except (*PAYLOAD_ERRORS, subprocess.SubprocessError, tarfile.TarError) as error:
        sys.exit(f"bootstrap: {error}")
