/*
 * Included-source fault tests for the real terminal-emulator JNI entry point.
 * All PTM operations and fork() are stubs: no real PTY, fork, child or JVM.
 * Fake JNI callbacks enforce pending-exception rules, reference ownership and
 * string release pairing (with fresh heap copies so ASan catches UAF). Tracked
 * native allocations must all be freed per case.
 * This is not an Android/ART integration test or proof of child reaping.
 */
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <signal.h>
#include <stdarg.h>
#include <stdbool.h>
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
    bool active;
};
struct Utf {
    jstring string;
    char *chars;
    bool active;
};
struct Chars {
    jstring string;
    jchar *chars;
    bool active;
};
struct State {
    const char *name;
    enum Pending pending;
    enum NativeFault native_fault;
    int fail_array_at, fail_string_alloc_at, fail_utf_at, fail_string_length_at;
    int fail_element_at, fail_length_at;
    bool fail_find_class;
    bool open_eintr_once, tcsetattr_eintr_once, ioctl_eintr_once, waitpid_eintr_once;
    int array_calls, string_alloc_calls, utf_calls, string_length_calls;
    int element_calls, length_calls;
    int active_blocks, active_utf, active_chars, local_refs;
    int find_class_calls, throw_calls, pid_copy_calls, critical_calls;
    int open_calls, close_calls, tcsetattr_calls, ioctl_calls, fork_calls;
    int kill_calls, waitpid_calls;
    int waitpid_status;
    int expected_blocks_at_fork;
    unsigned short expected_ws_row, expected_ws_col, expected_ws_xpixel, expected_ws_ypixel;
    const char *forbid_block_text_at_fork;
    const char *require_block_text_at_fork[3];
    bool ptm_open;
    struct Block blocks[MAX_BLOCKS];
    struct Utf utf[8];
    struct Chars chars[8];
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

static void no_pending_exception(void) {
    CHECK(state.pending == NO_EXCEPTION);
}
static struct Object *object(jobject value) {
    CHECK(value != nullptr);
    return (struct Object *)value;
}
static void add_local_ref(struct Object *value) {
    ++value->local_refs;
    ++state.local_refs;
}
static void track(void *pointer, size_t size) {
    CHECK(pointer != nullptr);
    for (int i = 0; i < MAX_BLOCKS; ++i) {
        if (!state.blocks[i].active) {
            state.blocks[i] = (struct Block){pointer, size, true};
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
[[maybe_unused]] static void *checked_malloc(size_t size) {
    if (++state.string_alloc_calls == state.fail_string_alloc_at)
        return nullptr;
    void *pointer = malloc(size);
    CHECK(pointer != nullptr);
    memset(pointer, 0xa5, size);
    track(pointer, size);
    return pointer;
}
[[maybe_unused]] static void *checked_calloc(size_t count, size_t size) {
    if (++state.array_calls == state.fail_array_at)
        return nullptr;
    void *pointer = calloc(count, size);
    CHECK(pointer != nullptr);
    track(pointer, count * size);
    return pointer;
}
[[maybe_unused]] static char *checked_strdup(const char *text) {
    if (++state.string_alloc_calls == state.fail_string_alloc_at)
        return nullptr;
    size_t size = strlen(text) + 1u;
    char *pointer = strdup(text);
    CHECK(pointer != nullptr);
    track(pointer, size);
    return pointer;
}
static void checked_free(void *pointer) {
    if (!pointer)
        return;
    for (int i = 0; i < MAX_BLOCKS; ++i) {
        if (state.blocks[i].active && state.blocks[i].pointer == pointer) {
            state.blocks[i].active = false;
            --state.active_blocks;
            free(pointer);
            return;
        }
    }
    fail("free must own a live allocation (no invalid/double free)", __LINE__);
}

static jboolean JNICALL jni_exception_check(JNIEnv *env) {
    (void)env;
    return state.pending == NO_EXCEPTION ? JNI_FALSE : JNI_TRUE;
}
static jclass JNICALL jni_find_class(JNIEnv *env, const char *name) {
    (void)env;
    no_pending_exception();
    CHECK(strcmp(name, "java/lang/RuntimeException") == 0);
    ++state.find_class_calls;
    if (state.fail_find_class) {
        state.pending = CLASS_LOOKUP_EXCEPTION;
        return nullptr;
    }
    add_local_ref(&exception_class);
    return (jclass)&exception_class;
}
static jint JNICALL jni_throw_new(JNIEnv *env, jclass clazz, const char *message) {
    (void)env;
    no_pending_exception();
    CHECK(clazz == (jclass)&exception_class);
    CHECK(exception_class.local_refs > 0);
    CHECK(message != nullptr && message[0] != '\0');
    ++state.throw_calls;
    state.pending = RUNTIME_EXCEPTION;
    return 0;
}
static void JNICALL jni_delete_local_ref(JNIEnv *env, jobject ref) {
    (void)env;
    /* DeleteLocalRef and ReleaseString*Chars are legal while an exception is pending. */
    if (ref == nullptr)
        return; /* JNI specifies DeleteLocalRef(nullptr) as a no-op. */
    struct Object *value = object(ref);
    CHECK(value->local_refs > 0);
    --value->local_refs;
    --state.local_refs;
}
static jsize JNICALL jni_array_length(JNIEnv *env, jarray array) {
    (void)env;
    no_pending_exception();
    struct Object *value = object(array);
    CHECK(value->kind == STRING_ARRAY || value->kind == PID_ARRAY);
    if (++state.length_calls == state.fail_length_at) {
        state.pending = OUT_OF_MEMORY;
        return 0;
    }
    return value->length;
}
static jobject JNICALL jni_array_element(JNIEnv *env, jobjectArray array, jsize index) {
    (void)env;
    no_pending_exception();
    struct Object *value = object(array);
    CHECK(value->kind == STRING_ARRAY);
    CHECK(index >= 0 && index < value->length);
    if (++state.element_calls == state.fail_element_at) {
        state.pending = OUT_OF_MEMORY;
        return nullptr;
    }
    jobject result = value->elements[index];
    if (result)
        add_local_ref(object(result));
    return result;
}
static jsize JNICALL jni_get_string_length(JNIEnv *env, jstring string) {
    (void)env;
    no_pending_exception();
    struct Object *value = object(string);
    CHECK(value->kind == STRING);
    if (++state.string_length_calls == state.fail_string_length_at) {
        state.pending = OUT_OF_MEMORY;
        return 0;
    }
    if (value->utf16 != nullptr)
        return value->utf16_length;
    CHECK(value->text != nullptr);
    return (jsize)strlen(value->text);
}
static const jchar *JNICALL jni_get_chars(JNIEnv *env, jstring string, jboolean *copy) {
    (void)env;
    no_pending_exception();
    struct Object *value = object(string);
    CHECK(value->kind == STRING);
    if (++state.utf_calls == state.fail_utf_at) {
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
    if (copy)
        *copy = JNI_TRUE;
    for (int i = 0; i < 8; ++i) {
        if (!state.chars[i].active) {
            state.chars[i] = (struct Chars){string, buffer, true};
            ++state.active_chars;
            return buffer;
        }
    }
    free(buffer);
    fail("UTF-16 tracking capacity", __LINE__);
    return nullptr;
}
static void JNICALL jni_release_chars(JNIEnv *env, jstring string, const jchar *chars) {
    (void)env;
    CHECK(string != nullptr && chars != nullptr);
    for (int i = 0; i < 8; ++i) {
        if (state.chars[i].active && state.chars[i].string == string &&
            state.chars[i].chars == chars) {
            state.chars[i].active = false;
            --state.active_chars;
            free(state.chars[i].chars);
            state.chars[i].chars = nullptr;
            return;
        }
    }
    fail("UTF-16 release must match the acquired jstring and pointer", __LINE__);
}
static const char *JNICALL jni_get_utf(JNIEnv *env, jstring string, jboolean *copy) {
    (void)env;
    no_pending_exception();
    struct Object *value = object(string); /* Rejects unchecked null cmd/cwd/elements. */
    CHECK(value->kind == STRING && value->text != nullptr);
    if (++state.utf_calls == state.fail_utf_at) {
        state.pending = OUT_OF_MEMORY;
        return nullptr;
    }
    size_t size = strlen(value->text) + 1u;
    char *buffer = (char *)malloc(size);
    CHECK(buffer != nullptr);
    memcpy(buffer, value->text, size);
    if (copy)
        *copy = JNI_TRUE;
    for (int i = 0; i < 8; ++i) {
        if (!state.utf[i].active) {
            state.utf[i] = (struct Utf){string, buffer, true};
            ++state.active_utf;
            return buffer;
        }
    }
    free(buffer);
    fail("UTF tracking capacity", __LINE__);
    return nullptr;
}
static void JNICALL jni_release_utf(JNIEnv *env, jstring string, const char *chars) {
    (void)env;
    CHECK(string != nullptr && chars != nullptr);
    for (int i = 0; i < 8; ++i) {
        if (state.utf[i].active && state.utf[i].string == string && state.utf[i].chars == chars) {
            state.utf[i].active = false;
            --state.active_utf;
            free(state.utf[i].chars);
            state.utf[i].chars = nullptr;
            return;
        }
    }
    fail("UTF release must match the acquired jstring and pointer", __LINE__);
}
static void JNICALL jni_set_pid(JNIEnv *env, jintArray array, jsize start, jsize length,
                                const jint *data) {
    (void)env;
    no_pending_exception();
    CHECK(array == (jintArray)&pid_array);
    CHECK(start == 0 && length == 1 && pid_array.length >= 1);
    CHECK(data != nullptr && *data == CHILD_PID);
    CHECK(state.active_blocks == 0 && state.active_utf == 0 && state.active_chars == 0 &&
          state.local_refs == 0);
    ++state.pid_copy_calls;
    if (state.native_fault == PID_COPY_FAIL) {
        state.pending = OUT_OF_MEMORY;
        return;
    }
    pid_array.pids[0] = *data;
}
/* Old source can run far enough to produce a useful regression failure. */
static void *JNICALL jni_get_critical(JNIEnv *env, jarray array, jboolean *copy) {
    (void)env;
    no_pending_exception();
    CHECK(array == (jarray)&pid_array && pid_array.length >= 1);
    if (copy)
        *copy = JNI_FALSE;
    ++state.critical_calls;
    return pid_array.pids;
}
static void JNICALL jni_release_critical(JNIEnv *env, jarray array, void *data, jint mode) {
    (void)env;
    CHECK(array == (jarray)&pid_array && data == pid_array.pids && mode == 0);
}
static const struct JNINativeInterface_ callbacks = {
    .FindClass = jni_find_class,
    .ThrowNew = jni_throw_new,
    .DeleteLocalRef = jni_delete_local_ref,
    .GetStringLength = jni_get_string_length,
    .GetStringChars = jni_get_chars,
    .ReleaseStringChars = jni_release_chars,
    .GetArrayLength = jni_array_length,
    .GetObjectArrayElement = jni_array_element,
    .GetStringUTFChars = jni_get_utf,
    .ReleaseStringUTFChars = jni_release_utf,
    .SetIntArrayRegion = jni_set_pid,
    .GetPrimitiveArrayCritical = jni_get_critical,
    .ReleasePrimitiveArrayCritical = jni_release_critical,
    .ExceptionCheck = jni_exception_check,
};
static JNIEnv environment = &callbacks;

static int fake_open(const char *path, int flags, ...) {
    CHECK(strcmp(path, "/dev/ptmx") == 0 && flags == (O_RDWR | O_CLOEXEC));
    CHECK(!state.ptm_open);
    ++state.open_calls;
    if (state.open_eintr_once) {
        state.open_eintr_once = false;
        errno = EINTR;
        return -1;
    }
    if (state.native_fault == OPEN_FAIL) {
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
    CHECK(fd == PTM_FD && state.ptm_open);
    return state.native_fault == GRANT_FAIL ? -1 : 0;
}
static int fake_unlockpt(int fd) {
    CHECK(fd == PTM_FD && state.ptm_open);
    return state.native_fault == UNLOCK_FAIL ? -1 : 0;
}
#ifdef __APPLE__
static char *fake_ptsname(int fd) {
    static char devname[] = "/never/opened";
    CHECK(fd == PTM_FD && state.ptm_open);
    return state.native_fault == PTSNAME_FAIL ? nullptr : devname;
}
#endif
[[maybe_unused]] static int fake_ptsname_r(int fd, char *buffer, size_t size) {
    CHECK(fd == PTM_FD && state.ptm_open);
    CHECK(size >= sizeof("/never/opened"));
    if (state.native_fault == PTSNAME_FAIL)
        return -1;
    memcpy(buffer, "/never/opened", sizeof("/never/opened"));
    return 0;
}
static int fake_tcgetattr(int fd, struct termios *value) {
    CHECK(fd == PTM_FD && state.ptm_open);
    memset(value, 0, sizeof(*value));
    return 0;
}
static int fake_tcsetattr(int fd, int action, const struct termios *value) {
    CHECK(fd == PTM_FD && state.ptm_open && action == TCSANOW && value != nullptr);
    ++state.tcsetattr_calls;
    if (state.tcsetattr_eintr_once) {
        state.tcsetattr_eintr_once = false;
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
    CHECK(size != nullptr && size->ws_row == state.expected_ws_row &&
          size->ws_col == state.expected_ws_col && size->ws_xpixel == state.expected_ws_xpixel &&
          size->ws_ypixel == state.expected_ws_ypixel);
    va_end(ap);
    if (state.ioctl_eintr_once) {
        state.ioctl_eintr_once = false;
        errno = EINTR;
        return -1;
    }
    return 0;
}
static pid_t fake_fork(void) {
    CHECK(state.ptm_open);
    /* Resources must survive until fork, not merely be absent at JNI return. */
    CHECK(state.active_blocks == state.expected_blocks_at_fork);
    CHECK(state.active_utf == 0 && state.active_chars == 0 && state.local_refs == 0);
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
    return state.native_fault == FORK_FAIL ? (pid_t)-1 : (pid_t)CHILD_PID;
}
[[maybe_unused]] static int fake_kill(pid_t pid, int sig) {
    CHECK(pid == CHILD_PID && sig == SIGKILL);
    ++state.kill_calls;
    return 0;
}
[[maybe_unused]] static pid_t fake_waitpid(pid_t pid, int *status, int options) {
    CHECK(pid == CHILD_PID && options == 0);
    ++state.waitpid_calls;
    if (state.waitpid_eintr_once) {
        state.waitpid_eintr_once = false;
        errno = EINTR;
        return -1;
    }
    if (status != nullptr)
        *status = state.waitpid_status;
    return pid;
}

static void copy_mock_string(char *dst, size_t cap, const char *src) {
    int written = snprintf(dst, cap, "%s", src != nullptr ? src : "");
    CHECK(written >= 0 && (size_t)written < cap);
}

struct ExecMock {
    int calls;
    const char *target_path;
    int eloop_once_for_loop_dir;
    int enoexec_once;
    char last_path[256];
    char last_argv0[256];
    char last_argv1[256];
    char last_argv2[256];
};
[[maybe_unused]] static struct ExecMock exec_mock;

[[maybe_unused]] static int fake_execve(const char *path, char *const argv[], char *const envp[]) {
    (void)envp;
    ++exec_mock.calls;
    copy_mock_string(exec_mock.last_path, sizeof(exec_mock.last_path), path);
    copy_mock_string(exec_mock.last_argv0, sizeof(exec_mock.last_argv0),
                     (argv && argv[0]) ? argv[0] : "");
    copy_mock_string(exec_mock.last_argv1, sizeof(exec_mock.last_argv1),
                     (argv && argv[0] && argv[1]) ? argv[1] : "");
    copy_mock_string(exec_mock.last_argv2, sizeof(exec_mock.last_argv2),
                     (argv && argv[0] && argv[1] && argv[2]) ? argv[2] : "");
    if (strncmp(path, "/denied/", 8) == 0) {
        errno = EACCES;
        return -1;
    }
    if (exec_mock.eloop_once_for_loop_dir && strncmp(path, "/loop/", 6) == 0) {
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
    if (exec_mock.target_path && strcmp(path, exec_mock.target_path) == 0) {
        if (exec_mock.enoexec_once) {
            exec_mock.enoexec_once = 0;
            errno = ENOEXEC;
            return -1;
        }
        errno = 0;
        return 0;
    }
    errno = ENOENT;
    return -1;
}

#define malloc checked_malloc
#define calloc checked_calloc
#define strdup checked_strdup
#define free checked_free
#define open fake_open
#define close fake_close
#define grantpt fake_grantpt
#define unlockpt fake_unlockpt
#ifdef __APPLE__
#define ptsname fake_ptsname
#endif
#define ptsname_r fake_ptsname_r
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
#undef strdup
#undef free
#undef open
#undef close
#undef grantpt
#undef unlockpt
#ifdef __APPLE__
#undef ptsname
#endif
#undef ptsname_r
#undef tcgetattr
#undef tcsetattr
#undef ioctl
#undef fork
#undef kill
#undef waitpid
#undef execve

static void reset(const char *name) {
    CHECK(state.active_blocks == 0 && state.active_utf == 0 && state.active_chars == 0 &&
          state.local_refs == 0 && !state.ptm_open);
    memset(&state, 0, sizeof(state));
    state.name = name;
    state.expected_ws_row = 24;
    state.expected_ws_col = 80;
    state.expected_ws_xpixel = 640;
    state.expected_ws_ypixel = 384;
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
    enum NativeFault native_fault;
    int fail_array_at, fail_string_alloc_at, fail_utf_at, fail_string_length_at;
    int fail_element_at, fail_length_at;
    int null_element; /* 1..4 for argv[0..1], envp[0..1]. */
    bool null_cmd, null_cwd, null_pid, empty_pid, fail_find_class, empty_vectors;
    bool open_eintr_once, tcsetattr_eintr_once, ioctl_eintr_once, waitpid_eintr_once;
    bool duplicate_env;
};
static void run_case(const struct Case *test) {
    reset(test->name);
    state.native_fault = test->native_fault;
    state.fail_array_at = test->fail_array_at;
    state.fail_string_alloc_at = test->fail_string_alloc_at;
    state.fail_utf_at = test->fail_utf_at;
    state.fail_string_length_at = test->fail_string_length_at;
    state.fail_element_at = test->fail_element_at;
    state.fail_length_at = test->fail_length_at;
    state.fail_find_class = test->fail_find_class;
    state.open_eintr_once = test->open_eintr_once;
    state.tcsetattr_eintr_once = test->tcsetattr_eintr_once;
    state.ioctl_eintr_once = test->ioctl_eintr_once;
    state.waitpid_eintr_once = test->waitpid_eintr_once;
    state.expected_blocks_at_fork = test->empty_vectors ? 2 : 8;
    if (test->duplicate_env) {
        env0.text = "DUP=first";
        env1.text = "KEEP=1";
        env2.text = "DUP=second";
        env_array.length = 3;
        env_array.elements[0] = (jobject)&env0;
        env_array.elements[1] = (jobject)&env1;
        env_array.elements[2] = (jobject)&env2;
        /* 1 argv_storage + 2 args + 1 envp + 2 surviving env entries + cwd + cmd = 8. */
        state.expected_blocks_at_fork = 8;
        state.forbid_block_text_at_fork = "DUP=first";
        state.require_block_text_at_fork[0] = "KEEP=1";
        state.require_block_text_at_fork[1] = "DUP=second";
    }
    if (test->empty_pid)
        pid_array.length = 0;
    if (test->null_element > 0 && test->null_element <= 2)
        args_array.elements[test->null_element - 1] = nullptr;
    if (test->null_element > 2)
        env_array.elements[test->null_element - 3] = nullptr;
    jint result = Java_com_termux_terminal_JNI_createSubprocess(
        &environment, nullptr, test->null_cmd ? nullptr : (jstring)&command,
        test->null_cwd ? nullptr : (jstring)&directory,
        test->empty_vectors ? nullptr : (jobjectArray)&args_array,
        test->empty_vectors ? nullptr : (jobjectArray)&env_array,
        test->null_pid ? nullptr : (jintArray)&pid_array, 24, 80, 8, 16);
    CHECK(state.pending == test->expected_exception);
    CHECK(state.active_blocks == 0 && state.active_utf == 0 && state.active_chars == 0 &&
          state.local_refs == 0);
    CHECK(state.critical_calls == 0);
    CHECK(pid_array.pids[1] == UNSET_PID); /* Only one jint may be written. */
    if (test->expected_exception == NO_EXCEPTION) {
        CHECK(result == PTM_FD && state.ptm_open);
        CHECK(pid_array.pids[0] == CHILD_PID && state.pid_copy_calls == 1);
        CHECK(state.fork_calls == 1 && state.close_calls == 0);
        CHECK(state.kill_calls == 0 && state.waitpid_calls == 0);
        CHECK(state.open_calls == (test->open_eintr_once ? 2 : 1));
        CHECK(state.tcsetattr_calls == (test->tcsetattr_eintr_once ? 2 : 1));
        CHECK(state.ioctl_calls == (test->ioctl_eintr_once ? 2 : 1));
        fake_close(result); /* The successful caller owns the returned PTM. */
    } else {
        CHECK(result == -1 && !state.ptm_open);
        CHECK(pid_array.pids[0] == UNSET_PID);
        CHECK(state.pid_copy_calls == (test->native_fault == PID_COPY_FAIL ? 1 : 0));
        CHECK(state.fork_calls ==
              (test->native_fault == FORK_FAIL || test->native_fault == PID_COPY_FAIL ? 1 : 0));
        CHECK(state.close_calls == (test->native_fault >= GRANT_FAIL ? 1 : 0));
        CHECK(state.kill_calls == (test->native_fault == PID_COPY_FAIL ? 1 : 0));
        int expected_waitpid =
            test->native_fault == PID_COPY_FAIL ? (test->waitpid_eintr_once ? 2 : 1) : 0;
        CHECK(state.waitpid_calls == expected_waitpid);
        if (test->expected_exception == OUT_OF_MEMORY)
            CHECK(state.find_class_calls == 0 && state.throw_calls == 0);
        if (test->fail_utf_at)
            CHECK(state.utf_calls == test->fail_utf_at);
        if (test->fail_length_at)
            CHECK(state.length_calls == test->fail_length_at);
        if (test->null_cmd || test->null_cwd || test->null_pid || test->empty_pid ||
            test->fail_length_at == 1 || test->fail_length_at == 2) {
            CHECK(state.array_calls == 0 && state.utf_calls == 0 && state.open_calls == 0);
        }
    }
    printf("PASS %s\n", test->name);
}

static void run_utf16_conversion_tests(void) {
    reset("utf16-to-utf8-encoding");
    /* Supplementary U+1F642 (surrogate pair D83D DE42), 2-byte U+00E9, 3-byte U+4E2D. */
    static const jchar emoji_path[] = {'/',    't', 'm',    'p', '/',   0xD83D,
                                       0xDE42, '-', 0x00E9, '-', 0x4E2D};
    static const jchar lone_surrogates[] = {'a', 0xD83D, 'b', 0xDE42, 0xD800};
    static const jchar empty_units[] = {0};
    struct Object emoji_obj = {
        .kind = STRING, .utf16 = emoji_path, .utf16_length = (jsize)(sizeof(emoji_path) / 2u)};
    struct Object lone_obj = {.kind = STRING,
                              .utf16 = lone_surrogates,
                              .utf16_length = (jsize)(sizeof(lone_surrogates) / 2u)};
    struct Object empty_obj = {.kind = STRING, .utf16 = empty_units, .utf16_length = 0};

    char const *err = nullptr;
    char *encoded_emoji = jstring_to_utf8(&environment, (jstring)&emoji_obj, &err);
    CHECK(encoded_emoji != nullptr && err == nullptr);
    CHECK(strcmp(encoded_emoji, "/tmp/\xF0\x9F\x99\x82-\xC3\xA9-\xE4\xB8\xAD") == 0);
    checked_free(encoded_emoji);

    char *encoded_lone = jstring_to_utf8(&environment, (jstring)&lone_obj, &err);
    CHECK(encoded_lone != nullptr && err == nullptr);
    CHECK(strcmp(encoded_lone, "a\xEF\xBF\xBD"
                               "b\xEF\xBF\xBD\xEF\xBF\xBD") == 0);
    checked_free(encoded_lone);

    char *encoded_empty = jstring_to_utf8(&environment, (jstring)&empty_obj, &err);
    CHECK(encoded_empty != nullptr && err == nullptr && encoded_empty[0] == '\0');
    checked_free(encoded_empty);

    /* End-to-end createSubprocess with supplementary code point and lone surrogate. */
    command = emoji_obj;
    arg0 = lone_obj;
    state.expected_blocks_at_fork = 8;
    state.require_block_text_at_fork[0] = "/tmp/\xF0\x9F\x99\x82-\xC3\xA9-\xE4\xB8\xAD";
    state.require_block_text_at_fork[1] = "a\xEF\xBF\xBD"
                                          "b\xEF\xBF\xBD\xEF\xBF\xBD";
    jint fd = Java_com_termux_terminal_JNI_createSubprocess(
        &environment, nullptr, (jstring)&command, (jstring)&directory, (jobjectArray)&args_array,
        (jobjectArray)&env_array, (jintArray)&pid_array, 24, 80, 8, 16);
    CHECK(fd == PTM_FD && state.pending == NO_EXCEPTION && state.ptm_open);
    CHECK(state.active_blocks == 0 && state.active_chars == 0 && state.local_refs == 0);
    fake_close(fd);

    /* Embedded NUL must be rejected with RuntimeException and zero leaks. */
    reset("utf16-embedded-nul-rejected");
    static const jchar nul_units[] = {'o', 'k', 0x0000, 'x'};
    arg1 = (struct Object){
        .kind = STRING, .utf16 = nul_units, .utf16_length = (jsize)(sizeof(nul_units) / 2u)};
    fd = Java_com_termux_terminal_JNI_createSubprocess(
        &environment, nullptr, (jstring)&command, (jstring)&directory, (jobjectArray)&args_array,
        (jobjectArray)&env_array, (jintArray)&pid_array, 24, 80, 8, 16);
    CHECK(fd == -1 && state.pending == RUNTIME_EXCEPTION && !state.ptm_open);
    CHECK(state.active_blocks == 0 && state.active_chars == 0 && state.local_refs == 0);
    CHECK(state.open_calls == 0);

    reset("utf16-embedded-nul-in-cmd");
    command = (struct Object){
        .kind = STRING, .utf16 = nul_units, .utf16_length = (jsize)(sizeof(nul_units) / 2u)};
    fd = Java_com_termux_terminal_JNI_createSubprocess(
        &environment, nullptr, (jstring)&command, (jstring)&directory, (jobjectArray)&args_array,
        (jobjectArray)&env_array, (jintArray)&pid_array, 24, 80, 8, 16);
    CHECK(fd == -1 && state.pending == RUNTIME_EXCEPTION && !state.ptm_open);
    CHECK(state.active_blocks == 0 && state.active_chars == 0 && state.local_refs == 0);
    CHECK(state.open_calls == 0);

    /* Also exercise fresh-copy allocation/release of jni_get_utf/jni_release_utf (R16-5). */
    reset("utf-stub-fresh-copy");
    jboolean is_copy = JNI_FALSE;
    const char *copy = callbacks.GetStringUTFChars(&environment, (jstring)&command, &is_copy);
    CHECK(copy != nullptr && is_copy == JNI_TRUE && copy != command.text);
    CHECK(strcmp(copy, command.text) == 0 && state.active_utf == 1);
    callbacks.ReleaseStringUTFChars(&environment, (jstring)&command, copy);
    CHECK(state.active_utf == 0);
    puts("PASS utf16-to-utf8-encoding");
}

static void run_jni_entry_guard_tests(void) {
    /* R06-15 & R16-7: JNI_waitFor(<=0), waitpid EINTR retry, JNI_close(<0), JNI_setPtyWindowSize.
     */
    reset("jni-entry-guards");
    CHECK(Java_com_termux_terminal_JNI_waitFor(&environment, nullptr, 0) == 1);
    CHECK(Java_com_termux_terminal_JNI_waitFor(&environment, nullptr, -1) == 1);
    CHECK(Java_com_termux_terminal_JNI_waitFor(&environment, nullptr, -42) == 1);
    CHECK(state.waitpid_calls == 0);

    state.waitpid_eintr_once = true;
    state.waitpid_status = 7 << 8; /* WIFEXITED with WEXITSTATUS == 7 */
    CHECK(Java_com_termux_terminal_JNI_waitFor(&environment, nullptr, CHILD_PID) == 7);
    CHECK(state.waitpid_calls == 2);

    Java_com_termux_terminal_JNI_close(&environment, nullptr, -1);
    Java_com_termux_terminal_JNI_close(&environment, nullptr, -99);
    CHECK(state.close_calls == 0);

    state.ptm_open = true;
    Java_com_termux_terminal_JNI_close(&environment, nullptr, PTM_FD);
    CHECK(state.close_calls == 1 && !state.ptm_open);

    /* JNI_setPtyWindowSize: negative fd is no-op; valid fd retries EINTR with exact pixel dims. */
    Java_com_termux_terminal_JNI_setPtyWindowSize(&environment, nullptr, -1, 30, 100, 9, 18);
    CHECK(state.ioctl_calls == 0);

    state.ptm_open = true;
    state.ioctl_eintr_once = true;
    state.expected_ws_row = 30;
    state.expected_ws_col = 100;
    state.expected_ws_xpixel = 900;
    state.expected_ws_ypixel = 540;
    Java_com_termux_terminal_JNI_setPtyWindowSize(&environment, nullptr, PTM_FD, 30, 100, 9, 18);
    CHECK(state.ioctl_calls == 2);
    fake_close(PTM_FD);
    puts("PASS jni-entry-guards");
}

int main(int argc, char **argv) {
    const struct Case cases[] = {
        {.name = "success"},
        {.name = "eintr-retries-open-tcsetattr-ioctl",
         .open_eintr_once = true,
         .tcsetattr_eintr_once = true,
         .ioctl_eintr_once = true},
        {.name = "duplicate-env-last-wins", .duplicate_env = true},
        {.name = "null-argument-and-environment-vectors", .empty_vectors = true},
        {.name = "argv-array-allocation-failure",
         .expected_exception = RUNTIME_EXCEPTION,
         .fail_array_at = 1},
        {.name = "envp-array-allocation-failure-frees-argv",
         .expected_exception = RUNTIME_EXCEPTION,
         .fail_array_at = 2},
        {.name = "alloc-argv-first",
         .expected_exception = RUNTIME_EXCEPTION,
         .fail_string_alloc_at = 1},
        {.name = "alloc-argv-partial",
         .expected_exception = RUNTIME_EXCEPTION,
         .fail_string_alloc_at = 2},
        {.name = "alloc-envp-first",
         .expected_exception = RUNTIME_EXCEPTION,
         .fail_string_alloc_at = 3},
        {.name = "alloc-envp-partial",
         .expected_exception = RUNTIME_EXCEPTION,
         .fail_string_alloc_at = 4},
        {.name = "alloc-cwd-failure",
         .expected_exception = RUNTIME_EXCEPTION,
         .fail_string_alloc_at = 5},
        {.name = "alloc-cmd-failure",
         .expected_exception = RUNTIME_EXCEPTION,
         .fail_string_alloc_at = 6},
        {.name = "chars-argv-first", .expected_exception = OUT_OF_MEMORY, .fail_utf_at = 1},
        {.name = "chars-argv-partial", .expected_exception = OUT_OF_MEMORY, .fail_utf_at = 2},
        {.name = "chars-envp-first", .expected_exception = OUT_OF_MEMORY, .fail_utf_at = 3},
        {.name = "chars-envp-partial", .expected_exception = OUT_OF_MEMORY, .fail_utf_at = 4},
        {.name = "chars-cwd-stops-before-cmd",
         .expected_exception = OUT_OF_MEMORY,
         .fail_utf_at = 5},
        {.name = "chars-cmd-frees-cwd", .expected_exception = OUT_OF_MEMORY, .fail_utf_at = 6},
        {.name = "string-length-exception-envp",
         .expected_exception = OUT_OF_MEMORY,
         .fail_string_length_at = 3},
        {.name = "null-argv-first", .expected_exception = RUNTIME_EXCEPTION, .null_element = 1},
        {.name = "null-argv-partial", .expected_exception = RUNTIME_EXCEPTION, .null_element = 2},
        {.name = "null-envp-first", .expected_exception = RUNTIME_EXCEPTION, .null_element = 3},
        {.name = "null-envp-partial", .expected_exception = RUNTIME_EXCEPTION, .null_element = 4},
        {.name = "element-exception-argv-first",
         .expected_exception = OUT_OF_MEMORY,
         .fail_element_at = 1},
        {.name = "element-exception-argv-partial",
         .expected_exception = OUT_OF_MEMORY,
         .fail_element_at = 2},
        {.name = "element-exception-envp-first",
         .expected_exception = OUT_OF_MEMORY,
         .fail_element_at = 3},
        {.name = "element-exception-envp-partial",
         .expected_exception = OUT_OF_MEMORY,
         .fail_element_at = 4},
        {.name = "null-command", .expected_exception = RUNTIME_EXCEPTION, .null_cmd = true},
        {.name = "null-directory", .expected_exception = RUNTIME_EXCEPTION, .null_cwd = true},
        {.name = "null-pid-array", .expected_exception = RUNTIME_EXCEPTION, .null_pid = true},
        {.name = "empty-pid-array", .expected_exception = RUNTIME_EXCEPTION, .empty_pid = true},
        {.name = "pid-length-exception", .expected_exception = OUT_OF_MEMORY, .fail_length_at = 1},
        {.name = "args-length-exception", .expected_exception = OUT_OF_MEMORY, .fail_length_at = 2},
        {.name = "env-length-exception", .expected_exception = OUT_OF_MEMORY, .fail_length_at = 3},
        {.name = "exception-class-lookup-failure",
         .expected_exception = CLASS_LOOKUP_EXCEPTION,
         .null_pid = true,
         .fail_find_class = true},
        {.name = "ptm-open-failure",
         .expected_exception = RUNTIME_EXCEPTION,
         .native_fault = OPEN_FAIL},
        {.name = "ptm-grant-failure",
         .expected_exception = RUNTIME_EXCEPTION,
         .native_fault = GRANT_FAIL},
        {.name = "ptm-unlock-failure",
         .expected_exception = RUNTIME_EXCEPTION,
         .native_fault = UNLOCK_FAIL},
        {.name = "ptm-name-failure",
         .expected_exception = RUNTIME_EXCEPTION,
         .native_fault = PTSNAME_FAIL},
        {.name = "fork-failure",
         .expected_exception = RUNTIME_EXCEPTION,
         .native_fault = FORK_FAIL},
        {.name = "pid-copy-exception-closes-ptm-and-reaps-child",
         .expected_exception = OUT_OF_MEMORY,
         .native_fault = PID_COPY_FAIL},
        {.name = "pid-copy-exception-retries-waitpid-eintr",
         .expected_exception = OUT_OF_MEMORY,
         .native_fault = PID_COPY_FAIL,
         .waitpid_eintr_once = true},
    };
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
    CHECK(state.active_blocks == 0 && state.active_utf == 0 && state.active_chars == 0 &&
          state.local_refs == 0 && !state.ptm_open);
    puts("PASS pending-exception-helper");

    run_utf16_conversion_tests();
    run_jni_entry_guard_tests();

#ifdef TERMUX_BSHELL
    /* Verify async-signal-safe PATH lookup: empty cmd -> ENOENT without exec,
     * ELOOP/EISDIR/ENAMETOOLONG skipped, EACCES precedence, empty PATH segments,
     * slash cmd + ENOEXEC, and envp == NULL default PATH. */
    reset("execve-path-async-safe");
    memset(&exec_mock, 0, sizeof(exec_mock));
    char *empty_sh_argv[] = {nullptr, "", nullptr};
    char *path_env[] = {"PATH=/loop:/dir:/long:/good", nullptr};
    errno = 0;
    execve_with_path_async_safe("", empty_sh_argv, path_env);
    CHECK(errno == ENOENT && exec_mock.calls == 0);
    errno = 0;
    execve_with_path_async_safe(nullptr, empty_sh_argv, path_env);
    CHECK(errno == ENOENT && exec_mock.calls == 0);

    memset(&exec_mock, 0, sizeof(exec_mock));
    exec_mock.eloop_once_for_loop_dir = 1;
    exec_mock.target_path = "/good/tool";
    char *tool_sh_argv[] = {nullptr, "tool", "--ok", nullptr};
    execve_with_path_async_safe("tool", tool_sh_argv, path_env);
    CHECK(exec_mock.calls == 4);
    CHECK(strcmp(exec_mock.last_path, "/good/tool") == 0);
    CHECK(strcmp(exec_mock.last_argv0, "tool") == 0);
    CHECK(strcmp(exec_mock.last_argv1, "--ok") == 0);

    memset(&exec_mock, 0, sizeof(exec_mock));
    exec_mock.target_path = "/good/script";
    exec_mock.enoexec_once = 1;
    char *script_sh_argv[] = {nullptr, "script", "--flag", nullptr};
    execve_with_path_async_safe("script", script_sh_argv, path_env);
    CHECK(exec_mock.calls == 5);
    CHECK(strcmp(exec_mock.last_path, TERMUX_BSHELL) == 0);
    CHECK(strcmp(exec_mock.last_argv0, TERMUX_BSHELL) == 0);
    CHECK(strcmp(exec_mock.last_argv1, "/good/script") == 0);
    CHECK(strcmp(exec_mock.last_argv2, "--flag") == 0);

    /* Slash command + ENOEXEC falls back directly to TERMUX_BSHELL without PATH search. */
    memset(&exec_mock, 0, sizeof(exec_mock));
    exec_mock.target_path = "/opt/script";
    exec_mock.enoexec_once = 1;
    char *slash_sh_argv[] = {nullptr, "/opt/script", "--arg", nullptr};
    execve_with_path_async_safe("/opt/script", slash_sh_argv, path_env);
    CHECK(exec_mock.calls == 2);
    CHECK(strcmp(exec_mock.last_path, TERMUX_BSHELL) == 0);
    CHECK(strcmp(exec_mock.last_argv0, TERMUX_BSHELL) == 0);
    CHECK(strcmp(exec_mock.last_argv1, "/opt/script") == 0);
    CHECK(strcmp(exec_mock.last_argv2, "--arg") == 0);

    /* EACCES takes precedence over subsequent ENOENT/ELOOP errors. */
    memset(&exec_mock, 0, sizeof(exec_mock));
    exec_mock.eloop_once_for_loop_dir = 1;
    char *eacces_env[] = {"PATH=/denied:/missing:/loop", nullptr};
    char *loop_sh_argv[] = {nullptr, "tool", nullptr};
    errno = 0;
    execve_with_path_async_safe("tool", loop_sh_argv, eacces_env);
    CHECK(exec_mock.calls == 3);
    CHECK(errno == EACCES);

    /* Empty PATH segments resolve to current directory ("./cmd"). */
    memset(&exec_mock, 0, sizeof(exec_mock));
    exec_mock.target_path = "./tool";
    char *leading_empty_env[] = {"PATH=:/missing", nullptr};
    execve_with_path_async_safe("tool", loop_sh_argv, leading_empty_env);
    CHECK(exec_mock.calls == 1 && strcmp(exec_mock.last_path, "./tool") == 0);

    memset(&exec_mock, 0, sizeof(exec_mock));
    exec_mock.target_path = "./tool";
    char *trailing_empty_env[] = {"PATH=/missing:", nullptr};
    execve_with_path_async_safe("tool", loop_sh_argv, trailing_empty_env);
    CHECK(exec_mock.calls == 2 && strcmp(exec_mock.last_path, "./tool") == 0);

    memset(&exec_mock, 0, sizeof(exec_mock));
    exec_mock.target_path = "./tool";
    char *middle_empty_env[] = {"PATH=/missing::/other", nullptr};
    execve_with_path_async_safe("tool", loop_sh_argv, middle_empty_env);
    CHECK(exec_mock.calls == 2 && strcmp(exec_mock.last_path, "./tool") == 0);

    /* envp == NULL falls back to TERMUX_DEFPATH. */
    memset(&exec_mock, 0, sizeof(exec_mock));
    const char *defpath = TERMUX_DEFPATH;
    const char *first_colon = strchr(defpath, ':');
    size_t first_len = first_colon ? (size_t)(first_colon - defpath) : strlen(defpath);
    char expected_defpath_target[256];
    int written = snprintf(expected_defpath_target, sizeof(expected_defpath_target), "%.*s/tool",
                           (int)first_len, defpath);
    CHECK(written > 0 && (size_t)written < sizeof(expected_defpath_target));
    exec_mock.target_path = expected_defpath_target;
    execve_with_path_async_safe("tool", loop_sh_argv, nullptr);
    CHECK(exec_mock.calls == 1 && strcmp(exec_mock.last_path, expected_defpath_target) == 0);

    /* Exhausted PATH without EACCES matches Bionic exec.cpp: returns last candidate's errno. */
    memset(&exec_mock, 0, sizeof(exec_mock));
    exec_mock.eloop_once_for_loop_dir = 1;
    char *missing_then_loop_env[] = {"PATH=/missing:/loop", nullptr};
    errno = 0;
    execve_with_path_async_safe("tool", loop_sh_argv, missing_then_loop_env);
    CHECK(exec_mock.calls == 2);
    CHECK(errno == ELOOP);

    memset(&exec_mock, 0, sizeof(exec_mock));
    exec_mock.eloop_once_for_loop_dir = 1;
    char *loop_then_missing_env[] = {"PATH=/loop:/missing", nullptr};
    errno = 0;
    execve_with_path_async_safe("tool", loop_sh_argv, loop_then_missing_env);
    CHECK(exec_mock.calls == 2);
    CHECK(errno == ENOENT);
    puts("PASS execve-path-async-safe");
#endif
    printf("%zu included-source JNI fault cases passed; no real JVM, PTY or fork\n", count + 3);
    return 0;
}
