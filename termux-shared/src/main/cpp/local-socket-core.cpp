#include "local-socket-core.h"

#include <cerrno>
#include <climits>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <poll.h>
#include <sys/ioctl.h>
#include <unistd.h>
#include <utility>

namespace local_socket {

ScopedFd::~ScopedFd() {
    if (fd >= 0)
        close(fd);
}

int ScopedFd::release() noexcept {
    return std::exchange(fd, -1);
}

ScopedUnlink::~ScopedUnlink() {
    if (path)
        unlink(path);
}

const char *make_socket_address(std::string_view path, SocketAddress &result) noexcept {
    if (path.empty())
        return "Path passed is empty";
    const bool is_abstract = path.front() == '\0';
    if (path.size() > kSunPathSize || (!is_abstract && path.size() == kSunPathSize))
        return "Path passed is too long";
    if (!is_abstract && path.find('\0') != std::string_view::npos)
        return "Path contains embedded NUL byte";

    result.address = {};
    result.address.sun_family = AF_UNIX;
    std::memcpy(result.address.sun_path, path.data(), path.size());
    result.length = static_cast<socklen_t>(offsetof(sockaddr_un, sun_path) + path.size() +
                                           (is_abstract ? 0u : 1u));
    result.is_abstract = is_abstract;
    char *out = result.display_path;
    if (is_abstract) {
        *out++ = '@';
        path.remove_prefix(1);
    }
    for (char byte : path) {
        if (byte == '\0') {
            *out++ = '\\';
            *out++ = '0';
        } else {
            *out++ = byte;
        }
    }
    *out = '\0';
    return nullptr;
}

namespace {

int with_cloexec(int fd) noexcept {
    if (fd == -1)
        return -1;
    const int flags = fcntl(fd, F_GETFD);
    if (flags != -1 && fcntl(fd, F_SETFD, flags | FD_CLOEXEC) != -1)
        return fd;
    const int saved_errno = errno;
    close(fd);
    errno = saved_errno;
    return -1;
}

} // namespace

int create_unix_stream_socket() noexcept {
    const int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    const int saved_errno = errno;
    if (fd != -1 || saved_errno != EINVAL)
        return fd;
    return with_cloexec(socket(AF_UNIX, SOCK_STREAM, 0));
}

int accept_cloexec(int fd) noexcept {
    for (;;) {
        int accepted = accept4(fd, nullptr, nullptr, SOCK_CLOEXEC);
        int saved_errno = errno;
        if (accepted == -1 && (saved_errno == ENOSYS || saved_errno == EINVAL)) {
            accepted = with_cloexec(accept(fd, nullptr, nullptr));
            saved_errno = errno;
        }
        if (accepted != -1 || saved_errno != EINTR)
            return accepted;
    }
}

int bytes_available(int fd, int &available) noexcept {
    int status;
    do {
        status = ioctl(fd, FIONREAD, &available);
    } while (status == -1 && errno == EINTR);
    return status;
}

bool timespec_to_milliseconds(timespec time, std::int64_t &result) noexcept {
    if (!std::in_range<std::int64_t>(time.tv_sec) || time.tv_nsec < 0 ||
        time.tv_nsec >= 1'000'000'000)
        return false;
    std::int64_t seconds_ms;
    return !__builtin_mul_overflow(static_cast<std::int64_t>(time.tv_sec), 1000, &seconds_ms) &&
           !__builtin_add_overflow(seconds_ms, time.tv_nsec / 1'000'000, &result);
}

bool milliseconds_to_timeval(int milliseconds, timeval &result) noexcept {
    if (milliseconds < 0)
        return false;
    result = {.tv_sec = milliseconds / 1000, .tv_usec = (milliseconds % 1000) * 1000};
    return true;
}

int set_socket_timeout(int fd, int option, int timeout) noexcept {
    timeval tv{};
    if (!milliseconds_to_timeval(timeout, tv)) {
        errno = EINVAL;
        return -1;
    }
    return setsockopt(fd, SOL_SOCKET, option, &tv, sizeof(tv));
}

int get_peer_credentials(int fd, ucred &cred) noexcept {
    cred = {.pid = -1, .uid = static_cast<uid_t>(-1), .gid = static_cast<gid_t>(-1)};
    socklen_t length = sizeof(cred);
    if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &cred, &length) == -1)
        return -1;
    if (length != sizeof(cred)) {
        errno = EIO;
        return -1;
    }
    return 0;
}

namespace {

[[maybe_unused]] const char *strerror_text(int status, char *buffer) noexcept {
    return status == 0 ? buffer : nullptr;
}

[[maybe_unused]] const char *strerror_text(const char *text, char *) noexcept {
    return text;
}

enum class DeadlineWaitStatus : std::uint8_t { Ready, Timeout, ClockFailed, PollError };

DeadlineWaitStatus wait_until_deadline(int fd, short events, std::int64_t deadline,
                                       int &error) noexcept {
    for (;;) {
        timespec now{};
        std::int64_t now_ms;
        if (clock_gettime(CLOCK_REALTIME, &now) == -1 || !timespec_to_milliseconds(now, now_ms))
            return DeadlineWaitStatus::ClockFailed;
        if (now_ms >= deadline)
            return DeadlineWaitStatus::Timeout;

        // Unsigned subtraction also represents the full difference when now_ms is negative.
        const auto remaining =
            static_cast<std::uint64_t>(deadline) - static_cast<std::uint64_t>(now_ms);
        const int timeout_ms = remaining > INT_MAX ? INT_MAX : static_cast<int>(remaining);
        pollfd pfd{.fd = fd, .events = events, .revents = 0};
        const int status = poll(&pfd, 1, timeout_ms);
        const int saved_errno = errno;
        if (status > 0)
            return DeadlineWaitStatus::Ready;
        if (status == -1 && saved_errno != EINTR) {
            error = saved_errno;
            return DeadlineWaitStatus::PollError;
        }
    }
}

// Share deadline, EINTR, and progress handling without conflating read EOF with send failure.
template <typename Byte, typename Operation>
TransferResult transfer(int fd, std::span<Byte> data, std::int64_t deadline, short events,
                        bool fill, Operation operation) noexcept {
    TransferResult result;
    while (!data.empty()) {
        bool nonblocking = false;
        if (deadline > 0) {
            switch (wait_until_deadline(fd, events, deadline, result.error)) {
            case DeadlineWaitStatus::Ready:
                nonblocking = true;
                break;
            case DeadlineWaitStatus::Timeout:
                result.status = TransferStatus::Timeout;
                return result;
            case DeadlineWaitStatus::ClockFailed:
                result.clock_failed = true;
                break;
            case DeadlineWaitStatus::PollError:
                result.status = TransferStatus::PollError;
                return result;
            }
        }

        const ssize_t count = operation(fd, data, nonblocking);
        const int saved_errno = errno;
        if (count == -1) {
            if (saved_errno == EINTR ||
                (nonblocking && (saved_errno == EAGAIN || saved_errno == EWOULDBLOCK)))
                continue;
            result.status = TransferStatus::IOError;
            result.error = saved_errno;
            break;
        }
        if (count == 0) {
            if (events == POLLOUT) {
                result.status = TransferStatus::IOError;
                result.error = EPIPE;
            }
            break;
        }
        result.bytes += static_cast<std::size_t>(count);
        if (!fill)
            break;
        data = data.subspan(static_cast<std::size_t>(count));
    }
    return result;
}

} // namespace

const char *errno_message(int error, std::span<char> buffer) noexcept {
    if (buffer.empty())
        return "Unknown error";
    if (const char *message =
            strerror_text(strerror_r(error, buffer.data(), buffer.size()), buffer.data()))
        return message;
    std::snprintf(buffer.data(), buffer.size(), "errno=%d", error);
    return buffer.data();
}

TransferResult read_socket(int fd, std::span<char> data, std::int64_t deadline,
                           bool read_all) noexcept {
    return transfer(fd, data, deadline, POLLIN, read_all,
                    [](int socket_fd, std::span<char> bytes, bool nonblocking) noexcept {
                        if (nonblocking)
                            return recv(socket_fd, bytes.data(), bytes.size(), MSG_DONTWAIT);
                        return read(socket_fd, bytes.data(), bytes.size());
                    });
}

TransferResult send_socket(int fd, std::span<const char> data, std::int64_t deadline) noexcept {
    return transfer(fd, data, deadline, POLLOUT, true,
                    [](int socket_fd, std::span<const char> bytes, bool nonblocking) noexcept {
                        return send(socket_fd, bytes.data(), bytes.size(),
                                    MSG_NOSIGNAL | (nonblocking ? MSG_DONTWAIT : 0));
                    });
}

CmdlineStatus get_process_cmdline(pid_t pid, Cmdline &result) noexcept {
    constexpr std::size_t max_size = 2u * 1024u * 1024u;
    char path[64];
    const int length =
        std::snprintf(path, sizeof(path), "/proc/%lld/cmdline", static_cast<long long>(pid));
    if (length < 0 || static_cast<std::size_t>(length) >= sizeof(path))
        return CmdlineStatus::Unavailable;
    FILE *file = fopen(path, "rb");
    const int open_errno = errno;
    if (!file)
        return open_errno == ENOMEM ? CmdlineStatus::OutOfMemory : CmdlineStatus::Unavailable;
    const auto close_file = [](FILE *stream) noexcept { std::fclose(stream); };
    const std::unique_ptr<FILE, decltype(close_file)> fp(file, close_file);

    Cmdline cmdline;
    std::size_t capacity = 0;
    char chunk[4096];
    for (;;) {
        const std::size_t count = fread(chunk, 1, sizeof(chunk), fp.get());
        const int read_errno = errno;
        if (ferror(fp.get()))
            return read_errno == ENOMEM ? CmdlineStatus::OutOfMemory : CmdlineStatus::Unavailable;
        if (count > max_size - cmdline.size)
            return CmdlineStatus::Unavailable;
        const std::size_t needed = cmdline.size + count;
        if (needed > capacity) {
            capacity = capacity == 0 ? sizeof(chunk) : capacity * 2;
            char *previous = cmdline.data.release();
            auto *expanded = static_cast<char *>(std::realloc(previous, capacity));
            cmdline.data.reset(expanded ? expanded : previous);
            if (!expanded)
                return CmdlineStatus::OutOfMemory;
        }
        if (count)
            std::memcpy(cmdline.data.get() + cmdline.size, chunk, count);
        cmdline.size = needed;
        if (count < sizeof(chunk))
            break;
    }
    if (!cmdline.size)
        return CmdlineStatus::Unavailable;
    result = std::move(cmdline);
    return CmdlineStatus::Read;
}

std::string_view get_process_name(std::string_view cmdline) noexcept {
    return cmdline.substr(0, cmdline.find('\0'));
}

std::string_view space_process_cmdline(std::span<char> cmdline) noexcept {
    if (cmdline.empty())
        return {};
    if (cmdline.back() == '\0')
        cmdline = cmdline.first(cmdline.size() - 1);
    for (char &byte : cmdline) {
        if (byte == '\0')
            byte = ' ';
    }
    return {cmdline.data(), cmdline.size()};
}

} // namespace local_socket
