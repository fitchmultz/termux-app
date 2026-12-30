# Native socket boundary checks

`local-socket-test.cpp` exercises the production socket core and JNI bridge
with real Linux AF_UNIX sockets. A small JNI table stands in for Android; these
tests do not exercise ART. They cover shutdown of a blocked listener, exact
socket addresses, bounded fragmented reads, deadlines and partial progress,
and resource cleanup when syscalls or JNI operations fail.

From the repository root on Linux with Clang and JDK 25 headers:

```sh
JAVA_HOME=/path/to/jdk-25 python3 tools/ci/check-local-sockets.py
```

Both CI and local runs use C++23 with `-fno-exceptions -fno-rtti`, strict
warnings, standalone header checks, Clang Static Analyzer, fatal ASan/UBSan
and TSan, and an `-O2 -DNDEBUG` build with always-active `CHECK` assertions.
If an NDK is installed under `ANDROID_NDK_HOME` or `ANDROID_HOME/ndk`, the
gate also analyzes the production translation units for `aarch64-linux-android28`.

Pass `--case close` or `--case read` to select a socket scenario, or `--source`
to test an alternate copy of the JNI bridge with the same socket core.
