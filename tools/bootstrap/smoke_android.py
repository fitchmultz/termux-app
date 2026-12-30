#!/usr/bin/env python3
"""Opt-in Android ARM64 command smoke checks in a NEW private extraction, never $PREFIX."""

from __future__ import annotations

import argparse
import os
import platform
import subprocess
import sys
import zipfile
from pathlib import Path

import bootstrap_metadata as bm
import bootstrap_verify as bv


def run_smoke_checks(archive_path: Path, work_dir: Path) -> None:
    bm.require(
        platform.machine() == "aarch64" and Path("/system/bin/linker64").exists(),
        "Requires Android ARM64",
    )
    work = work_dir.resolve()
    live_prefix = Path(bm.PREFIX)
    bm.require(
        work != live_prefix and live_prefix not in work.parents and not work.exists(),
        "Use a NEW directory outside the live prefix",
    )
    bv.verify(archive_path, bm.load_lock(bm.HERE / "bootstrap.lock.json"))
    work.mkdir(parents=True)
    prefix = work / "usr"
    with zipfile.ZipFile(archive_path) as archive:
        archive.extractall(prefix)
        executables = set(archive.read("EXECUTABLES.txt").decode().splitlines())
        for name in executables:
            (prefix / name).chmod(0o700)
        for entry in archive.infolist():
            if not entry.is_dir() and entry.filename not in executables:
                bm.require(
                    not os.access(prefix / entry.filename, os.X_OK),
                    f"Unexpected execute permission: {entry.filename}",
                )
        for line in archive.read("SYMLINKS.txt").decode().splitlines():
            target, name = line.split("←")
            destination = prefix / name.removeprefix("./")
            destination.parent.mkdir(parents=True, exist_ok=True)
            if target.startswith(bm.PREFIX):
                target = str(prefix / target[len(bm.PREFIX) :])
            os.symlink(target, destination)
    for directory in ("home", "tmp"):
        (work / directory).mkdir()
    environment = {
        "HOME": str(work / "home"),
        "TMPDIR": str(work / "tmp"),
        "PATH": "/system/bin",
        "LD_LIBRARY_PATH": str(prefix / "lib"),
        "LANG": "C.UTF-8",
        "GIT_CONFIG_NOSYSTEM": "1",
        "GIT_TEMPLATE_DIR": str(prefix / "share/git-core/templates"),
    }
    live_status = Path(bm.PREFIX) / "var/lib/dpkg/status"
    before = bm.sha(live_status)

    def run(
        name: str, *arguments: object, stdin: str | None = None, expected: int = 0
    ) -> str:
        command = [
            "/system/bin/linker64",
            str(prefix / "bin" / name),
            *map(str, arguments),
        ]
        result = subprocess.run(  # noqa: S603 -- runs verified extracted ARM64 binary via /system/bin/linker64
            command,
            check=False,
            env=environment,
            cwd=work,
            input=stdin,
            capture_output=True,
            text=True,
        )
        text = result.stdout + result.stderr
        print(
            f"{name} {' '.join(map(str, arguments))}: exit={result.returncode}; {text.splitlines()[:2]}"
        )
        bm.require(result.returncode == expected, text)
        return text

    for name, arguments in (
        ("git", ["--version"]),
        ("ssh", ["-V"]),
        ("tmux", ["-V"]),
        ("jq", ["--version"]),
        ("rg", ["--version"]),
        ("fd", ["--version"]),
        ("fzf", ["--version"]),
        ("rsync", ["--version"]),
        ("tree", ["--version"]),
        ("zip", ["-v"]),
        ("wget", ["--version"]),
        ("zsh", ["--version"]),
        ("lsd", ["--version"]),
        ("bat", ["--version"]),
        ("delta", ["--version"]),
        ("direnv", ["version"]),
        ("git-lfs", ["version"]),
    ):
        run(name, *arguments)
    run("sftp", "-h", expected=1)
    run("scp", "-h", expected=1)
    run("git", "init", "-q", work / "repository")
    bm.require(
        (work / "repository/.git/config").is_file(),
        "git init did not create a repository",
    )
    hooks = list((work / "repository/.git/hooks").glob("*.sample"))
    bm.require(
        hooks and all(os.access(hook, os.X_OK) for hook in hooks),
        "Generated Git hook samples lost execute permission",
    )
    for service in ("sshd", "ssh-agent"):
        bm.require(
            os.access(prefix / f"var/service/{service}/run", os.X_OK)
            and (prefix / f"var/service/{service}/down").is_file(),
            f"Service delivery/disabled state broken: {service}",
        )
    print(
        f"Verified {len(hooks)} generated Git hook samples executable; service scripts executable but disabled"
    )
    bm.require(
        run("jq", "-r", ".answer", stdin='{"answer":42}\n').strip() == "42",
        "jq processing failed",
    )
    (work / "evidence.txt").write_text("default-tools-offline\n", encoding="utf-8")
    bm.require(
        "default-tools-offline"
        in run("rg", "default-tools-offline", work / "evidence.txt"),
        "rg search failed",
    )
    bm.require(
        "evidence.txt" in run("fd", "--no-ignore", "evidence", work), "fd search failed"
    )
    bm.require(
        run("fzf", "--filter", "offline", stdin="online\noffline\n").strip()
        == "offline",
        "fzf filter failed",
    )
    run("rsync", work / "evidence.txt", work / "copy.txt")
    bm.require(
        (work / "copy.txt").read_text(encoding="utf-8") == "default-tools-offline\n",
        "rsync copy failed",
    )
    run("zip", "-q", "-j", work / "evidence.zip", work / "evidence.txt")
    with zipfile.ZipFile(work / "evidence.zip") as archive:
        bm.require(
            archive.read("evidence.txt") == b"default-tools-offline\n",
            "zip content differs",
        )
    with (work / "evidence.txt").open(encoding="utf-8") as marker:
        bm.require(
            f"n{marker.name}\n" in run("lsof", "-n", "-P", "-Fn"),
            "lsof did not report the open marker while scanning processes",
        )
    bm.require(
        bm.sha(live_status) == before, "Live dpkg status changed during smoke checks"
    )
    print(
        "PASS: extracted-payload native commands + local operations; no network/postinst/service execution; live dpkg status unchanged"
    )


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path, help="Path to bootstrap-aarch64.zip")
    parser.add_argument(
        "--work",
        type=Path,
        required=True,
        help="New build-private directory; must not exist",
    )
    args = parser.parse_args(argv)
    try:
        run_smoke_checks(args.archive, args.work)
    except (*bv.PAYLOAD_ERRORS, subprocess.SubprocessError) as error:
        print(f"smoke_android: {error}", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
