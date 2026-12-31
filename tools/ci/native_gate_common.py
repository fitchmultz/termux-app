"""Compiler, source policy, analyzer, and sanitizer checks shared by native CI gates."""

from __future__ import annotations

import os
import platform
import re
import shlex
import shutil
import subprocess
import sys
from itertools import pairwise
from pathlib import Path

ASAN_PROBE = """\
#include <limits.h>
#include <stdlib.h>
#include <string.h>

static void no_argument(void) {}

int main(int argc, char **argv) {
    if (argc == 1) return 0;
    if (argv[1][0] == 'u') {
        int *p = (int *)malloc(sizeof(*p));
        if (p == nullptr) return 0;
        void (*volatile release)(void *) = free;
        release(p);
        *(volatile int *)p = 1;
    } else if (argv[1][0] == 'l') {
        volatile char *p = (char *)malloc(32);
        if (p == nullptr) return 0;
        *p = 1;
    } else if (argv[1][0] == 'f') {
        volatile double zero = 0.0;
        volatile double quotient = 1.0 / zero;
        (void)quotient;
    } else if (argv[1][0] == 'c') {
        void (*target)(void) = no_argument;
        void (*mismatched)(int);
        static_assert(sizeof(target) == sizeof(mismatched));
        memcpy(&mismatched, &target, sizeof(mismatched));
        void (*volatile call)(int) = mismatched;
        call(1);
    } else {
        volatile int max = INT_MAX;
        volatile int overflow = max + 1;
        (void)overflow;
    }
    return 0;
}
"""

TSAN_PROBE = """\
#include <pthread.h>

// Keep the handshake out of the raced value's TSan shadow cell.
alignas(64) static volatile int shared;
alignas(64) static int writer_done;
alignas(64) static int reader_done;

static void *write_shared(void *arg) {
    (void)arg;
    shared = 1;
    __atomic_store_n(&writer_done, 1, __ATOMIC_RELAXED);
    while (__atomic_load_n(&reader_done, __ATOMIC_RELAXED) == 0) {}
    return nullptr;
}

int main(int argc, char **argv) {
    (void)argv;
    if (argc == 1) return 0;
    pthread_t writer;
    if (pthread_create(&writer, nullptr, write_shared, nullptr) != 0) return 0;
    // Keep both threads alive during the race, without a happens-before edge.
    while (__atomic_load_n(&writer_done, __ATOMIC_RELAXED) == 0) {}
    (void)shared;
    __atomic_store_n(&reader_done, 1, __ATOMIC_RELAXED);
    return pthread_join(writer, nullptr);
}
"""

_C_TOKENS = re.compile(
    r'//[^\n]*|/\*[\s\S]*?\*/|R"(?P<raw>[^\s()\\]{0,16})\([\s\S]*?\)(?P=raw)"|'
    r'"(?:\\[\s\S]|[^"\\])*"|\b\d[\w\']*|\'(?:\\[\s\S]|[^\'\\])*\'|[A-Za-z_]\w*|\S',
)
_BANNED_CALLS = {
    "alloca",
    "__builtin_alloca",
    "__builtin_alloca_with_align",
    "gets",
    "strcpy",
    "strcat",
    "sprintf",
    "vsprintf",
    "strerror",
}
_SCANF_FORMAT_ARGS = {
    "scanf": 0,
    "vscanf": 0,
    "fscanf": 1,
    "sscanf": 1,
    "vfscanf": 1,
    "vsscanf": 1,
}
_SCANF_CONVERSIONS = re.compile(
    r"%%|%(?:[0-9]+\$)?(?P<discard>\*)?(?P<width>[0-9]+)?(?P<allocate>m)?"
    r"(?:hh|ll|[hljztL])?(?P<conversion>\[\^?\]?[^]]*\]|[a-zA-Z])",
)
_C_ESCAPE = re.compile(r"\\(?:[0-7]{1,3}|x[0-9a-fA-F]+|.)")


def find_executable(explicit: str | None, candidates: tuple[str, ...]) -> str | None:
    if explicit:
        return shutil.which(explicit)
    for name in candidates:
        resolved = shutil.which(name)
        if resolved is not None:
            return resolved
    return None


def is_clang(compiler: str) -> bool:
    result = run(
        [compiler, "-E", "-x", "c", "-"],
        stdin="#ifdef __clang__\ntermux_clang\n#endif\n",
        timeout=15,
        capture=True,
    )
    return "termux_clang" in result.stdout.splitlines()


def sanitizer_env(*, thread: bool = False) -> dict[str, str]:
    env = os.environ.copy()
    for name in ("ASAN", "LSAN", "UBSAN", "TSAN", "MSAN", "HWASAN"):
        env.pop(f"{name}_OPTIONS", None)
    if thread:
        env["TSAN_OPTIONS"] = "halt_on_error=1"
    else:
        env.update(
            ASAN_OPTIONS="detect_leaks=1:halt_on_error=1:detect_stack_use_after_return=1:strict_string_checks=1",
            LSAN_OPTIONS="detect_leaks=1:exitcode=1:halt_on_error=1",
            UBSAN_OPTIONS="halt_on_error=1:print_stacktrace=1",
        )
    return env


def run(
    command: list[str],
    *,
    env: dict[str, str] | None = None,
    timeout: int = 90,
    check: bool = True,
    capture: bool = False,
    stdin: str | None = None,
) -> subprocess.CompletedProcess[str]:
    sys.stdout.write("+ " + shlex.join(command) + "\n")
    sys.stdout.flush()
    return subprocess.run(  # noqa: S603 -- validated compiler/harness argv
        command,
        env=env,
        check=check,
        timeout=timeout,
        capture_output=capture,
        input=stdin,
        text=True,
    )


def check_sanitizer_runtime(
    build: list[str],
    work: Path,
    *,
    language: str,
    env: dict[str, str],
    thread: bool = False,
    function: bool = False,
) -> None:
    name = "tsan-probe" if thread else "asan-ubsan-probe"
    source = work / (name + ".c")
    binary = work / name
    source.write_text(TSAN_PROBE if thread else ASAN_PROBE, encoding="utf-8")
    run([*build, "-x", language, str(source), "-o", str(binary)], env=env)
    # Failing even without an injected fault means the runtime is unusable.
    run([str(binary)], env=env, timeout=20)
    faults = (
        (("race", "ThreadSanitizer: data race"),)
        if thread
        else (
            ("uaf", "AddressSanitizer: heap-use-after-free"),
            ("leak", "LeakSanitizer: detected memory leaks"),
            ("overflow", "runtime error: signed integer overflow"),
            ("float-divide-by-zero", "runtime error: division by zero"),
        )
    )
    if function:
        faults = (*faults, ("call", "through pointer to incorrect function type"))
    for fault, diagnostic in faults:
        result = run(
            [str(binary), fault], env=env, timeout=20, check=False, capture=True
        )
        if result.returncode == 0 or diagnostic not in result.stderr:
            sys.exit(
                f"{name}: expected fatal {fault} (status {result.returncode}); "
                f"diagnostic: {diagnostic}\n{result.stdout}{result.stderr}",
            )


def _decode_c_escape(match: re.Match[str]) -> str:
    value = match[0][1:]
    if value.startswith("x") and len(value) > 1:
        return chr(int(value[1:], 16) & 0xFF)
    if value[0] in "01234567":
        return chr(int(value, 8) & 0xFF)
    return value


def _has_unbounded_scanf(tokens: list[str], open_paren: int, format_arg: int) -> bool:
    depth = 0
    arg = 0
    literal: list[str] = []
    for item in tokens[open_paren + 1 :]:
        if item in (")", ",") and depth == 0:
            if arg == format_arg or item == ")":
                break
            arg += 1
        elif item == "(":
            depth += 1
        elif item == ")":
            depth -= 1
        elif arg == format_arg and item.startswith('"'):
            literal.append(_C_ESCAPE.sub(_decode_c_escape, item[1:-1]))
        elif arg == format_arg and item.startswith('R"'):
            literal.append(item.partition("(")[2].rpartition(")")[0])
    format_string = "".join(literal).partition("\0")[0]
    return any(
        spec["conversion"] is not None
        and spec["conversion"].startswith(("s", "S", "["))
        and not (spec["width"] or spec["discard"] or spec["allocate"])
        for spec in _SCANF_CONVERSIONS.finditer(format_string)
    )


def _check_source_calls(path: Path) -> None:
    source = path.read_text(encoding="utf-8").replace("\\\n", "")
    matches = [
        match
        for match in _C_TOKENS.finditer(source)
        if not match[0].startswith(("//", "/*"))
    ]
    tokens = [match[0] for match in matches]
    for index, (name, following) in enumerate(pairwise(tokens)):
        if following != "(":
            continue
        format_arg = _SCANF_FORMAT_ARGS.get(name)
        if name in _BANNED_CALLS or (
            format_arg is not None
            and _has_unbounded_scanf(tokens, index + 1, format_arg)
        ):
            line = source.count("\n", 0, matches[index].start()) + 1
            sys.exit(f"{path}:{line}: prohibited or unbounded call to {name}")


def check_native_sources(
    build: list[str],
    sources: tuple[Path, ...],
    headers: tuple[Path, ...],
    *,
    language: str,
    env: dict[str, str],
    fallback: bool = False,
) -> None:
    for path in (*sources, *headers):
        _check_source_calls(path)
    release = ("-O2", "-DNDEBUG")
    modes = (
        ((), release, (*release, "-DCOMPAT_C23_FORCE_FALLBACK"))
        if fallback
        else ((), release)
    )
    for mode in modes:
        # None of these TUs use legitimately variable-bound parameter types.
        syntax = [*build, *mode, "-Werror=vla", "-Werror=alloca", "-fsyntax-only"]
        for source in sources:
            run([*syntax, str(source)], env=env)
        for header in headers:
            stdin = "static_assert(1);\n"
            run(
                [*syntax, "-x", language, "-include", str(header), "-"],
                env=env,
                stdin=stdin,
            )


def check_static_analyzer(
    build: list[str],
    sources: tuple[Path, ...],
    *,
    env: dict[str, str],
) -> None:
    for source in sources:
        release = [*build, "-O2", "-DNDEBUG"]
        run([*release, "-c", str(source), "-o", "/dev/null"], env=env)
        run(
            [
                *release,
                "-Werror=fortify-source",
                "--analyze",
                "-Xanalyzer",
                "-analyzer-output=text",
                "-Xanalyzer",
                "-analyzer-werror",
                str(source),
                "-o",
                "/dev/null",
            ],
            env=env,
        )


def check_codec_fuzzer(
    build: list[str], source: Path, work: Path, *, env: dict[str, str]
) -> None:
    binary = work / "jni-utf-codec"
    run(
        [
            *build,
            "-g",
            "-O1",
            "-DTERMUX_FUZZ_CODEC",
            "-Dmain=termux_native_smoke_main",
            "-Werror=vla",
            "-Werror=alloca",
            "-fsanitize=fuzzer,address,undefined,float-divide-by-zero,function",
            "-fno-sanitize-recover=all",
            "-fno-omit-frame-pointer",
            str(source),
            "-o",
            str(binary),
        ],
        env=env,
    )
    run(
        [str(binary), "-runs=4000", "-max_len=4096", f"-artifact_prefix={work}/"],
        env=env,
        timeout=20,
    )


def android_analyzer(language: str, env: dict[str, str]) -> list[str] | None:
    ndk_home = env.get("ANDROID_NDK_HOME")
    sdk_home = env.get("ANDROID_HOME")
    if ndk_home:
        candidates = [Path(ndk_home)]
    elif sdk_home:
        sdk = Path(sdk_home)
        versions = [
            path
            for path in (sdk / "ndk").glob("*")
            if re.fullmatch(r"\d+(\.\d+)*", path.name)
        ]
        candidates = [
            *sorted(
                versions,
                key=lambda path: tuple(map(int, path.name.split("."))),
                reverse=True,
            ),
            sdk / "ndk-bundle",
        ]
    else:
        return None

    if sys.platform == "darwin":
        host = "darwin-x86_64"
    elif sys.platform.startswith("linux") and platform.machine() in {"x86_64", "amd64"}:
        host = "linux-x86_64"
    else:
        return None
    for ndk in candidates:
        toolchain = ndk / "toolchains/llvm/prebuilt" / host
        compiler = toolchain / "bin" / ("clang" if language == "c" else "clang++")
        sysroot = toolchain / "sysroot"
        if compiler.is_file() and sysroot.is_dir():
            return [
                str(compiler),
                "--target=aarch64-linux-android28",
                f"--sysroot={sysroot}",
            ]
    if ndk_home:
        sys.exit(
            f"Android NDK compiler and sysroot unavailable in ANDROID_NDK_HOME: {ndk_home}"
        )
    return None
