/*
 * Included-source fault tests for the real terminal-emulator JNI entry point.
 * All PTM operations and fork() are stubs: no real PTY, fork, child or JVM.
 * Fake JNI callbacks enforce pending-exception rules, reference ownership and
 * string release pairing (with fresh heap copies so ASan catches UAF). Tracked
 * native allocations must all be freed per case.
 * This is not an Android/ART integration test or proof of child reaping.
 */
#include "jni_cleanup_fixture_test.h"
#define malloc checked_malloc
#define calloc checked_calloc
#define free checked_free
#define open fake_open
#define close fake_close
#define grantpt fake_grantpt
#define unlockpt fake_unlockpt
#ifdef __APPLE__
#define ptsname fake_ptsname
#else
#define ptsname_r fake_ptsname_r
#endif
#define tcgetattr fake_tcgetattr
#define tcsetattr fake_tcsetattr
#define ioctl fake_ioctl
#define fork fake_fork
#define kill fake_kill
#define waitpid fake_waitpid
#define execve fake_execve
#ifndef TERMUX_JNI_SOURCE
#define TERMUX_JNI_SOURCE "../../terminal-emulator/src/main/jni/termux.c"
#endif
#include TERMUX_JNI_SOURCE
#undef malloc
#undef calloc
#undef free
#undef open
#undef close
#undef grantpt
#undef unlockpt
#ifdef __APPLE__
#undef ptsname
#else
#undef ptsname_r
#endif
#undef tcgetattr
#undef tcsetattr
#undef ioctl
#undef fork
#undef kill
#undef waitpid
#undef execve

struct Case {
    const char *name;
    enum Pending expected_exception;
    struct Faults faults;
    int null_element; /* 1..4 for argv[0..1], envp[0..1]. */
    bool null_cmd, null_cwd, null_pid, empty_pid, empty_vectors;
    bool duplicate_env;
};
static jint create_with_objects(jstring cmd, jstring cwd, jobjectArray args, jobjectArray env,
                                jintArray pid) {
    return Java_com_termux_terminal_JNI_createSubprocess(&environment, nullptr, cmd, cwd, args, env,
                                                         pid, 24, 80, 8, 16);
}
static void run_case(const struct Case *test) {
    const struct Faults faults = test->faults;
    reset(test->name);
    state.faults = faults;
    state.expected_blocks_at_fork = test->empty_vectors ? 2 : 8;
    if (test->duplicate_env) {
        env0.text = "DUP=first";
        env1.text = "KEEP=1";
        env2.text = "DUP=second";
        env_array.length = 3;
        env_array.elements[0] = (jobject)&env0;
        env_array.elements[1] = (jobject)&env1;
        env_array.elements[2] = (jobject)&env2;
        state.forbid_block_text_at_fork = "DUP=first";
        state.require_block_text_at_fork[0] = "KEEP=1";
        state.require_block_text_at_fork[1] = "DUP=second";
    }
    pid_array.length = test->empty_pid ? 0 : 2;
    if (test->null_element > 0) {
        const int index = test->null_element - 1;
        (index < 2 ? &args_array : &env_array)->elements[index % 2] = nullptr;
    }
    jint result = create_with_objects(test->null_cmd ? nullptr : (jstring)&command,
                                      test->null_cwd ? nullptr : (jstring)&directory,
                                      test->empty_vectors ? nullptr : (jobjectArray)&args_array,
                                      test->empty_vectors ? nullptr : (jobjectArray)&env_array,
                                      test->null_pid ? nullptr : (jintArray)&pid_array);
    CHECK(state.pending == test->expected_exception);
    CHECK(state.active_blocks == 0 && state.active_chars == 0 && state.local_refs == 0);
    CHECK(pid_array.pids[1] == UNSET_PID); /* Only one jint may be written. */
    if (test->expected_exception == NO_EXCEPTION) {
        CHECK(result == PTM_FD && state.ptm_open);
        CHECK(pid_array.pids[0] == CHILD_PID && state.pid_copy_calls == 1);
        CHECK(state.fork_calls == 1 && state.close_calls == 0);
        CHECK(state.kill_calls == 0 && state.waitpid_calls == 0);
        CHECK(state.open_calls == (faults.open_eintr_once ? 2 : 1));
        CHECK(state.tcsetattr_calls == (faults.tcsetattr_eintr_once ? 2 : 1));
        CHECK(state.ioctl_calls == (faults.ioctl_eintr_once ? 2 : 1));
        fake_close(result); /* The successful caller owns the returned PTM. */
    } else {
        CHECK(result == -1 && !state.ptm_open);
        CHECK(pid_array.pids[0] == UNSET_PID);
        CHECK(state.pid_copy_calls == (faults.native_fault == PID_COPY_FAIL ? 1 : 0));
        CHECK(state.fork_calls ==
              (faults.native_fault == FORK_FAIL || faults.native_fault == PID_COPY_FAIL ? 1 : 0));
        CHECK(state.close_calls == (faults.native_fault >= GRANT_FAIL ? 1 : 0));
        CHECK(state.kill_calls == (faults.native_fault == PID_COPY_FAIL ? 1 : 0));
        int expected_waitpid =
            faults.native_fault == PID_COPY_FAIL ? (faults.waitpid_eintr_once ? 2 : 1) : 0;
        CHECK(state.waitpid_calls == expected_waitpid);
        if (test->expected_exception == OUT_OF_MEMORY)
            CHECK(state.find_class_calls == 0 && state.throw_calls == 0);
        CHECK(!faults.fail_chars_at || state.char_calls == faults.fail_chars_at);
        CHECK(!faults.fail_length_at || state.length_calls == faults.fail_length_at);
        if (test->null_cmd || test->null_cwd || test->null_pid || test->empty_pid ||
            faults.fail_length_at == 1 || faults.fail_length_at == 2) {
            CHECK(state.array_calls == 0 && state.char_calls == 0 && state.open_calls == 0);
        }
    }
    printf("PASS %s\n", test->name);
}

static void run_utf16_conversion_tests(void) {
    reset("utf16-to-utf8-encoding");
    constexpr jchar empty[] = {0};
    constexpr jchar emoji[] = {'/', 't', 'm', 'p', '/', 0xD83D, 0xDE42, '-', 0x00E9, '-', 0x4E2D};
    constexpr jchar lone[] = {'a', 0xD83D, 'b', 0xDE42, 0xD800};
    constexpr jchar nul[] = {'o', 'k', 0, 'x'};
    constexpr char emoji_utf8[] = "/tmp/\xF0\x9F\x99\x82-\xC3\xA9-\xE4\xB8\xAD";
    constexpr char lone_utf8[] = "a\xEF\xBF\xBD"
                                 "b\xEF\xBF\xBD\xEF\xBF\xBD";
#define UTF16_OBJECT(units) \
    ((struct Object){.kind = STRING, .utf16 = units, .utf16_length = sizeof(units) / sizeof(jchar)})
    const struct {
        struct Object value;
        const char *expected;
    } cases[] = {{UTF16_OBJECT(emoji), emoji_utf8},
                 {UTF16_OBJECT(lone), lone_utf8},
                 {{.kind = STRING, .utf16 = empty}, ""},
                 {UTF16_OBJECT(nul), nullptr}};
    for (size_t i = 0; i < sizeof(cases) / sizeof(cases[0]); ++i) {
        struct Object value = cases[i].value;
        const char *error = nullptr;
        char *encoded = jstring_to_utf8(&environment, (jstring)&value, &error);
        if (cases[i].expected) {
            CHECK(encoded && !error && strcmp(encoded, cases[i].expected) == 0);
        } else {
            CHECK(!encoded && error && state.active_chars == 0);
        }
        free_utf8(encoded);
    }
    command = UTF16_OBJECT(emoji);
    arg0 = UTF16_OBJECT(lone);
    state.expected_blocks_at_fork = 8;
    state.require_block_text_at_fork[0] = emoji_utf8;
    state.require_block_text_at_fork[1] = lone_utf8;
    jint fd = create_with_objects((jstring)&command, (jstring)&directory, (jobjectArray)&args_array,
                                  (jobjectArray)&env_array, (jintArray)&pid_array);
    CHECK(fd == PTM_FD && state.pending == NO_EXCEPTION && state.ptm_open);
    CHECK(state.active_blocks == 0 && state.active_chars == 0 && state.local_refs == 0);
    fake_close(fd);
    for (int in_command = 0; in_command < 2; ++in_command) {
        reset("utf16-embedded-nul-rejected");
        *(in_command ? &command : &arg1) = UTF16_OBJECT(nul);
        fd = create_with_objects((jstring)&command, (jstring)&directory, (jobjectArray)&args_array,
                                 (jobjectArray)&env_array, (jintArray)&pid_array);
        CHECK(fd == -1 && state.pending == RUNTIME_EXCEPTION && !state.ptm_open);
        CHECK(state.active_blocks == 0 && state.active_chars == 0 && state.local_refs == 0 &&
              state.open_calls == 0);
    }
#undef UTF16_OBJECT
    puts("PASS utf16-to-utf8-encoding");
}
static void run_jni_entry_guard_tests(void) {
    /* R06-15 & R16-7: JNI_waitFor(<=0), waitpid EINTR retry, JNI_close(<0), JNI_setPtyWindowSize.
     */
    reset("jni-entry-guards");
    CHECK(Java_com_termux_terminal_JNI_waitFor(&environment, nullptr, 0) == 1);
    CHECK(Java_com_termux_terminal_JNI_waitFor(&environment, nullptr, -1) == 1);
    CHECK(state.waitpid_calls == 0);

    state.faults.waitpid_eintr_once = true;
    state.waitpid_status = 7 << 8; /* WIFEXITED with WEXITSTATUS == 7 */
    CHECK(Java_com_termux_terminal_JNI_waitFor(&environment, nullptr, CHILD_PID) == 7);
    CHECK(state.waitpid_calls == 2);

    Java_com_termux_terminal_JNI_close(&environment, nullptr, -1);
    CHECK(state.close_calls == 0);

    state.ptm_open = true;
    Java_com_termux_terminal_JNI_close(&environment, nullptr, PTM_FD);
    CHECK(state.close_calls == 1 && !state.ptm_open);

    /* JNI_setPtyWindowSize: negative fd is no-op; valid fd retries EINTR with exact pixel dims. */
    Java_com_termux_terminal_JNI_setPtyWindowSize(&environment, nullptr, -1, 30, 100, 9, 18);
    CHECK(state.ioctl_calls == 0);

    state.ptm_open = true;
    state.faults.ioctl_eintr_once = true;
    state.expected_size = (struct winsize){30, 100, 900, 540};
    Java_com_termux_terminal_JNI_setPtyWindowSize(&environment, nullptr, PTM_FD, 30, 100, 9, 18);
    CHECK(state.ioctl_calls == 2);
    state.expected_size = (struct winsize){0, UINT16_MAX, UINT16_MAX, 0};
    Java_com_termux_terminal_JNI_setPtyWindowSize(&environment, nullptr, PTM_FD, -1, UINT16_MAX,
                                                  UINT16_MAX, UINT16_MAX);
    CHECK(state.ioctl_calls == 3);
    fake_close(PTM_FD);
    puts("PASS jni-entry-guards");
}
static void run_path_lookup_tests(void) {
    reset("execve-path-async-safe");
    const char *defpath = TERMUX_DEFPATH;
    const char *colon = strchr(defpath, ':');
    const size_t first_len = colon ? (size_t)(colon - defpath) : strlen(defpath);
    char expected_defpath[256];
    const int written =
        snprintf(expected_defpath, sizeof(expected_defpath), "%.*s/tool", (int)first_len, defpath);
    CHECK(written > 0 && (size_t)written < sizeof(expected_defpath));
    const struct {
        char *command, *path;
        const char *target;
        int calls, error;
        bool shell_fallback;
    } cases[] = {
        {"", "PATH=/good", nullptr, 0, ENOENT, false},
        {nullptr, "PATH=/good", nullptr, 0, ENOENT, false},
        {"tool", "PATH=/loop:/dir:/long:/good", "/good/tool", 4, 0, false},
        {"script", "PATH=/loop:/dir:/long:/good", "/good/script", 5, ENOENT, true},
        {"/opt/script", "PATH=/loop:/dir:/long:/good", "/opt/script", 2, ENOENT, true},
        {"tool", "PATH=/denied:/missing:/loop", nullptr, 3, EACCES, false},
        {"tool", "PATH=:/missing", "./tool", 1, 0, false},
        {"tool", "PATH=/missing:", "./tool", 2, 0, false},
        {"tool", "PATH=/missing::/other", "./tool", 2, 0, false},
        {"tool", nullptr, expected_defpath, 1, 0, false},
        {"tool", "PATH=/missing:/loop", nullptr, 2, ELOOP, false},
        {"tool", "PATH=/loop:/missing", nullptr, 2, ENOENT, false},
    };
    for (size_t i = 0; i < sizeof(cases) / sizeof(cases[0]); ++i) {
        memset(&exec_mock, 0, sizeof(exec_mock));
        exec_mock.command = cases[i].command;
        exec_mock.target = cases[i].target;
        exec_mock.shell = TERMUX_BSHELL;
        exec_mock.shell_fallback = cases[i].shell_fallback;
        char *shell_argv[] = {nullptr, cases[i].command, "--flag", nullptr};
        char *envp[] = {cases[i].path, nullptr};
        errno = 0;
        execve_with_path_async_safe(cases[i].command, shell_argv, cases[i].path ? envp : nullptr);
        CHECK(exec_mock.calls == cases[i].calls && errno == cases[i].error);
    }
    puts("PASS execve-path-async-safe");
}
#ifdef TERMUX_FUZZ_CODEC
int LLVMFuzzerTestOneInput(const uint8_t *data, size_t size);
int LLVMFuzzerTestOneInput(const uint8_t *data, size_t size) {
    reset("fuzz-utf16-to-utf8");
    // Use explicit byte assembly rather than imposing alignment or endianness on fuzzer input.
    constexpr size_t max_units = 2048u;
    jchar units[max_units];
    const size_t count = size / 2u;
    if (count > max_units)
        return 0;
    bool contains_nul = false;
    for (size_t i = 0; i < count; ++i) {
        units[i] = (jchar)((uint32_t)data[2u * i] | ((uint32_t)data[2u * i + 1u] << 8u));
        contains_nul |= units[i] == 0;
    }
    struct Object input = {.kind = STRING, .utf16 = units, .utf16_length = (jsize)count};
    const char *error = nullptr;
    char *encoded = jstring_to_utf8(&environment, (jstring)&input, &error);
    CHECK(state.pending == NO_EXCEPTION && state.active_chars == 0);
    if (contains_nul) {
        CHECK(encoded == nullptr && error != nullptr);
    } else {
        CHECK(encoded != nullptr && error == nullptr);
        CHECK(strlen(encoded) <= 3u * count);
        free_utf8(encoded);
    }
    CHECK(state.active_blocks == 0 && state.local_refs == 0);
    return 0;
}

// The sanitizer runtime supplies main in the fuzz build.
int main(int argc, char **argv);
#endif
int main(int argc, char **argv) {
#define FAULT(label, member, fault, exception) \
    {.name = label, .faults.member = fault, .expected_exception = exception}
#define INPUT(label, member, fault)                                             \
    {                                                                           \
        .name = label, .member = fault, .expected_exception = RUNTIME_EXCEPTION \
    }
    const struct Case cases[] = {
        {.name = "success"},
        {.name = "eintr-retries-open-tcsetattr-ioctl",
         .faults.open_eintr_once = true,
         .faults.tcsetattr_eintr_once = true,
         .faults.ioctl_eintr_once = true},
        {.name = "duplicate-env-last-wins", .duplicate_env = true},
        {.name = "null-argument-and-environment-vectors", .empty_vectors = true},
        FAULT("argv-array-allocation-failure", fail_array_at, 1, RUNTIME_EXCEPTION),
        FAULT("envp-array-allocation-failure-frees-argv", fail_array_at, 2, RUNTIME_EXCEPTION),
        FAULT("alloc-argv-first", fail_string_alloc_at, 1, RUNTIME_EXCEPTION),
        FAULT("alloc-argv-partial", fail_string_alloc_at, 2, RUNTIME_EXCEPTION),
        FAULT("alloc-envp-first", fail_string_alloc_at, 3, RUNTIME_EXCEPTION),
        FAULT("alloc-envp-partial", fail_string_alloc_at, 4, RUNTIME_EXCEPTION),
        FAULT("alloc-cwd-failure", fail_string_alloc_at, 5, RUNTIME_EXCEPTION),
        FAULT("alloc-cmd-failure", fail_string_alloc_at, 6, RUNTIME_EXCEPTION),
        FAULT("chars-argv-first", fail_chars_at, 1, OUT_OF_MEMORY),
        FAULT("chars-argv-partial", fail_chars_at, 2, OUT_OF_MEMORY),
        FAULT("chars-envp-first", fail_chars_at, 3, OUT_OF_MEMORY),
        FAULT("chars-envp-partial", fail_chars_at, 4, OUT_OF_MEMORY),
        FAULT("chars-cwd-stops-before-cmd", fail_chars_at, 5, OUT_OF_MEMORY),
        FAULT("chars-cmd-frees-cwd", fail_chars_at, 6, OUT_OF_MEMORY),
        FAULT("string-length-exception-envp", fail_string_length_at, 3, OUT_OF_MEMORY),
        INPUT("null-argv-first", null_element, 1),
        INPUT("null-argv-partial", null_element, 2),
        INPUT("null-envp-first", null_element, 3),
        INPUT("null-envp-partial", null_element, 4),
        FAULT("element-exception-argv-first", fail_element_at, 1, OUT_OF_MEMORY),
        FAULT("element-exception-argv-partial", fail_element_at, 2, OUT_OF_MEMORY),
        FAULT("element-exception-envp-first", fail_element_at, 3, OUT_OF_MEMORY),
        FAULT("element-exception-envp-partial", fail_element_at, 4, OUT_OF_MEMORY),
        INPUT("null-command", null_cmd, true),
        INPUT("null-directory", null_cwd, true),
        INPUT("null-pid-array", null_pid, true),
        INPUT("empty-pid-array", empty_pid, true),
        FAULT("pid-length-exception", fail_length_at, 1, OUT_OF_MEMORY),
        FAULT("args-length-exception", fail_length_at, 2, OUT_OF_MEMORY),
        FAULT("env-length-exception", fail_length_at, 3, OUT_OF_MEMORY),
        {.name = "exception-class-lookup-failure",
         .expected_exception = CLASS_LOOKUP_EXCEPTION,
         .null_pid = true,
         .faults.fail_find_class = true},
        FAULT("ptm-open-failure", native_fault, OPEN_FAIL, RUNTIME_EXCEPTION),
        FAULT("ptm-grant-failure", native_fault, GRANT_FAIL, RUNTIME_EXCEPTION),
        FAULT("ptm-unlock-failure", native_fault, UNLOCK_FAIL, RUNTIME_EXCEPTION),
        FAULT("ptm-name-failure", native_fault, PTSNAME_FAIL, RUNTIME_EXCEPTION),
        FAULT("fork-failure", native_fault, FORK_FAIL, RUNTIME_EXCEPTION),
        FAULT("pid-copy-exception-closes-ptm-and-reaps-child", native_fault, PID_COPY_FAIL,
              OUT_OF_MEMORY),
        {.name = "pid-copy-exception-retries-waitpid-eintr",
         .expected_exception = OUT_OF_MEMORY,
         .faults.native_fault = PID_COPY_FAIL,
         .faults.waitpid_eintr_once = true},
        FAULT("argv-local-capacity", fail_capacity_at, 1, OUT_OF_MEMORY),
        FAULT("env-local-capacity", fail_capacity_at, 2, OUT_OF_MEMORY),
    };
#undef INPUT
#undef FAULT
    if (argc > 2) {
        fprintf(stderr, "Usage: %s [case-name]\n", argc > 0 ? argv[0] : "jni-cleanup-harness");
        return 2;
    }
    const char *selected = argc == 2 ? argv[1] : nullptr;
    if (selected != nullptr) {
        bool known = false;
        for (size_t i = 0; i < sizeof(cases) / sizeof(cases[0]); ++i) {
            if (strcmp(selected, cases[i].name) == 0) {
                known = true;
                break;
            }
        }
        if (!known) {
            fprintf(stderr, "Unknown case: %s\nUsage: %s [case-name]\n", selected, argv[0]);
            return 2;
        }
    }
    size_t count = 0;
    for (size_t i = 0; i < sizeof(cases) / sizeof(cases[0]); ++i) {
        if (selected != nullptr && strcmp(selected, cases[i].name) != 0)
            continue;
        run_case(&cases[i]);
        ++count;
    }
    reset("pending-exception-helper");
    state.pending = OUT_OF_MEMORY;
    CHECK(throw_runtime_exception(&environment, "must preserve original") == -1);
    CHECK(state.pending == OUT_OF_MEMORY && state.find_class_calls == 0 && state.throw_calls == 0);
    CHECK(state.active_blocks == 0 && state.active_chars == 0 && state.local_refs == 0 &&
          !state.ptm_open);
    puts("PASS pending-exception-helper");
    run_utf16_conversion_tests();
    run_jni_entry_guard_tests();
    run_path_lookup_tests();
    printf("%zu included-source JNI fault cases passed; no real JVM, PTY or fork\n", count + 4);
    return 0;
}
