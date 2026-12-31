// Linux socket boundary tests. JNI values use a small table, not an Android VM.
#include "local-socket-test-fixture.h"

#include <fcntl.h>
#include <limits>

#ifndef LOCAL_SOCKET_SOURCE
#define LOCAL_SOCKET_SOURCE "../../main/cpp/local-socket.cpp"
#endif
#define read socket_test::observedRead
#include "../../main/cpp/local-socket-core.cpp"
#undef read
#include LOCAL_SOCKET_SOURCE

using namespace socket_test;

static void closeWakesBlockedAccept() {
    JNIEnv env = environment();
    const std::string name = "termux-native-test-" + std::to_string(getpid());
    socklen_t exactLen = 0;
    sockaddr_un address = makeAbstractAddress(name, exactLen);
    ByteArray path = makeByteArray({address.sun_path, name.size() + 1});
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

static void abstractSocketExactLengthAndMax108() {
    JNIEnv env = environment();
    const std::string name = "termux-exact-" + std::to_string(getpid());
    socklen_t exactLen = 0;
    sockaddr_un addr = makeAbstractAddress(name, exactLen);
    ByteArray path = makeByteArray({addr.sun_path, name.size() + 1});

    Java_com_termux_shared_net_socket_local_LocalSocketManager_createServerSocketNative(
        &env, nullptr, nullptr, reinterpret_cast<jbyteArray>(&path), 4);
    CHECK(result.retval == 0);
    int serverFd = result.data;

    // Exact-length abstract connect must succeed; NUL-padded sizeof(addr) must fail.
    int exactClient = socket(AF_UNIX, SOCK_STREAM, 0);
    CHECK(exactClient >= 0);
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
    std::string maxName = "termux-max-" + std::to_string(getpid()) + "-";
    maxName.append(socket_core::kSunPathSize - 1 - maxName.size(), 'x');
    CHECK(maxName.size() == socket_core::kSunPathSize - 1);
    socklen_t maxLen = 0;
    sockaddr_un maxAddr = makeAbstractAddress(maxName, maxLen);
    CHECK(maxLen == sizeof(maxAddr));
    ByteArray maxPath = makeByteArray({maxAddr.sun_path, socket_core::kSunPathSize});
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
    ByteArray tooLongAbstract{
        std::vector<jbyte>(socket_core::kSunPathSize + 1, static_cast<jbyte>('a'))};
    tooLongAbstract.bytes[0] = 0;
    Java_com_termux_shared_net_socket_local_LocalSocketManager_createServerSocketNative(
        &env, nullptr, nullptr, reinterpret_cast<jbyteArray>(&tooLongAbstract), 4);
    CHECK(result.retval == -1);
    std::cout << "PASS abstract socket exact addrlen, error formatting, and 108-byte limit\n";
}

static void filesystemSocketNulLengthAndPostBindUnlink() {
    JNIEnv env = environment();
    const SocketDirectory directory;

    // Embedded NUL in filesystem path must be rejected without creating the prefix file.
    const std::string nulPrefix = directory.path("nul.sock");
    std::string withEmbeddedNul = nulPrefix;
    withEmbeddedNul.push_back('\0');
    withEmbeddedNul.append("tail");
    ByteArray nulPath = makeByteArray(withEmbeddedNul);
    Java_com_termux_shared_net_socket_local_LocalSocketManager_createServerSocketNative(
        &env, nullptr, nullptr, reinterpret_cast<jbyteArray>(&nulPath), 4);
    CHECK(result.retval == -1);
    CHECK(access(nulPrefix.c_str(), F_OK) == -1 && errno == ENOENT);

    // 108-byte filesystem path must be rejected (max is 107).
    std::string tooLongFs = directory.path("long");
    tooLongFs.resize(socket_core::kSunPathSize, 'f');
    CHECK(tooLongFs.size() == socket_core::kSunPathSize);
    ByteArray tooLongFsPath = makeByteArray(tooLongFs);
    Java_com_termux_shared_net_socket_local_LocalSocketManager_createServerSocketNative(
        &env, nullptr, nullptr, reinterpret_cast<jbyteArray>(&tooLongFsPath), 4);
    CHECK(result.retval == -1);

    // Post-bind failure (null JniResult) must unlink the newly created filesystem socket.
    const std::string fsSock = directory.path("server.sock");
    ByteArray fsPath = makeByteArray(fsSock);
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

static void jniResultAndGuardChecks() {
    JNIEnv env = environment();
    failMethodLookup = true;
    CHECK(!getJniResult(&env, nullptr));
    CHECK(lookupException && liveLocalRefs == 0);
    env.ExceptionClear();
    failMethodLookup = false;
    CHECK(getJniResult(&env, nullptr));
    CHECK(result.retval == 0 && result.message == nullptr);
    CHECK(newStringCalls == 0 && newStringUtfCalls == 0 && liveLocalRefs == 0);

    CHECK(getJniResult(&env, nullptr, -1, 0, "boom", 0));
    CHECK(result.retval == -1 && result.message != nullptr);
    CHECK(newStringCalls == 1 && newStringUtfCalls == 0 && liveLocalRefs == 0);
    CHECK(lastNewString == std::vector<jchar>({'b', 'o', 'o', 'm'}));

    // Verify non-BMP UTF-8 (U+1F600) -> surrogate pair and invalid raw bytes -> U+FFFD without
    // NewStringUTF.
    const std::string rawBytes = "ok\xF0\x9F\x98\x80\xFF\xFE\xC0\xAF\xED\xA0\x80";
    CHECK(getJniResult(&env, nullptr, -1, 0, rawBytes, 0));
    CHECK(newStringUtfCalls == 0 && liveLocalRefs == 0);
    CHECK(lastNewString == std::vector<jchar>({'o', 'k', 0xD83D, 0xDE00, 0xFFFD, 0xFFFD, 0xFFFD,
                                               0xFFFD, 0xFFFD, 0xFFFD, 0xFFFD}));

    // Verify null array and invalid fd guards.
    const auto expectGuardFailure = [](auto call) {
        result.retval = 0;
        CHECK(call() != nullptr);
        CHECK(result.retval == -1);
    };
    expectGuardFailure([&] {
        return Java_com_termux_shared_net_socket_local_LocalSocketManager_createServerSocketNative(
            &env, nullptr, nullptr, nullptr, 1);
    });
    expectGuardFailure([&] {
        return Java_com_termux_shared_net_socket_local_LocalSocketManager_readNative(
            &env, nullptr, nullptr, 0, nullptr, 0, 1, 0, JNI_FALSE);
    });
    expectGuardFailure([&] {
        return Java_com_termux_shared_net_socket_local_LocalSocketManager_sendNative(
            &env, nullptr, nullptr, 0, nullptr, 0, 1, 0);
    });
    expectGuardFailure([&] {
        return Java_com_termux_shared_net_socket_local_LocalSocketManager_shutdownSocketNative(
            &env, nullptr, nullptr, -1);
    });
    CHECK(liveLocalRefs == 0);
}

static void processCmdlineChecks() {
    using namespace std::string_view_literals;
    struct Case {
        std::string_view input;
        std::string_view expected;
    };
    constexpr std::array<Case, 4> nameCases{{
        {""sv, ""sv},
        {"\0foo"sv, ""sv},
        {"foo"sv, "foo"sv},
        {"foo\0bar\0"sv, "foo"sv},
    }};
    for (const auto &test : nameCases) {
        CHECK(socket_core::get_process_name(test.input) == test.expected);
    }
    constexpr std::array<Case, 8> spacedCases{{
        {""sv, ""sv},
        {"foo"sv, "foo"sv},
        {"foo\0"sv, "foo"sv},
        {"foo\0bar\0"sv, "foo bar"sv},
        {"foo\0\0bar\0"sv, "foo  bar"sv},
        {"\0foo"sv, " foo"sv},
        {"\0"sv, ""sv},
        {"\0\0"sv, " "sv},
    }};
    for (const auto &test : spacedCases) {
        std::string mutableCopy(test.input);
        CHECK(socket_core::space_process_cmdline(mutableCopy) == test.expected);
    }
}

int main(int argc, char **argv) {
    if (argc > 2) {
        std::cerr << "Usage: " << (argc > 0 ? argv[0] : "local-socket-test") << " [close|read]\n";
        return 2;
    }
    const std::string_view suite = argc == 2 ? std::string_view(argv[1]) : std::string_view{};
    if (!suite.empty() && suite != "close" && suite != "read") {
        std::cerr << "Unknown suite: " << suite << "\nUsage: " << argv[0] << " [close|read]\n";
        return 2;
    }

    jniResultAndGuardChecks();
    processCmdlineChecks();
    jniErrorsShortCircuit();
    if (suite.empty() || suite == "close") {
        closeWakesBlockedAccept();
        abstractSocketExactLengthAndMax108();
        filesystemSocketNulLengthAndPostBindUnlink();
    }
    if (suite.empty() || suite == "read") {
        fragmentedReadStaysWithinArray();
        shortReadAndOffsetSend();
        releaseArraysOnEarlyReturn();
        deadlinePollsBlockingReadAndReportsPartialProgress();
        deadlinePollsBlockingSendAndReportsPartialProgress();
    }
    return 0;
}
