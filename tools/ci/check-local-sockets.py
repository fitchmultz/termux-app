#!/usr/bin/env python3
"""Run production JNI socket code against real Linux sockets with Clang Static Analyzer, ASan/UBSan, and TSan.

Requires a C++23 compiler, Clang Static Analyzer, libc development headers, and
JDK 25 JAVA_HOME JNI headers. The harness supplies JNI values, not an Android VM; full
Android tests/builds remain separate.
"""

from __future__ import annotations

import argparse
import os
import resource
import sys
import tempfile
from pathlib import Path

from native_gate_common import find_executable, run

CLANGXX_CANDIDATES = ("clang++-22", "clang++-21", "clang++-20", "clang++")
CXX_CANDIDATES = (*CLANGXX_CANDIDATES, "g++-15", "g++-14", "g++")

CXX23_FLAGS = [
    "-std=c++23",
    "-Wall",
    "-Wextra",
    "-Werror",
    "-Wshadow",
]


def main() -> int:
    root = Path(__file__).resolve().parents[2]
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--cxx",
        default=os.environ.get("CXX"),
        help=f"host C++23 compiler executable (default: CXX env or {'/'.join(CXX_CANDIDATES)})",
    )
    parser.add_argument(
        "--analyzer",
        default=os.environ.get("CLANGXX"),
        help=f"Clang++ executable for static analysis (default: CLANGXX env or {'/'.join(CLANGXX_CANDIDATES)})",
    )
    parser.add_argument(
        "--source",
        type=Path,
        default=root / "termux-shared/src/main/cpp/local-socket.cpp",
    )
    parser.add_argument("--case", choices=("close", "read"))
    args = parser.parse_args()
    if not sys.platform.startswith("linux"):
        parser.error("this harness uses Linux AF_UNIX sockets")

    compiler = find_executable(args.cxx, CXX_CANDIDATES)
    if compiler is None:
        parser.error(
            f"host C++23 compiler unavailable: {args.cxx or '/'.join(CXX_CANDIDATES)}; "
            "install clang-22 (or g++-15) and libc6-dev in the test container",
        )
    analyzer = find_executable(args.analyzer, CLANGXX_CANDIDATES)
    if analyzer is None:
        parser.error(
            f"Clang++ Static Analyzer unavailable: {args.analyzer or '/'.join(CLANGXX_CANDIDATES)}; "
            "install clang-22 in the test container",
        )

    java_home = os.environ.get("JAVA_HOME")
    if not java_home:
        parser.error("JAVA_HOME must select a JDK 25 installation")
    include = Path(java_home) / "include"
    if not (include / "jni.h").is_file() or not (include / "linux/jni_md.h").is_file():
        parser.error(f"JNI headers missing from JAVA_HOME: {include}")

    harness = root / "termux-shared/src/test/cpp"
    harness_source = harness / "local-socket-test.cpp"
    source = (
        str(args.source.resolve(strict=True)).replace("\\", "\\\\").replace('"', '\\"')
    )
    resource.setrlimit(resource.RLIMIT_CORE, (0, 0))

    common_cppflags = [
        "-I" + str(harness),
        "-I" + str(include),
        "-I" + str(include / "linux"),
        '-DLOCAL_SOCKET_SOURCE="' + source + '"',
    ]
    case_args = [args.case] if args.case else []

    asan_env = dict(
        os.environ,
        ASAN_OPTIONS="detect_leaks=1:halt_on_error=1",
        UBSAN_OPTIONS="halt_on_error=1:print_stacktrace=1",
    )
    tsan_env = dict(
        os.environ,
        TSAN_OPTIONS="halt_on_error=1",
    )

    with tempfile.TemporaryDirectory(prefix="termux-local-sockets-") as temporary:
        work = Path(temporary)
        # 1. Clang Static Analyzer (findings fatal).
        run(
            [
                analyzer,
                *CXX23_FLAGS,
                "-O2",
                "--analyze",
                "-Xanalyzer",
                "-analyzer-output=text",
                "-Xanalyzer",
                "-analyzer-werror",
                *common_cppflags,
                str(harness_source),
                "-o",
                "/dev/null",
            ],
            env=asan_env,
        )

        # 2. Fatal ASan + UBSan build and run.
        asan_binary = str(work / "local-socket-test-asan")
        run(
            [
                compiler,
                *CXX23_FLAGS,
                "-pthread",
                "-g",
                "-O1",
                "-fsanitize=address,undefined",
                "-fno-sanitize-recover=all",
                "-fno-omit-frame-pointer",
                *common_cppflags,
                str(harness_source),
                "-o",
                asan_binary,
            ],
            env=asan_env,
        )
        run([asan_binary, *case_args], env=asan_env, timeout=20)

        # 3. Separate fatal TSan build and run.
        tsan_binary = str(work / "local-socket-test-tsan")
        run(
            [
                compiler,
                *CXX23_FLAGS,
                "-pthread",
                "-g",
                "-O1",
                "-fsanitize=thread",
                "-fno-sanitize-recover=all",
                "-fno-omit-frame-pointer",
                *common_cppflags,
                str(harness_source),
                "-o",
                tsan_binary,
            ],
            env=tsan_env,
        )
        run([tsan_binary, *case_args], env=tsan_env, timeout=20)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
