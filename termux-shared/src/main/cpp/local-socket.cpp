#include "local-socket-core.h"

#include <android/log.h>
#include <jni.h>

#include <cerrno>
#include <cstdarg>
#include <cstdio>
#include <cstdlib>
#include <limits>
#include <memory>
#include <type_traits>
#include <unistd.h>

namespace socket_core = local_socket;

namespace {

constexpr char kLogTag[] = "local-socket";

struct DeleteLocalRef {
    JNIEnv *env;
    void operator()(jobject ref) const noexcept {
        env->DeleteLocalRef(ref);
    }
};

template <class Ref> using LocalRef = std::unique_ptr<std::remove_pointer_t<Ref>, DeleteLocalRef>;

bool ensure_local_capacity(JNIEnv *env, jint count) noexcept {
    if (env->ExceptionCheck())
        return false;
    const jint status = env->EnsureLocalCapacity(count);
    return !env->ExceptionCheck() && status == JNI_OK;
}

// Ill-formed UTF-8 is replaced with U+FFFD. Output never exceeds input.size() UTF-16 units.
jchar *append_utf8(std::string_view input, jchar *out) noexcept {
    const size_t n = input.size();
    size_t i = 0;
    while (i < n) {
        const uint8_t b0 = static_cast<uint8_t>(input[i]);
        if (b0 < 0x80u) {
            *out++ = static_cast<jchar>(b0);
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
                const bool valid_b1 = (b0 == 0xE0u)   ? (b1 >= 0xA0u && b1 <= 0xBFu)
                                      : (b0 == 0xEDu) ? (b1 >= 0x80u && b1 <= 0x9Fu)
                                                      : ((b1 & 0xC0u) == 0x80u);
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
                const bool valid_b1 = (b0 == 0xF0u)   ? (b1 >= 0x90u && b1 <= 0xBFu)
                                      : (b0 == 0xF4u) ? (b1 >= 0x80u && b1 <= 0x8Fu)
                                                      : ((b1 & 0xC0u) == 0x80u);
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
            *out++ = static_cast<jchar>(cp);
        } else {
            cp -= 0x10000u;
            *out++ = static_cast<jchar>(0xD800u | (cp >> 10));
            *out++ = static_cast<jchar>(0xDC00u | (cp & 0x3FFu));
        }
    }
    return out;
}

void throw_out_of_memory(JNIEnv *env) noexcept {
    if (env->ExceptionCheck())
        return;
    LocalRef<jclass> clazz(env->FindClass("java/lang/OutOfMemoryError"), {env});
    if (!env->ExceptionCheck() && clazz)
        env->ThrowNew(clazz.get(), "Native out of memory");
}

struct JniStringChars {
    JNIEnv *env;
    jstring str;
    const jchar *chars;
    JniStringChars(JNIEnv *e, jstring s) noexcept
        : env(e), str(s), chars(e->GetStringChars(s, nullptr)) {
    }
    ~JniStringChars() {
        if (chars)
            env->ReleaseStringChars(str, chars);
    }
    JniStringChars(const JniStringChars &) = delete;
    JniStringChars &operator=(const JniStringChars &) = delete;
};

// NewString accepts UTF-16 directly, including NULs and supplementary code points.
jstring utf8_to_jstring(JNIEnv *env, std::string_view input, jstring title = nullptr) noexcept {
    jsize title_length = 0;
    if (title) {
        title_length = env->GetStringLength(title);
        if (env->ExceptionCheck() || title_length < 0)
            return nullptr;
    }

    std::size_t capacity;
    const auto prefix_length = title ? static_cast<std::size_t>(title_length) + 2 : 0;
    if (__builtin_add_overflow(prefix_length, input.size(), &capacity) ||
        capacity > static_cast<std::size_t>(std::numeric_limits<jsize>::max()) ||
        capacity > std::numeric_limits<std::size_t>::max() / sizeof(jchar)) {
        throw_out_of_memory(env);
        return nullptr;
    }
    if (capacity == 0) {
        constexpr jchar empty = 0;
        return env->NewString(&empty, 0);
    }
    const std::unique_ptr<jchar, decltype(&std::free)> utf16(
        static_cast<jchar *>(std::malloc(capacity * sizeof(jchar))), &std::free);
    if (!utf16) {
        throw_out_of_memory(env);
        return nullptr;
    }
    jchar *end = utf16.get();
    if (title_length > 0) {
        JniStringChars owned(env, title);
        if (env->ExceptionCheck())
            return nullptr;
        if (!owned.chars) {
            throw_out_of_memory(env);
            return nullptr;
        }
        // Preserve paired surrogates and replace unpaired ones as in the UTF-8 path.
        for (jsize i = 0; i < title_length; ++i) {
            const auto unit = owned.chars[i];
            if (unit < 0xD800 || unit > 0xDFFF) {
                *end++ = unit;
            } else if (unit <= 0xDBFF && i + 1 < title_length && owned.chars[i + 1] >= 0xDC00 &&
                       owned.chars[i + 1] <= 0xDFFF) {
                *end++ = unit;
                *end++ = owned.chars[++i];
            } else {
                *end++ = 0xFFFD;
            }
        }
    }
    if (title) {
        *end++ = ':';
        *end++ = ' ';
    }
    end = append_utf8(input, end);
    return env->NewString(utf16.get(), static_cast<jsize>(end - utf16.get()));
}

auto borrow_byte_array(JNIEnv *env, jbyteArray array, jint mode) noexcept {
    auto release = [env, array, mode](jbyte *data) noexcept {
        env->ReleaseByteArrayElements(array, data, mode);
    };
    return std::unique_ptr<jbyte, decltype(release)>(env->GetByteArrayElements(array, nullptr),
                                                     release);
}

jobject getJniResult(JNIEnv *env, jstring title, int retval, int error, std::string_view text,
                     int data) noexcept {
    if (!ensure_local_capacity(env, 3))
        return nullptr;

    LocalRef<jclass> clazz(env->FindClass("com/termux/shared/jni/models/JniResult"), {env});
    if (env->ExceptionCheck() || !clazz)
        return nullptr;
    const jmethodID constructor =
        env->GetMethodID(clazz.get(), "<init>", "(IILjava/lang/String;I)V");
    if (env->ExceptionCheck() || !constructor)
        return nullptr;

    LocalRef<jstring> message(nullptr, {env});
    if (!text.empty()) {
        message.reset(utf8_to_jstring(env, text, title));
        if (env->ExceptionCheck() || !message)
            return nullptr;
    }
    LocalRef<jobject> obj(
        env->NewObject(clazz.get(), constructor, retval, error, message.get(), data), {env});
    if (env->ExceptionCheck())
        return nullptr;
    if (!obj)
        __android_log_write(ANDROID_LOG_ERROR, kLogTag, "Failed to create JniResult");
    return obj.release();
}

jobject getJniResult(JNIEnv *env, jstring title, int data = 0) noexcept {
    return getJniResult(env, title, 0, 0, {}, data);
}

[[gnu::format(printf, 5, 6)]]
jobject failure(JNIEnv *env, jstring title, int error, int data, const char *format, ...) noexcept {
    // Enough for an escaped sun_path, operation details, and the system error.
    char text[512];
    va_list args;
    va_start(args, format);
    const int length = std::vsnprintf(text, sizeof(text), format, args);
    va_end(args);
    if (length < 0 || static_cast<std::size_t>(length) >= sizeof(text))
        return getJniResult(env, title, -1, error, "Native socket operation failed", data);
    if (error) {
        char reason[128];
        const auto used = static_cast<std::size_t>(length);
        const auto space = sizeof(text) - used;
        const int appended =
            std::snprintf(text + used, space, ": %s", socket_core::errno_message(error, reason));
        if (appended < 0 || static_cast<std::size_t>(appended) >= space)
            text[used] = '\0';
    }
    return getJniResult(env, title, -1, error, text, data);
}

jobject invalid_fd(JNIEnv *env, jstring title, const char *operation, jint fd) noexcept {
    return failure(env, title, 0, 0, "%s(): Invalid fd \"%d\" passed", operation, fd);
}

jobject transfer_socket(JNIEnv *env, jstring title, jint fd, jbyteArray array, jint offset,
                        jint bytes, jlong deadline, bool sending, bool read_all) noexcept {
    const char *operation = sending ? "sendNative" : "readNative";
    if (fd < 0)
        return invalid_fd(env, title, operation, fd);
    if (!array)
        return failure(env, title, 0, 0, "%s(): data passed is null", operation);
    const jsize length = env->GetArrayLength(array);
    if (env->ExceptionCheck())
        return nullptr;
    if (offset < 0 || bytes < 0 || bytes > length || offset > length - bytes)
        return failure(env, title, 0, 0, "%s(): Invalid buffer range", operation);
    if (bytes == 0)
        return getJniResult(env, title);

    auto owned = borrow_byte_array(env, array, sending ? JNI_ABORT : 0);
    if (env->ExceptionCheck())
        return nullptr;
    if (!owned) {
        throw_out_of_memory(env);
        return nullptr;
    }
    std::span<char> buffer(reinterpret_cast<char *>(owned.get() + offset),
                           static_cast<std::size_t>(bytes));
    const auto result = sending ? socket_core::send_socket(fd, buffer, deadline)
                                : socket_core::read_socket(fd, buffer, deadline, read_all);
    owned.reset();
    if (env->ExceptionCheck())
        return nullptr;
    if (result.clock_failed) {
        char warning[160];
        std::snprintf(
            warning, sizeof(warning),
            "%s(): Deadline \"%lld\" timeout will not work since failed to get current time",
            operation, static_cast<long long>(deadline));
        __android_log_write(ANDROID_LOG_WARN, kLogTag, warning);
    }
    const auto progress = static_cast<int>(result.bytes);
    switch (result.status) {
    case socket_core::TransferStatus::Complete:
        return getJniResult(env, title, progress);
    case socket_core::TransferStatus::Timeout:
        return failure(env, title, 0, progress, "%s(): Deadline \"%lld\" timeout", operation,
                       static_cast<long long>(deadline));
    case socket_core::TransferStatus::PollError:
        return failure(env, title, result.error, progress, "%s(): Failed to poll on fd %d",
                       operation, fd);
    case socket_core::TransferStatus::IOError:
        return failure(env, title, result.error, progress, "%s(): Failed to %s on fd %d", operation,
                       sending ? "send" : "read", fd);
    }
    return nullptr;
}

} // namespace

extern "C" {

JNIEXPORT jobject JNICALL
Java_com_termux_shared_net_socket_local_LocalSocketManager_createServerSocketNative(JNIEnv *,
                                                                                    jclass, jstring,
                                                                                    jbyteArray,
                                                                                    jint) noexcept;
JNIEXPORT jobject JNICALL
Java_com_termux_shared_net_socket_local_LocalSocketManager_closeSocketNative(JNIEnv *, jclass,
                                                                             jstring,
                                                                             jint) noexcept;
JNIEXPORT jobject JNICALL
Java_com_termux_shared_net_socket_local_LocalSocketManager_shutdownSocketNative(JNIEnv *, jclass,
                                                                                jstring,
                                                                                jint) noexcept;
JNIEXPORT jobject JNICALL Java_com_termux_shared_net_socket_local_LocalSocketManager_acceptNative(
    JNIEnv *, jclass, jstring, jint) noexcept;
JNIEXPORT jobject JNICALL Java_com_termux_shared_net_socket_local_LocalSocketManager_readNative(
    JNIEnv *, jclass, jstring, jint, jbyteArray, jint, jint, jlong, jboolean) noexcept;
JNIEXPORT jobject JNICALL Java_com_termux_shared_net_socket_local_LocalSocketManager_sendNative(
    JNIEnv *, jclass, jstring, jint, jbyteArray, jint, jint, jlong) noexcept;
JNIEXPORT jobject JNICALL
Java_com_termux_shared_net_socket_local_LocalSocketManager_availableNative(JNIEnv *, jclass,
                                                                           jstring, jint) noexcept;
JNIEXPORT jobject JNICALL
Java_com_termux_shared_net_socket_local_LocalSocketManager_setSocketReadTimeoutNative(
    JNIEnv *, jclass, jstring, jint, jint) noexcept;
JNIEXPORT jobject JNICALL
Java_com_termux_shared_net_socket_local_LocalSocketManager_setSocketSendTimeoutNative(
    JNIEnv *, jclass, jstring, jint, jint) noexcept;
JNIEXPORT jobject JNICALL
Java_com_termux_shared_net_socket_local_LocalSocketManager_getPeerCredNative(JNIEnv *, jclass,
                                                                             jstring, jint,
                                                                             jobject) noexcept;

JNIEXPORT jobject JNICALL
Java_com_termux_shared_net_socket_local_LocalSocketManager_createServerSocketNative(
    JNIEnv *env, jclass, jstring title, jbyteArray path_array, jint backlog) noexcept {
    if (backlog < 1 || backlog > 500)
        return failure(env, title, 0, 0,
                       "createServerSocketNative(): Backlog \"%d\" is not between 1-500", backlog);
    if (!path_array)
        return failure(env, title, 0, 0, "createServerSocketNative(): Path passed is null");
    const jsize length = env->GetArrayLength(path_array);
    if (env->ExceptionCheck())
        return nullptr;
    if (length <= 0)
        return failure(env, title, 0, 0, "createServerSocketNative(): Path passed is empty");
    if (static_cast<std::size_t>(length) > socket_core::kSunPathSize)
        return failure(env, title, 0, 0, "createServerSocketNative(): Path passed is too long");

    auto path = borrow_byte_array(env, path_array, JNI_ABORT);
    if (env->ExceptionCheck())
        return nullptr;
    if (!path) {
        throw_out_of_memory(env);
        return nullptr;
    }
    socket_core::SocketAddress address;
    const char *path_error = socket_core::make_socket_address(
        {reinterpret_cast<const char *>(path.get()), static_cast<std::size_t>(length)}, address);
    path.reset();
    if (env->ExceptionCheck())
        return nullptr;
    if (path_error)
        return failure(env, title, 0, 0, "createServerSocketNative(): %s", path_error);

    socket_core::ScopedFd socket(socket_core::create_unix_stream_socket());
    if (socket.fd == -1) {
        const int saved_errno = errno;
        return failure(env, title, saved_errno, 0,
                       "createServerSocketNative(): Create local socket failed");
    }
    if (bind(socket.fd, reinterpret_cast<sockaddr *>(&address.address), address.length) == -1) {
        const int saved_errno = errno;
        return failure(
            env, title, saved_errno, 0,
            "createServerSocketNative(): Bind to local socket at path \"%s\" with fd %d failed",
            address.display_path, socket.fd);
    }
    // Unlink only a newly bound filesystem socket if listen or Java result construction fails.
    socket_core::ScopedUnlink bound_path;
    if (!address.is_abstract)
        bound_path.path = address.address.sun_path;
    if (listen(socket.fd, backlog) == -1) {
        const int saved_errno = errno;
        return failure(
            env, title, saved_errno, 0,
            "createServerSocketNative(): Listen on local socket at path \"%s\" with fd %d failed",
            address.display_path, socket.fd);
    }
    jobject result = getJniResult(env, title, socket.fd);
    if (result) {
        socket.release();
        bound_path.path = nullptr;
    }
    return result;
}

JNIEXPORT jobject JNICALL
Java_com_termux_shared_net_socket_local_LocalSocketManager_closeSocketNative(JNIEnv *env, jclass,
                                                                             jstring title,
                                                                             jint fd) noexcept {
    if (fd < 0)
        return invalid_fd(env, title, "closeSocketNative", fd);
    // close alone does not wake a Linux thread blocked in accept or read on the socket.
    shutdown(fd, SHUT_RDWR);
    if (close(fd) == -1) {
        const int saved_errno = errno;
        return failure(env, title, saved_errno, 0,
                       "closeSocketNative(): Failed to close socket fd %d", fd);
    }
    return getJniResult(env, title);
}

JNIEXPORT jobject JNICALL
Java_com_termux_shared_net_socket_local_LocalSocketManager_shutdownSocketNative(JNIEnv *env, jclass,
                                                                                jstring title,
                                                                                jint fd) noexcept {
    if (fd < 0)
        return invalid_fd(env, title, "shutdownSocketNative", fd);
    if (shutdown(fd, SHUT_RDWR) == -1) {
        const int saved_errno = errno;
        return failure(env, title, saved_errno, 0,
                       "shutdownSocketNative(): Failed to shut down socket fd %d", fd);
    }
    return getJniResult(env, title);
}

JNIEXPORT jobject JNICALL Java_com_termux_shared_net_socket_local_LocalSocketManager_acceptNative(
    JNIEnv *env, jclass, jstring title, jint fd) noexcept {
    if (fd < 0)
        return invalid_fd(env, title, "acceptNative", fd);
    socket_core::ScopedFd client(socket_core::accept_cloexec(fd));
    if (client.fd == -1) {
        const int saved_errno = errno;
        return failure(env, title, saved_errno, 0,
                       "acceptNative(): Failed to accept client on fd %d", fd);
    }
    jobject result = getJniResult(env, title, client.fd);
    if (result)
        client.release();
    return result;
}

JNIEXPORT jobject JNICALL Java_com_termux_shared_net_socket_local_LocalSocketManager_readNative(
    JNIEnv *env, jclass, jstring title, jint fd, jbyteArray array, jint offset, jint bytes,
    jlong deadline, jboolean read_all) noexcept {
    return transfer_socket(env, title, fd, array, offset, bytes, deadline, false,
                           read_all != JNI_FALSE);
}

JNIEXPORT jobject JNICALL Java_com_termux_shared_net_socket_local_LocalSocketManager_sendNative(
    JNIEnv *env, jclass, jstring title, jint fd, jbyteArray array, jint offset, jint bytes,
    jlong deadline) noexcept {
    return transfer_socket(env, title, fd, array, offset, bytes, deadline, true, true);
}

JNIEXPORT jobject JNICALL
Java_com_termux_shared_net_socket_local_LocalSocketManager_availableNative(JNIEnv *env, jclass,
                                                                           jstring title,
                                                                           jint fd) noexcept {
    if (fd < 0)
        return invalid_fd(env, title, "availableNative", fd);
    int available = 0;
    if (socket_core::bytes_available(fd, available) == -1) {
        const int saved_errno = errno;
        return failure(env, title, saved_errno, 0,
                       "availableNative(): Failed to get number of unread bytes in the receive "
                       "buffer of fd %d",
                       fd);
    }
    return getJniResult(env, title, available);
}

JNIEXPORT jobject JNICALL
Java_com_termux_shared_net_socket_local_LocalSocketManager_setSocketReadTimeoutNative(
    JNIEnv *env, jclass, jstring title, jint fd, jint timeout) noexcept {
    if (fd < 0)
        return invalid_fd(env, title, "setSocketReadTimeoutNative", fd);
    if (socket_core::set_socket_timeout(fd, SO_RCVTIMEO, timeout) == -1) {
        const int saved_errno = errno;
        return failure(env, title, saved_errno, 0,
                       "setSocketReadTimeoutNative(): Failed to set socket receiving (SO_RCVTIMEO) "
                       "timeout for fd %d",
                       fd);
    }
    return getJniResult(env, title);
}

JNIEXPORT jobject JNICALL
Java_com_termux_shared_net_socket_local_LocalSocketManager_setSocketSendTimeoutNative(
    JNIEnv *env, jclass, jstring title, jint fd, jint timeout) noexcept {
    if (fd < 0)
        return invalid_fd(env, title, "setSocketSendTimeoutNative", fd);
    if (socket_core::set_socket_timeout(fd, SO_SNDTIMEO, timeout) == -1) {
        const int saved_errno = errno;
        return failure(env, title, saved_errno, 0,
                       "setSocketSendTimeoutNative(): Failed to set socket sending (SO_SNDTIMEO) "
                       "timeout for fd %d",
                       fd);
    }
    return getJniResult(env, title);
}

JNIEXPORT jobject JNICALL
Java_com_termux_shared_net_socket_local_LocalSocketManager_getPeerCredNative(
    JNIEnv *env, jclass, jstring title, jint fd, jobject peer_cred) noexcept {
    if (fd < 0)
        return invalid_fd(env, title, "getPeerCredNative", fd);
    if (!peer_cred)
        return failure(env, title, 0, 0, "getPeerCredNative(): peerCred passed is null");

    ucred cred;
    if (socket_core::get_peer_credentials(fd, cred) == -1) {
        const int saved_errno = errno;
        return failure(env, title, saved_errno, 0,
                       "getPeerCredNative(): Failed to get peer credentials for fd %d", fd);
    }
    if (!ensure_local_capacity(env, 2))
        return nullptr;
    LocalRef<jclass> clazz(env->FindClass("com/termux/shared/net/socket/local/PeerCred"), {env});
    if (env->ExceptionCheck() || !clazz)
        return nullptr;
    const auto field = [&](const char *name, const char *signature) noexcept -> jfieldID {
        const jfieldID id = env->GetFieldID(clazz.get(), name, signature);
        return env->ExceptionCheck() ? nullptr : id;
    };
    const jfieldID pid = field("pid", "I");
    const jfieldID uid = pid ? field("uid", "I") : nullptr;
    const jfieldID gid = uid ? field("gid", "I") : nullptr;
    constexpr char string_signature[] = "Ljava/lang/String;";
    const jfieldID name = gid ? field("pname", string_signature) : nullptr;
    const jfieldID command = name ? field("cmdline", string_signature) : nullptr;
    if (!command)
        return nullptr;
    static_assert(sizeof(jint) == sizeof(uid_t) && sizeof(jint) == sizeof(gid_t));
    env->SetIntField(peer_cred, pid, static_cast<jint>(cred.pid));
    if (env->ExceptionCheck())
        return nullptr;
    env->SetIntField(peer_cred, uid, static_cast<jint>(cred.uid));
    if (env->ExceptionCheck())
        return nullptr;
    env->SetIntField(peer_cred, gid, static_cast<jint>(cred.gid));
    if (env->ExceptionCheck())
        return nullptr;

    // Android may deny access to a different app's /proc entry; IDs are still available.
    if (cred.pid > 0) {
        socket_core::Cmdline cmdline;
        switch (socket_core::get_process_cmdline(cred.pid, cmdline)) {
        case socket_core::CmdlineStatus::Read: {
            const auto set_field = [&](jfieldID id, std::string_view bytes) noexcept {
                LocalRef<jstring> value(utf8_to_jstring(env, bytes), {env});
                if (env->ExceptionCheck() || !value)
                    return false;
                env->SetObjectField(peer_cred, id, value.get());
                return !env->ExceptionCheck();
            };
            if (!set_field(name,
                           socket_core::get_process_name({cmdline.data.get(), cmdline.size})) ||
                !set_field(command,
                           socket_core::space_process_cmdline({cmdline.data.get(), cmdline.size})))
                return nullptr;
            break;
        }
        case socket_core::CmdlineStatus::Unavailable:
            break;
        case socket_core::CmdlineStatus::OutOfMemory:
            throw_out_of_memory(env);
            return nullptr;
        }
    }
    clazz.reset();
    return getJniResult(env, title);
}

} // extern "C"
