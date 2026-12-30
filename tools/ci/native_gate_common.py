"""Shared host toolchain lookup and command execution helpers for Linux native CI gates."""

from __future__ import annotations

import os
import shlex
import shutil
import subprocess
import sys
from pathlib import Path

ASAN_PROBE = """\
#include <limits.h>
#include <stdlib.h>

int main(int argc, char **argv) {
    if (argc == 1) return 0;
    if (argv[1][0] == 'u') {
        int *p = (int *)malloc(sizeof(*p));
        if (p == NULL) return 0;
        void (*volatile release)(void *) = free;
        release(p);
        *(volatile int *)p = 1;
    } else if (argv[1][0] == 'l') {
        volatile char *p = (char *)malloc(32);
        if (p == NULL) return 0;
        *p = 1;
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
    return NULL;
}

int main(int argc, char **argv) {
    (void)argv;
    if (argc == 1) return 0;
    pthread_t writer;
    if (pthread_create(&writer, NULL, write_shared, NULL) != 0) return 0;
    // Keep both threads alive during the race, without a happens-before edge.
    while (__atomic_load_n(&writer_done, __ATOMIC_RELAXED) == 0) {}
    (void)shared;
    __atomic_store_n(&reader_done, 1, __ATOMIC_RELAXED);
    return pthread_join(writer, NULL);
}
"""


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
        [compiler, "-E", "-x", "c", "-"],
        input="#ifdef __clang__\ntermux_clang\n#endif\n",
        check=True,
        timeout=15,
        capture_output=True,
        text=True,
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


def run(command: list[str], *, env: dict[str, str], timeout: int = 90) -> None:
    sys.stdout.write("+ " + shlex.join(command) + "\n")
    sys.stdout.flush()
    subprocess.run(command, env=env, check=True, timeout=timeout)


def check_sanitizer_runtime(
    build: list[str],
    work: Path,
    *,
    language: str,
    env: dict[str, str],
    thread: bool = False,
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
        )
    )
    for fault, diagnostic in faults:
        command = [str(binary), fault]
        print("+ " + shlex.join(command), flush=True)
        result = subprocess.run(
            command, env=env, check=False, capture_output=True, text=True, timeout=20
        )
        if result.returncode == 0 or diagnostic not in result.stderr:
            sys.exit(
                f"{name}: expected fatal {fault} (status {result.returncode}); "
                f"diagnostic: {diagnostic}\n{result.stdout}{result.stderr}"
            )
