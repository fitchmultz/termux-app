"""Debian archive safety checks, ELF ABI/dependency inspection, and payload verification."""

from __future__ import annotations

import contextlib
import hashlib
import lzma
import re
import struct
import subprocess
import tarfile
import zipfile
import zlib
from collections.abc import Callable, Generator
from dataclasses import dataclass
from pathlib import Path, PurePosixPath
from typing import Literal

import bootstrap_metadata as bm

try:
    from compression.zstd import ZstdError
except ImportError:
    ZSTD_ERRORS: tuple[type[BaseException], ...] = ()
else:
    ZSTD_ERRORS = (ZstdError,)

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
SYSTEM_LIBS = frozenset(
    {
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
)
PAYLOAD_ERRORS: tuple[type[BaseException], ...] = (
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
    *ZSTD_ERRORS,
)


@dataclass(frozen=True, slots=True)
class PayloadReport:
    package_count: int
    command_count: int
    symlink_count: int
    elf_count: int
    fixture_count: int
    optional_fixture_notes: tuple[str, ...]
    zip_bytes: int
    expanded_bytes: int

    def format_lines(self) -> tuple[str, ...]:
        return (
            *self.optional_fixture_notes,
            (
                f"Verified {self.package_count} packages (file lists/checksums), "
                f"{self.command_count} commands, {self.symlink_count} symlinks, "
                f"{self.elf_count} ARM64 ELFs"
            ),
            (
                "Production ELF closure/API-24 notes checked; "
                f"{self.fixture_count} optional installed-test ELFs inspected, not claimed runnable"
            ),
            f"ZIP bytes={self.zip_bytes}; expanded bytes={self.expanded_bytes}",
        )


@contextlib.contextmanager
def _dpkg_deb_tar(
    mode: Literal["--ctrl-tarfile", "--fsys-tarfile"], deb: Path, error_message: str
) -> Generator[tarfile.TarFile]:
    with subprocess.Popen(  # noqa: S603 -- fixed dpkg-deb tar mode against verified local .deb path
        ["dpkg-deb", mode, str(deb)], stdout=subprocess.PIPE
    ) as process:
        bm.require(process.stdout is not None, error_message)
        with tarfile.open(fileobj=process.stdout, mode="r|") as archive:
            yield archive
        bm.require(process.wait() == 0, error_message)


def _dpkg_deb_field(deb: Path) -> str:
    result = subprocess.run(  # noqa: S603 -- fixed dpkg-deb --field against verified local .deb path
        ["dpkg-deb", "--field", str(deb)],
        check=True,
        capture_output=True,
        text=True,
    )
    return result.stdout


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
                bm.require(parts, f"Symlink outside prefix: {origin}")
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
        bm.require(name not in active, f"Symlink cycle: {name}")
        active.add(name)
        target = links[name]
        bm.require(target and "\0" not in target, f"Invalid symlink target: {name}")
        if target.startswith("/"):
            bm.require(
                target == bm.PREFIX_ROOT or target.startswith(bm.PREFIX),
                f"Symlink outside prefix: {name} -> {target}",
            )
            parent: list[str] = []
            target = target[len(bm.PREFIX) :]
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
        with _dpkg_deb_tar(
            "--ctrl-tarfile", deb, "dpkg-deb control inspection failed"
        ) as archive:
            for member in archive:
                name = member.name.removeprefix("./")
                bm.require(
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
                    bm.require(
                        expected is not None and digest == expected,
                        f"Unreviewed preinst script in {record['Package']} "
                        f"(sha256={digest}); second-stage bootstrap never runs preinst",
                    )
        metadata = _dpkg_deb_field(deb)
        actual = bm.single_record(metadata, "package control")
        for field in (
            "Package",
            "Version",
            "Architecture",
            "Depends",
            "Pre-Depends",
            "Conflicts",
            "Breaks",
        ):
            bm.require(
                actual.get(field) == record.get(field),
                f"Package metadata mismatch: {record['Package']} {field}",
            )
        with _dpkg_deb_tar(
            "--fsys-tarfile", deb, "dpkg-deb tar inspection failed"
        ) as archive:
            for member in archive:
                name = member.name.removeprefix("./").rstrip("/")
                if name in ("", ".") and member.isdir():
                    continue
                bm.require(relative_path(name), f"Unsafe package path: {name}")
                path = "/" + name
                bm.require(
                    path.startswith(bm.PREFIX)
                    or (
                        member.isdir()
                        and (path == bm.PREFIX_ROOT or path in bm.PREFIX_ANCESTORS)
                    ),
                    f"Package writes outside prefix: {name}",
                )
                bm.require(
                    member.isfile()
                    or member.isdir()
                    or member.issym()
                    or member.islnk(),
                    f"Unsupported package entry: {name}",
                )
                if member.issym():
                    # Do not let a later entry hide an earlier link's target.
                    relative = path.removeprefix(bm.PREFIX)
                    bm.require(
                        links.setdefault(relative, member.linkname) == member.linkname,
                        f"Conflicting symlinks: {name}",
                    )
                if member.islnk():
                    target = member.linkname.removeprefix("./")
                    bm.require(
                        target.startswith(bm.PREFIX.lstrip("/"))
                        and relative_path(target),
                        f"Unsafe hardlink: {name}",
                    )
                    hardlinks.append((name, ("/" + target).removeprefix(bm.PREFIX)))
                if path.startswith(bm.PREFIX):
                    paths.add(path.removeprefix(bm.PREFIX))
    for name in paths:
        bm.require(
            not has_link_parent(name, links),
            f"Package extraction would traverse a symlink: {name}",
        )
    for name, target in hardlinks:
        bm.require(
            not has_link_parent(target, links),
            f"Hardlink target would traverse a symlink: {name} -> {target}",
        )
    symlink_resolver(links)
    # Preserve the package's case-sensitive names even on macOS, where e.g. a
    # man page named "window" overwrites a distinct "WINDOW" symlink during tar extraction.
    return [f"{target}←./{name}" for name, target in links.items()]


def elf_contract(data: bytes, name: str) -> tuple[list[str], list[int]]:
    bm.require(len(data) >= 64, f"Truncated ELF header: {name}")
    bm.require(
        data[:6] == b"\x7fELF\x02\x01" and struct.unpack_from("<H", data, 18)[0] == 183,
        f"Not little-endian ARM64 ELF: {name}",
    )
    header = struct.unpack_from("<HHIQQQIHHHHHH", data, 16)
    offset, size, count = header[5], header[10], header[11]
    bm.require(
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
            bm.require(
                start + length <= len(data) and length % 16 == 0,
                f"Invalid ELF dynamic section: {name}",
            )
            bm.require(section[6] < count, f"Invalid ELF dynamic sh_link: {name}")
            strings = sections[section[6]]
            string_start, string_size = strings[4], strings[5]
            string_end = string_start + string_size
            bm.require(
                strings[1] == 3 and string_end <= len(data),  # SHT_STRTAB
                f"Invalid ELF dynamic string table: {name}",
            )
            for pos in range(start, start + length, 16):
                tag, value = struct.unpack_from("<qQ", data, pos)
                if tag == 1:
                    begin = string_start + value
                    end = data.find(b"\0", begin, string_end)
                    bm.require(
                        begin < string_end and end > begin,
                        f"Invalid ELF DT_NEEDED string: {name}",
                    )
                    needed.append(data[begin:end].decode())
        if kind == 7:  # SHT_NOTE: Android ABI note, when supplied by the compiler.
            end = start + length
            bm.require(end <= len(data), f"Invalid ELF note section: {name}")
            pos = start
            while pos < end:
                bm.require(pos + 12 <= end, f"Truncated ELF note header: {name}")
                namesz, descsz, tag = struct.unpack_from("<III", data, pos)
                desc = pos + 12 + ((namesz + 3) & ~3)
                next_pos = desc + ((descsz + 3) & ~3)
                bm.require(next_pos <= end, f"Truncated ELF note data: {name}")
                note_name = data[pos + 12 : pos + 12 + namesz].rstrip(b"\0")
                if note_name == b"Android" and tag == 1 and descsz >= 4:
                    apis.append(struct.unpack_from("<I", data, desc)[0])
                pos = next_pos
    return needed, apis


def archive_text(archive: zipfile.ZipFile, files: set[str], name: str) -> str:
    bm.require(name in files, f"Missing ZIP file: {name}")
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
                normalized == bm.PREFIX_ROOT or normalized in bm.PREFIX_ANCESTORS
            ):
                continue
            relative = normalized.removeprefix(bm.PREFIX)
            bm.require(
                normalized.startswith(bm.PREFIX) and relative_path(relative),
                f"Invalid dpkg file-list path: {path}",
            )
            if path.endswith("/"):
                bm.require(relative in dirs, f"Missing package-owned directory: {path}")
            else:
                bm.require(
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
            relative = path.removeprefix(bm.PREFIX.lstrip("/"))
            bm.require(
                path.startswith(bm.PREFIX.lstrip("/")) and relative in package_files,
                f"Invalid dpkg checksum path: {path}",
            )
            bm.require(
                hashlib.md5(archive.read(relative), usedforsecurity=False).hexdigest()
                == digest.lower(),
                f"dpkg checksum mismatch: {relative}",
            )
            checksummed.add(relative)
        # The generator hashes every extracted regular file, including conffiles.
        uncovered = package_files - checksummed
        bm.require(
            not uncovered, f"Missing dpkg checksum: {min(uncovered, default='')}"
        )
        owned.update(package_files)
    unowned = (files | links.keys()) - generated - owned
    bm.require(not unowned, f"Unowned payload file: {min(unowned, default='')}")


def verify_payload(
    archive_path: Path,
    lock: bm.LockData,
    *,
    profile: bm.Profile | None = None,
    backport: bm.LsofBackport | None = None,
) -> PayloadReport:
    active_profile = bm.default_profile() if profile is None else profile
    packages = bm.delivered_packages(lock, profile=active_profile, backport=backport)
    with zipfile.ZipFile(archive_path) as archive:
        names = archive.namelist()
        bm.require(len(names) == len(set(names)), "Duplicate ZIP entries")
        files = {name for name in names if not name.endswith("/")}
        dirs = {name.removesuffix("/") for name in names if name.endswith("/")}
        bm.require(files.isdisjoint(dirs), "ZIP file/directory collision")
        for name in names:
            bm.require(
                relative_path(name.removesuffix("/")), f"Unsafe ZIP path: {name}"
            )
        executable_lines = [
            line
            for line in archive_text(archive, files, "EXECUTABLES.txt").splitlines()
            if line.strip()
        ]
        executables = set(executable_lines)
        bm.require(
            executable_lines == sorted(executables),
            "Invalid executable manifest order/duplicates",
        )
        bm.require(executables <= files, "Missing executable file")
        for entry in archive.infolist():
            if not entry.is_dir():
                bm.require(
                    bool((entry.external_attr >> 16) & 0o111)
                    == (entry.filename in executables),
                    f"Executable metadata mismatch: {entry.filename}",
                )
        links: dict[str, str] = {}
        for line in archive_text(archive, files, "SYMLINKS.txt").splitlines():
            if not line.strip():
                continue
            target, separator, name = line.partition("←")
            bm.require(separator and "←" not in name, f"Invalid symlink row: {line}")
            name = name.removeprefix("./")
            bm.require(
                name not in links
                and name not in files
                and name not in dirs
                and relative_path(name),
                f"Unsafe/duplicate symlink: {name}",
            )
            links[name] = target
        for name in files | dirs | links.keys():
            bm.require(
                not has_link_parent(name, links),
                f"Nested path under symlink: {name}",
            )
        resolve = symlink_resolver(links)
        for command in (*active_profile.commands, "lsof"):
            target = resolve(f"bin/{command}")
            bm.require(target in files, f"Missing command: {command}")
            bm.require(target in executables, f"Command not executable: {command}")
        status = bm.paragraphs(archive_text(archive, files, "var/lib/dpkg/status"))
        for record in status:
            bm.required_fields(
                record, ("Package", "Version", "Architecture", "Status"), "dpkg status"
            )
        bm.require(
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
        elf_count = 0
        fixtures: list[str] = []
        optional_notes: list[str] = []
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
                        optional_notes.append(
                            f"Optional installed-test fixture: {name}; API notes={apis}; missing={missing}"
                        )
                else:
                    bm.require(
                        not any(api > 24 for api in apis),
                        f"ELF requires Android >24: {name}",
                    )
                    bm.require(
                        not missing, f"Missing shared library: {name} -> {missing}"
                    )
        verify_dpkg_files(archive, files, dirs, links, packages)
        for service in ("sshd", "ssh-agent"):
            bm.require(
                f"var/service/{service}/down" in names,
                f"Service unexpectedly enabled: {service}",
            )
        return PayloadReport(
            package_count=len(status),
            command_count=len(active_profile.commands) + 1,
            symlink_count=len(links),
            elf_count=elf_count,
            fixture_count=len(fixtures),
            optional_fixture_notes=tuple(optional_notes),
            zip_bytes=archive_path.stat().st_size,
            expanded_bytes=sum(i.file_size for i in archive.infolist()),
        )


def verify(
    archive_path: Path,
    lock: bm.LockData,
    *,
    profile: bm.Profile | None = None,
    backport: bm.LsofBackport | None = None,
) -> PayloadReport:
    bm.require(
        lock.archive_sha256 is not None and bm.sha(archive_path) == lock.archive_sha256,
        "Bootstrap archive SHA-256 differs from lock",
    )
    return verify_payload(archive_path, lock, profile=profile, backport=backport)
