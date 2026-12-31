"""Host regressions for native C/C++ compiler detection and sanitizer gates."""

from __future__ import annotations

import os
import shlex
import shutil
import subprocess
import sys
import unittest
from unittest.mock import patch

from ci_test_support import CI, HostTest
from native_gate_common import (
    check_sanitizer_runtime,
    find_executable,
    is_clang,
    sanitizer_env,
)

CLANG_CANDIDATES = ("clang-23", "clang-22", "clang-21", "clang-20", "clang")


class NativeGateTest(HostTest):
    def test_ambient_sanitizer_settings_do_not_disable_checks(self) -> None:
        with patch.dict(
            os.environ,
            ASAN_OPTIONS="detect_stack_use_after_return=0",
            LSAN_OPTIONS="detect_leaks=0",
            UBSAN_OPTIONS="halt_on_error=0",
            TSAN_OPTIONS="halt_on_error=0",
        ):
            asan = sanitizer_env()
            tsan = sanitizer_env(thread=True)
        asan_opts = set(asan["ASAN_OPTIONS"].split(":"))
        lsan_opts = set(asan["LSAN_OPTIONS"].split(":"))
        ubsan_opts = set(asan["UBSAN_OPTIONS"].split(":"))
        tsan_opts = set(tsan["TSAN_OPTIONS"].split(":"))
        self.assertTrue(
            {
                "detect_stack_use_after_return=1",
                "strict_string_checks=1",
                "halt_on_error=1",
            }
            <= asan_opts
        )
        self.assertTrue(
            {"detect_leaks=1", "exitcode=1", "halt_on_error=1"} <= lsan_opts
        )
        self.assertIn("halt_on_error=1", ubsan_opts)
        self.assertIn("halt_on_error=1", tsan_opts)
        for opts in (asan_opts, lsan_opts, ubsan_opts, tsan_opts):
            self.assertFalse(any(opt.endswith("=0") for opt in opts))
        self.assertNotIn("TSAN_OPTIONS", asan)
        for name in ("ASAN_OPTIONS", "LSAN_OPTIONS", "UBSAN_OPTIONS"):
            self.assertNotIn(name, tsan)

    def test_clang_detection_uses_predefined_macro_not_banner(self) -> None:
        compiler = find_executable(None, CLANG_CANDIDATES)
        if compiler is None:
            self.fail("host Clang is required")
        self.assertTrue(is_clang(compiler))
        imposter = self.write(
            "bin/clang-imposter",
            "#!/bin/bash\n"
            'echo "clang compatibility wrapper" >&2\n'
            f'exec {shlex.quote(compiler)} -U__clang__ "$@"\n',
            executable=True,
        )
        self.assertFalse(is_clang(str(imposter)))
        broken = self.write(
            "bin/broken-compiler", "#!/bin/bash\nexit 37\n", executable=True
        )
        with self.assertRaises(subprocess.CalledProcessError) as error:
            is_clang(str(broken))
        self.assertEqual(37, error.exception.returncode)

    def test_runtime_probe_rejects_a_real_compiler_without_instrumentation(
        self,
    ) -> None:
        compiler = find_executable(None, CLANG_CANDIDATES)
        if compiler is None:
            self.fail("host Clang is required")
        with self.assertRaisesRegex(SystemExit, "expected fatal uaf"):
            check_sanitizer_runtime(
                [compiler, "-std=c23", "-O1"],
                self.work,
                language="c",
                env=sanitizer_env(),
            )

    @unittest.skipUnless(
        sys.platform.startswith("linux"), "socket sanitizer gate runs on Linux"
    )
    @unittest.skipIf(
        os.environ.get("FOLD_CI_HOST_ONLY") == "1",
        "native sanitizer gate test skipped in --host-only mode",
    )
    def test_socket_build_keeps_library_and_optimized_checks_enabled(self) -> None:
        compiler = find_executable(
            None, ("clang++-23", "clang++-22", "clang++-21", "clang++-20", "clang++")
        )
        if compiler is None:
            self.fail("host Clang++ is required")
        # Use the gate's real build and execution path. This fixture fails to
        # compile if the ASan pass loses library checks, and aborts only in the
        # unsanitized optimized pass under NDEBUG.
        self.write(
            "termux-shared/src/test/cpp/local-socket-test.cpp",
            """\
#include <cstdio>
#include <cstdlib>

#if __has_feature(address_sanitizer) && !defined(_GLIBCXX_ASSERTIONS)
#error ASan build disabled libstdc++ assertions
#endif

#define CHECK(condition) do { \\
    if (!(condition)) { \\
        std::fputs("optimized socket checks remain active\\n", stderr); \\
        std::abort(); \\
    } \\
} while (false)

int main() {
#if defined(NDEBUG) && defined(__OPTIMIZE__) && !__has_feature(address_sanitizer) && !__has_feature(thread_sanitizer)
    CHECK(false);
#endif
}
""",
        )
        source = self.write("local-socket.cpp", "")
        self.write("termux-shared/src/main/cpp/local-socket-core.cpp", "")
        self.write("termux-shared/src/main/cpp/local-socket-core.h", "")
        self.write("termux-shared/src/test/cpp/local-socket-test-fixture.h", "")
        self.write("termux-shared/src/test/cpp/android/log.h", "")
        self.env["JAVA_HOME"] = str(self.work / "jdk")
        self.write("jdk/include/jni.h", "")
        self.write("jdk/include/linux/jni_md.h", "")
        (self.work / "tools/ci").mkdir(parents=True)
        for name in ("check-local-sockets.py", "native_gate_common.py"):
            shutil.copyfile(CI / name, self.work / "tools/ci" / name)
        result = self.command(
            sys.executable,
            "-B",
            "tools/ci/check-local-sockets.py",
            "--cxx",
            compiler,
            "--analyzer",
            compiler,
            "--source",
            source,
        )
        self.assertNotEqual(0, result.returncode, result.stdout)
        self.assertIn("optimized socket checks remain active", result.stderr)


if __name__ == "__main__":
    unittest.main()
