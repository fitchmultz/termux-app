#!/usr/bin/env python3
"""Compile/run included-source JNI fault tests on the Linux CI host, not Android.

Requires a host C23 compiler, Clang Static Analyzer, libc development headers,
and JDK 25 JAVA_HOME. The actual termux.c is included by jni_cleanup_harness.c,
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

from native_gate_common import find_executable, is_clang, run

CLANG_CANDIDATES = ("clang-22", "clang-21", "clang-20", "clang")
CC_CANDIDATES = (*CLANG_CANDIDATES, "gcc-15", "gcc-14", "gcc")

C23_FLAGS = [
    "-std=c23",
    "-Wall",
    "-Wextra",
    "-Werror",
    "-Wpedantic",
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
    harness = root / "tools/ci/jni_cleanup_harness.c"
    resource.setrlimit(resource.RLIMIT_CORE, (0, 0))
    env = dict(
        os.environ,
        ASAN_OPTIONS="detect_leaks=1:halt_on_error=1",
        UBSAN_OPTIONS="halt_on_error=1:print_stacktrace=1",
    )
    base = [compiler, *C23_FLAGS, "-g", "-O1"]
    optimized = [compiler, *C23_FLAGS, "-O2", "-DNDEBUG"]
    sanitizer_flags = [
        "-fsanitize=address,undefined",
        "-fno-sanitize-recover=all",
        "-fno-omit-frame-pointer",
    ]
    if is_clang(compiler):
        sanitizer_flags.append("-fsanitize=function")

    literal = str(source).replace("\\", "\\\\").replace('"', '\\"')
    common_cppflags = [
        "-I" + str(include),
        "-I" + str(include / "linux"),
        '-DTERMUX_JNI_SOURCE="' + literal + '"',
    ]

    with tempfile.TemporaryDirectory(prefix="termux-jni-cleanup-") as temporary:
        work = Path(temporary)
        # Clang Static Analyzer must pass with findings fatal before runtime checks.
        run(
            [
                analyzer,
                *C23_FLAGS,
                "-O2",
                "-DNDEBUG",
                "--analyze",
                "-Xanalyzer",
                "-analyzer-output=text",
                "-Xanalyzer",
                "-analyzer-werror",
                *common_cppflags,
                str(harness),
                "-o",
                "/dev/null",
            ],
            env=env,
        )

        # Fail closed if host ASan/UBSan runtime cannot execute even a trivial probe.
        probe_source = work / "sanitizer-probe.c"
        probe_binary = work / "sanitizer-probe"
        probe_source.write_text("int main(void) { return 0; }\n", encoding="utf-8")
        run(
            [*base, *sanitizer_flags, str(probe_source), "-o", str(probe_binary)],
            env=env,
        )
        run([str(probe_binary)], env=env, timeout=20)
        print("ASan/UBSan enabled (fatal, fail-closed)", flush=True)

        binary = work / "jni-cleanup-harness"
        run(
            [
                *base,
                *sanitizer_flags,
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
    print(
        "Included-source JNI fault harness passed (C23 + Clang Static Analyzer + fatal ASan/UBSan + -O2 runtime). "
        "Full NDK, ART, process-lifecycle, and real-socket integration remain separate gates.",
        flush=True,
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
