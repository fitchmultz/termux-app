// Linux socket boundary tests. JNI values use a small table, not an Android VM.
#include <array>
#include <atomic>
#include <chrono>
#include <cstdlib>
#include <fcntl.h>
#include <fstream>
#include <future>
#include <iostream>
#include <limits>
#include <string>
#include <thread>
#include <vector>
#include <sys/syscall.h>
#include <unistd.h>

[[noreturn]] static void checkFailed(const char *expression, int line) {
    std::cerr << "FAIL line " << line << ": " << expression << '\n';
    std::abort();
}
#define CHECK(expr)                       \
    do {                                  \
        if (!(expr))                      \
            checkFailed(#expr, __LINE__); \
    } while (false)

static std::promise<void> *firstReadCompleted;
static std::atomic<bool> observedFirstRead;
static ssize_t observedRead(int fd, void *buffer, size_t length) {
    ssize_t count = ::read(fd, buffer, length);
    if (firstReadCompleted && count > 0 && !observedFirstRead.exchange(true)) {
        firstReadCompleted->set_value();
    }
    return count;
}

#ifndef LOCAL_SOCKET_SOURCE
#define LOCAL_SOCKET_SOURCE "../../main/cpp/local-socket.cpp"
#endif
#define read observedRead
#include "../../main/cpp/local-socket-core.cpp"
#undef read
#include LOCAL_SOCKET_SOURCE

struct ByteArray {
    std::vector<jbyte> bytes;
    jint releaseMode = -1;
};

struct NativeResult {
    int retval;
    int error;
    jstring message;
    int data;
};
thread_local NativeResult result;

static thread_local bool lookupException;
static thread_local bool failNewObject;
static thread_local bool failBorrow;
static thread_local bool failStringLength;
static thread_local bool failStringChars;
static thread_local int stringReleases;
static thread_local int failIntField;
static thread_local int intFieldWrites;
static thread_local std::array<jint, 3> peerIdsWritten;
static thread_local int peerStringsWritten;
static thread_local bool failMethodLookup;
static thread_local int failFieldLookup;
static thread_local int fieldLookups;
static std::atomic<int> newStringCalls;
static std::atomic<int> newStringUtfCalls;
static std::atomic<int> liveLocalRefs;
static thread_local std::vector<jchar> lastNewString;
static jclass JNICALL findClass(JNIEnv *, const char *) {
    CHECK(!lookupException);
    ++liveLocalRefs;
    return reinterpret_cast<jclass>(1);
}
static jmethodID JNICALL getMethodID(JNIEnv *, jclass, const char *, const char *) {
    CHECK(!lookupException);
    if (failMethodLookup) {
        lookupException = true;
        return nullptr;
    }
    return reinterpret_cast<jmethodID>(1);
}
static jboolean JNICALL exceptionCheck(JNIEnv *) {
    return lookupException;
}
static jstring JNICALL newStringUTF(JNIEnv *, const char *) {
    ++newStringUtfCalls;
    ++liveLocalRefs;
    return reinterpret_cast<jstring>(1);
}
static jstring JNICALL newString(JNIEnv *, const jchar *unicode, jsize len) {
    ++newStringCalls;
    ++liveLocalRefs;
    lastNewString.assign(unicode, unicode + static_cast<size_t>(len));
    return reinterpret_cast<jstring>(1);
}
static void JNICALL deleteLocalRef(JNIEnv *, jobject ref) {
    if (ref != nullptr) {
        int prev = liveLocalRefs.fetch_sub(1);
        CHECK(prev > 0);
    }
}
static jobject JNICALL newObjectV(JNIEnv *, jclass, jmethodID, va_list arguments) {
    result.retval = va_arg(arguments, int);
    result.error = va_arg(arguments, int);
    result.message = va_arg(arguments, jstring);
    result.data = va_arg(arguments, int);
    if (failNewObject)
        return nullptr;
    return reinterpret_cast<jobject>(1);
}
static jbyte *JNICALL getByteArrayElements(JNIEnv *, jbyteArray array, jboolean *) {
    auto *buffer = reinterpret_cast<ByteArray *>(array);
    buffer->releaseMode = -1;
    if (failBorrow)
        lookupException = true;
    return buffer->bytes.data();
}
static jsize JNICALL getArrayLength(JNIEnv *, jarray array) {
    return static_cast<jsize>(reinterpret_cast<ByteArray *>(array)->bytes.size());
}
static void JNICALL releaseByteArrayElements(JNIEnv *, jbyteArray array, jbyte *data, jint mode) {
    auto *buffer = reinterpret_cast<ByteArray *>(array);
    CHECK(buffer->releaseMode == -1 && data == buffer->bytes.data());
    buffer->releaseMode = mode;
    errno = EDOM; // JNI cleanup must not clobber the syscall failure in JniResult.
}

static JNIEnv environment() {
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

static bool isAcceptSyscall(long number) {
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

static bool waitForBlockedAccept(pid_t tid, int server) {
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

static void closeWakesBlockedAccept() {
    JNIEnv env = environment();
    sockaddr_un address{};
    address.sun_family = AF_UNIX;
    std::string name = "termux-native-test-" + std::to_string(getpid());
    memcpy(address.sun_path + 1, name.data(), name.size());
    ByteArray path{{reinterpret_cast<jbyte *>(address.sun_path),
                    reinterpret_cast<jbyte *>(address.sun_path) + name.size() + 1}};
    Java_com_termux_shared_net_socket_local_LocalSocketManager_createServerSocketNative(
        &env, nullptr, nullptr, reinterpret_cast<jbyteArray>(&path), 1);
    CHECK(result.retval == 0);
    int server = result.data;
    CHECK((fcntl(server, F_GETFD) & FD_CLOEXEC) == FD_CLOEXEC);
    std::promise<pid_t> listenerTid;
    auto tid = listenerTid.get_future();
    auto accepted = std::async(std::launch::async, [&] {
        JNIEnv listenerEnv = environment();
        listenerTid.set_value(gettid());
        Java_com_termux_shared_net_socket_local_LocalSocketManager_acceptNative(
            &listenerEnv, nullptr, nullptr, server);
        return result;
    });
    CHECK(tid.wait_for(std::chrono::seconds(1)) == std::future_status::ready);
    CHECK(waitForBlockedAccept(tid.get(), server));
    Java_com_termux_shared_net_socket_local_LocalSocketManager_closeSocketNative(&env, nullptr,
                                                                                 nullptr, server);
    CHECK(result.retval == 0);
    bool stopped = accepted.wait_for(std::chrono::seconds(1)) == std::future_status::ready;
    if (!stopped) {
        // Let the baseline's leaked accept finish, so a failing test leaves no blocked worker.
        int client = socket(AF_UNIX, SOCK_STREAM, 0);
        socklen_t exactLen =
            static_cast<socklen_t>(offsetof(sockaddr_un, sun_path) + name.size() + 1);
        CHECK(connect(client, reinterpret_cast<sockaddr *>(&address), exactLen) == 0);
        close(client);
    }
    NativeResult acceptResult = accepted.get();
    if (acceptResult.retval == 0)
        close(acceptResult.data);
    if (!stopped || acceptResult.retval == 0) {
        std::cerr << "closeSocketNative left accept blocked or accepted after close\n";
        std::exit(1);
    }
    std::cout << "PASS closeSocketNative wakes blocked Linux accept\n";
}

static void fragmentedReadStaysWithinArray() {
    int sockets[2];
    CHECK(socketpair(AF_UNIX, SOCK_STREAM, 0, sockets) == 0);
    ByteArray output{std::vector<jbyte>(8)};
    CHECK(write(sockets[1], "A", 1) == 1);
    std::promise<void> firstFragment;
    firstReadCompleted = &firstFragment;
    observedFirstRead = false;
    auto reader = std::async(std::launch::async, [&] {
        JNIEnv env = environment();
        Java_com_termux_shared_net_socket_local_LocalSocketManager_readNative(
            &env, nullptr, nullptr, sockets[0], reinterpret_cast<jbyteArray>(&output), 0, 8, 0,
            JNI_TRUE);
        return result;
    });
    // Observe completion, not queue emptiness: recv can still copy newly arriving data before
    // returning.
    CHECK(firstFragment.get_future().wait_for(std::chrono::seconds(1)) ==
          std::future_status::ready);
    CHECK(write(sockets[1], "BCDEFGHI", 8) == 8);
    shutdown(sockets[1], SHUT_WR);
    CHECK(reader.wait_for(std::chrono::seconds(1)) == std::future_status::ready);
    NativeResult readResult = reader.get();
    firstReadCompleted = nullptr;
    CHECK(readResult.retval == 0);
    CHECK(readResult.data == 8);
    CHECK(std::string(output.bytes.begin(), output.bytes.end()) == "ABCDEFGH");
    char remaining = 0;
    CHECK(read(sockets[0], &remaining, 1) == 1);
    CHECK(remaining == 'I');
    close(sockets[0]);
    close(sockets[1]);
    std::cout << "PASS fragmented JNI read stays within array and leaves remaining byte\n";
}

static void shortReadAndOffsetSend() {
    JNIEnv env = environment();
    int sockets[2];
    CHECK(socketpair(AF_UNIX, SOCK_STREAM, 0, sockets) == 0);
    ByteArray input{{'x', 'A', 0, 'y'}};
    ByteArray output{{'1', '2', '3', '4', '5'}};
    Java_com_termux_shared_net_socket_local_LocalSocketManager_sendNative(
        &env, nullptr, nullptr, sockets[1], reinterpret_cast<jbyteArray>(&input), 1, 2, 0);
    CHECK(result.retval == 0 && result.data == 2 && input.releaseMode == JNI_ABORT);
    // Keep the peer open: a fill-buffer read would hang waiting for a third byte.
    Java_com_termux_shared_net_socket_local_LocalSocketManager_readNative(
        &env, nullptr, nullptr, sockets[0], reinterpret_cast<jbyteArray>(&output), 1, 3, 0,
        JNI_FALSE);
    CHECK(result.retval == 0 && result.data == 2 && output.releaseMode == 0);
    CHECK(output.bytes == std::vector<jbyte>({'1', 'A', 0, '4', '5'}));
    Java_com_termux_shared_net_socket_local_LocalSocketManager_readNative(
        &env, nullptr, nullptr, sockets[0], reinterpret_cast<jbyteArray>(&output), 0, 5, 1,
        JNI_FALSE);
    CHECK(result.retval == -1 && output.releaseMode == 0);
    close(sockets[0]);
    close(sockets[1]);
    std::cout << "PASS short JNI read, offset send, NUL and deadline\n";
}

static void releaseArraysOnEarlyReturn() {
    JNIEnv env = environment();
    ByteArray buffer{{'x'}};
    auto array = reinterpret_cast<jbyteArray>(&buffer);
    int sockets[2];
    CHECK(socketpair(AF_UNIX, SOCK_STREAM, 0, sockets) == 0);
    failBorrow = true; // Return acquired elements with a pending VM error; only release is legal.
    CHECK(!Java_com_termux_shared_net_socket_local_LocalSocketManager_readNative(
        &env, nullptr, nullptr, sockets[0], array, 0, 1, 0, JNI_FALSE));
    CHECK(env.ExceptionCheck() && buffer.releaseMode == 0);
    env.ExceptionClear();
    CHECK(!Java_com_termux_shared_net_socket_local_LocalSocketManager_sendNative(
        &env, nullptr, nullptr, sockets[0], array, 0, 1, 0));
    CHECK(env.ExceptionCheck() && buffer.releaseMode == JNI_ABORT);
    env.ExceptionClear();
    failBorrow = false;

    // The real syscall fails and ReleaseByteArrayElements sets an unrelated errno.
    close(sockets[0]);
    CHECK(Java_com_termux_shared_net_socket_local_LocalSocketManager_readNative(
        &env, nullptr, nullptr, sockets[0], array, 0, 1, 0, JNI_FALSE));
    CHECK(result.retval == -1 && result.error == EBADF && buffer.releaseMode == 0);
    CHECK(Java_com_termux_shared_net_socket_local_LocalSocketManager_sendNative(
        &env, nullptr, nullptr, sockets[0], array, 0, 1, 0));
    CHECK(result.retval == -1 && result.error == EBADF && buffer.releaseMode == JNI_ABORT);
    close(sockets[1]);
    std::cout << "PASS JNI read and send preserve errors and release arrays on early return\n";
}

static int64_t currentTimeMs() {
    timespec ts{};
    int64_t milliseconds;
    CHECK(::clock_gettime(CLOCK_REALTIME, &ts) == 0);
    CHECK(socket_core::timespec_to_milliseconds(ts, milliseconds));
    return milliseconds;
}

static std::string lastNewStringAscii() {
    std::string out;
    out.reserve(lastNewString.size());
    for (jchar ch : lastNewString) {
        out.push_back(ch < 128 ? static_cast<char>(ch) : '?');
    }
    return out;
}

static void abstractSocketExactLengthAndMax108() {
    JNIEnv env = environment();
    const std::string name = "termux-exact-" + std::to_string(getpid());
    sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    memcpy(addr.sun_path + 1, name.data(), name.size());
    const size_t pathBytes = name.size() + 1;
    ByteArray path{{reinterpret_cast<jbyte *>(addr.sun_path),
                    reinterpret_cast<jbyte *>(addr.sun_path) + pathBytes}};

    Java_com_termux_shared_net_socket_local_LocalSocketManager_createServerSocketNative(
        &env, nullptr, nullptr, reinterpret_cast<jbyteArray>(&path), 4);
    CHECK(result.retval == 0);
    int serverFd = result.data;

    // Exact-length abstract connect must succeed; NUL-padded sizeof(addr) must fail.
    int exactClient = socket(AF_UNIX, SOCK_STREAM, 0);
    CHECK(exactClient >= 0);
    socklen_t exactLen = static_cast<socklen_t>(offsetof(sockaddr_un, sun_path) + pathBytes);
    CHECK(connect(exactClient, reinterpret_cast<sockaddr *>(&addr), exactLen) == 0);
    close(exactClient);

    int paddedClient = socket(AF_UNIX, SOCK_STREAM, 0);
    CHECK(paddedClient >= 0);
    CHECK(connect(paddedClient, reinterpret_cast<sockaddr *>(&addr), sizeof(addr)) == -1);
    CHECK(errno == ECONNREFUSED);
    close(paddedClient);

    // Duplicate bind error must format abstract socket path safely (not empty "").
    lastNewString.clear();
    Java_com_termux_shared_net_socket_local_LocalSocketManager_createServerSocketNative(
        &env, nullptr, nullptr, reinterpret_cast<jbyteArray>(&path), 4);
    CHECK(result.retval == -1 && result.error == EADDRINUSE);
    std::string errMsg = lastNewStringAscii();
    CHECK(errMsg.find("@" + name) != std::string::npos);

    close(serverFd);

    // 108-byte abstract socket must succeed and connect with exact length 108.
    constexpr size_t kSunPathLen = sizeof(static_cast<sockaddr_un *>(nullptr)->sun_path);
    std::string maxName = "termux-max-" + std::to_string(getpid()) + "-";
    maxName.append(kSunPathLen - 1 - maxName.size(), 'x');
    CHECK(maxName.size() == kSunPathLen - 1);
    sockaddr_un maxAddr{};
    maxAddr.sun_family = AF_UNIX;
    maxAddr.sun_path[0] = '\0';
    memcpy(maxAddr.sun_path + 1, maxName.data(), maxName.size());
    ByteArray maxPath{{reinterpret_cast<jbyte *>(maxAddr.sun_path),
                       reinterpret_cast<jbyte *>(maxAddr.sun_path) + kSunPathLen}};
    Java_com_termux_shared_net_socket_local_LocalSocketManager_createServerSocketNative(
        &env, nullptr, nullptr, reinterpret_cast<jbyteArray>(&maxPath), 4);
    CHECK(result.retval == 0);
    int maxServerFd = result.data;

    int maxClient = socket(AF_UNIX, SOCK_STREAM, 0);
    CHECK(maxClient >= 0);
    CHECK(connect(maxClient, reinterpret_cast<sockaddr *>(&maxAddr), sizeof(maxAddr)) == 0);
    close(maxClient);
    close(maxServerFd);

    // 109-byte abstract socket must fail.
    ByteArray tooLongAbstract{std::vector<jbyte>(kSunPathLen + 1, static_cast<jbyte>('a'))};
    tooLongAbstract.bytes[0] = 0;
    Java_com_termux_shared_net_socket_local_LocalSocketManager_createServerSocketNative(
        &env, nullptr, nullptr, reinterpret_cast<jbyteArray>(&tooLongAbstract), 4);
    CHECK(result.retval == -1);
    std::cout << "PASS abstract socket exact addrlen, error formatting, and 108-byte limit\n";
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

static void filesystemSocketNulLengthAndPostBindUnlink() {
    JNIEnv env = environment();
    const SocketDirectory directory;

    // Embedded NUL in filesystem path must be rejected without creating the prefix file.
    const std::string nulPrefix = directory.path("nul.sock");
    std::string withEmbeddedNul = nulPrefix;
    withEmbeddedNul.push_back('\0');
    withEmbeddedNul.append("tail");
    ByteArray nulPath{
        {reinterpret_cast<const jbyte *>(withEmbeddedNul.data()),
         reinterpret_cast<const jbyte *>(withEmbeddedNul.data()) + withEmbeddedNul.size()}};
    Java_com_termux_shared_net_socket_local_LocalSocketManager_createServerSocketNative(
        &env, nullptr, nullptr, reinterpret_cast<jbyteArray>(&nulPath), 4);
    CHECK(result.retval == -1);
    CHECK(access(nulPrefix.c_str(), F_OK) == -1 && errno == ENOENT);

    // 108-byte filesystem path must be rejected (max is 107).
    constexpr size_t kSunPathLen = sizeof(static_cast<sockaddr_un *>(nullptr)->sun_path);
    std::string tooLongFs = directory.path("long");
    tooLongFs.resize(kSunPathLen, 'f');
    CHECK(tooLongFs.size() == kSunPathLen);
    ByteArray tooLongFsPath{{reinterpret_cast<const jbyte *>(tooLongFs.data()),
                             reinterpret_cast<const jbyte *>(tooLongFs.data()) + tooLongFs.size()}};
    Java_com_termux_shared_net_socket_local_LocalSocketManager_createServerSocketNative(
        &env, nullptr, nullptr, reinterpret_cast<jbyteArray>(&tooLongFsPath), 4);
    CHECK(result.retval == -1);

    // Post-bind failure (null JniResult) must unlink the newly created filesystem socket.
    const std::string fsSock = directory.path("server.sock");
    ByteArray fsPath{{reinterpret_cast<const jbyte *>(fsSock.data()),
                      reinterpret_cast<const jbyte *>(fsSock.data()) + fsSock.size()}};
    failNewObject = true;
    jobject nullResult =
        Java_com_termux_shared_net_socket_local_LocalSocketManager_createServerSocketNative(
            &env, nullptr, nullptr, reinterpret_cast<jbyteArray>(&fsPath), 4);
    failNewObject = false;
    CHECK(nullResult == nullptr);
    CHECK(access(fsSock.c_str(), F_OK) == -1 && errno == ENOENT);

    // Normal bind creates the file, and a conflicting EADDRINUSE bind must not unlink it.
    Java_com_termux_shared_net_socket_local_LocalSocketManager_createServerSocketNative(
        &env, nullptr, nullptr, reinterpret_cast<jbyteArray>(&fsPath), 4);
    CHECK(result.retval == 0);
    int boundFd = result.data;
    CHECK(access(fsSock.c_str(), F_OK) == 0);

    Java_com_termux_shared_net_socket_local_LocalSocketManager_createServerSocketNative(
        &env, nullptr, nullptr, reinterpret_cast<jbyteArray>(&fsPath), 4);
    CHECK(result.retval == -1 && result.error == EADDRINUSE);
    CHECK(access(fsSock.c_str(), F_OK) == 0);

    close(boundFd);
    std::cout
        << "PASS filesystem socket embedded NUL, 107-byte limit, and post-bind unlink guard\n";
}

static void deadlinePollsBlockingReadAndReportsPartialProgress() {
    JNIEnv env = environment();
    int sockets[2];
    CHECK(socketpair(AF_UNIX, SOCK_STREAM, 0, sockets) == 0);

    // Blocking read on silent peer must time out via poll() instead of blocking indefinitely.
    ByteArray emptyBuf{std::vector<jbyte>(4, 0)};
    auto start = std::chrono::steady_clock::now();
    Java_com_termux_shared_net_socket_local_LocalSocketManager_readNative(
        &env, nullptr, nullptr, sockets[0], reinterpret_cast<jbyteArray>(&emptyBuf), 0, 4,
        currentTimeMs() + 50, JNI_FALSE);
    auto elapsedMs = std::chrono::duration_cast<std::chrono::milliseconds>(
                         std::chrono::steady_clock::now() - start)
                         .count();
    CHECK(result.retval == -1 && result.data == 0 && emptyBuf.releaseMode == 0);
    CHECK(elapsedMs >= 30 && elapsedMs < 2000);

    // Partial read followed by deadline timeout must report bytesRead in intData and preserve
    // bytes.
    CHECK(write(sockets[1], "ABC", 3) == 3);
    ByteArray partialBuf{std::vector<jbyte>(8, 0)};
    Java_com_termux_shared_net_socket_local_LocalSocketManager_readNative(
        &env, nullptr, nullptr, sockets[0], reinterpret_cast<jbyteArray>(&partialBuf), 0, 8,
        currentTimeMs() + 50, JNI_TRUE);
    CHECK(result.retval == -1 && result.data == 3 && partialBuf.releaseMode == 0);
    CHECK(std::string(partialBuf.bytes.begin(), partialBuf.bytes.begin() + 3) == "ABC");

    close(sockets[0]);
    close(sockets[1]);
    std::cout
        << "PASS readNative enforces blocking deadline via poll() and reports partial bytesRead\n";
}

static void deadlinePollsBlockingSendAndReportsPartialProgress() {
    JNIEnv env = environment();
    int sockets[2];
    CHECK(socketpair(AF_UNIX, SOCK_STREAM, 0, sockets) == 0);

    int smallBuf = 4096;
    setsockopt(sockets[1], SOL_SOCKET, SO_SNDBUF, &smallBuf, sizeof(smallBuf));
    setsockopt(sockets[0], SOL_SOCKET, SO_RCVBUF, &smallBuf, sizeof(smallBuf));

    constexpr int kLargeSize = 512 * 1024;
    ByteArray payload{std::vector<jbyte>(kLargeSize, static_cast<jbyte>('Z'))};
    auto start = std::chrono::steady_clock::now();
    Java_com_termux_shared_net_socket_local_LocalSocketManager_sendNative(
        &env, nullptr, nullptr, sockets[1], reinterpret_cast<jbyteArray>(&payload), 0, kLargeSize,
        currentTimeMs() + 60);
    auto elapsedMs = std::chrono::duration_cast<std::chrono::milliseconds>(
                         std::chrono::steady_clock::now() - start)
                         .count();
    CHECK(result.retval == -1 && payload.releaseMode == JNI_ABORT);
    CHECK(result.data > 0 && result.data < kLargeSize);
    CHECK(elapsedMs >= 30 && elapsedMs < 2000);

    close(sockets[0]);
    close(sockets[1]);
    std::cout
        << "PASS sendNative enforces blocking deadline via poll() and reports partial bytesSent\n";
}

static void jniErrorsShortCircuit() {
    JNIEnv env = environment();
    auto title = reinterpret_cast<jstring>(1);
    failStringLength = true;
    CHECK(!getJniResult(&env, title, -1, 0, "error", 0));
    CHECK(env.ExceptionCheck() && stringReleases == 0);
    env.ExceptionClear();
    failStringLength = false;
    failStringChars = true;
    CHECK(!getJniResult(&env, title, -1, 0, "error", 0));
    CHECK(env.ExceptionCheck() && stringReleases == 1);
    env.ExceptionClear();
    failStringChars = false;
    CHECK(getJniResult(&env, title, -1, 0, "error", 0));
    CHECK(lastNewStringAscii() == "T: error" && stringReleases == 2);

    int sockets[2];
    CHECK(socketpair(AF_UNIX, SOCK_STREAM, 0, sockets) == 0);
    failFieldLookup = 2;
    fieldLookups = 0;
    CHECK(!Java_com_termux_shared_net_socket_local_LocalSocketManager_getPeerCredNative(
        &env, nullptr, nullptr, sockets[0], reinterpret_cast<jobject>(1)));
    CHECK(env.ExceptionCheck() && fieldLookups == 2 && intFieldWrites == 0 && liveLocalRefs == 0);
    env.ExceptionClear();
    failFieldLookup = 0;
    for (failIntField = 1; failIntField <= 3; ++failIntField) {
        intFieldWrites = 0;
        CHECK(!Java_com_termux_shared_net_socket_local_LocalSocketManager_getPeerCredNative(
            &env, nullptr, nullptr, sockets[0], reinterpret_cast<jobject>(1)));
        CHECK(env.ExceptionCheck() && intFieldWrites == failIntField);
        env.ExceptionClear();
    }
    failIntField = 0;
    intFieldWrites = 0;
    CHECK(Java_com_termux_shared_net_socket_local_LocalSocketManager_getPeerCredNative(
        &env, nullptr, nullptr, sockets[0], reinterpret_cast<jobject>(1)));
    CHECK(intFieldWrites == 3 && peerIdsWritten[0] == getpid() &&
          peerIdsWritten[1] == static_cast<jint>(getuid()) &&
          peerIdsWritten[2] == static_cast<jint>(getgid()));
    CHECK(peerStringsWritten == 2 && liveLocalRefs == 0 && result.retval == 0);
    CHECK(Java_com_termux_shared_net_socket_local_LocalSocketManager_setSocketReadTimeoutNative(
        &env, nullptr, nullptr, sockets[0], -1));
    CHECK(result.retval == -1 && result.error == EINVAL);
    close(sockets[0]);
    close(sockets[1]);

    int64_t milliseconds;
    CHECK(!socket_core::timespec_to_milliseconds({std::numeric_limits<time_t>::max(), 0},
                                                 milliseconds));
    CHECK(!socket_core::timespec_to_milliseconds({INT64_MAX / 1000, 999'000'000}, milliseconds));
    std::cout << "PASS JNI errors short-circuit and time conversions reject invalid input\n";
}

#ifdef TERMUX_FUZZ_CODEC
extern "C" int LLVMFuzzerTestOneInput(const std::uint8_t *data, std::size_t size) {
    JNIEnv env = environment();
    const std::string_view input =
        size ? std::string_view(reinterpret_cast<const char *>(data), size) : std::string_view{};
    LocalRef<jstring> result_string(utf8_to_jstring(&env, input), {&env});
    CHECK(result_string && !env.ExceptionCheck() && lastNewString.size() <= size);
    for (std::size_t i = 0; i < lastNewString.size(); ++i) {
        const jchar unit = lastNewString[i];
        if (unit >= 0xD800 && unit <= 0xDBFF) {
            ++i;
            CHECK(i < lastNewString.size());
            CHECK(lastNewString[i] >= 0xDC00 && lastNewString[i] <= 0xDFFF);
        } else {
            CHECK(unit < 0xDC00 || unit > 0xDFFF);
        }
    }
    result_string.reset();
    CHECK(liveLocalRefs == 0);
    return 0;
}
#endif

int main(int argc, char **argv) {
    JNIEnv env = environment();
    failMethodLookup = true;
    CHECK(!getJniResult(&env, nullptr));
    CHECK(lookupException && liveLocalRefs == 0);
    env.ExceptionClear();
    failMethodLookup = false;
    CHECK(getJniResult(&env, nullptr));
    CHECK(getJniResult(&env, nullptr));
    CHECK(result.retval == 0 && result.message == nullptr);
    CHECK(newStringCalls == 0);
    CHECK(newStringUtfCalls == 0);
    CHECK(getJniResult(&env, nullptr, -1, 0, "boom", 0));
    CHECK(result.retval == -1 && result.message != nullptr);
    CHECK(newStringCalls == 1);
    CHECK(newStringUtfCalls == 0);
    CHECK(liveLocalRefs == 0);
    CHECK(lastNewString == std::vector<jchar>({'b', 'o', 'o', 'm'}));
    // Verify non-BMP UTF-8 (U+1F600) -> surrogate pair and invalid raw bytes -> U+FFFD without
    // NewStringUTF.
    std::string rawBytes = "ok\xF0\x9F\x98\x80\xFF\xFE\xC0\xAF\xED\xA0\x80";
    CHECK(getJniResult(&env, nullptr, -1, 0, rawBytes, 0));
    CHECK(newStringUtfCalls == 0);
    CHECK(liveLocalRefs == 0);
    CHECK(lastNewString == std::vector<jchar>({'o', 'k', 0xD83D, 0xDE00, 0xFFFD, 0xFFFD, 0xFFFD,
                                               0xFFFD, 0xFFFD, 0xFFFD, 0xFFFD}));
    // Verify null array and invalid fd guards.
    result.retval = 0;
    CHECK(Java_com_termux_shared_net_socket_local_LocalSocketManager_createServerSocketNative(
              &env, nullptr, nullptr, nullptr, 1) != nullptr);
    CHECK(result.retval == -1);
    result.retval = 0;
    CHECK(Java_com_termux_shared_net_socket_local_LocalSocketManager_readNative(
              &env, nullptr, nullptr, 0, nullptr, 0, 1, 0, JNI_FALSE) != nullptr);
    CHECK(result.retval == -1);
    result.retval = 0;
    CHECK(Java_com_termux_shared_net_socket_local_LocalSocketManager_sendNative(
              &env, nullptr, nullptr, 0, nullptr, 0, 1, 0) != nullptr);
    CHECK(result.retval == -1);
    result.retval = 0;
    CHECK(Java_com_termux_shared_net_socket_local_LocalSocketManager_shutdownSocketNative(
              &env, nullptr, nullptr, -1) != nullptr);
    CHECK(result.retval == -1);
    CHECK(liveLocalRefs == 0);
    const auto spaced = [](std::string value) {
        return std::string(socket_core::space_process_cmdline(value));
    };
    CHECK(socket_core::get_process_name("").empty());
    CHECK(socket_core::get_process_name(std::string("\0foo", 4)).empty());
    CHECK(socket_core::get_process_name("foo") == "foo");
    CHECK(socket_core::get_process_name(std::string("foo\0bar\0", 8)) == "foo");
    CHECK(spaced("").empty());
    CHECK(spaced("foo") == "foo");
    CHECK(spaced(std::string("foo\0", 4)) == "foo");
    CHECK(spaced(std::string("foo\0bar\0", 8)) == "foo bar");
    CHECK(spaced(std::string("foo\0\0bar\0", 9)) == "foo  bar");
    CHECK(spaced(std::string("\0foo", 4)) == " foo");
    CHECK(spaced(std::string("\0", 1)).empty());
    CHECK(spaced(std::string("\0\0", 2)) == " ");
    jniErrorsShortCircuit();
    if (argc == 1 || std::string(argv[1]) == "close") {
        closeWakesBlockedAccept();
        abstractSocketExactLengthAndMax108();
        filesystemSocketNulLengthAndPostBindUnlink();
    }
    if (argc == 1 || std::string(argv[1]) == "read") {
        fragmentedReadStaysWithinArray();
        shortReadAndOffsetSend();
        releaseArraysOnEarlyReturn();
        deadlinePollsBlockingReadAndReportsPartialProgress();
        deadlinePollsBlockingSendAndReportsPartialProgress();
    }
    return 0;
}
