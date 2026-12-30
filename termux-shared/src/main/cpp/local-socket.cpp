#include <atomic>
#include <cerrno>
#include <climits>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <ctime>
#include <exception>
#include <fcntl.h>
#include <jni.h>
#include <memory>
#include <mutex>
#include <new>
#include <poll.h>
#include <string>
#include <unistd.h>
#include <vector>

#include <android/log.h>

#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/types.h>
#include <sys/un.h>

#define LOG_TAG "local-socket"

using namespace std;

/* Decode arbitrary UTF-8 bytes into valid UTF-16 jchar units, replacing ill-formed sequences with U+FFFD. */
static std::vector<jchar> utf8_to_utf16(const std::string& input) {
    std::vector<jchar> out;
    out.reserve(input.size());
    const size_t n = input.size();
    size_t i = 0;
    while (i < n) {
        const uint8_t b0 = static_cast<uint8_t>(input[i]);
        if (b0 < 0x80u) {
            out.push_back(static_cast<jchar>(b0));
            ++i;
            continue;
        }
        uint32_t cp = 0xFFFDu;
        if (b0 >= 0xC2u && b0 <= 0xDFu) {
            if (i + 1 < n) {
                const uint8_t b1 = static_cast<uint8_t>(input[i + 1]);
                if ((b1 & 0xC0u) == 0x80u) {
                    cp = ((b0 & 0x1Fu) << 6) | (b1 & 0x3Fu);
                    i += 2;
                } else {
                    ++i;
                }
            } else {
                ++i;
            }
        } else if (b0 >= 0xE0u && b0 <= 0xEFu) {
            if (i + 1 < n) {
                const uint8_t b1 = static_cast<uint8_t>(input[i + 1]);
                const bool valid_b1 =
                    (b0 == 0xE0u) ? (b1 >= 0xA0u && b1 <= 0xBFu) :
                    (b0 == 0xEDu) ? (b1 >= 0x80u && b1 <= 0x9Fu) :
                                    ((b1 & 0xC0u) == 0x80u);
                if (valid_b1) {
                    if (i + 2 < n) {
                        const uint8_t b2 = static_cast<uint8_t>(input[i + 2]);
                        if ((b2 & 0xC0u) == 0x80u) {
                            cp = ((b0 & 0x0Fu) << 12) | ((b1 & 0x3Fu) << 6) | (b2 & 0x3Fu);
                            i += 3;
                        } else {
                            i += 2;
                        }
                    } else {
                        i += 2;
                    }
                } else {
                    ++i;
                }
            } else {
                ++i;
            }
        } else if (b0 >= 0xF0u && b0 <= 0xF4u) {
            if (i + 1 < n) {
                const uint8_t b1 = static_cast<uint8_t>(input[i + 1]);
                const bool valid_b1 =
                    (b0 == 0xF0u) ? (b1 >= 0x90u && b1 <= 0xBFu) :
                    (b0 == 0xF4u) ? (b1 >= 0x80u && b1 <= 0x8Fu) :
                                    ((b1 & 0xC0u) == 0x80u);
                if (valid_b1) {
                    if (i + 2 < n) {
                        const uint8_t b2 = static_cast<uint8_t>(input[i + 2]);
                        if ((b2 & 0xC0u) == 0x80u) {
                            if (i + 3 < n) {
                                const uint8_t b3 = static_cast<uint8_t>(input[i + 3]);
                                if ((b3 & 0xC0u) == 0x80u) {
                                    cp = ((b0 & 0x07u) << 18) | ((b1 & 0x3Fu) << 12) |
                                         ((b2 & 0x3Fu) << 6) | (b3 & 0x3Fu);
                                    i += 4;
                                } else {
                                    i += 3;
                                }
                            } else {
                                i += 3;
                            }
                        } else {
                            i += 2;
                        }
                    } else {
                        i += 2;
                    }
                } else {
                    ++i;
                }
            } else {
                ++i;
            }
        } else {
            ++i;
        }

        if (cp <= 0xFFFFu) {
            out.push_back(static_cast<jchar>(cp));
        } else {
            cp -= 0x10000u;
            out.push_back(static_cast<jchar>(0xD800u | (cp >> 10)));
            out.push_back(static_cast<jchar>(0xDC00u | (cp & 0x3FFu)));
        }
    }
    return out;
}

/* Construct a Java String via UTF-16 NewString so non-BMP or invalid UTF-8 never triggers CheckJNI SIGABRT. */
static jstring utf8_to_jstring(JNIEnv *env, const std::string& input) {
    static const jchar kEmpty = 0;
    std::vector<jchar> utf16 = utf8_to_utf16(input);
    if (utf16.size() > static_cast<size_t>(INT32_MAX)) return nullptr;
    return env->NewString(utf16.empty() ? &kEmpty : utf16.data(), static_cast<jsize>(utf16.size()));
}

static auto borrow_byte_array(JNIEnv *env, jbyteArray array, jint mode) noexcept {
    auto release = [env, array, mode](jbyte *data) noexcept {
        env->ReleaseByteArrayElements(array, data, mode);
    };
    return std::unique_ptr<jbyte, decltype(release)>(env->GetByteArrayElements(array, nullptr), release);
}

struct JniStringChars {
    JNIEnv *env;
    jstring str;
    const jchar *chars;
    JniStringChars(JNIEnv *e, jstring s) noexcept
        : env(e), str(s), chars(e->GetStringChars(s, nullptr)) {}
    ~JniStringChars() {
        if (chars) env->ReleaseStringChars(str, chars);
    }
    JniStringChars(const JniStringChars&) = delete;
    JniStringChars& operator=(const JniStringChars&) = delete;
};

/* Convert a jstring to a UTF-8 std::string without creating Java local references. */
string jstring_to_stdstr(JNIEnv *env, jstring jString) {
    if (!jString) return "";
    jsize length = env->GetStringLength(jString);
    if (length <= 0) return "";
    JniStringChars scoped(env, jString);
    if (!scoped.chars) return "";
    const jchar* chars = scoped.chars;
    std::string out;
    out.reserve(static_cast<size_t>(length));
    for (jsize i = 0; i < length; ++i) {
        uint32_t cp = chars[i];
        if (cp >= 0xD800u && cp <= 0xDBFFu && i + 1 < length) {
            uint32_t low = chars[i + 1];
            if (low >= 0xDC00u && low <= 0xDFFFu) {
                cp = 0x10000u + (((cp - 0xD800u) << 10) | (low - 0xDC00u));
                ++i;
            } else {
                cp = 0xFFFDu;
            }
        } else if (cp >= 0xD800u && cp <= 0xDFFFu) {
            cp = 0xFFFDu;
        }
        if (cp <= 0x7Fu) {
            out.push_back(static_cast<char>(cp));
        } else if (cp <= 0x7FFu) {
            out.push_back(static_cast<char>(0xC0u | (cp >> 6)));
            out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
        } else if (cp <= 0xFFFFu) {
            out.push_back(static_cast<char>(0xE0u | (cp >> 12)));
            out.push_back(static_cast<char>(0x80u | ((cp >> 6) & 0x3Fu)));
            out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
        } else {
            out.push_back(static_cast<char>(0xF0u | (cp >> 18)));
            out.push_back(static_cast<char>(0x80u | ((cp >> 12) & 0x3Fu)));
            out.push_back(static_cast<char>(0x80u | ((cp >> 6) & 0x3Fu)));
            out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
        }
    }
    return out;
}

static int set_fd_cloexec(int fd) {
    int flags = fcntl(fd, F_GETFD);
    if (flags == -1) return -1;
    return fcntl(fd, F_SETFD, flags | FD_CLOEXEC);
}

static int create_unix_stream_socket() {
#ifdef SOCK_CLOEXEC
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd != -1 || errno != EINVAL) return fd;
#endif
    int fd_fallback = socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd_fallback != -1 && set_fd_cloexec(fd_fallback) == -1) {
        int saved = errno;
        close(fd_fallback);
        errno = saved;
        return -1;
    }
    return fd_fallback;
}

static int accept_cloexec(int fd) {
    while (true) {
        int clientFd = -1;
#if defined(SOCK_CLOEXEC) && (defined(__linux__) || defined(__ANDROID__))
        clientFd = accept4(fd, nullptr, nullptr, SOCK_CLOEXEC);
        if (clientFd == -1 && (errno == ENOSYS || errno == EINVAL)) {
            clientFd = accept(fd, nullptr, nullptr);
            if (clientFd != -1 && set_fd_cloexec(clientFd) == -1) {
                int saved = errno;
                close(clientFd);
                errno = saved;
                return -1;
            }
        }
#else
        clientFd = accept(fd, nullptr, nullptr);
        if (clientFd != -1 && set_fd_cloexec(clientFd) == -1) {
            int saved = errno;
            close(clientFd);
            errno = saved;
            return -1;
        }
#endif
        if (clientFd == -1 && errno == EINTR) continue;
        return clientFd;
    }
}

/* Get characters before first occurrence of the delim in a std::string. */
string get_string_till_first_delim(const string& str, char delim) {
    size_t pos = str.find(delim);
    return pos == string::npos ? str : str.substr(0, pos);
}

/* Replace `\0` values with spaces in a std::string, matching getline(..., '\0') semantics. */
string replace_null_with_space(const string& str) {
    if (str.empty())
        return "";

    size_t end = str.size();
    if (str.back() == '\0')
        end--;

    string str_spaced;
    str_spaced.reserve(end);
    for (size_t i = 0; i < end; i++) {
        str_spaced.push_back(str[i] == '\0' ? ' ' : str[i]);
    }
    return str_spaced;
}

/*
 * Get /proc/[pid]/cmdline for a process with pid.
 *
 * https://manpages.debian.org/testing/manpages/proc.5.en.html
 */
string get_process_cmdline(const pid_t pid) {
    string cmdline;
    char buf[BUFSIZ];
    size_t len;
    char procfile[64];
    int written = snprintf(procfile, sizeof(procfile), "/proc/%d/cmdline", pid);
    if (written < 0 || static_cast<size_t>(written) >= sizeof(procfile))
        return cmdline;
    std::unique_ptr<FILE, decltype(&fclose)> fp(fopen(procfile, "rb"), &fclose);
    if (fp) {
        cmdline.reserve(256);
        while ((len = fread(buf, 1, sizeof(buf), fp.get())) > 0) {
            cmdline.append(buf, len);
            if (len < sizeof(buf)) break;
        }
    }

    return cmdline;
}

/* Extract process name from /proc/[pid]/cmdline value of a process. */
string get_process_name_from_cmdline(const string& cmdline) {
    return get_string_till_first_delim(cmdline, '\0');
}

/* Replace `\0` values with spaces in /proc/[pid]/cmdline value of a process. */
string get_process_cmdline_spaced(const string& cmdline) {
    return replace_null_with_space(cmdline);
}


/* Send an ERROR log message to android logcat. */
void log_error(string message) {
    __android_log_write(ANDROID_LOG_ERROR, LOG_TAG, message.c_str());
}

/* Send an WARN log message to android logcat. */
void log_warn(string message) {
    __android_log_write(ANDROID_LOG_WARN, LOG_TAG, message.c_str());
}

/* Get "title: message" formatted string. */
string get_title_and_message(JNIEnv *env, jstring title, string message) {
    if (title)
        message = jstring_to_stdstr(env, title) + ": " + message;
    return message;
}


/* Convert timespec to milliseconds. */
int64_t timespec_to_milliseconds(const struct timespec* const time) {
    return (((int64_t)time->tv_sec) * 1000) + (((int64_t)time->tv_nsec)/1000000);
}

/* Convert milliseconds to timeval. */
timeval milliseconds_to_timeval(int milliseconds) {
    struct timeval tv = {};
    tv.tv_sec = milliseconds / 1000;
    tv.tv_usec = (milliseconds % 1000) * 1000;
    return tv;
}


// Note: Exceptions thrown from JNI must be caught with Throwable class instead of Exception,
// otherwise exception will be sent to UncaughtExceptionHandler of the thread.
// Android studio complains that getJniResult functions always return nullptr since linter is broken
// for jboolean and jobject if comparisons.
bool checkJniException(JNIEnv *env) {
    if (env->ExceptionCheck()) {
        jthrowable throwable = env->ExceptionOccurred();
        if (throwable != NULL) {
            env->ExceptionClear();
            env->Throw(throwable);
            env->DeleteLocalRef(throwable);
            return true;
        }
    }

    return false;
}

string getJniResultString(const int retvalParam, const int errnoParam,
                          string errmsgParam, const int intDataParam) {
    return "retval=" + to_string(retvalParam) + ", errno=" + to_string(errnoParam) +
           ", errmsg=\"" + errmsgParam + "\"" + ", intData=" + to_string(intDataParam);
}

// Publish only a complete cache. A failed lookup must not poison later calls.
struct JniIds {
    std::mutex lock;
    std::atomic<bool> ready{false};
    jclass clazz = nullptr;

    template<class Lookup>
    bool ensure(JNIEnv *env, const char *name, Lookup lookup) {
        if (ready.load(std::memory_order_acquire)) return true;
        std::lock_guard<std::mutex> guard(lock);
        if (ready.load(std::memory_order_relaxed)) return true;
        jclass local = env->FindClass(name);
        if (local) {
            clazz = static_cast<jclass>(env->NewGlobalRef(local));
            env->DeleteLocalRef(local);
        }
        if (!clazz || !lookup() || env->ExceptionCheck()) {
            if (clazz) env->DeleteGlobalRef(clazz);
            clazz = nullptr;
            log_error(string("Failed to cache JNI class or members for ") + name);
            return false;
        }
        ready.store(true, std::memory_order_release);
        return true;
    }
};

static struct ResultIds : JniIds {
    jmethodID constructor = nullptr;

    bool ensure(JNIEnv *env) {
        return JniIds::ensure(env, "com/termux/shared/jni/models/JniResult", [&] {
            constructor = env->GetMethodID(clazz, "<init>", "(IILjava/lang/String;I)V");
            return constructor != nullptr;
        });
    }
} resultIds;

static struct PeerIds : JniIds {
    jfieldID pid = nullptr, uid = nullptr, gid = nullptr, name = nullptr, command = nullptr;

    bool ensure(JNIEnv *env) {
        return JniIds::ensure(env, "com/termux/shared/net/socket/local/PeerCred", [&] {
            return (pid = env->GetFieldID(clazz, "pid", "I")) &&
                   (uid = env->GetFieldID(clazz, "uid", "I")) &&
                   (gid = env->GetFieldID(clazz, "gid", "I")) &&
                   (name = env->GetFieldID(clazz, "pname", "Ljava/lang/String;")) &&
                   (command = env->GetFieldID(clazz, "cmdline", "Ljava/lang/String;"));
        });
    }
} peerIds;

/* Get "com/termux/shared/jni/models/JniResult" object that can be returned as result for a JNI call. */
jobject getJniResult(JNIEnv *env, jstring title, const int retvalParam, const int errnoParam,
                     string errmsgParam, const int intDataParam) {
    if (!resultIds.ensure(env)) return nullptr;

    jstring message = nullptr;
    if (!errmsgParam.empty()) {
        errmsgParam = get_title_and_message(env, title, string(errmsgParam));
        if (env->ExceptionCheck()) return nullptr;
        message = utf8_to_jstring(env, errmsgParam);
        if (!message) return nullptr;
    }
    jobject obj = env->NewObject(resultIds.clazz, resultIds.constructor, retvalParam, errnoParam, message, intDataParam);
    if (message) env->DeleteLocalRef(message);
    if (checkJniException(env)) return NULL;
    if (obj == NULL) {
        log_error(get_title_and_message(env, title,
                                        "Failed to get JniResult object for " +
                                        getJniResultString(retvalParam, errnoParam, errmsgParam, intDataParam)));
        return NULL;
    }

    return obj;
}


jobject getJniResult(JNIEnv *env, jstring title, const int retvalParam, const int errnoParam) {
    return getJniResult(env, title, retvalParam, errnoParam, strerror(errnoParam), 0);
}

jobject getJniResult(JNIEnv *env, jstring title, const int retvalParam, string errmsgPrefixParam) {
    return getJniResult(env, title, retvalParam, 0, errmsgPrefixParam, 0);
}

jobject getJniResult(JNIEnv *env, jstring title, const int retvalParam, const int errnoParam, string errmsgPrefixParam) {
    return getJniResult(env, title, retvalParam, errnoParam, errmsgPrefixParam + ": " + string(strerror(errnoParam)), 0);
}

static jobject getJniErrnoResult(JNIEnv *env, jstring title, const int retvalParam, const int errnoParam,
                                 const string& errmsgPrefixParam, const int intDataParam) {
    return getJniResult(env, title, retvalParam, errnoParam,
                        errmsgPrefixParam + ": " + string(strerror(errnoParam)), intDataParam);
}

jobject getJniResult(JNIEnv *env, jstring title, const int intDataParam) {
    return getJniResult(env, title, 0, 0, "", intDataParam);
}

jobject getJniResult(JNIEnv *env, jstring title) {
    return getJniResult(env, title, 0, 0, "", 0);
}

struct ScopedFd {
    int fd;
    explicit ScopedFd(int f) noexcept : fd(f) {}
    ~ScopedFd() {
        if (fd >= 0) close(fd);
    }
    ScopedFd(const ScopedFd&) = delete;
    ScopedFd& operator=(const ScopedFd&) = delete;
    int release() noexcept {
        int out = fd;
        fd = -1;
        return out;
    }
};

struct ScopedUnlink {
    const char *path = nullptr;
    ScopedUnlink() = default;
    ~ScopedUnlink() {
        if (path != nullptr) unlink(path);
    }
    ScopedUnlink(const ScopedUnlink&) = delete;
    ScopedUnlink& operator=(const ScopedUnlink&) = delete;
    void arm(const char *socketPath) noexcept {
        path = socketPath;
    }
    void release() noexcept {
        path = nullptr;
    }
};

static std::string format_socket_path(const char *path, size_t len, bool isAbstract) {
    std::string out;
    out.reserve(len + (isAbstract ? 1u : 0u));
    size_t start = 0;
    if (isAbstract) {
        out.push_back('@');
        start = 1;
    }
    for (size_t i = start; i < len; ++i) {
        if (path[i] == '\0') {
            out.append("\\0");
        } else {
            out.push_back(path[i]);
        }
    }
    return out;
}

enum class DeadlineWaitStatus {
    Ready,
    Timeout,
    ClockFailed,
    PollError,
};

static DeadlineWaitStatus wait_until_deadline(int fd, short events, int64_t deadline, int *outErrno) {
    struct timespec now = {};
    while (true) {
        if (clock_gettime(CLOCK_REALTIME, &now) == -1) {
            return DeadlineWaitStatus::ClockFailed;
        }
        int64_t nowMs = timespec_to_milliseconds(&now);
        if (nowMs >= deadline) {
            return DeadlineWaitStatus::Timeout;
        }

        uint64_t remaining = static_cast<uint64_t>(deadline) - static_cast<uint64_t>(nowMs);
        int timeoutMs = remaining > static_cast<uint64_t>(INT_MAX) ? INT_MAX : static_cast<int>(remaining);
        struct pollfd pfd = {};
        pfd.fd = fd;
        pfd.events = events;
        int ret = poll(&pfd, 1, timeoutMs);
        if (ret > 0) {
            return DeadlineWaitStatus::Ready;
        }
        if (ret == -1) {
            if (errno == EINTR) continue;
            *outErrno = errno;
            return DeadlineWaitStatus::PollError;
        }
    }
}

static jobject throw_native_exception(JNIEnv *env, const char *className, const char *message) noexcept {
    if (!env->ExceptionCheck()) {
        jclass exClass = env->FindClass(className);
        if (exClass != nullptr) {
            env->ThrowNew(exClass, message);
            env->DeleteLocalRef(exClass);
        }
    }
    return nullptr;
}

static jobject handle_jni_cpp_exception(JNIEnv *env) noexcept {
    try {
        throw;
    } catch (const std::bad_alloc&) {
        __android_log_write(ANDROID_LOG_ERROR, LOG_TAG, "Native out of memory in local-socket JNI boundary");
        return throw_native_exception(env, "java/lang/OutOfMemoryError", "Native out of memory");
    } catch (const std::exception& e) {
        __android_log_write(ANDROID_LOG_ERROR, LOG_TAG, "Unhandled C++ exception in local-socket JNI boundary");
        return throw_native_exception(env, "java/lang/RuntimeException", e.what());
    } catch (...) {
        __android_log_write(ANDROID_LOG_ERROR, LOG_TAG, "Unknown C++ exception in local-socket JNI boundary");
        return throw_native_exception(env, "java/lang/RuntimeException", "Unknown native exception");
    }
}


extern "C"
JNIEXPORT jobject JNICALL
Java_com_termux_shared_net_socket_local_LocalSocketManager_createServerSocketNative(JNIEnv *env, jclass,
                                                                                    jstring logTitle,
                                                                                    jbyteArray pathArray,
                                                                                    jint backlog) try {
    if (backlog < 1 || backlog > 500) {
        return getJniResult(env, logTitle, -1, "createServerSocketNative(): Backlog \"" +
                                               to_string(backlog) + "\" is not between 1-500");
    }

    if (pathArray == nullptr) {
        return getJniResult(env, logTitle, -1, "createServerSocketNative(): Path passed is null");
    }

    // On Linux, sun_path is 108 bytes (UNIX_PATH_MAX): abstract sockets may use all 108 bytes,
    // while filesystem paths reserve 1 byte for the terminating NUL (max 107 bytes).
    constexpr size_t kSunPathSize = sizeof(static_cast<struct sockaddr_un *>(nullptr)->sun_path);
    jsize chars = env->GetArrayLength(pathArray);
    if (checkJniException(env)) return NULL;
    if (chars <= 0) {
        return getJniResult(env, logTitle, -1, "createServerSocketNative(): Path passed is empty");
    }
    const size_t pathLen = static_cast<size_t>(chars);
    if (pathLen > kSunPathSize) {
        return getJniResult(env, logTitle, -1, "createServerSocketNative(): Path passed is too long");
    }

    auto path = borrow_byte_array(env, pathArray, JNI_ABORT);
    if (checkJniException(env)) return NULL;
    if (path == nullptr) {
        return getJniResult(env, logTitle, -1, "createServerSocketNative(): Path passed is null");
    }

    const bool isAbstract = (path.get()[0] == '\0');
    if (!isAbstract) {
        if (pathLen >= kSunPathSize) {
            path.reset();
            if (checkJniException(env)) return NULL;
            return getJniResult(env, logTitle, -1, "createServerSocketNative(): Path passed is too long");
        }
        if (memchr(path.get(), '\0', pathLen) != nullptr) {
            path.reset();
            if (checkJniException(env)) return NULL;
            return getJniResult(env, logTitle, -1, "createServerSocketNative(): Path contains embedded NUL byte");
        }
    }

    struct sockaddr_un adr = {};
    adr.sun_family = AF_UNIX;
    memcpy(&adr.sun_path, path.get(), pathLen);

    path.reset();
    if (checkJniException(env)) return NULL;

    const string displayPath = format_socket_path(adr.sun_path, pathLen, isAbstract);
    const socklen_t addrlen = static_cast<socklen_t>(
        offsetof(struct sockaddr_un, sun_path) + pathLen + (isAbstract ? 0u : 1u));

    // Unlink newly bound filesystem socket path if listen() or JniResult allocation fails.
    ScopedUnlink boundPath;

    // Create server socket with SOCK_CLOEXEC (fallback fcntl(FD_CLOEXEC)).
    ScopedFd ownedFd(create_unix_stream_socket());
    int fd = ownedFd.fd;
    if (fd == -1) {
        return getJniResult(env, logTitle, -1, errno, "createServerSocketNative(): Create local socket failed");
    }

    // Bind exact address length to server socket
    if (::bind(fd, reinterpret_cast<struct sockaddr*>(&adr), addrlen) == -1) {
        int errnoBackup = errno;
        return getJniResult(env, logTitle, -1, errnoBackup,
                            "createServerSocketNative(): Bind to local socket at path \"" + displayPath + "\" with fd " + to_string(fd) + " failed");
    }
    if (!isAbstract) {
        boundPath.arm(adr.sun_path);
    }

    // Start listening for client sockets on server socket
    if (listen(fd, backlog) == -1) {
        int errnoBackup = errno;
        return getJniResult(env, logTitle, -1, errnoBackup,
                            "createServerSocketNative(): Listen on local socket at path \"" + displayPath + "\" with fd " + to_string(fd) + " failed");
    }

    // Return success and server socket fd in JniResult.intData field
    jobject result = getJniResult(env, logTitle, fd);
    if (result) {
        ownedFd.release();
        boundPath.release();
    }
    return result;
} catch (...) {
    return handle_jni_cpp_exception(env);
}

extern "C"
JNIEXPORT jobject JNICALL
Java_com_termux_shared_net_socket_local_LocalSocketManager_closeSocketNative(JNIEnv *env, jclass,
                                                                             jstring logTitle, jint fd) try {
    if (fd < 0) {
        return getJniResult(env, logTitle, -1, "closeSocketNative(): Invalid fd \"" + to_string(fd) + "\" passed");
    }

    // close() alone does not wake another Linux thread blocked in accept/read on this socket.
    shutdown(fd, SHUT_RDWR);
    if (close(fd) == -1) {
        return getJniResult(env, logTitle, -1, errno, "closeSocketNative(): Failed to close socket fd " + to_string(fd));
    }

    // Return success
    return getJniResult(env, logTitle);
} catch (...) {
    return handle_jni_cpp_exception(env);
}

extern "C"
JNIEXPORT jobject JNICALL
Java_com_termux_shared_net_socket_local_LocalSocketManager_shutdownSocketNative(JNIEnv *env, jclass,
                                                                                jstring logTitle, jint fd) try {
    if (fd < 0) {
        return getJniResult(env, logTitle, -1, "shutdownSocketNative(): Invalid fd \"" + to_string(fd) + "\" passed");
    }

    if (shutdown(fd, SHUT_RDWR) == -1) {
        return getJniResult(env, logTitle, -1, errno, "shutdownSocketNative(): Failed to shut down socket fd " + to_string(fd));
    }
    return getJniResult(env, logTitle);
} catch (...) {
    return handle_jni_cpp_exception(env);
}

extern "C"
JNIEXPORT jobject JNICALL
Java_com_termux_shared_net_socket_local_LocalSocketManager_acceptNative(JNIEnv *env, jclass,
                                                                        jstring logTitle, jint fd) try {
    if (fd < 0) {
        return getJniResult(env, logTitle, -1, "acceptNative(): Invalid fd \"" + to_string(fd) + "\" passed");
    }

    // Accept client socket with SOCK_CLOEXEC (fallback fcntl(FD_CLOEXEC)) and EINTR retry.
    ScopedFd ownedClientFd(accept_cloexec(fd));
    int clientFd = ownedClientFd.fd;
    if (clientFd == -1) {
        return getJniResult(env, logTitle, -1, errno, "acceptNative(): Failed to accept client on fd " + to_string(fd));
    }

    // Return success and client socket fd in JniResult.intData field
    jobject result = getJniResult(env, logTitle, clientFd);
    if (result) ownedClientFd.release();
    return result;
} catch (...) {
    return handle_jni_cpp_exception(env);
}

extern "C"
JNIEXPORT jobject JNICALL
Java_com_termux_shared_net_socket_local_LocalSocketManager_readNative(JNIEnv *env, jclass,
                                                                      jstring logTitle,
                                                                      jint fd, jbyteArray dataArray,
                                                                      jint offset, jint bytes, jlong deadline,
                                                                      jboolean readAll) try {
    if (fd < 0) {
        return getJniResult(env, logTitle, -1, "readNative(): Invalid fd \"" + to_string(fd) + "\" passed");
    }

    if (dataArray == nullptr) {
        return getJniResult(env, logTitle, -1, "readNative(): data passed is null");
    }
    jsize arrayLength = env->GetArrayLength(dataArray);
    if (checkJniException(env)) return NULL;
    if (offset < 0 || bytes < 0 || offset > arrayLength - bytes) {
        return getJniResult(env, logTitle, -1, "readNative(): Invalid buffer range");
    }
    if (bytes == 0) return getJniResult(env, logTitle, 0);

    auto data = borrow_byte_array(env, dataArray, 0);
    if (checkJniException(env)) return NULL;
    if (data == nullptr) {
        return getJniResult(env, logTitle, -1, "readNative(): data passed is null");
    }

    jbyte* current = data.get() + offset;
    int bytesRead = 0;
    while (bytesRead < bytes) {
        bool deadlinePolled = false;
        if (deadline > 0) {
            int pollErrno = 0;
            DeadlineWaitStatus status = wait_until_deadline(fd, POLLIN, deadline, &pollErrno);
            if (status == DeadlineWaitStatus::Timeout) {
                data.reset();
                if (checkJniException(env)) return NULL;
                return getJniResult(env, logTitle, -1, 0,
                                    "readNative(): Deadline \"" + to_string(deadline) + "\" timeout",
                                    bytesRead);
            }
            if (status == DeadlineWaitStatus::PollError) {
                data.reset();
                if (checkJniException(env)) return NULL;
                return getJniErrnoResult(env, logTitle, -1, pollErrno,
                                         "readNative(): Failed to poll on fd " + to_string(fd),
                                         bytesRead);
            }
            if (status == DeadlineWaitStatus::ClockFailed) {
                log_warn(get_title_and_message(env, logTitle,
                                               "readNative(): Deadline \"" + to_string(deadline) +
                                               "\" timeout will not work since failed to get current time"));
            } else {
                deadlinePolled = true;
            }
        }

        // Read data from socket; avoid blocking past the polled window when a deadline is active.
        ssize_t ret = deadlinePolled
                          ? recv(fd, current, static_cast<size_t>(bytes - bytesRead), MSG_DONTWAIT)
                          : read(fd, current, static_cast<size_t>(bytes - bytesRead));
        if (ret == -1) {
            if (errno == EINTR) continue;
            if (deadlinePolled && (errno == EAGAIN || errno == EWOULDBLOCK)) continue;
            int errnoBackup = errno;
            data.reset();
            if (checkJniException(env)) return NULL;
            return getJniErrnoResult(env, logTitle, -1, errnoBackup,
                                     "readNative(): Failed to read on fd " + to_string(fd),
                                     bytesRead);
        }
        // EOF, peer closed writing end
        if (ret == 0) {
            break;
        }

        bytesRead += static_cast<int>(ret);
        if (!readAll) break;
        current += ret;
    }

    data.reset();
    if (checkJniException(env)) return NULL;

    // Return success and bytes read in JniResult.intData field
    return getJniResult(env, logTitle, bytesRead);
} catch (...) {
    return handle_jni_cpp_exception(env);
}


extern "C"
JNIEXPORT jobject JNICALL
Java_com_termux_shared_net_socket_local_LocalSocketManager_sendNative(JNIEnv *env, jclass,
                                                                      jstring logTitle,
                                                                      jint fd, jbyteArray dataArray,
                                                                      jint offset, jint bytes, jlong deadline) try {
    if (fd < 0) {
        return getJniResult(env, logTitle, -1, "sendNative(): Invalid fd \"" + to_string(fd) + "\" passed");
    }

    if (dataArray == nullptr) {
        return getJniResult(env, logTitle, -1, "sendNative(): data passed is null");
    }
    jsize arrayLength = env->GetArrayLength(dataArray);
    if (checkJniException(env)) return NULL;
    if (offset < 0 || bytes < 0 || offset > arrayLength - bytes) {
        return getJniResult(env, logTitle, -1, "sendNative(): Invalid buffer range");
    }
    if (bytes == 0) return getJniResult(env, logTitle, 0);

    auto data = borrow_byte_array(env, dataArray, JNI_ABORT);
    if (checkJniException(env)) return NULL;
    if (data == nullptr) {
        return getJniResult(env, logTitle, -1, "sendNative(): data passed is null");
    }

    jbyte* current = data.get() + offset;
    int bytesSent = 0;
    while (bytes > 0) {
        bool deadlinePolled = false;
        if (deadline > 0) {
            int pollErrno = 0;
            DeadlineWaitStatus status = wait_until_deadline(fd, POLLOUT, deadline, &pollErrno);
            if (status == DeadlineWaitStatus::Timeout) {
                data.reset();
                if (checkJniException(env)) return NULL;
                return getJniResult(env, logTitle, -1, 0,
                                    "sendNative(): Deadline \"" + to_string(deadline) + "\" timeout",
                                    bytesSent);
            }
            if (status == DeadlineWaitStatus::PollError) {
                data.reset();
                if (checkJniException(env)) return NULL;
                return getJniErrnoResult(env, logTitle, -1, pollErrno,
                                         "sendNative(): Failed to poll on fd " + to_string(fd),
                                         bytesSent);
            }
            if (status == DeadlineWaitStatus::ClockFailed) {
                log_warn(get_title_and_message(env, logTitle,
                                               "sendNative(): Deadline \"" + to_string(deadline) +
                                               "\" timeout will not work since failed to get current time"));
            } else {
                deadlinePolled = true;
            }
        }

        // Send data to socket; avoid blocking past the polled window when a deadline is active.
        int sendFlags = MSG_NOSIGNAL | (deadlinePolled ? MSG_DONTWAIT : 0);
        ssize_t ret = send(fd, current, static_cast<size_t>(bytes), sendFlags);
        if (ret == -1) {
            if (errno == EINTR) continue;
            if (deadlinePolled && (errno == EAGAIN || errno == EWOULDBLOCK)) continue;
            int errnoBackup = errno;
            data.reset();
            if (checkJniException(env)) return NULL;
            return getJniErrnoResult(env, logTitle, -1, errnoBackup,
                                     "sendNative(): Failed to send on fd " + to_string(fd),
                                     bytesSent);
        }
        if (ret == 0) {
            data.reset();
            if (checkJniException(env)) return NULL;
            return getJniErrnoResult(env, logTitle, -1, EPIPE,
                                     "sendNative(): Failed to send on fd " + to_string(fd),
                                     bytesSent);
        }

        bytesSent += static_cast<int>(ret);
        bytes -= static_cast<jint>(ret);
        current += ret;
    }

    data.reset();
    if (checkJniException(env)) return NULL;

    // Return success and bytes sent in JniResult.intData field
    return getJniResult(env, logTitle, bytesSent);
} catch (...) {
    return handle_jni_cpp_exception(env);
}

extern "C"
JNIEXPORT jobject JNICALL
Java_com_termux_shared_net_socket_local_LocalSocketManager_availableNative(JNIEnv *env, jclass,
                                                                           jstring logTitle, jint fd) try {
    if (fd < 0) {
        return getJniResult(env, logTitle, -1, "availableNative(): Invalid fd \"" + to_string(fd) + "\" passed");
    }

    int available = 0;
    int ioctlRet;
    do {
        ioctlRet = ioctl(fd, SIOCINQ, &available);
    } while (ioctlRet == -1 && errno == EINTR);
    if (ioctlRet == -1) {
        return getJniResult(env, logTitle, -1, errno,
                            "availableNative(): Failed to get number of unread bytes in the receive buffer of fd " + to_string(fd));
    }

    // Return success and bytes available in JniResult.intData field
    return getJniResult(env, logTitle, available);
} catch (...) {
    return handle_jni_cpp_exception(env);
}

/* Sets socket option timeout in milliseconds. */
int set_socket_timeout(int fd, int option, int timeout) {
    struct timeval tv = milliseconds_to_timeval(timeout);
    socklen_t len = sizeof(tv);
    return setsockopt(fd, SOL_SOCKET, option, &tv, len);
}

extern "C"
JNIEXPORT jobject JNICALL
Java_com_termux_shared_net_socket_local_LocalSocketManager_setSocketReadTimeoutNative(JNIEnv *env, jclass,
                                                                                      jstring logTitle,
                                                                                      jint fd, jint timeout) try {
    if (fd < 0) {
        return getJniResult(env, logTitle, -1, "setSocketReadTimeoutNative(): Invalid fd \"" + to_string(fd) + "\" passed");
    }

    if (set_socket_timeout(fd, SO_RCVTIMEO, timeout) == -1) {
        return getJniResult(env, logTitle, -1, errno,
                            "setSocketReadTimeoutNative(): Failed to set socket receiving (SO_RCVTIMEO) timeout for fd " + to_string(fd));
    }

    // Return success
    return getJniResult(env, logTitle);
} catch (...) {
    return handle_jni_cpp_exception(env);
}

extern "C"
JNIEXPORT jobject JNICALL
Java_com_termux_shared_net_socket_local_LocalSocketManager_setSocketSendTimeoutNative(JNIEnv *env, jclass,
                                                                                      jstring logTitle,
                                                                                      jint fd, jint timeout) try {
    if (fd < 0) {
        return getJniResult(env, logTitle, -1, "setSocketSendTimeoutNative(): Invalid fd \"" +
                                               to_string(fd) + "\" passed");
    }

    if (set_socket_timeout(fd, SO_SNDTIMEO, timeout) == -1) {
        return getJniResult(env, logTitle, -1, errno,
                            "setSocketSendTimeoutNative(): Failed to set socket sending (SO_SNDTIMEO) timeout for fd " + to_string(fd));
    }

    // Return success
    return getJniResult(env, logTitle);
} catch (...) {
    return handle_jni_cpp_exception(env);
}

extern "C"
JNIEXPORT jobject JNICALL
Java_com_termux_shared_net_socket_local_LocalSocketManager_getPeerCredNative(JNIEnv *env, jclass,
                                                                             jstring logTitle,
                                                                             jint fd, jobject peerCred) try {
    if (fd < 0) {
        return getJniResult(env, logTitle, -1, "getPeerCredNative(): Invalid fd \"" + to_string(fd) + "\" passed");
    }

    if (peerCred == nullptr) {
        return getJniResult(env, logTitle, -1, "getPeerCredNative(): peerCred passed is null");
    }

    // Initialize to -1 instead of 0 in case a failed getsockopt() call somehow doesn't report failure and returns the uid of root
    struct ucred cred = {};
    cred.pid = -1; cred.uid = -1; cred.gid = -1;

    socklen_t len = sizeof(cred);

    if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &cred, &len) == -1) {
        return getJniResult(env, logTitle, -1, errno, "getPeerCredNative(): Failed to get peer credentials for fd " + to_string(fd));
    }

    // Fill "com.termux.shared.net.socket.local.PeerCred" object.
    // The pid, uid and gid will always be set based on ucred.
    // The pname and cmdline will only be set if current process has access to "/proc/[pid]/cmdline"
    // of peer process. Processes of other users/apps are not normally accessible.
    // Java owns the PeerCred instance; cache the field IDs used to populate it.
    if (!peerIds.ensure(env)) return nullptr;
    env->SetIntField(peerCred, peerIds.pid, cred.pid);
    env->SetIntField(peerCred, peerIds.uid, cred.uid);
    env->SetIntField(peerCred, peerIds.gid, cred.gid);
    if (env->ExceptionCheck()) return nullptr;

    if (cred.pid > 0) {
        string cmdline = get_process_cmdline(cred.pid);
        if (!cmdline.empty()) {
            jstring pname = utf8_to_jstring(env, get_process_name_from_cmdline(cmdline));
            if (!pname) return nullptr;
            env->SetObjectField(peerCred, peerIds.name, pname);
            env->DeleteLocalRef(pname);
            if (env->ExceptionCheck()) return nullptr;

            jstring args = utf8_to_jstring(env, get_process_cmdline_spaced(cmdline));
            if (!args) return nullptr;
            env->SetObjectField(peerCred, peerIds.command, args);
            env->DeleteLocalRef(args);
            if (env->ExceptionCheck()) return nullptr;
        }
    }

    // Return success since PeerCred was filled successfully
    return getJniResult(env, logTitle);
} catch (...) {
    return handle_jni_cpp_exception(env);
}
