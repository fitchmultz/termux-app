#include <atomic>
#include <cerrno>
#include <cstdio>
#include <ctime>
#include <jni.h>
#include <mutex>
#include <string>
#include <unistd.h>

#include <android/log.h>

#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/types.h>
#include <sys/un.h>

#define LOG_TAG "local-socket"

using namespace std;


/* Convert a jstring to a std:string. */
string jstring_to_stdstr(JNIEnv *env, jstring jString) {
    jclass stringClass = env->FindClass("java/lang/String");
    jmethodID getBytes = env->GetMethodID(stringClass, "getBytes", "()[B");
    jbyteArray jStringBytesArray = (jbyteArray) env->CallObjectMethod(jString, getBytes);
    jsize length = env->GetArrayLength(jStringBytesArray);
    jbyte* jStringBytes = env->GetByteArrayElements(jStringBytesArray, nullptr);
    std::string stdString((char *)jStringBytes, length);
    env->ReleaseByteArrayElements(jStringBytesArray, jStringBytes, JNI_ABORT);
    return stdString;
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
    FILE *fp = fopen(procfile, "rb");
    if (fp) {
        cmdline.reserve(256);
        while ((len = fread(buf, 1, sizeof(buf), fp)) > 0) {
            cmdline.append(buf, len);
        }
        fclose(fp);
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
        if (local) clazz = static_cast<jclass>(env->NewGlobalRef(local));
        if (!clazz || !lookup() || env->ExceptionCheck()) {
            if (env->ExceptionCheck()) env->ExceptionClear();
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
        message = env->NewStringUTF(errmsgParam.c_str());
        if (!message) return nullptr;
    }
    jobject obj = env->NewObject(resultIds.clazz, resultIds.constructor, retvalParam, errnoParam, message, intDataParam);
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

jobject getJniResult(JNIEnv *env, jstring title, const int intDataParam) {
    return getJniResult(env, title, 0, 0, "", intDataParam);
}

jobject getJniResult(JNIEnv *env, jstring title) {
    return getJniResult(env, title, 0, 0, "", 0);
}


extern "C"
JNIEXPORT jobject JNICALL
Java_com_termux_shared_net_socket_local_LocalSocketManager_createServerSocketNative(JNIEnv *env, jclass,
                                                                                    jstring logTitle,
                                                                                    jbyteArray pathArray,
                                                                                    jint backlog) {
    if (backlog < 1 || backlog > 500) {
        return getJniResult(env, logTitle, -1, "createServerSocketNative(): Backlog \"" +
                                               to_string(backlog) + "\" is not between 1-500");
    }

    // Create server socket
    int fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd == -1) {
        return getJniResult(env, logTitle, -1, errno, "createServerSocketNative(): Create local socket failed");
    }

    jbyte* path = env->GetByteArrayElements(pathArray, nullptr);
    if (checkJniException(env)) return NULL;
    if (path == nullptr) {
        close(fd);
        return getJniResult(env, logTitle, -1, "createServerSocketNative(): Path passed is null");
    }

    // On Linux, sun_path is 108 bytes (UNIX_PATH_MAX) in size
    int chars = env->GetArrayLength(pathArray);
    if (checkJniException(env)) return NULL;
    if (chars < 0 || chars >= 108 || static_cast<size_t>(chars) >= sizeof(struct sockaddr_un) - sizeof(sa_family_t)) {
        env->ReleaseByteArrayElements(pathArray, path, JNI_ABORT);
        if (checkJniException(env)) return NULL;
        close(fd);
        return getJniResult(env, logTitle, -1, "createServerSocketNative(): Path passed is too long");
    }

    struct sockaddr_un adr = {};
    adr.sun_family = AF_UNIX;
    memcpy(&adr.sun_path, path, chars);

    // Bind path to server socket
    if (::bind(fd, reinterpret_cast<struct sockaddr*>(&adr), sizeof(adr)) == -1) {
        int errnoBackup = errno;
        env->ReleaseByteArrayElements(pathArray, path, JNI_ABORT);
        if (checkJniException(env)) return NULL;
        close(fd);
        return getJniResult(env, logTitle, -1, errnoBackup,
                            "createServerSocketNative(): Bind to local socket at path \"" + string(adr.sun_path) + "\" with fd " + to_string(fd) + " failed");
    }

    // Start listening for client sockets on server socket
    if (listen(fd, backlog) == -1) {
        int errnoBackup = errno;
        env->ReleaseByteArrayElements(pathArray, path, JNI_ABORT);
        if (checkJniException(env)) return NULL;
        close(fd);
        return getJniResult(env, logTitle, -1, errnoBackup,
                            "createServerSocketNative(): Listen on local socket at path \"" + string(adr.sun_path) + "\" with fd " + to_string(fd) + " failed");
    }

    env->ReleaseByteArrayElements(pathArray, path, JNI_ABORT);
    if (checkJniException(env)) return NULL;

    // Return success and server socket fd in JniResult.intData field
    return getJniResult(env, logTitle, fd);
}

extern "C"
JNIEXPORT jobject JNICALL
Java_com_termux_shared_net_socket_local_LocalSocketManager_closeSocketNative(JNIEnv *env, jclass,
                                                                             jstring logTitle, jint fd) {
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
}

extern "C"
JNIEXPORT jobject JNICALL
Java_com_termux_shared_net_socket_local_LocalSocketManager_shutdownSocketNative(JNIEnv *env, jclass,
                                                                                jstring logTitle, jint fd) {
    if (shutdown(fd, SHUT_RDWR) == -1) {
        return getJniResult(env, logTitle, -1, errno, "shutdownSocketNative(): Failed to shut down socket fd " + to_string(fd));
    }
    return getJniResult(env, logTitle);
}

extern "C"
JNIEXPORT jobject JNICALL
Java_com_termux_shared_net_socket_local_LocalSocketManager_acceptNative(JNIEnv *env, jclass,
                                                                        jstring logTitle, jint fd) {
    if (fd < 0) {
        return getJniResult(env, logTitle, -1, "acceptNative(): Invalid fd \"" + to_string(fd) + "\" passed");
    }

    // Accept client socket
    int clientFd = accept(fd, nullptr, nullptr);
    if (clientFd == -1) {
        return getJniResult(env, logTitle, -1, errno, "acceptNative(): Failed to accept client on fd " + to_string(fd));
    }

    // Return success and client socket fd in JniResult.intData field
    return getJniResult(env, logTitle, clientFd);
}

extern "C"
JNIEXPORT jobject JNICALL
Java_com_termux_shared_net_socket_local_LocalSocketManager_readNative(JNIEnv *env, jclass,
                                                                      jstring logTitle,
                                                                      jint fd, jbyteArray dataArray,
                                                                      jint offset, jint bytes, jlong deadline,
                                                                      jboolean readAll) {
    if (fd < 0) {
        return getJniResult(env, logTitle, -1, "readNative(): Invalid fd \"" + to_string(fd) + "\" passed");
    }

    if (offset < 0 || bytes < 0 || offset > env->GetArrayLength(dataArray) - bytes) {
        return getJniResult(env, logTitle, -1, "readNative(): Invalid buffer range");
    }
    if (bytes == 0) return getJniResult(env, logTitle, 0);

    jbyte* data = env->GetByteArrayElements(dataArray, nullptr);
    if (checkJniException(env)) return NULL;
    if (data == nullptr) {
        return getJniResult(env, logTitle, -1, "readNative(): data passed is null");
    }

    struct timespec time = {};
    jbyte* current = data + offset;
    int bytesRead = 0;
    while (bytesRead < bytes) {
        if (deadline > 0) {
            if (clock_gettime(CLOCK_REALTIME, &time) != -1) {
                // If current time is greater than the time defined in deadline
                if (timespec_to_milliseconds(&time) > deadline) {
                    env->ReleaseByteArrayElements(dataArray, data, 0);
                    if (checkJniException(env)) return NULL;
                    return getJniResult(env, logTitle, -1,
                                        "readNative(): Deadline \"" + to_string(deadline) + "\" timeout");
                }
            } else {
                log_warn(get_title_and_message(env, logTitle,
                                               "readNative(): Deadline \"" + to_string(deadline) +
                                               "\" timeout will not work since failed to get current time"));
            }
        }

        // Read data from socket
        int ret = read(fd, current, bytes - bytesRead);
        if (ret == -1) {
            int errnoBackup = errno;
            env->ReleaseByteArrayElements(dataArray, data, 0);
            if (checkJniException(env)) return NULL;
            return getJniResult(env, logTitle, -1, errnoBackup, "readNative(): Failed to read on fd "  + to_string(fd));
        }
        // EOF, peer closed writing end
        if (ret == 0) {
            break;
        }

        bytesRead += ret;
        if (!readAll) break;
        current += ret;
    }

    env->ReleaseByteArrayElements(dataArray, data, 0);
    if (checkJniException(env)) return NULL;

    // Return success and bytes read in JniResult.intData field
    return getJniResult(env, logTitle, bytesRead);
}


extern "C"
JNIEXPORT jobject JNICALL
Java_com_termux_shared_net_socket_local_LocalSocketManager_sendNative(JNIEnv *env, jclass,
                                                                      jstring logTitle,
                                                                      jint fd, jbyteArray dataArray,
                                                                      jint offset, jint bytes, jlong deadline) {
    if (fd < 0) {
        return getJniResult(env, logTitle, -1, "sendNative(): Invalid fd \"" + to_string(fd) + "\" passed");
    }

    if (offset < 0 || bytes < 0 || offset > env->GetArrayLength(dataArray) - bytes) {
        return getJniResult(env, logTitle, -1, "sendNative(): Invalid buffer range");
    }
    if (bytes == 0) return getJniResult(env, logTitle, 0);

    jbyte* data = env->GetByteArrayElements(dataArray, nullptr);
    if (checkJniException(env)) return NULL;
    if (data == nullptr) {
        return getJniResult(env, logTitle, -1, "sendNative(): data passed is null");
    }

    struct timespec time = {};
    jbyte* current = data + offset;
    while (bytes > 0) {
        if (deadline > 0) {
            if (clock_gettime(CLOCK_REALTIME, &time) != -1) {
                // If current time is greater than the time defined in deadline
                if (timespec_to_milliseconds(&time) > deadline) {
                    env->ReleaseByteArrayElements(dataArray, data, JNI_ABORT);
                    if (checkJniException(env)) return NULL;
                    return getJniResult(env, logTitle, -1,
                                        "sendNative(): Deadline \"" + to_string(deadline) + "\" timeout");
                }
            } else {
                log_warn(get_title_and_message(env, logTitle,
                                               "sendNative(): Deadline \"" + to_string(deadline) +
                                               "\" timeout will not work since failed to get current time"));
            }
        }

        // Send data to socket
        int ret = send(fd, current, bytes, MSG_NOSIGNAL);
        if (ret == -1) {
            int errnoBackup = errno;
            env->ReleaseByteArrayElements(dataArray, data, JNI_ABORT);
            if (checkJniException(env)) return NULL;
            return getJniResult(env, logTitle, -1, errnoBackup, "sendNative(): Failed to send on fd " + to_string(fd));
        }

        bytes -= ret;
        current += ret;
    }

    env->ReleaseByteArrayElements(dataArray, data, JNI_ABORT);
    if (checkJniException(env)) return NULL;

    // Return success
    return getJniResult(env, logTitle);
}

extern "C"
JNIEXPORT jobject JNICALL
Java_com_termux_shared_net_socket_local_LocalSocketManager_availableNative(JNIEnv *env, jclass,
                                                                           jstring logTitle, jint fd) {
    if (fd < 0) {
        return getJniResult(env, logTitle, -1, "availableNative(): Invalid fd \"" + to_string(fd) + "\" passed");
    }

    int available = 0;
    if (ioctl(fd, SIOCINQ, &available) == -1) {
        return getJniResult(env, logTitle, -1, errno,
                            "availableNative(): Failed to get number of unread bytes in the receive buffer of fd " + to_string(fd));
    }

    // Return success and bytes available in JniResult.intData field
    return getJniResult(env, logTitle, available);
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
                                                                                      jint fd, jint timeout) {
    if (fd < 0) {
        return getJniResult(env, logTitle, -1, "setSocketReadTimeoutNative(): Invalid fd \"" + to_string(fd) + "\" passed");
    }

    if (set_socket_timeout(fd, SO_RCVTIMEO, timeout) == -1) {
        return getJniResult(env, logTitle, -1, errno,
                            "setSocketReadTimeoutNative(): Failed to set socket receiving (SO_RCVTIMEO) timeout for fd " + to_string(fd));
    }

    // Return success
    return getJniResult(env, logTitle);
}

extern "C"
JNIEXPORT jobject JNICALL
Java_com_termux_shared_net_socket_local_LocalSocketManager_setSocketSendTimeoutNative(JNIEnv *env, jclass,
                                                                                      jstring logTitle,
                                                                                      jint fd, jint timeout) {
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
}

extern "C"
JNIEXPORT jobject JNICALL
Java_com_termux_shared_net_socket_local_LocalSocketManager_getPeerCredNative(JNIEnv *env, jclass,
                                                                             jstring logTitle,
                                                                             jint fd, jobject peerCred) {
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

    string cmdline = get_process_cmdline(cred.pid);
    if (!cmdline.empty()) {
        jstring pname = env->NewStringUTF(get_process_name_from_cmdline(cmdline).c_str());
        if (!pname) return nullptr;
        env->SetObjectField(peerCred, peerIds.name, pname);
        if (env->ExceptionCheck()) return nullptr;
        jstring args = env->NewStringUTF(get_process_cmdline_spaced(cmdline).c_str());
        if (!args) return nullptr;
        env->SetObjectField(peerCred, peerIds.command, args);
        if (env->ExceptionCheck()) return nullptr;
    }

    // Return success since PeerCred was filled successfully
    return getJniResult(env, logTitle);
}
