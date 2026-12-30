#ifndef TERMUX_LOCAL_SOCKET_CORE_H
#define TERMUX_LOCAL_SOCKET_CORE_H

#include <cstddef>
#include <cstdint>
#include <cstdlib>
#include <memory>
#include <span>
#include <string_view>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/un.h>
#include <time.h>

namespace local_socket {

struct ScopedFd {
    int fd;
    explicit ScopedFd(int value) noexcept : fd(value) {
    }
    ~ScopedFd();
    ScopedFd(const ScopedFd &) = delete;
    ScopedFd &operator=(const ScopedFd &) = delete;
    int release() noexcept;
};

struct ScopedUnlink {
    const char *path = nullptr;
    ScopedUnlink() = default;
    ~ScopedUnlink();
    ScopedUnlink(const ScopedUnlink &) = delete;
    ScopedUnlink &operator=(const ScopedUnlink &) = delete;
};

constexpr std::size_t kSunPathSize = sizeof(sockaddr_un::sun_path);
struct SocketAddress {
    sockaddr_un address{};
    socklen_t length = 0;
    bool is_abstract = false;
    char display_path[2 * kSunPathSize + 1]{};
};

// Returns a static error phrase for invalid paths, otherwise nullptr.
const char *make_socket_address(std::string_view path, SocketAddress &result) noexcept;
int create_unix_stream_socket() noexcept;
int accept_cloexec(int fd) noexcept;
int bytes_available(int fd, int &available) noexcept;
int set_socket_timeout(int fd, int option, int timeout) noexcept;
int get_peer_credentials(int fd, ucred &cred) noexcept;
const char *errno_message(int error, std::span<char> buffer) noexcept;

bool timespec_to_milliseconds(timespec time, std::int64_t &result) noexcept;
bool milliseconds_to_timeval(int milliseconds, timeval &result) noexcept;

enum class TransferStatus : std::uint8_t { Complete, Timeout, PollError, IOError };
struct TransferResult {
    TransferStatus status = TransferStatus::Complete;
    std::size_t bytes = 0;
    int error = 0;
    bool clock_failed = false;
};

TransferResult read_socket(int fd, std::span<char> data, std::int64_t deadline,
                           bool read_all) noexcept;
TransferResult send_socket(int fd, std::span<const char> data, std::int64_t deadline) noexcept;

struct Cmdline {
    std::unique_ptr<char, decltype(&std::free)> data{nullptr, &std::free};
    std::size_t size = 0;
};

enum class CmdlineStatus : std::uint8_t { Read, Unavailable, OutOfMemory };
CmdlineStatus get_process_cmdline(pid_t pid, Cmdline &result) noexcept;
std::string_view get_process_name(std::string_view cmdline) noexcept;
std::string_view space_process_cmdline(std::span<char> cmdline) noexcept;

} // namespace local_socket

#endif
