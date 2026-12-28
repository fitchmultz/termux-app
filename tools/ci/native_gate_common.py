"""Shared host toolchain lookup and command execution helpers for Linux native CI gates."""

from __future__ import annotations

import shlex
import shutil
import subprocess
import sys


def find_executable(explicit: str | None, candidates: tuple[str, ...]) -> str | None:
    if explicit:
        return shutil.which(explicit)
    for name in candidates:
        resolved = shutil.which(name)
        if resolved is not None:
            return resolved
    return None


def is_clang(compiler: str) -> bool:
    result = subprocess.run(
        [compiler, "--version"],
        check=False,
        capture_output=True,
        text=True,
    )
    return "clang" in (result.stdout + result.stderr).lower()


def run(command: list[str], *, env: dict[str, str], timeout: int = 90) -> None:
    sys.stdout.write("+ " + shlex.join(command) + "\n")
    sys.stdout.flush()
    subprocess.run(command, env=env, check=True, timeout=timeout)
