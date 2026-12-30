#!/usr/bin/env python3
"""Lock authenticated Android-7 packages; build offline with the pinned upstream generator."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import zipfile
import zlib
from collections.abc import Callable
from dataclasses import replace
from pathlib import Path

import bootstrap_metadata as bm
import bootstrap_verify as bv
import snapshot


def _verify_inrelease_signature(work: Path, keyring: Path, release: Path) -> str:
    result = subprocess.run(  # noqa: S603 -- fixed gpgv invocation on pinned keyring and temp InRelease
        [
            "gpgv",
            "--homedir",
            str(work),
            "--status-fd",
            "1",
            "--keyring",
            str(keyring),
            str(release),
        ],
        check=True,
        text=True,
        capture_output=True,
    )
    return result.stdout


def _run_upstream_generator(
    work: Path,
    repo: Path,
    additional: tuple[str, ...],
    environment: dict[str, str],
) -> None:
    subprocess.run(  # noqa: S603 -- fixed SHA-256-verified upstream generate-bootstraps.sh script
        [
            "bash",
            str(work / "upstream/scripts/generate-bootstraps.sh"),
            "--pm",
            "apt",
            "--architectures",
            "aarch64",
            "--add",
            ",".join(additional),
            "--repository",
            repo.as_uri(),
        ],
        cwd=work,
        env=environment,
        umask=0o077,
        check=True,
    )


def fetch(
    url: str,
    digest: str,
    cache: Path,
    offline: bool = False,
    recover: Callable[[], bool] | None = None,
    *,
    backport: bm.LsofBackport | None = None,
) -> Path:
    bm.require(bm.SHA256_RE.fullmatch(digest), "Invalid SHA-256")
    destination = cache / digest
    if destination.exists():
        bm.require(
            destination.is_file() and bm.sha(destination) == digest,
            f"Checksum mismatch in cache: {destination}; remove it explicitly",
        )
        return destination
    bm.require(not offline, f"Missing offline input: {url} ({digest})")
    bm.require(url.startswith("https://"), f"Not an HTTPS input: {url}")
    active_backport = bm.default_lsof_backport() if backport is None else backport
    cache.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="download-", dir=cache) as work:
        temporary = Path(work) / "input"
        try:
            snapshot.curl_download(url, temporary)
        except subprocess.CalledProcessError:
            if url == active_backport.url and digest == active_backport.sha256:
                # The browser URL already failed; use only the fixed public API transport.
                snapshot.download_public_asset(
                    Path(active_backport.filename).name, temporary
                )
            else:
                if recover is None or not recover():
                    raise
                bm.require(
                    destination.is_file() and bm.sha(destination) == digest,
                    f"Recovered input checksum mismatch: {destination}",
                )
                return destination
        bm.require(bm.sha(temporary) == digest, f"Checksum mismatch: {url}")
        bm.fsync_file(temporary)
        os.replace(temporary, destination)
        bm.fsync_dir(cache)
    return destination


def source_files(
    cache: Path,
    offline: bool = False,
    recover: Callable[[], bool] | None = None,
    *,
    profile: bm.Profile | None = None,
) -> dict[str, Path]:
    active_profile = bm.default_profile() if profile is None else profile
    base = (
        "https://raw.githubusercontent.com/termux/termux-packages/"
        + active_profile.upstream_commit
    )
    return {
        name: fetch(f"{base}/{name}", digest, cache, offline, recover)
        for name, digest in active_profile.sources.items()
    }


def manifest(lines: list[str] | set[str]) -> bytes:
    return "".join(line + "\n" for line in sorted(lines)).encode()


def canonicalize(source: Path, output: Path, links: list[str]) -> None:
    with (
        zipfile.ZipFile(source) as archive,
        zipfile.ZipFile(output, "w", zipfile.ZIP_DEFLATED, compresslevel=9) as result,
    ):
        bm.require(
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


def _print_report(report: bv.PayloadReport) -> None:
    for line in report.format_lines():
        print(line)


def refresh(args: argparse.Namespace) -> None:
    profile = bm.default_profile()
    sources = source_files(args.cache, profile=profile)
    release_bytes = (args.metadata / "InRelease").read_bytes()
    with tempfile.TemporaryDirectory(dir=args.cache, prefix="authenticate-") as work:
        work_dir = Path(work)
        release = work_dir / "InRelease"
        release.write_bytes(release_bytes)
        release.chmod(0o400)
        stdout = _verify_inrelease_signature(
            work_dir,
            sources["packages/termux-keyring/termux-autobuilds.gpg"],
            release,
        )
        bm.require(
            f"[GNUPG:] VALIDSIG {profile.signer} " in stdout,
            "Unexpected repository signer",
        )
        # gpgv verifies a clear signature but does not extract its plaintext.
        envelope = release_bytes.decode().replace("\r\n", "\n")
        armor, separator, message = envelope.partition("\n\n")
        body, signature, _ = message.partition("\n-----BEGIN PGP SIGNATURE-----\n")
        bm.require(
            armor.startswith("-----BEGIN PGP SIGNED MESSAGE-----\n")
            and separator
            and signature,
            "Invalid InRelease clear-signature envelope",
        )
        text = "\n".join(line.removeprefix("- ") for line in body.splitlines())
        signed = bm.single_record(text, "InRelease")
        bm.required_fields(signed, ("SHA256", "Date"), "InRelease")
        entries = [
            line.split() for line in signed["SHA256"].splitlines() if line.strip()
        ]
        expected: list[tuple[str, int]] = []
        for row in entries:
            if (
                len(row) != 3
                or bm.SHA256_RE.fullmatch(row[0]) is None
                or re.fullmatch(r"[0-9]+", row[1]) is None
            ):
                raise ValueError("Invalid InRelease SHA256 row")
            if row[2] == "main/binary-aarch64/Packages":
                expected.append((row[0], int(row[1])))
        index_bytes = (args.metadata / "Packages").read_bytes()
        index_digest = hashlib.sha256(index_bytes).hexdigest()
        bm.require(
            expected == [(index_digest, len(index_bytes))],
            "Unauthenticated Packages index",
        )
        latest: dict[str, dict[str, str]] = {}
        for record in bm.paragraphs(index_bytes.decode()):
            bm.required_fields(record, bm.REQUIRED_PACKAGE_FIELDS, "Packages index")
            name = record["Package"]
            if name not in latest or bm.version_matches(
                record["Version"], ">>", latest[name]["Version"]
            ):
                latest[name] = record
        packages = bm.closure(list(latest.values()), profile)
        lock = {
            "schema": 1,
            "profile_sha256": bm.sha(bm.HERE / "profile.json"),
            "provenance": {
                "repository": profile.repository,
                "date": signed["Date"],
                "signer": profile.signer,
                "inrelease_sha256": hashlib.sha256(release_bytes).hexdigest(),
                "index_sha256": index_digest,
            },
            "packages": [
                {key: record[key] for key in bm.FIELDS if key in record}
                for record in packages
            ],
        }
        bm.atomic_write(args.lock, (json.dumps(lock, indent=2) + "\n").encode())
        bm.atomic_write(args.lock.with_suffix(".InRelease"), release_bytes)
        print(
            f"Authenticated and locked {len(packages)} packages from {signed['Date']}"
        )


def build(args: argparse.Namespace) -> None:
    profile = bm.default_profile()
    backport = bm.default_lsof_backport()
    lock = bm.load_lock(args.lock, profile)
    if getattr(args, "reuse_verified", False) and args.output.is_file():
        try:
            report = bv.verify(args.output, lock, profile=profile, backport=backport)
            _print_report(report)
            print(f"Reused verified bootstrap sha256={bm.sha(args.output)}")
            return
        except bv.PAYLOAD_ERRORS as error:
            print(
                f"Existing bootstrap failed verification ({error}); rebuilding",
                file=sys.stderr,
            )
    packages = bm.delivered_packages(lock, profile=profile, backport=backport)

    def recover() -> bool:
        return snapshot.restore(
            args.lock,
            bm.HERE / "profile.json",
            args.cache,
            args.cache.parent / "snapshot-archives",
        )

    sources = source_files(args.cache, args.offline, recover, profile=profile)
    files = [
        fetch(
            backport.url
            if r["Package"] == "lsof"
            else profile.repository + "/" + r["Filename"],
            r["SHA256"],
            args.cache,
            args.offline,
            None if r["Package"] == "lsof" else recover,
            backport=backport,
        )
        for r in packages
    ]
    links = bv.check_debs(packages, files)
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
            + "\n\n",
            encoding="utf-8",
        )
        all_index = repo / "dists/stable/main/binary-all/Packages"
        all_index.parent.mkdir(parents=True)
        all_index.write_text("", encoding="utf-8")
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
        _run_upstream_generator(
            work,
            repo,
            (*profile.additional_packages, *profile.supplemental_packages),
            environment,
        )
        canonical = work / "canonical.zip"
        canonicalize(work / "bootstrap-aarch64.zip", canonical, links)
        # Only a newly refreshed package lock lacks the output digest. Never repin a mismatch.
        if lock.archive_sha256 is None:
            report = bv.verify_payload(
                canonical, lock, profile=profile, backport=backport
            )
            _print_report(report)
            updated_lock = replace(lock, archive_sha256=bm.sha(canonical))
            bm.atomic_write(
                args.lock,
                (json.dumps(updated_lock.to_dict(), indent=2) + "\n").encode(),
            )
        else:
            report = bv.verify(canonical, lock, profile=profile, backport=backport)
            _print_report(report)
        bm.fsync_file(canonical)
        os.replace(canonical, args.output)
        bm.fsync_dir(args.output.parent)
    print(
        f"bootstrap sha256={bm.sha(args.output)}; Python={sys.version.split()[0]}; zlib={zlib.ZLIB_RUNTIME_VERSION}"
    )


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    for command in ("refresh", "build", "verify"):
        child = sub.add_parser(command)
        child.add_argument("--lock", type=Path, default=bm.HERE / "bootstrap.lock.json")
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
        report = bv.verify(args.output, bm.load_lock(args.lock))
        _print_report(report)
    elif args.command == "build":
        build(args)
    else:
        refresh(args)


if __name__ == "__main__":
    try:
        main()
    except (*bv.PAYLOAD_ERRORS, subprocess.SubprocessError, tarfile.TarError) as error:
        sys.exit(f"bootstrap: {error}")
