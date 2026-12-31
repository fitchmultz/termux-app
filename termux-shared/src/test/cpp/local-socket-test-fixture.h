// Fake JNI table and Linux socket test fixture for local-socket-test.cpp.
#ifndef TERMUX_LOCAL_SOCKET_TEST_FIXTURE_H
#define TERMUX_LOCAL_SOCKET_TEST_FIXTURE_H

#include "local-socket-core.h"

#include <jni.h>

#include <array>
#include <atomic>
#include <cerrno>
#include <chrono>
#include <cstdarg>
#include <cstddef>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <future>
#include <iostream>
#include <string>
#include <string_view>
#include <sys/syscall.h>
#include <thread>
#include <unistd.h>
#include <vector>

namespace socket_test {

[[noreturn]] inline void checkFailed(const char *expression, int line) {
    std::cerr << "FAIL line " << line << ": " << expression << '\n';
    std::abort();
}
#define CHECK(expr)                                    \
    do {                                               \
        if (!(expr))                                   \
            socket_test::checkFailed(#expr, __LINE__); \
    } while (false)

inline std::promise<void> *firstReadCompleted = nullptr;
inline std::atomic<bool> observedFirstRead{false};

inline ssize_t observedRead(int fd, void *buffer, size_t length) {
    ssize_t count = ::read(fd, buffer, length);
    if (firstReadCompleted && count > 0 && !observedFirstRead.exchange(true)) {
        firstReadCompleted->set_value();
    }
    return count;
}

struct ByteArray {
    std::vector<jbyte> bytes;
    jint releaseMode = -1;
};

inline ByteArray makeByteArray(std::string_view bytes) {
    const auto *raw = reinterpret_cast<const jbyte *>(bytes.data());
    return ByteArray{{raw, raw + bytes.size()}};
}

inline sockaddr_un makeAbstractAddress(std::string_view name, socklen_t &addrLen) {
    CHECK(name.size() < local_socket::kSunPathSize);
    sockaddr_un address{};
    address.sun_family = AF_UNIX;
    std::memcpy(address.sun_path + 1, name.data(), name.size());
    addrLen = static_cast<socklen_t>(offsetof(sockaddr_un, sun_path) + name.size() + 1);
    return address;
}

struct NativeResult {
    int retval;
    int error;
    jstring message;
    int data;
};

inline thread_local NativeResult result{};
inline thread_local bool lookupException = false;
inline thread_local bool failNewObject = false;
inline thread_local bool failBorrow = false;
inline thread_local bool failStringLength = false;
inline thread_local bool failStringChars = false;
inline thread_local int stringReleases = 0;
inline thread_local int failIntField = 0;
inline thread_local int intFieldWrites = 0;
inline thread_local std::array<jint, 3> peerIdsWritten{};
inline thread_local int peerStringsWritten = 0;
inline thread_local bool failMethodLookup = false;
inline thread_local int failFieldLookup = 0;
inline thread_local int fieldLookups = 0;
inline std::atomic<int> newStringCalls{0};
inline std::atomic<int> newStringUtfCalls{0};
inline std::atomic<int> liveLocalRefs{0};
inline thread_local std::vector<jchar> lastNewString;

inline jclass JNICALL findClass(JNIEnv *, const char *) {
    CHECK(!lookupException);
    ++liveLocalRefs;
    return reinterpret_cast<jclass>(1);
}
inline jmethodID JNICALL getMethodID(JNIEnv *, jclass, const char *, const char *) {
    CHECK(!lookupException);
    if (failMethodLookup) {
        lookupException = true;
        return nullptr;
    }
    return reinterpret_cast<jmethodID>(1);
}
inline jboolean JNICALL exceptionCheck(JNIEnv *) {
    return lookupException;
}
inline jstring JNICALL newStringUTF(JNIEnv *, const char *) {
    ++newStringUtfCalls;
    ++liveLocalRefs;
    return reinterpret_cast<jstring>(1);
}
inline jstring JNICALL newString(JNIEnv *, const jchar *unicode, jsize len) {
    ++newStringCalls;
    ++liveLocalRefs;
    lastNewString.assign(unicode, unicode + static_cast<size_t>(len));
    return reinterpret_cast<jstring>(1);
}
inline void JNICALL deleteLocalRef(JNIEnv *, jobject ref) {
    if (ref != nullptr) {
        int prev = liveLocalRefs.fetch_sub(1);
        CHECK(prev > 0);
    }
}
inline jobject JNICALL newObjectV(JNIEnv *, jclass, jmethodID, va_list arguments) {
    result.retval = va_arg(arguments, int);
    result.error = va_arg(arguments, int);
    result.message = va_arg(arguments, jstring);
    result.data = va_arg(arguments, int);
    if (failNewObject)
        return nullptr;
    return reinterpret_cast<jobject>(1);
}
inline jbyte *JNICALL getByteArrayElements(JNIEnv *, jbyteArray array, jboolean *) {
    auto *buffer = reinterpret_cast<ByteArray *>(array);
    buffer->releaseMode = -1;
    if (failBorrow)
        lookupException = true;
    return buffer->bytes.data();
}
inline jsize JNICALL getArrayLength(JNIEnv *, jarray array) {
    return static_cast<jsize>(reinterpret_cast<ByteArray *>(array)->bytes.size());
}
inline void JNICALL releaseByteArrayElements(JNIEnv *, jbyteArray array, jbyte *data, jint mode) {
    auto *buffer = reinterpret_cast<ByteArray *>(array);
    CHECK(buffer->releaseMode == -1 && data == buffer->bytes.data());
    buffer->releaseMode = mode;
    errno = EDOM; // JNI cleanup must not clobber the syscall failure in JniResult.
}

inline JNIEnv environment() {
    static const JNINativeInterface_ functions = [] {
        JNINativeInterface_ table{};
        table.FindClass = findClass;
        table.GetMethodID = getMethodID;
        table.GetFieldID = [](JNIEnv *, jclass, const char *, const char *) -> jfieldID {
            CHECK(!lookupException);
            if (++fieldLookups == failFieldLookup) {
                lookupException = true;
                return nullptr;
            }
            return reinterpret_cast<jfieldID>(1);
        };
        table.DeleteLocalRef = deleteLocalRef;
        table.EnsureLocalCapacity = [](JNIEnv *, jint) -> jint {
            CHECK(!lookupException);
            return JNI_OK;
        };
        table.GetStringLength = [](JNIEnv *, jstring) -> jsize {
            CHECK(!lookupException);
            lookupException = failStringLength;
            return 1;
        };
        table.GetStringChars = [](JNIEnv *, jstring, jboolean *) -> const jchar * {
            CHECK(!lookupException);
            lookupException = failStringChars;
            static constexpr jchar title = 'T';
            return &title;
        };
        table.ReleaseStringChars = [](JNIEnv *, jstring, const jchar *) { ++stringReleases; };
        table.SetIntField = [](JNIEnv *, jobject, jfieldID, jint value) {
            CHECK(!lookupException);
            CHECK(intFieldWrites < static_cast<int>(peerIdsWritten.size()));
            peerIdsWritten[static_cast<std::size_t>(intFieldWrites)] = value;
            if (++intFieldWrites == failIntField)
                lookupException = true;
        };
        table.SetObjectField = [](JNIEnv *, jobject, jfieldID, jobject value) {
            CHECK(!lookupException && value != nullptr && !lastNewString.empty());
            ++peerStringsWritten;
        };
        table.ThrowNew = [](JNIEnv *, jclass, const char *) -> jint {
            lookupException = true;
            return 0;
        };
        table.ExceptionClear = [](JNIEnv *) { lookupException = false; };
        table.ExceptionCheck = exceptionCheck;
        table.NewStringUTF = newStringUTF;
        table.NewString = newString;
        table.NewObjectV = newObjectV;
        table.GetByteArrayElements = getByteArrayElements;
        table.GetArrayLength = getArrayLength;
        table.ReleaseByteArrayElements = releaseByteArrayElements;
        return table;
    }();
    return JNIEnv{&functions};
}

inline bool isAcceptSyscall(long number) {
#ifdef SYS_accept
    if (number == SYS_accept)
        return true;
#endif
#ifdef SYS_accept4
    if (number == SYS_accept4)
        return true;
#endif
    return false;
}

inline bool waitForBlockedAccept(pid_t tid, int server) {
    const auto path = "/proc/self/task/" + std::to_string(tid) + "/syscall";
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(1);
    do {
        // Linux reports "running" until the thread blocks. libc may use accept4 for accept.
        std::ifstream syscall(path);
        long number;
        std::string fdToken;
        if (syscall >> number >> fdToken && isAcceptSyscall(number)) {
            char *end;
            auto fd = std::strtoull(fdToken.c_str(), &end, 0);
            if (end != fdToken.c_str() && *end == '\0' &&
                fd == static_cast<unsigned long long>(server))
                return true;
        }
        std::this_thread::yield();
    } while (std::chrono::steady_clock::now() < deadline);
    return false;
}

inline int64_t currentTimeMs() {
    timespec ts{};
    int64_t milliseconds;
    CHECK(::clock_gettime(CLOCK_REALTIME, &ts) == 0);
    CHECK(local_socket::timespec_to_milliseconds(ts, milliseconds));
    return milliseconds;
}

inline std::string lastNewStringAscii() {
    std::string out;
    out.reserve(lastNewString.size());
    for (jchar ch : lastNewString) {
        out.push_back(ch < 128 ? static_cast<char>(ch) : '?');
    }
    return out;
}

class SocketDirectory {
  public:
    SocketDirectory() {
        CHECK(mkdtemp(directory_) == directory_);
    }
    ~SocketDirectory() {
        unlink(path("server.sock").c_str());
        unlink(path("nul.sock").c_str());
        rmdir(directory_);
    }
    SocketDirectory(const SocketDirectory &) = delete;
    SocketDirectory &operator=(const SocketDirectory &) = delete;
    std::string path(std::string_view name) const {
        return std::string(directory_) + '/' + std::string(name);
    }

  private:
    char directory_[sizeof("/tmp/termux-test-XXXXXX")] = "/tmp/termux-test-XXXXXX";
};

} // namespace socket_test

#endif
