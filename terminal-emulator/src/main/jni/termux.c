#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <limits.h>
#include <paths.h>
#include <signal.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

#define TERMUX_UNUSED(x) x __attribute__((__unused__))
#ifdef __APPLE__
# define LACKS_PTSNAME_R
#endif
#ifdef _PATH_BSHELL
# define TERMUX_BSHELL _PATH_BSHELL
#elif defined(__ANDROID__)
# define TERMUX_BSHELL "/system/bin/sh"
#else
# define TERMUX_BSHELL "/bin/sh"
#endif
#ifdef _PATH_DEFPATH
# define TERMUX_DEFPATH _PATH_DEFPATH
#elif defined(__ANDROID__)
# define TERMUX_DEFPATH "/system/bin:/system/xbin"
#else
# define TERMUX_DEFPATH "/bin:/usr/bin"
#endif

static int throw_runtime_exception(JNIEnv* env, char const* message)
{
    // Preserve the original exception, notably OutOfMemoryError from JNI string access.
    if ((*env)->ExceptionCheck(env)) return -1;
    jclass exClass = (*env)->FindClass(env, "java/lang/RuntimeException");
    if (exClass) {
        (*env)->ThrowNew(env, exClass, message);
        (*env)->DeleteLocalRef(env, exClass);
    }
    return -1;
}

static void free_string_array(char** array)
{
    if (!array) return;
    for (char** item = array; *item; ++item) free(*item);
    free(array);
}

static unsigned short clamp_u16_dim(jint value)
{
    if (value <= 0) return 0;
    if (value > USHRT_MAX) return USHRT_MAX;
    return (unsigned short) value;
}

static unsigned short clamp_u16_product(jint a, jint b)
{
    if (a <= 0 || b <= 0) return 0;
    uint64_t product = (uint64_t) a * (uint64_t) b;
    return product > USHRT_MAX ? USHRT_MAX : (unsigned short) product;
}

static struct winsize make_winsize(jint rows, jint cols, jint cell_width, jint cell_height)
{
    return (struct winsize) {
        .ws_row = clamp_u16_dim(rows),
        .ws_col = clamp_u16_dim(cols),
        .ws_xpixel = clamp_u16_product(cols, cell_width),
        .ws_ypixel = clamp_u16_product(rows, cell_height),
    };
}

static size_t cstr_len_raw(const char* s)
{
    size_t len = 0;
    if (!s) return 0;
    while (s[len] != '\0') ++len;
    return len;
}

static void write_all_raw(int fd, const char* buf, size_t len)
{
    while (len > 0) {
        ssize_t written = write(fd, buf, len);
        if (written < 0) {
            if (errno == EINTR) continue;
            return;
        }
        buf += written;
        len -= (size_t) written;
    }
}

static void write_str_raw(int fd, const char* s)
{
    if (!s) return;
    write_all_raw(fd, s, cstr_len_raw(s));
}

static void write_int_raw(int fd, int value)
{
    char buf[16];
    size_t pos = sizeof(buf);
    unsigned int v = value < 0 ? (unsigned int) (-(value + 1)) + 1u : (unsigned int) value;
    do {
        buf[--pos] = (char) ('0' + (v % 10u));
        v /= 10u;
    } while (v != 0);
    if (value < 0) buf[--pos] = '-';
    write_all_raw(fd, buf + pos, sizeof(buf) - pos);
}

static const char* errno_message(int errnum)
{
    switch (errnum) {
        case ENOENT: return "No such file or directory";
        case EACCES: return "Permission denied";
        case ENOTDIR: return "Not a directory";
        case ENOEXEC: return "Exec format error";
        case E2BIG: return "Argument list too long";
        case ENOMEM: return "Cannot allocate memory";
        case ELOOP: return "Too many levels of symbolic links";
        case EISDIR: return "Is a directory";
        default: return NULL;
    }
}

static void write_child_error(const char* op, const char* target, int errnum)
{
    write_str_raw(STDERR_FILENO, op);
    write_str_raw(STDERR_FILENO, "(\"");
    write_str_raw(STDERR_FILENO, target);
    write_str_raw(STDERR_FILENO, "\"): ");
    const char* msg = errno_message(errnum);
    if (msg) {
        write_str_raw(STDERR_FILENO, msg);
    } else {
        write_str_raw(STDERR_FILENO, "errno=");
        write_int_raw(STDERR_FILENO, errnum);
    }
    write_str_raw(STDERR_FILENO, "\n");
}

static void deduplicate_envp_last_wins(char** envp, jsize count)
{
    if (!envp || count <= 1) return;
    jsize write_idx = 0;
    for (jsize i = 0; i < count; ++i) {
        char* entry = envp[i];
        if (!entry) continue;
        const char* eq = strchr(entry, '=');
        if (!eq) {
            envp[write_idx++] = entry;
            continue;
        }
        size_t key_len = (size_t) (eq - entry) + 1u;
        bool superseded = false;
        for (jsize j = i + 1; j < count; ++j) {
            if (envp[j] && strncmp(entry, envp[j], key_len) == 0) {
                superseded = true;
                break;
            }
        }
        if (superseded) {
            free(entry);
        } else {
            envp[write_idx++] = entry;
        }
    }
    envp[write_idx] = NULL;
}

#if defined(__linux__) && defined(SYS_getdents64)
struct termux_dirent64 {
    uint64_t d_ino;
    int64_t d_off;
    unsigned short d_reclen;
    unsigned char d_type;
    char d_name[];
};

static int parse_nonneg_fd(const char* name, size_t max_len)
{
    if (!name || max_len == 0 || name[0] < '0' || name[0] > '9') return -1;
    int value = 0;
    for (size_t i = 0; i < max_len && name[i] != '\0'; ++i) {
        if (name[i] < '0' || name[i] > '9') return -1;
        int digit = name[i] - '0';
        if (value > (INT_MAX - digit) / 10) return -1;
        value = value * 10 + digit;
    }
    return value;
}
#endif

static void close_inherited_fds_async_safe(long max_fd)
{
#if defined(SYS_close_range) && !defined(__ANDROID__)
    if (syscall(SYS_close_range, 3U, ~0U, 0U) == 0) return;
#endif
#if defined(__linux__) && defined(SYS_getdents64)
    int dir_fd = open("/proc/self/fd", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (dir_fd >= 0) {
        uint64_t aligned_buf[128];
        char* buf = (char*) aligned_buf;
        bool scan_ok = true;
        for (;;) {
            long nread = syscall(SYS_getdents64, dir_fd, buf, sizeof(aligned_buf));
            if (nread == 0) break;
            if (nread < 0) {
                if (errno == EINTR) continue;
                scan_ok = false;
                break;
            }
            for (long offset = 0; offset + (long) sizeof(struct termux_dirent64) <= nread; ) {
                struct termux_dirent64 entry;
                memcpy(&entry, buf + offset, sizeof(entry));
                if (entry.d_reclen <= offsetof(struct termux_dirent64, d_name)
                    || offset + (long) entry.d_reclen > nread) {
                    scan_ok = false;
                    break;
                }
                const char* name = buf + offset + offsetof(struct termux_dirent64, d_name);
                size_t name_max = (size_t) entry.d_reclen - offsetof(struct termux_dirent64, d_name);
                int fd = parse_nonneg_fd(name, name_max);
                if (fd > 2 && fd != dir_fd) close(fd);
                offset += (long) entry.d_reclen;
            }
            if (!scan_ok) break;
        }
        close(dir_fd);
        if (scan_ok) return;
    }
#endif
    for (int fd = 3; fd < (int) max_fd; ++fd) close(fd);
}

static bool has_slash(const char* s)
{
    if (!s) return false;
    for (; *s; ++s) {
        if (*s == '/') return true;
    }
    return false;
}

static bool starts_with_path_eq(const char* s)
{
    return s && s[0] == 'P' && s[1] == 'A' && s[2] == 'T' && s[3] == 'H' && s[4] == '=';
}

static void execve_with_path_async_safe(const char* cmd, char** sh_argv, char* const envp[])
{
    if (!cmd || cmd[0] == '\0') {
        errno = ENOENT;
        return;
    }
    if (has_slash(cmd)) {
        execve(cmd, sh_argv + 1, envp);
        if (errno == ENOEXEC) {
            sh_argv[0] = (char*) TERMUX_BSHELL;
            sh_argv[1] = (char*) cmd;
            execve(TERMUX_BSHELL, sh_argv, envp);
        }
        return;
    }

    const char* path = NULL;
    if (envp) {
        for (char* const* e = envp; *e; ++e) {
            if (starts_with_path_eq(*e)) {
                path = *e + 5;
                break;
            }
        }
    }
    if (!path) path = TERMUX_DEFPATH;

    size_t cmd_len = cstr_len_raw(cmd);
    int saved_eacces = 0;
    int last_err = ENOENT;
    const char* p = path;
    for (;;) {
        const char* colon = p;
        while (*colon && *colon != ':') ++colon;
        size_t dir_len = (size_t) (colon - p);
        char candidate[PATH_MAX];
        size_t pos = 0;
        bool fits = true;
        if (dir_len == 0) {
            if (2u + cmd_len >= sizeof(candidate)) {
                fits = false;
            } else {
                candidate[pos++] = '.';
                candidate[pos++] = '/';
            }
        } else {
            bool need_slash = p[dir_len - 1] != '/';
            if (dir_len + (need_slash ? 1u : 0u) + cmd_len >= sizeof(candidate)) {
                fits = false;
            } else {
                for (size_t k = 0; k < dir_len; ++k) candidate[pos++] = p[k];
                if (need_slash) candidate[pos++] = '/';
            }
        }
        if (!fits) {
            last_err = ENAMETOOLONG;
        } else {
            for (size_t k = 0; k < cmd_len; ++k) candidate[pos++] = cmd[k];
            candidate[pos] = '\0';
            execve(candidate, sh_argv + 1, envp);
            if (errno == ENOEXEC) {
                sh_argv[0] = (char*) TERMUX_BSHELL;
                sh_argv[1] = (char*) candidate;
                execve(TERMUX_BSHELL, sh_argv, envp);
                return;
            }
            if (errno == EACCES) {
                saved_eacces = EACCES;
            } else if (errno == ENOENT || errno == ENOTDIR || errno == EISDIR
                       || errno == ELOOP || errno == ENAMETOOLONG) {
                last_err = errno;
            } else {
                return;
            }
        }
        if (*colon == '\0') break;
        p = colon + 1;
    }
    errno = saved_eacces ? saved_eacces : last_err;
}

static int create_subprocess(JNIEnv* env,
        char const* cmd,
        char const* cwd,
        char** sh_argv_slot,
        char** envp,
        int* pProcessId,
        jint rows,
        jint columns,
        jint cell_width,
        jint cell_height)
{
    int ptm = open("/dev/ptmx", O_RDWR | O_CLOEXEC);
    if (ptm < 0) return throw_runtime_exception(env, "Cannot open /dev/ptmx");

#ifdef LACKS_PTSNAME_R
    char* devname;
#else
    char devname[64];
#endif
    if (grantpt(ptm) || unlockpt(ptm) ||
#ifdef LACKS_PTSNAME_R
            (devname = ptsname(ptm)) == NULL
#else
            ptsname_r(ptm, devname, sizeof(devname))
#endif
       ) {
        close(ptm);
        return throw_runtime_exception(env, "Cannot grantpt()/unlockpt()/ptsname_r() on /dev/ptmx");
    }

    // Enable UTF-8 mode and disable flow control to prevent Ctrl+S from locking up the display.
    struct termios tios;
    if (tcgetattr(ptm, &tios) == 0) {
        tios.c_iflag |= IUTF8;
        tios.c_iflag &= ~(tcflag_t) (IXON | IXOFF);
        tcsetattr(ptm, TCSANOW, &tios);
    }

    /** Set initial winsize. */
    struct winsize sz = make_winsize(rows, columns, cell_width, cell_height);
    ioctl(ptm, TIOCSWINSZ, &sz);

    // Prepare non-null exec vectors (with a reserved leading slot for ENOEXEC _PATH_BSHELL fallback)
    // and fd-limit fallback before fork() so the child runs strictly async-signal-safe code.
    char* default_sh_argv[3] = { NULL, (char*) cmd, NULL };
    char** exec_sh_argv = (sh_argv_slot && sh_argv_slot[1]) ? sh_argv_slot : default_sh_argv;
    char* empty_envp[] = { NULL };
    char* const* exec_envp = envp ? envp : empty_envp;
    long max_fd = sysconf(_SC_OPEN_MAX);
    if (max_fd < 3) max_fd = 1024;
    else if (max_fd > 65536) max_fd = 65536;

    pid_t pid = fork();
    if (pid < 0) {
        close(ptm);
        return throw_runtime_exception(env, "Fork failed");
    } else if (pid > 0) {
        *pProcessId = (int) pid;
        return ptm;
    } else {
        // Child executes strictly async-signal-safe POSIX/Linux syscalls only.
        sigset_t signals_to_unblock;
        sigfillset(&signals_to_unblock);
        sigprocmask(SIG_UNBLOCK, &signals_to_unblock, 0);

        close(ptm);
        setsid();

        int pts = open(devname, O_RDWR);
        if (pts < 0) _exit(127);

        if (dup2(pts, 0) < 0 || dup2(pts, 1) < 0 || dup2(pts, 2) < 0) _exit(127);

        close_inherited_fds_async_safe(max_fd);

        if (chdir(cwd) != 0) {
            write_child_error("chdir", cwd, errno);
        }
        execve_with_path_async_safe(cmd, exec_sh_argv, exec_envp);
        write_child_error("exec", cmd, errno);
        _exit(127);
    }
}

JNIEXPORT jint JNICALL Java_com_termux_terminal_JNI_createSubprocess(
        JNIEnv* env,
        jclass TERMUX_UNUSED(clazz),
        jstring cmd,
        jstring cwd,
        jobjectArray args,
        jobjectArray envVars,
        jintArray processIdArray,
        jint rows,
        jint columns,
        jint cell_width,
        jint cell_height)
{
    // JNI string access requires nonnull jstrings; reject invalid inputs before acquiring resources.
    if (!cmd || !cwd) return throw_runtime_exception(env, "cmd and cwd must not be null");

    // Validate the PID destination before allocating resources or starting a child.
    if (!processIdArray) return throw_runtime_exception(env, "processIdArray must not be null");
    jsize process_id_size = (*env)->GetArrayLength(env, processIdArray);
    if ((*env)->ExceptionCheck(env)) return -1;
    if (process_id_size < 1) return throw_runtime_exception(env, "processIdArray must have at least one element");

    char const* error_message = NULL;
    char const* cmd_cwd = NULL;
    char const* cmd_utf8 = NULL;
    char** argv_storage = NULL;
    char** envp = NULL;
    int procId = 0;
    int ptm = -1;

    jsize size = args ? (*env)->GetArrayLength(env, args) : 0;
    if ((*env)->ExceptionCheck(env)) goto cleanup;
    if (size > 0) {
        // Reserve slot 0 for async-signal-safe ENOEXEC _PATH_BSHELL fallback; argv[0..] lives at argv_storage[1..].
        argv_storage = (char**) calloc((size_t) size + 2, sizeof(char*));
        if (!argv_storage) return throw_runtime_exception(env, "Couldn't allocate argv array");
        for (int i = 0; i < size; ++i) {
            jstring arg_java_string = (jstring) (*env)->GetObjectArrayElement(env, args, i);
            if (!arg_java_string) {
                if (!(*env)->ExceptionCheck(env)) error_message = "Null string in argv";
                goto cleanup;
            }
            char const* arg_utf8 = (*env)->GetStringUTFChars(env, arg_java_string, NULL);
            if (!arg_utf8) {
                (*env)->DeleteLocalRef(env, arg_java_string);
                goto cleanup;
            }
            argv_storage[i + 1] = strdup(arg_utf8);
            (*env)->ReleaseStringUTFChars(env, arg_java_string, arg_utf8);
            (*env)->DeleteLocalRef(env, arg_java_string);
            if (!argv_storage[i + 1]) {
                error_message = "strdup() failed for argv";
                goto cleanup;
            }
        }
    }

    size = envVars ? (*env)->GetArrayLength(env, envVars) : 0;
    if ((*env)->ExceptionCheck(env)) goto cleanup;
    if (size > 0) {
        envp = (char**) calloc((size_t) size + 1, sizeof(char*));
        if (!envp) {
            error_message = "calloc() for envp array failed";
            goto cleanup;
        }
        for (int i = 0; i < size; ++i) {
            jstring env_java_string = (jstring) (*env)->GetObjectArrayElement(env, envVars, i);
            if (!env_java_string) {
                if (!(*env)->ExceptionCheck(env)) error_message = "Null string in envp";
                goto cleanup;
            }
            char const* env_utf8 = (*env)->GetStringUTFChars(env, env_java_string, 0);
            if (!env_utf8) {
                (*env)->DeleteLocalRef(env, env_java_string);
                goto cleanup;
            }
            envp[i] = strdup(env_utf8);
            (*env)->ReleaseStringUTFChars(env, env_java_string, env_utf8);
            (*env)->DeleteLocalRef(env, env_java_string);
            if (!envp[i]) {
                error_message = "strdup() failed for envp";
                goto cleanup;
            }
        }
        deduplicate_envp_last_wins(envp, size);
    }

    cmd_cwd = (*env)->GetStringUTFChars(env, cwd, NULL);
    if (!cmd_cwd) goto cleanup;

    cmd_utf8 = (*env)->GetStringUTFChars(env, cmd, NULL);
    if (!cmd_utf8) goto cleanup;

    ptm = create_subprocess(env, cmd_utf8, cmd_cwd, argv_storage, envp, &procId, rows, columns, cell_width, cell_height);

cleanup:
    if (cmd_utf8) (*env)->ReleaseStringUTFChars(env, cmd, cmd_utf8);
    if (cmd_cwd) (*env)->ReleaseStringUTFChars(env, cwd, cmd_cwd);
    if (argv_storage) {
        for (char** item = argv_storage + 1; *item; ++item) free(*item);
        free(argv_storage);
    }
    free_string_array(envp);

    if (error_message && !(*env)->ExceptionCheck(env)) return throw_runtime_exception(env, error_message);
    if (ptm < 0 || (*env)->ExceptionCheck(env)) return ptm;

    // Copy just the PID without acquiring a critical array after fork().
    jint process_id = (jint) procId;
    (*env)->SetIntArrayRegion(env, processIdArray, 0, 1, &process_id);
    if ((*env)->ExceptionCheck(env)) {
        close(ptm);
        if (procId > 0) {
            kill(procId, SIGKILL);
            int status = 0;
            pid_t ret;
            do {
                ret = waitpid(procId, &status, 0);
            } while (ret == -1 && errno == EINTR);
        }
        return -1;
    }

    return ptm;
}

JNIEXPORT void JNICALL Java_com_termux_terminal_JNI_setPtyWindowSize(JNIEnv* TERMUX_UNUSED(env), jclass TERMUX_UNUSED(clazz), jint fd, jint rows, jint cols, jint cell_width, jint cell_height)
{
    struct winsize sz = make_winsize(rows, cols, cell_width, cell_height);
    ioctl(fd, TIOCSWINSZ, &sz);
}

JNIEXPORT jint JNICALL Java_com_termux_terminal_JNI_waitFor(JNIEnv* TERMUX_UNUSED(env), jclass TERMUX_UNUSED(clazz), jint pid)
{
    int status = 0;
    pid_t ret;
    do {
        ret = waitpid(pid, &status, 0);
    } while (ret == -1 && errno == EINTR);
    if (ret < 0) {
        // Negative values encode POSIX signals (-WTERMSIG); return generic non-zero exit code instead.
        return 1;
    }
    if (WIFEXITED(status)) {
        return WEXITSTATUS(status);
    } else if (WIFSIGNALED(status)) {
        return -WTERMSIG(status);
    } else {
        // Should never happen - waitpid(2) says "One of the first three macros will evaluate to a non-zero (true) value".
        return 0;
    }
}

JNIEXPORT void JNICALL Java_com_termux_terminal_JNI_close(JNIEnv* TERMUX_UNUSED(env), jclass TERMUX_UNUSED(clazz), jint fileDescriptor)
{
    close(fileDescriptor);
}
