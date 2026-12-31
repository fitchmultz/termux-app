"""Profile, backport, lock ingress models, atomic I/O, and Debian closure validation."""

from __future__ import annotations

import hashlib
import json
import os
import re
import subprocess
import tempfile
from collections.abc import Iterator, Mapping
from dataclasses import dataclass
from pathlib import Path, PurePosixPath
from types import MappingProxyType

HERE = Path(__file__).resolve().parent
PREFIX = "/data/data/com.termux/files/usr/"
PREFIX_ROOT = PREFIX.rstrip("/")
PREFIX_ANCESTORS = frozenset(str(path) for path in PurePosixPath(PREFIX_ROOT).parents)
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
COMMIT_RE = re.compile(r"[0-9a-f]{40}")
SIGNER_RE = re.compile(r"[0-9A-F]{40}")
PACKAGE_FILENAME_RE = re.compile(r"pool/[a-zA-Z0-9_+.:/-]+\.deb")
POSITIVE_INT_RE = re.compile(r"[0-9]+")
DEPENDENCY_ATOM_RE = re.compile(
    r"([a-z0-9][a-z0-9+.-]*)(?:\s*\((<<|<=|=|>=|>>)\s*([^()\s]+)\))?"
)
ALLOWED_COMPARE_OPERATORS = frozenset({"<<", "<=", "=", ">=", ">>"})
FORBIDDEN_RUNTIME_RE = re.compile(
    r"(python.*|nodejs.*|perl|ruby.*|clang.*|gcc.*|rust.*|golang.*|openjdk.*|termux-services|runit)"
)


@dataclass(frozen=True, slots=True)
class Profile:
    repository: str
    upstream_commit: str
    sources: Mapping[str, str]
    signer: str
    base_packages: tuple[str, ...]
    additional_packages: tuple[str, ...]
    supplemental_packages: tuple[str, ...]
    commands: tuple[str, ...]


@dataclass(frozen=True, slots=True)
class LsofBackport:
    base_version: str
    base_sha256: str
    version: str
    filename: str
    size: str
    sha256: str
    url: str


@dataclass(frozen=True, slots=True)
class LockProvenance:
    repository: str
    date: str
    signer: str
    inrelease_sha256: str
    index_sha256: str

    def to_dict(self) -> dict[str, str]:
        return {
            "repository": self.repository,
            "date": self.date,
            "signer": self.signer,
            "inrelease_sha256": self.inrelease_sha256,
            "index_sha256": self.index_sha256,
        }


@dataclass(frozen=True, slots=True)
class LockData:
    schema: int
    profile_sha256: str
    provenance: LockProvenance
    packages: tuple[Mapping[str, str], ...]
    archive_sha256: str | None = None

    def package_dicts(self) -> list[dict[str, str]]:
        return [dict(pkg) for pkg in self.packages]

    def to_dict(self) -> dict[str, object]:
        data: dict[str, object] = {
            "schema": self.schema,
            "profile_sha256": self.profile_sha256,
            "provenance": self.provenance.to_dict(),
            "packages": self.package_dicts(),
        }
        if self.archive_sha256 is not None:
            data["archive_sha256"] = self.archive_sha256
        return data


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


def atomic_write(path: Path, data: bytes) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as stream:
        temporary = Path(stream.name)
        try:
            stream.write(data)
            stream.flush()
            os.fsync(stream.fileno())
            stream.close()
            os.replace(temporary, path)
            fsync_dir(path.parent)
        finally:
            temporary.unlink(missing_ok=True)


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


def _require_str_tuple(
    value: object, message: str, *, allow_empty: bool = False
) -> tuple[str, ...]:
    if not isinstance(value, list):
        raise ValueError(message)
    items: list[str] = []
    for item in value:
        if not isinstance(item, str) or not item.strip():
            raise ValueError(message)
        items.append(item)
    if not allow_empty and not items:
        raise ValueError(message)
    return tuple(items)


def _validate_package_filename(filename: str, message: str) -> str:
    require(
        PACKAGE_FILENAME_RE.fullmatch(filename) is not None
        and ".." not in PurePosixPath(filename).parts,
        message,
    )
    return filename


def parse_profile(raw: object) -> Profile:
    obj = _as_str_dict(raw, "Profile must be a JSON object")
    repository = _require_https_url(obj.get("repository"), "Invalid profile repository")
    upstream_commit = _require_nonempty_str(
        obj.get("upstream_commit"), "Invalid profile upstream_commit"
    )
    require(
        COMMIT_RE.fullmatch(upstream_commit) is not None,
        "Invalid profile upstream_commit",
    )
    raw_sources = _as_str_dict(obj.get("sources"), "Profile sources must be an object")
    require(bool(raw_sources), "Profile sources must be nonempty")
    validated_sources: dict[str, str] = {}
    for name, digest in raw_sources.items():
        source_path = PurePosixPath(name)
        require(
            bool(name)
            and not source_path.is_absolute()
            and ".." not in source_path.parts
            and str(source_path) == name,
            f"Invalid profile source path: {name}",
        )
        validated_sources[name] = _require_sha256(
            digest, f"Invalid profile source SHA-256: {name}"
        )
    signer = _require_nonempty_str(obj.get("signer"), "Invalid profile signer")
    require(SIGNER_RE.fullmatch(signer) is not None, "Invalid profile signer")
    base_packages = _require_str_tuple(
        obj.get("base_packages"), "Invalid profile base_packages"
    )
    additional_packages = _require_str_tuple(
        obj.get("additional_packages"),
        "Invalid profile additional_packages",
        allow_empty=True,
    )
    supplemental_packages = _require_str_tuple(
        obj.get("supplemental_packages"),
        "Invalid profile supplemental_packages",
        allow_empty=True,
    )
    commands = _require_str_tuple(
        obj.get("commands"), "Invalid profile commands", allow_empty=True
    )
    return Profile(
        repository=repository,
        upstream_commit=upstream_commit,
        sources=MappingProxyType(validated_sources),
        signer=signer,
        base_packages=base_packages,
        additional_packages=additional_packages,
        supplemental_packages=supplemental_packages,
        commands=commands,
    )


def load_profile(path: Path = HERE / "profile.json") -> Profile:
    raw: object = json.loads(path.read_text(encoding="utf-8"))
    return parse_profile(raw)


def default_profile() -> Profile:
    return load_profile(HERE / "profile.json")


def parse_lsof_backport(raw: object) -> LsofBackport:
    obj = _as_str_dict(raw, "lsof backport pin must be a JSON object")
    base_version = _require_nonempty_str(
        obj.get("base_version"), "Invalid lsof backport base_version"
    )
    base_sha256 = _require_sha256(
        obj.get("base_sha256"), "Invalid lsof backport base_sha256"
    )
    version = _require_nonempty_str(obj.get("version"), "Invalid lsof backport version")
    filename = _validate_package_filename(
        _require_nonempty_str(obj.get("filename"), "Invalid lsof backport filename"),
        "Invalid lsof backport filename",
    )
    size = _require_positive_int_str(obj.get("size"), "Invalid lsof backport size")
    digest = _require_sha256(obj.get("sha256"), "Invalid lsof backport sha256")
    url = _require_https_url(obj.get("url"), "Invalid lsof backport url")
    return LsofBackport(
        base_version=base_version,
        base_sha256=base_sha256,
        version=version,
        filename=filename,
        size=size,
        sha256=digest,
        url=url,
    )


def load_lsof_backport(path: Path = HERE / "lsof/backport.json") -> LsofBackport:
    raw: object = json.loads(path.read_text(encoding="utf-8"))
    return parse_lsof_backport(raw)


def default_lsof_backport() -> LsofBackport:
    return load_lsof_backport(HERE / "lsof/backport.json")


def parse_lock_json(raw: object, *, require_archive_sha256: bool = False) -> LockData:
    obj = _as_str_dict(raw, "Bootstrap lock must be a JSON object")
    schema = obj.get("schema")
    if type(schema) is not int or schema != 1:
        raise ValueError("Invalid bootstrap lock schema")
    profile_sha256 = _require_sha256(
        obj.get("profile_sha256"), "Invalid bootstrap profile_sha256"
    )
    archive_sha256: str | None = None
    if require_archive_sha256 or "archive_sha256" in obj:
        archive_sha256 = _require_sha256(
            obj.get("archive_sha256"), "Invalid bootstrap archive_sha256"
        )
    prov_obj = _as_str_dict(
        obj.get("provenance"), "Bootstrap lock provenance must be an object"
    )
    provenance = LockProvenance(
        repository=_require_nonempty_str(
            prov_obj.get("repository"), "Invalid bootstrap provenance repository"
        ),
        date=_require_nonempty_str(
            prov_obj.get("date"), "Invalid bootstrap provenance date"
        ),
        signer=_require_nonempty_str(
            prov_obj.get("signer"), "Invalid bootstrap provenance signer"
        ),
        inrelease_sha256=_require_sha256(
            prov_obj.get("inrelease_sha256"),
            "Invalid bootstrap provenance inrelease_sha256",
        ),
        index_sha256=_require_sha256(
            prov_obj.get("index_sha256"), "Invalid bootstrap provenance index_sha256"
        ),
    )
    raw_packages = obj.get("packages")
    if not isinstance(raw_packages, list) or not raw_packages:
        raise ValueError("Bootstrap lock packages must be a nonempty list")
    records: list[Mapping[str, str]] = []
    for index, raw_entry in enumerate(raw_packages):
        label = f"bootstrap packages[{index}]"
        if not isinstance(raw_entry, dict):
            raise ValueError(f"Invalid {label}: expected an object")
        entry: dict[str, str] = {}
        for key, value in raw_entry.items():
            if not isinstance(key, str) or not isinstance(value, str):
                raise ValueError(f"Invalid {label}: expected a string mapping")
            entry[key] = value
        for field in REQUIRED_PACKAGE_FIELDS:
            if not entry.get(field, "").strip():
                raise ValueError(
                    f"Invalid {label}.{field}: missing required field: {field}"
                )
        _require_positive_int_str(
            entry["Size"],
            f"Invalid {label}.Size: Invalid package size: {entry['Package']}",
        )
        _require_sha256(
            entry["SHA256"],
            f"Invalid {label}.SHA256: Invalid package SHA-256: {entry['Package']}",
        )
        records.append(MappingProxyType(entry))
    return LockData(
        schema=schema,
        profile_sha256=profile_sha256,
        provenance=provenance,
        packages=tuple(records),
        archive_sha256=archive_sha256,
    )


def _stanzas(text: str) -> Iterator[str]:
    # Stream one stanza at a time instead of retaining an entire Packages index
    # as a second list of strings.
    body = text.strip()
    start = 0
    for separator in re.finditer(r"\n\s*\n", body):
        yield body[start : separator.start()]
        start = separator.end()
    yield body[start:]


def paragraphs(text: str) -> list[dict[str, str]]:
    records: list[dict[str, str]] = []
    for stanza in _stanzas(text):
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
    record: Mapping[str, str], fields: tuple[str, ...], origin: str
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
    require(
        operator in ALLOWED_COMPARE_OPERATORS,
        f"Unsupported version comparison operator: {operator}",
    )
    result = subprocess.run(  # noqa: S603 -- fixed dpkg --compare-versions with allowlisted operator
        ["dpkg", "--compare-versions", actual, operator, expected],
        check=False,
    )
    require(result.returncode in (0, 1), "dpkg version comparison failed")
    return result.returncode == 0


def closure(
    records: list[dict[str, str]], profile: Profile | None = None
) -> list[dict[str, str]]:
    active_profile = default_profile() if profile is None else profile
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
            FORBIDDEN_RUNTIME_RE.fullmatch(name) is None,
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
        *active_profile.base_packages,
        *active_profile.additional_packages,
        *active_profile.supplemental_packages,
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


def load_lock(path: Path, profile: Profile | None = None) -> LockData:
    raw: object = json.loads(path.read_text(encoding="utf-8"))
    lock = parse_lock_json(raw, require_archive_sha256=False)
    active_profile = default_profile() if profile is None else profile
    require(
        lock.profile_sha256 == sha(HERE / "profile.json"),
        "Stale lock/profile",
    )
    require(
        lock.provenance.signer == active_profile.signer
        and lock.provenance.repository == active_profile.repository
        and sha(path.with_suffix(".InRelease")) == lock.provenance.inrelease_sha256,
        "Lock provenance differs from saved signed snapshot",
    )
    records = lock.package_dicts()
    require(
        closure(records, active_profile) == records,
        "Lock contains unused or unordered packages",
    )
    for record in records:
        _validate_package_filename(record["Filename"], "Unsafe package filename")
    return lock


def apply_lsof_backport(
    packages: list[dict[str, str]], backport: LsofBackport | None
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


def delivered_packages(
    lock: LockData,
    *,
    profile: Profile | None = None,
    backport: LsofBackport | None = None,
) -> list[dict[str, str]]:
    active_backport = default_lsof_backport() if backport is None else backport
    records = apply_lsof_backport(lock.package_dicts(), active_backport)
    require(
        closure(records, profile) == records,
        "Delivered package closure differs from the lock",
    )
    return records
