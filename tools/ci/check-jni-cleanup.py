#!/usr/bin/env python3
"""Compile/run included-source JNI fault tests on the Linux CI host, not Android.

Requires a host C23 compiler, Clang Static Analyzer, libc development headers,
and JDK 25 JAVA_HOME. The actual termux.c is included by jni_cleanup_harness_test.c,
with fake JNI callbacks, tracked allocators, and PTM/fork stubs. It never starts
a terminal subprocess. A separate full NDK build remains required; this is not an
ART or socket test.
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

CLANG_CANDIDATES = ("clang-23", "clang-22", "clang-21", "clang-20", "clang")
CC_CANDIDATES = (*CLANG_CANDIDATES, "gcc-16", "gcc-15", "gcc-14", "gcc")

C23_FLAGS = [
    "-std=c23",
    "-Wall",
    "-Wextra",
    "-Werror",
    "-Wpedantic",
    "-Wmissing-prototypes",
    "-Wundef",
    "-Wswitch-enum",
    "-Wformat=2",
    "-Wconversion",
    "-Wsign-conversion",
    "-Wshadow",
]


def main() -> int:
    root = Path(__file__).resolve().parents[2]
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--cc",
        default=os.environ.get("CC"),
        help=f"host C23 compiler executable (default: CC env or {'/'.join(CC_CANDIDATES)})",
    )
    parser.add_argument(
        "--analyzer",
        default=os.environ.get("CLANG"),
        help=f"Clang executable for static analysis (default: CLANG env or {'/'.join(CLANG_CANDIDATES)})",
    )
    parser.add_argument(
        "--source",
        type=Path,
        default=root / "terminal-emulator/src/main/jni/termux.c",
        help="termux.c path to include under identical strict C23 flags",
    )
    parser.add_argument(
        "--case",
        help="run one named harness case, plus the pending-exception helper",
    )
    parser.add_argument(
        "--sanitizers",
        choices=("require",),
        default="require",
        help="fatal ASan/UBSan checks are mandatory and fail closed",
    )
    args = parser.parse_args()
    if not sys.platform.startswith("linux"):
        parser.error(
            "this CI harness requires a Linux host (not an Android binary or emulator)"
        )
    compiler = find_executable(args.cc, CC_CANDIDATES)
    if compiler is None:
        parser.error(
            f"host C23 compiler unavailable: {args.cc or '/'.join(CC_CANDIDATES)}; "
            "install clang-22 (or gcc-15) and libc6-dev in the test container",
        )
    analyzer = find_executable(args.analyzer, CLANG_CANDIDATES)
    if analyzer is None:
        parser.error(
            f"Clang Static Analyzer unavailable: {args.analyzer or '/'.join(CLANG_CANDIDATES)}; "
            "install clang-22 in the test container",
        )
    java_home = os.environ.get("JAVA_HOME")
    if not java_home:
        parser.error("JAVA_HOME must select a JDK 25 installation")
    include = Path(java_home) / "include"
    if not (include / "jni.h").is_file() or not (include / "linux/jni_md.h").is_file():
        parser.error(f"JNI headers missing from JAVA_HOME: {include}")

    source = args.source.resolve(strict=True)
    jni_dir = root / "terminal-emulator/src/main/jni"
    log_header = root / "termux-shared/src/test/cpp/android/log.h"
    fixture_header = root / "tools/ci/jni_cleanup_fixture_test.h"
    harness = root / "tools/ci/jni_cleanup_harness_test.c"
    resource.setrlimit(resource.RLIMIT_CORE, (0, 0))
    env = sanitizer_env()
    base = [compiler, *C23_FLAGS, "-g", "-O1"]
    optimized = [compiler, *C23_FLAGS, "-O2", "-DNDEBUG", "-DCOMPAT_C23_FORCE_FALLBACK"]
    sanitizer_flags = [
        "-fsanitize=address,undefined,float-divide-by-zero",
        "-fno-sanitize-recover=all",
        "-fno-omit-frame-pointer",
    ]
    function_sanitizer = is_clang(compiler)
    if function_sanitizer:
        sanitizer_flags.append("-fsanitize=function")

    literal = str(source).replace("\\", "\\\\").replace('"', '\\"')
    common_cppflags = [
        "-I" + str(jni_dir),
        "-I" + str(include),
        "-I" + str(include / "linux"),
        '-DTERMUX_JNI_SOURCE="' + literal + '"',
    ]

    check_native_sources(
        [compiler, *C23_FLAGS, *common_cppflags],
        (source, harness),
        (
            jni_dir / "termux_jni.h",
            jni_dir / "compat_c23.h",
            log_header,
            fixture_header,
        ),
        language="c",
        env=env,
        fallback=True,
    )
    check_static_analyzer(
        [analyzer, *C23_FLAGS, *common_cppflags], (source, harness), env=env
    )
    if ndk := android_analyzer("c", env):
        check_native_sources(
            [*ndk, *C23_FLAGS],
            (source,),
            (jni_dir / "termux_jni.h", jni_dir / "compat_c23.h"),
            language="c",
            env=env,
            fallback=True,
        )
        check_static_analyzer([*ndk, *C23_FLAGS], (source,), env=env)

    with tempfile.TemporaryDirectory(prefix="termux-jni-cleanup-") as temporary:
        work = Path(temporary)
        asan_build = [*base, *sanitizer_flags]
        check_sanitizer_runtime(
            asan_build,
            work,
            language="c",
            env=env,
            function=function_sanitizer,
        )
        check_codec_fuzzer(
            [analyzer, *C23_FLAGS, *common_cppflags], harness, work, env=env
        )

        binary = work / "jni-cleanup-harness"
        run(
            [
                *asan_build,
                *common_cppflags,
                str(harness),
                "-o",
                str(binary),
            ],
            env=env,
        )
        run([str(binary), *([args.case] if args.case else [])], env=env, timeout=20)

        opt_binary = work / "jni-cleanup-harness-o2"
        run(
            [
                *optimized,
                *common_cppflags,
                str(harness),
                "-o",
                str(opt_binary),
            ],
            env=env,
        )
        run([str(opt_binary), *([args.case] if args.case else [])], env=env, timeout=20)
    sys.stdout.write(
        "JNI fault harness passed: C23, Clang Static Analyzer, fatal ASan/UBSan, and -O2/-DNDEBUG.\n",
    )
    sys.stdout.flush()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
