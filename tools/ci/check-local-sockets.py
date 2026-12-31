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

from native_gate_common import (
    android_analyzer,
    check_codec_fuzzer,
    check_native_sources,
    check_sanitizer_runtime,
    check_static_analyzer,
    find_executable,
    is_clang,
    run,
    sanitizer_env,
)

CLANGXX_CANDIDATES = ("clang++-23", "clang++-22", "clang++-21", "clang++-20", "clang++")
CXX_CANDIDATES = (*CLANGXX_CANDIDATES, "g++-16", "g++-15", "g++-14", "g++")

CXX23_FLAGS = [
    "-std=c++23",
    "-fno-exceptions",
    "-fno-rtti",
    "-Wall",
    "-Wextra",
    "-Werror",
    "-Wshadow",
    "-Wconversion",
    "-Wsign-conversion",
    "-Wundef",
    "-Wpedantic",
    "-Wswitch-enum",
    "-Wformat=2",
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
    source = args.source.resolve(strict=True)
    literal = str(source).replace("\\", "\\\\").replace('"', '\\"')
    core = root / "termux-shared/src/main/cpp/local-socket-core.cpp"
    resource.setrlimit(resource.RLIMIT_CORE, (0, 0))

    common_cppflags = [
        "-I" + str(core.parent),
        "-I" + str(harness),
        "-I" + str(include),
        "-I" + str(include / "linux"),
        '-DLOCAL_SOCKET_SOURCE="' + literal + '"',
    ]
    case_args = [args.case] if args.case else []

    base = [compiler, *CXX23_FLAGS, "-pthread"]
    sanitized = [
        *base,
        "-g",
        "-O1",
        "-fno-sanitize-recover=all",
        "-fno-omit-frame-pointer",
    ]
    # vptr instrumentation requires RTTI; the bridge deliberately builds with -fno-rtti.
    asan_build = [
        *sanitized,
        "-D_GLIBCXX_ASSERTIONS",
        "-fsanitize=address,undefined,float-divide-by-zero",
    ]
    function_sanitizer = is_clang(compiler)
    if function_sanitizer:
        asan_build.append("-fsanitize=function")
    asan_env = sanitizer_env()
    tsan_build = [*sanitized, "-fsanitize=thread"]
    tsan_env = sanitizer_env(thread=True)

    check_native_sources(
        [*base, *common_cppflags],
        (core, source, harness_source),
        (
            core.with_suffix(".h"),
            harness / "android/log.h",
            harness / "local-socket-test-fixture.h",
        ),
        language="c++",
        env=asan_env,
    )
    check_static_analyzer(
        [analyzer, *CXX23_FLAGS, "-pthread", *common_cppflags],
        (core, source, harness_source),
        env=asan_env,
    )
    if ndk := android_analyzer("c++", asan_env):
        check_native_sources(
            [*ndk, *CXX23_FLAGS],
            (core, source),
            (core.with_suffix(".h"),),
            language="c++",
            env=asan_env,
        )
        check_static_analyzer([*ndk, *CXX23_FLAGS], (core, source), env=asan_env)

    with tempfile.TemporaryDirectory(prefix="termux-local-sockets-") as temporary:
        work = Path(temporary)
        # Prove each sanitizer fails on its own fault before testing socket code.
        check_sanitizer_runtime(
            asan_build, work, language="c++", env=asan_env, function=function_sanitizer
        )
        check_sanitizer_runtime(
            tsan_build, work, language="c++", env=tsan_env, thread=True
        )

        # 2. Fatal ASan + LSan + UBSan build and run.
        asan_binary = str(work / "local-socket-test-asan")
        run(
            [
                *asan_build,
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
                *tsan_build,
                *common_cppflags,
                str(harness_source),
                "-o",
                tsan_binary,
            ],
            env=tsan_env,
        )
        run([tsan_binary, *case_args], env=tsan_env, timeout=20)

        # 4. Exercise always-active CHECK assertions in a release-mode build.
        opt_binary = str(work / "local-socket-test-o2")
        run(
            [
                *base,
                "-O2",
                "-DNDEBUG",
                *common_cppflags,
                str(harness_source),
                "-o",
                opt_binary,
            ],
            env=asan_env,
        )
        run([opt_binary, *case_args], env=asan_env, timeout=20)

        check_codec_fuzzer(
            [analyzer, *CXX23_FLAGS, "-pthread", *common_cppflags],
            harness_source,
            work,
            env=asan_env,
        )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
