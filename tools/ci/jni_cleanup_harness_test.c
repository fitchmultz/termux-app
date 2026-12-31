/*
 * Included-source fault tests for the real terminal-emulator JNI entry point.
 * All PTM operations and fork() are stubs: no real PTY, fork, child or JVM.
 * Fake JNI callbacks enforce pending-exception rules, reference ownership and
 * string release pairing (with fresh heap copies so ASan catches UAF). Tracked
 * native allocations must all be freed per case.
 * This is not an Android/ART integration test or proof of child reaping.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <signal.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

#define MAX_BLOCKS 32
#define PTM_FD 77
#define CHILD_PID 4242
#define UNSET_PID (-1234)

enum ObjectKind { STRING, STRING_ARRAY, PID_ARRAY, EXCEPTION_CLASS };
enum Pending { NO_EXCEPTION, OUT_OF_MEMORY, RUNTIME_EXCEPTION, CLASS_LOOKUP_EXCEPTION };
enum NativeFault {
    NATIVE_OK,
    OPEN_FAIL,
    GRANT_FAIL,
    UNLOCK_FAIL,
    PTSNAME_FAIL,
    FORK_FAIL,
    PID_COPY_FAIL
};
struct Object {
    enum ObjectKind kind;
    const char *text;
    const jchar *utf16;
    jsize utf16_length;
    jsize length;
    jobject elements[4];
    jint pids[2];
    int local_refs;
};
struct Block {
    void *pointer;
    size_t size;
    bool active, utf8;
};
struct Chars {
    jstring string;
    jchar *chars;
};
struct Faults {
    enum NativeFault native_fault;
    int fail_array_at, fail_string_alloc_at, fail_chars_at, fail_string_length_at;
    int fail_element_at, fail_length_at, fail_capacity_at;
    bool fail_find_class;
    bool open_eintr_once, tcsetattr_eintr_once, ioctl_eintr_once, waitpid_eintr_once;
};
struct State {
    const char *name;
    enum Pending pending;
    struct Faults faults;
    int array_calls, string_alloc_calls, char_calls, string_length_calls;
    int element_calls, length_calls, capacity_calls;
    int active_blocks, active_chars, local_refs;
    int find_class_calls, throw_calls, pid_copy_calls;
    int open_calls, close_calls, tcsetattr_calls, ioctl_calls, fork_calls;
    int kill_calls, waitpid_calls;
    int waitpid_status;
    int expected_blocks_at_fork;
    struct winsize expected_size;
    const char *forbid_block_text_at_fork;
    const char *require_block_text_at_fork[3];
    bool ptm_open;
    struct Block blocks[MAX_BLOCKS];
    struct Chars chars;
} state;
static struct Object command, directory, arg0, arg1, env0, env1, env2, args_array, env_array,
    pid_array, exception_class;

static void fail(const char *condition, int line) {
    fprintf(stderr, "FAIL [%s] line %d: %s\n", state.name, line, condition);
    abort();
}
#define CHECK(condition)                \
    do {                                \
        if (!(condition))               \
            fail(#condition, __LINE__); \
    } while (0)
static struct Object *object(jobject value) {
    CHECK(value != nullptr);
    return (struct Object *)value;
}
static void add_local_ref(struct Object *value) {
    ++value->local_refs;
    ++state.local_refs;
}
static void track(void *pointer, size_t size, bool utf8) {
    CHECK(pointer != nullptr);
    for (int i = 0; i < MAX_BLOCKS; ++i) {
        if (!state.blocks[i].active) {
            state.blocks[i] = (struct Block){pointer, size, true, utf8};
            ++state.active_blocks;
            return;
        }
    }
    fail("allocation tracking capacity", __LINE__);
}
static bool has_live_block_string(const char *expected) {
    size_t need = strlen(expected) + 1u;
    for (int i = 0; i < MAX_BLOCKS; ++i) {
        if (state.blocks[i].active && state.blocks[i].size == need &&
            memcmp(state.blocks[i].pointer, expected, need) == 0) {
            return true;
        }
    }
    return false;
}
static void *checked_malloc(size_t size) {
    if (++state.string_alloc_calls == state.faults.fail_string_alloc_at)
        return nullptr;
    void *pointer = malloc(size);
    CHECK(pointer != nullptr);
    memset(pointer, 0xa5, size);
    track(pointer, size, true);
    return pointer;
}
static void *checked_calloc(size_t count, size_t size) {
    if (++state.array_calls == state.faults.fail_array_at)
        return nullptr;
    void *pointer = calloc(count, size);
    CHECK(pointer != nullptr);
    track(pointer, count * size, false);
    return pointer;
}
static void checked_free(void *pointer) {
    if (!pointer)
        return;
    for (int i = 0; i < MAX_BLOCKS; ++i) {
        if (state.blocks[i].active && state.blocks[i].pointer == pointer) {
            if (state.blocks[i].utf8) {
                const unsigned char *bytes = pointer;
                for (size_t j = 0; j < state.blocks[i].size; ++j)
                    CHECK(bytes[j] == 0);
            }
            state.blocks[i].active = false;
            --state.active_blocks;
            free(pointer);
            return;
        }
    }
    fail("free must own a live allocation (no invalid/double free)", __LINE__);
}
static jboolean JNICALL jni_exception_check(JNIEnv *) {
    return state.pending == NO_EXCEPTION ? JNI_FALSE : JNI_TRUE;
}
static jclass JNICALL jni_find_class(JNIEnv *, const char *name) {
    CHECK(state.pending == NO_EXCEPTION);
    CHECK(strcmp(name, "java/lang/RuntimeException") == 0);
    ++state.find_class_calls;
    if (state.faults.fail_find_class) {
        state.pending = CLASS_LOOKUP_EXCEPTION;
        return nullptr;
    }
    add_local_ref(&exception_class);
    return (jclass)&exception_class;
}
static jint JNICALL jni_throw_new(JNIEnv *, jclass clazz, const char *message) {
    CHECK(state.pending == NO_EXCEPTION);
    CHECK(clazz == (jclass)&exception_class);
    CHECK(exception_class.local_refs > 0);
    CHECK(message != nullptr && message[0] != '\0');
    ++state.throw_calls;
    state.pending = RUNTIME_EXCEPTION;
    return 0;
}
static void JNICALL jni_delete_local_ref(JNIEnv *, jobject ref) {
    /* DeleteLocalRef and ReleaseString*Chars are legal while an exception is pending. */
    if (ref == nullptr)
        return; /* JNI specifies DeleteLocalRef(nullptr) as a no-op. */
    struct Object *value = object(ref);
    CHECK(value->local_refs > 0);
    --value->local_refs;
    --state.local_refs;
}
static jint JNICALL jni_ensure_local_capacity(JNIEnv *, jint capacity) {
    CHECK(state.pending == NO_EXCEPTION);
    CHECK(capacity == 1 && state.local_refs == 0);
    if (++state.capacity_calls == state.faults.fail_capacity_at) {
        state.pending = OUT_OF_MEMORY;
        return JNI_ERR;
    }
    return JNI_OK;
}
static jsize JNICALL jni_array_length(JNIEnv *, jarray array) {
    CHECK(state.pending == NO_EXCEPTION);
    struct Object *value = object(array);
    CHECK(value->kind == STRING_ARRAY || value->kind == PID_ARRAY);
    if (++state.length_calls == state.faults.fail_length_at) {
        state.pending = OUT_OF_MEMORY;
        return 0;
    }
    return value->length;
}
static jobject JNICALL jni_array_element(JNIEnv *, jobjectArray array, jsize index) {
    CHECK(state.pending == NO_EXCEPTION);
    struct Object *value = object(array);
    CHECK(value->kind == STRING_ARRAY);
    CHECK(index >= 0 && index < value->length);
    if (++state.element_calls == state.faults.fail_element_at) {
        state.pending = OUT_OF_MEMORY;
        return nullptr;
    }
    jobject result = value->elements[index];
    if (result)
        add_local_ref(object(result));
    return result;
}
static jsize JNICALL jni_get_string_length(JNIEnv *, jstring string) {
    CHECK(state.pending == NO_EXCEPTION);
    struct Object *value = object(string);
    CHECK(value->kind == STRING);
    if (++state.string_length_calls == state.faults.fail_string_length_at) {
        state.pending = OUT_OF_MEMORY;
        return 0;
    }
    if (value->utf16 != nullptr)
        return value->utf16_length;
    CHECK(value->text != nullptr);
    return (jsize)strlen(value->text);
}
static const jchar *JNICALL jni_get_chars(JNIEnv *, jstring string, jboolean *) {
    CHECK(state.pending == NO_EXCEPTION);
    struct Object *value = object(string);
    CHECK(value->kind == STRING);
    if (++state.char_calls == state.faults.fail_chars_at) {
        state.pending = OUT_OF_MEMORY;
        return nullptr;
    }
    jsize len = value->utf16 != nullptr ? value->utf16_length : (jsize)strlen(value->text);
    CHECK(len >= 0);
    size_t alloc_units = len > 0 ? (size_t)len : 1u;
    jchar *buffer = (jchar *)malloc(alloc_units * sizeof(jchar));
    CHECK(buffer != nullptr);
    if (value->utf16 != nullptr) {
        if (len > 0)
            memcpy(buffer, value->utf16, (size_t)len * sizeof(jchar));
    } else {
        for (jsize i = 0; i < len; ++i)
            buffer[i] = (jchar)(unsigned char)value->text[i];
    }
    CHECK(state.active_chars == 0);
    state.chars = (struct Chars){string, buffer};
    ++state.active_chars;
    return buffer;
}
static void JNICALL jni_release_chars(JNIEnv *, jstring string, const jchar *chars) {
    CHECK(state.active_chars == 1 && state.chars.string == string && state.chars.chars == chars);
    free(state.chars.chars);
    state.chars = (struct Chars){0};
    --state.active_chars;
}
static void JNICALL jni_set_pid(JNIEnv *, jintArray array, jsize start, jsize length,
                                const jint *data) {
    CHECK(state.pending == NO_EXCEPTION);
    CHECK(array == (jintArray)&pid_array);
    CHECK(start == 0 && length == 1 && pid_array.length >= 1);
    CHECK(data != nullptr && *data == CHILD_PID);
    CHECK(state.active_blocks == 0 && state.active_chars == 0 && state.local_refs == 0);
    ++state.pid_copy_calls;
    if (state.faults.native_fault == PID_COPY_FAIL) {
        state.pending = OUT_OF_MEMORY;
        return;
    }
    pid_array.pids[0] = *data;
}
static void *JNICALL jni_get_critical(JNIEnv *, jarray, jboolean *) {
    fail("subprocess setup must use SetIntArrayRegion, not a critical array", __LINE__);
    return nullptr;
}
static const struct JNINativeInterface_ callbacks = {
    .FindClass = jni_find_class,
    .ThrowNew = jni_throw_new,
    .DeleteLocalRef = jni_delete_local_ref,
    .EnsureLocalCapacity = jni_ensure_local_capacity,
    .GetStringLength = jni_get_string_length,
    .GetStringChars = jni_get_chars,
    .ReleaseStringChars = jni_release_chars,
    .GetArrayLength = jni_array_length,
    .GetObjectArrayElement = jni_array_element,
    .SetIntArrayRegion = jni_set_pid,
    .GetPrimitiveArrayCritical = jni_get_critical,
    .ExceptionCheck = jni_exception_check,
};
static JNIEnv environment = &callbacks;
static int fake_open(const char *path, int flags, ...) {
    CHECK(strcmp(path, "/dev/ptmx") == 0 && flags == (O_RDWR | O_CLOEXEC));
    CHECK(!state.ptm_open);
    ++state.open_calls;
    if (state.faults.open_eintr_once) {
        state.faults.open_eintr_once = false;
        errno = EINTR;
        return -1;
    }
    if (state.faults.native_fault == OPEN_FAIL) {
        errno = EACCES;
        return -1;
    }
    state.ptm_open = true;
    return PTM_FD;
}
static int fake_close(int fd) {
    CHECK(fd == PTM_FD && state.ptm_open);
    ++state.close_calls;
    state.ptm_open = false;
    return 0;
}
static int fake_grantpt(int fd) {
    CHECK(fd == PTM_FD);
    return state.faults.native_fault == GRANT_FAIL ? -1 : 0;
}
static int fake_unlockpt(int fd) {
    CHECK(fd == PTM_FD);
    return state.faults.native_fault == UNLOCK_FAIL ? -1 : 0;
}
#ifdef __APPLE__
static char *fake_ptsname(int fd) {
    static char devname[] = "/never/opened";
    CHECK(fd == PTM_FD && state.ptm_open);
    return state.faults.native_fault == PTSNAME_FAIL ? nullptr : devname;
}
#else
static int fake_ptsname_r(int fd, char *buffer, size_t size) {
    CHECK(fd == PTM_FD && state.ptm_open);
    CHECK(size >= sizeof("/never/opened"));
    if (state.faults.native_fault == PTSNAME_FAIL)
        return -1;
    memcpy(buffer, "/never/opened", sizeof("/never/opened"));
    return 0;
}
#endif
static int fake_tcgetattr(int fd, struct termios *value) {
    CHECK(fd == PTM_FD && state.ptm_open);
    memset(value, 0, sizeof(*value));
    return 0;
}
static int fake_tcsetattr(int fd, int action, const struct termios *value) {
    CHECK(fd == PTM_FD && state.ptm_open && action == TCSANOW && value != nullptr);
    ++state.tcsetattr_calls;
    if (state.faults.tcsetattr_eintr_once) {
        state.faults.tcsetattr_eintr_once = false;
        errno = EINTR;
        return -1;
    }
    return 0;
}
static int fake_ioctl(int fd, unsigned long request, ...) {
    CHECK(fd == PTM_FD && state.ptm_open && request == TIOCSWINSZ);
    ++state.ioctl_calls;
    va_list ap;
    va_start(ap, request);
    struct winsize *size = va_arg(ap, struct winsize *);
    CHECK(size != nullptr && size->ws_row == state.expected_size.ws_row &&
          size->ws_col == state.expected_size.ws_col &&
          size->ws_xpixel == state.expected_size.ws_xpixel &&
          size->ws_ypixel == state.expected_size.ws_ypixel);
    va_end(ap);
    if (state.faults.ioctl_eintr_once) {
        state.faults.ioctl_eintr_once = false;
        errno = EINTR;
        return -1;
    }
    return 0;
}
static pid_t fake_fork(void) {
    CHECK(state.ptm_open);
    /* Resources must survive until fork, not merely be absent at JNI return. */
    CHECK(state.active_blocks == state.expected_blocks_at_fork);
    CHECK(state.active_chars == 0 && state.local_refs == 0);
    if (state.forbid_block_text_at_fork != nullptr)
        CHECK(!has_live_block_string(state.forbid_block_text_at_fork));
    for (size_t i = 0;
         i < sizeof(state.require_block_text_at_fork) / sizeof(state.require_block_text_at_fork[0]);
         ++i) {
        if (state.require_block_text_at_fork[i] != nullptr)
            CHECK(has_live_block_string(state.require_block_text_at_fork[i]));
    }
    ++state.fork_calls;
    /* Never return zero: the production child branch cannot execute. */
    return state.faults.native_fault == FORK_FAIL ? (pid_t)-1 : (pid_t)CHILD_PID;
}
static int fake_kill(pid_t pid, int sig) {
    CHECK(pid == CHILD_PID && sig == SIGKILL);
    ++state.kill_calls;
    return 0;
}
static pid_t fake_waitpid(pid_t pid, int *status, int options) {
    CHECK(pid == CHILD_PID && options == 0);
    ++state.waitpid_calls;
    if (state.faults.waitpid_eintr_once) {
        state.faults.waitpid_eintr_once = false;
        errno = EINTR;
        return -1;
    }
    *status = state.waitpid_status;
    return pid;
}
static struct {
    const char *command, *target;
    int calls;
    bool shell_fallback;
} exec_mock;
static int fake_execve(const char *, char *const[], char *const[]);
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
static int fake_execve(const char *path, char *const argv[], char *const[]) {
    ++exec_mock.calls;
    if (exec_mock.shell_fallback && strcmp(path, TERMUX_BSHELL) == 0) {
        CHECK(strcmp(argv[0], TERMUX_BSHELL) == 0 && strcmp(argv[1], exec_mock.target) == 0 &&
              strcmp(argv[2], "--flag") == 0 && argv[3] == nullptr);
        errno = ENOENT; // A successful exec does not return; the stub must.
        return -1;
    }
    if (strncmp(path, "/denied/", 8) == 0) {
        errno = EACCES;
        return -1;
    }
    if (strncmp(path, "/loop/", 6) == 0) {
        errno = ELOOP;
        return -1;
    }
    if (strncmp(path, "/dir/", 5) == 0) {
        errno = EISDIR;
        return -1;
    }
    if (strncmp(path, "/long/", 6) == 0) {
        errno = ENAMETOOLONG;
        return -1;
    }
    if (exec_mock.target && strcmp(path, exec_mock.target) == 0) {
        CHECK(strcmp(argv[0], exec_mock.command) == 0 && strcmp(argv[1], "--flag") == 0 &&
              argv[2] == nullptr);
        if (exec_mock.shell_fallback) {
            errno = ENOEXEC;
            return -1;
        }
        errno = 0;
        return 0;
    }
    errno = ENOENT;
    return -1;
}
static void reset(const char *name) {
    CHECK(state.active_blocks == 0 && state.active_chars == 0 && state.local_refs == 0 &&
          !state.ptm_open);
    memset(&state, 0, sizeof(state));
    state.name = name;
    state.expected_size = (struct winsize){24, 80, 640, 384};
    command = (struct Object){.kind = STRING, .text = "/bin/example"};
    directory = (struct Object){.kind = STRING, .text = "/example/directory"};
    arg0 = (struct Object){.kind = STRING, .text = "example"};
    arg1 = (struct Object){.kind = STRING, .text = "argument"};
    env0 = (struct Object){.kind = STRING, .text = "ONE=1"};
    env1 = (struct Object){.kind = STRING, .text = "TWO=2"};
    env2 = (struct Object){.kind = STRING, .text = "THREE=3"};
    args_array = (struct Object){
        .kind = STRING_ARRAY, .length = 2, .elements = {(jobject)&arg0, (jobject)&arg1}};
    env_array = (struct Object){
        .kind = STRING_ARRAY, .length = 2, .elements = {(jobject)&env0, (jobject)&env1}};
    pid_array = (struct Object){.kind = PID_ARRAY, .length = 2, .pids = {UNSET_PID, UNSET_PID}};
    exception_class = (struct Object){.kind = EXCEPTION_CLASS};
}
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
        checked_free(encoded);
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
    CHECK(argc <= 2);
    size_t count = 0;
    for (size_t i = 0; i < sizeof(cases) / sizeof(cases[0]); ++i) {
        if (argc == 2 && strcmp(argv[1], cases[i].name) != 0)
            continue;
        run_case(&cases[i]);
        ++count;
    }
    CHECK(count != 0);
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
