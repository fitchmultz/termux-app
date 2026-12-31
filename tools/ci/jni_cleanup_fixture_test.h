/*
 * Fake JNI callbacks, tracked allocators, and POSIX PTM/fork/execve stubs for
 * tools/ci/jni_cleanup_harness_test.c.
 */
#ifndef TERMUX_JNI_CLEANUP_FIXTURE_TEST_H
#define TERMUX_JNI_CLEANUP_FIXTURE_TEST_H

#if defined(__linux__) && !defined(_GNU_SOURCE)
#define _GNU_SOURCE
#endif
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
};
struct ExecMock {
    const char *command;
    const char *target;
    const char *shell;
    int calls;
    bool shell_fallback;
};

[[maybe_unused]] static struct State state;
[[maybe_unused]] static struct Object command, directory, arg0, arg1, env0, env1, env2, args_array,
    env_array, pid_array, exception_class;
[[maybe_unused]] static struct ExecMock exec_mock;

[[noreturn]] static inline void fail(const char *condition, int line) {
    fprintf(stderr, "FAIL [%s] line %d: %s\n", state.name ? state.name : "unset", line, condition);
    abort();
}
#define CHECK(condition)                \
    do {                                \
        if (!(condition))               \
            fail(#condition, __LINE__); \
    } while (0)

static inline struct Object *object(jobject value) {
    CHECK(value != nullptr);
    return (struct Object *)value;
}
static inline void add_local_ref(struct Object *value) {
    ++value->local_refs;
    ++state.local_refs;
}
static inline void track(void *pointer, size_t size, bool utf8) {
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
static inline bool has_live_block_string(const char *expected) {
    size_t need = strlen(expected) + 1u;
    for (int i = 0; i < MAX_BLOCKS; ++i) {
        if (state.blocks[i].active && state.blocks[i].size == need &&
            memcmp(state.blocks[i].pointer, expected, need) == 0) {
            return true;
        }
    }
    return false;
}
static inline void *checked_malloc(size_t size) {
    if (++state.string_alloc_calls == state.faults.fail_string_alloc_at)
        return nullptr;
    void *pointer = malloc(size);
    CHECK(pointer != nullptr);
    memset(pointer, 0xa5, size);
    track(pointer, size, true);
    return pointer;
}
static inline void *checked_calloc(size_t count, size_t size) {
    if (++state.array_calls == state.faults.fail_array_at)
        return nullptr;
    void *pointer = calloc(count, size);
    CHECK(pointer != nullptr);
    track(pointer, count * size, false);
    return pointer;
}
static inline void checked_free(void *pointer) {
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

static inline jboolean JNICALL jni_exception_check(JNIEnv *) {
    return state.pending == NO_EXCEPTION ? JNI_FALSE : JNI_TRUE;
}
static inline jclass JNICALL jni_find_class(JNIEnv *, const char *name) {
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
static inline jint JNICALL jni_throw_new(JNIEnv *, jclass clazz, const char *message) {
    CHECK(state.pending == NO_EXCEPTION);
    CHECK(clazz == (jclass)&exception_class);
    CHECK(exception_class.local_refs > 0);
    CHECK(message != nullptr && message[0] != '\0');
    ++state.throw_calls;
    state.pending = RUNTIME_EXCEPTION;
    return 0;
}
static inline void JNICALL jni_delete_local_ref(JNIEnv *, jobject ref) {
    /* DeleteLocalRef and ReleaseString*Chars are legal while an exception is pending. */
    if (ref == nullptr)
        return; /* JNI specifies DeleteLocalRef(nullptr) as a no-op. */
    struct Object *value = object(ref);
    CHECK(value->local_refs > 0);
    --value->local_refs;
    --state.local_refs;
}
static inline jint JNICALL jni_ensure_local_capacity(JNIEnv *, jint capacity) {
    CHECK(state.pending == NO_EXCEPTION);
    CHECK(capacity == 1 && state.local_refs == 0);
    if (++state.capacity_calls == state.faults.fail_capacity_at) {
        state.pending = OUT_OF_MEMORY;
        return JNI_ERR;
    }
    return JNI_OK;
}
static inline jsize JNICALL jni_array_length(JNIEnv *, jarray array) {
    CHECK(state.pending == NO_EXCEPTION);
    struct Object *value = object(array);
    CHECK(value->kind == STRING_ARRAY || value->kind == PID_ARRAY);
    if (++state.length_calls == state.faults.fail_length_at) {
        state.pending = OUT_OF_MEMORY;
        return 0;
    }
    return value->length;
}
static inline jobject JNICALL jni_array_element(JNIEnv *, jobjectArray array, jsize index) {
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
static inline jsize JNICALL jni_get_string_length(JNIEnv *, jstring string) {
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
static inline const jchar *JNICALL jni_get_chars(JNIEnv *, jstring string, jboolean *) {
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
static inline void JNICALL jni_release_chars(JNIEnv *, jstring string, const jchar *chars) {
    CHECK(state.active_chars == 1 && state.chars.string == string && state.chars.chars == chars);
    free(state.chars.chars);
    state.chars = (struct Chars){0};
    --state.active_chars;
}
static inline void JNICALL jni_set_pid(JNIEnv *, jintArray array, jsize start, jsize length,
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
static inline void *JNICALL jni_get_critical(JNIEnv *, jarray, jboolean *) {
    fail("subprocess setup must use SetIntArrayRegion, not a critical array", __LINE__);
}
[[maybe_unused]] static const struct JNINativeInterface_ callbacks = {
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
[[maybe_unused]] static JNIEnv environment = &callbacks;

static inline int fake_open(const char *path, int flags, ...) {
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
static inline int fake_close(int fd) {
    CHECK(fd == PTM_FD && state.ptm_open);
    ++state.close_calls;
    state.ptm_open = false;
    return 0;
}
static inline int fake_grantpt(int fd) {
    CHECK(fd == PTM_FD);
    return state.faults.native_fault == GRANT_FAIL ? -1 : 0;
}
static inline int fake_unlockpt(int fd) {
    CHECK(fd == PTM_FD);
    return state.faults.native_fault == UNLOCK_FAIL ? -1 : 0;
}
#ifdef __APPLE__
static inline char *fake_ptsname(int fd) {
    static char devname[] = "/never/opened";
    CHECK(fd == PTM_FD && state.ptm_open);
    return state.faults.native_fault == PTSNAME_FAIL ? nullptr : devname;
}
#else
static inline int fake_ptsname_r(int fd, char *buffer, size_t size) {
    CHECK(fd == PTM_FD && state.ptm_open);
    CHECK(size >= sizeof("/never/opened"));
    if (state.faults.native_fault == PTSNAME_FAIL)
        return -1;
    memcpy(buffer, "/never/opened", sizeof("/never/opened"));
    return 0;
}
#endif
static inline int fake_tcgetattr(int fd, struct termios *value) {
    CHECK(fd == PTM_FD && state.ptm_open);
    memset(value, 0, sizeof(*value));
    return 0;
}
static inline int fake_tcsetattr(int fd, int action, const struct termios *value) {
    CHECK(fd == PTM_FD && state.ptm_open && action == TCSANOW && value != nullptr);
    ++state.tcsetattr_calls;
    if (state.faults.tcsetattr_eintr_once) {
        state.faults.tcsetattr_eintr_once = false;
        errno = EINTR;
        return -1;
    }
    return 0;
}
static inline int fake_ioctl(int fd, unsigned long request, ...) {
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
static inline pid_t fake_fork(void) {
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
static inline int fake_kill(pid_t pid, int sig) {
    CHECK(pid == CHILD_PID && sig == SIGKILL);
    ++state.kill_calls;
    return 0;
}
static inline pid_t fake_waitpid(pid_t pid, int *status, int options) {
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
static inline int fake_execve(const char *path, char *const argv[], char *const[]) {
    ++exec_mock.calls;
    if (exec_mock.shell_fallback && exec_mock.shell && strcmp(path, exec_mock.shell) == 0) {
        CHECK(argv[0] && strcmp(argv[0], exec_mock.shell) == 0);
        CHECK(argv[1] && exec_mock.target && strcmp(argv[1], exec_mock.target) == 0);
        CHECK(argv[2] && strcmp(argv[2], "--flag") == 0 && argv[3] == nullptr);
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
        CHECK(argv[0] && exec_mock.command && strcmp(argv[0], exec_mock.command) == 0);
        CHECK(argv[1] && strcmp(argv[1], "--flag") == 0 && argv[2] == nullptr);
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

static inline void reset(const char *name) {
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

#endif
