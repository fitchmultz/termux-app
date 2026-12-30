package com.termux.shared.net.socket.local;

import android.system.OsConstants;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.errors.Error;
import com.termux.shared.file.FileUtils;
import com.termux.shared.jni.models.JniResult;
import com.termux.shared.logger.Logger;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** The server socket for {@link LocalSocketManager}. */
public class LocalServerSocket implements Closeable {

    public static final String LOG_TAG = "LocalServerSocket";

    /** The {@link LocalSocketManager} instance for the local socket. */
    @NonNull protected final LocalSocketManager mLocalSocketManager;

    /** The {@link LocalSocketRunConfig} containing run config for the {@link LocalServerSocket}. */
    @NonNull protected final LocalSocketRunConfig mLocalSocketRunConfig;

    /** Cached JNI log titles (`<defaultTag>.<title> (server|client)`). */
    @NonNull protected final String mLogTitle;
    @NonNull private final String mClientLogTitle;

    private static final int INITIAL_RETRY_MS = 50;
    private static final int MAX_RETRY_MS = 1000;
    /** The {@link ClientSocketListener} {@link Thread} for the {@link LocalServerSocket}. */
    @Nullable protected Thread mClientSocketListener;

    /**
     * The required permissions for server socket file parent directory.
     * Creation of a new socket will fail if the server starter app process does not have
     * write and search (execute) permission on the directory in which the socket is created.
     */
    public static final String SERVER_SOCKET_PARENT_DIRECTORY_PERMISSIONS = "rwx"; // Default: "rwx"

    /**
     * Create an new instance of {@link LocalServerSocket}.
     *
     * @param localSocketManager The {@link #mLocalSocketManager} value.
     */
    protected LocalServerSocket(@NonNull LocalSocketManager localSocketManager) {
        mLocalSocketManager = localSocketManager;
        mLocalSocketRunConfig = localSocketManager.getLocalSocketRunConfig();
        String baseLogTitle = mLocalSocketRunConfig.getLogTitle();
        mLogTitle = baseLogTitle + " (server)";
        mClientLogTitle = baseLogTitle + " (client)";
    }

    /** Start server by creating server socket. */
    public synchronized Error start() {
        Logger.logDebug(LOG_TAG, "start");
        if (mClientSocketListener != null) {
            return LocalSocketErrno.ERRNO_CREATE_SERVER_SOCKET_FAILED.getError(
                mLocalSocketRunConfig.getTitle(), "Listener already started");
        }

        String path = mLocalSocketRunConfig.getPath();
        if (path == null || path.isEmpty()) {
            return LocalSocketErrno.ERRNO_SERVER_SOCKET_PATH_NULL_OR_EMPTY.getError(mLocalSocketRunConfig.getTitle());
        }

        boolean isAbstract = mLocalSocketRunConfig.isAbstractNamespaceSocket();
        if (!isAbstract) {
            if (!path.startsWith("/")) {
                return LocalSocketErrno.ERRNO_SERVER_SOCKET_PATH_NOT_ABSOLUTE.getError(mLocalSocketRunConfig.getTitle(), path);
            }
            path = FileUtils.getCanonicalPath(path, null);
        }

        // Match JNI: abstract sockets may use all 108 bytes of sun_path; filesystem paths reserve 1 byte for NUL.
        int maxPathBytes = isAbstract ? 108 : 107;
        if (path.getBytes(StandardCharsets.UTF_8).length > maxPathBytes) {
            return LocalSocketErrno.ERRNO_SERVER_SOCKET_PATH_TOO_LONG.getError(mLocalSocketRunConfig.getTitle(), path);
        }

        int backlog = mLocalSocketRunConfig.getBacklog();
        if (backlog <= 0) {
            return LocalSocketErrno.ERRNO_SERVER_SOCKET_BACKLOG_INVALID.getError(mLocalSocketRunConfig.getTitle(), backlog);
        }

        Error error;

        // If server socket is not in abstract namespace
        if (!isAbstract) {

            // Create the server socket file parent directory and set SERVER_SOCKET_PARENT_DIRECTORY_PERMISSIONS if missing
            String socketParentPath = new File(path).getParent();
            error = FileUtils.validateDirectoryFileExistenceAndPermissions(mLocalSocketRunConfig.getTitle() + " server socket file parent",
                socketParentPath,
                null, true,
                SERVER_SOCKET_PARENT_DIRECTORY_PERMISSIONS, true, true,
                false, false);
            if (error != null)
                return error;


            // Delete the server socket file to stop any existing servers and for bind() to succeed
            error = deleteServerSocketFile();
            if (error != null)
                return error;
        }

        // Create the server socket
        JniResult result = LocalSocketManager.createServerSocket(mLogTitle,
            path.getBytes(StandardCharsets.UTF_8), backlog);
        if (result == null || result.retval != 0) {
            return LocalSocketErrno.ERRNO_CREATE_SERVER_SOCKET_FAILED.getError(mLocalSocketRunConfig.getTitle(), JniResult.getErrorString(result));
        }

        int fd = result.intData;
        if (fd < 0) {
            return LocalSocketErrno.ERRNO_SERVER_SOCKET_FD_INVALID.getError(fd, mLocalSocketRunConfig.getTitle());
        }

        // Update fd to signify that server socket has been created successfully
        mLocalSocketRunConfig.setFD(fd);

        try {
            mClientSocketListener = new Thread(new ClientSocketListener(fd));
            mClientSocketListener.setUncaughtExceptionHandler(mLocalSocketManager.getLocalSocketManagerClientThreadUEH());
            mClientSocketListener.start();
        } catch (RuntimeException | OutOfMemoryError e) {
            mLocalSocketRunConfig.setFD(-1);
            LocalSocketManager.closeSocket(mLogTitle, fd);
            deleteServerSocketFile();
            mClientSocketListener = null;
            return LocalSocketErrno.ERRNO_CREATE_SERVER_SOCKET_FAILED.getError(
                e, mLocalSocketRunConfig.getTitle(), e.getMessage());
        }

        return null;
    }

    /** Stop server. */
    public synchronized Error stop() {
        Logger.logDebug(LOG_TAG, "stop");

        Error closeError = closeServerSocket(false);
        Error deleteError = deleteServerSocketFile();
        return closeError != null ? closeError : deleteError;
    }

    /** Close server socket. */
    public synchronized Error closeServerSocket(boolean logErrorMessage) {
        Logger.logDebug(LOG_TAG, "closeServerSocket");

        try {
            close();
        } catch (IOException e) {
            Error error = LocalSocketErrno.ERRNO_CLOSE_SERVER_SOCKET_FAILED_WITH_EXCEPTION.getError(e, mLocalSocketRunConfig.getTitle(), e.getMessage());
            if (logErrorMessage && Logger.getLogLevel() >= Logger.LOG_LEVEL_NORMAL)
                Logger.logErrorExtended(LOG_TAG, error.getErrorLogString());
            return error;
        }

        return null;
    }

    /** Stop accepting; the listener closes its descriptor after its last native call returns. */
    @Override
    public synchronized void close() throws IOException {
        Logger.logDebug(LOG_TAG, "close");

        int fd = mLocalSocketRunConfig.getFD();

        if (fd >= 0) {
            // The listener retains the descriptor until its last native accept has returned.
            mLocalSocketRunConfig.setFD(-1);
            if (mClientSocketListener != null) mClientSocketListener.interrupt(); // Wake retry backoff.
            JniResult result = LocalSocketManager.shutdownSocket(mLogTitle, fd);
            if (result == null || result.retval != 0) {
                throw new IOException(JniResult.getErrorString(result));
            }
        }
    }

    /**
     * Delete server socket file if not an abstract namespace socket. This will cause any existing
     * running server to stop.
     */
    private Error deleteServerSocketFile() {
        if (!mLocalSocketRunConfig.isAbstractNamespaceSocket())
            return FileUtils.deleteSocketFile(mLocalSocketRunConfig.getTitle() + " server socket file", mLocalSocketRunConfig.getPath(), true);
        else
            return null;
    }

    private boolean isAccepting() {
        return mLocalSocketRunConfig.getFD() >= 0 && !mLocalSocketManager.isClosed()
            && !Thread.currentThread().isInterrupted();
    }

    private static int backoff(int delay) {
        try {
            Thread.sleep(delay);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return Math.min(delay * 2, MAX_RETRY_MS);
    }

    /** Report once per failed accept streak. Stop may race with the final native return. */
    @Nullable
    public LocalClientSocket accept() {
        int delay = INITIAL_RETRY_MS;
        while (isAccepting()) {
            int fd = mLocalSocketRunConfig.getFD();
            if (fd < 0) break;
            JniResult result = LocalSocketManager.accept(mClientLogTitle, fd);
            if (result == null || result.retval != 0 || result.intData < 0) {
                if (!isAccepting()) break;
                if (result != null && result.errno == OsConstants.EINTR) continue;
                if (delay == INITIAL_RETRY_MS) {
                    mLocalSocketManager.onError(result != null && result.retval == 0
                        ? LocalSocketErrno.ERRNO_CLIENT_SOCKET_FD_INVALID.getError(result.intData, mLocalSocketRunConfig.getTitle())
                        : LocalSocketErrno.ERRNO_ACCEPT_CLIENT_SOCKET_FAILED.getError(mLocalSocketRunConfig.getTitle(), JniResult.getErrorString(result)));
                }
                delay = backoff(delay);
                continue;
            }

            delay = INITIAL_RETRY_MS;
            int clientFD = result.intData;
            LocalClientSocket client = null;
            boolean accepted = false;
            try {
                if (!isAccepting()) break;
                PeerCred peer = new PeerCred();
                result = LocalSocketManager.getPeerCred(mClientLogTitle, clientFD, peer);
                if (result == null || result.retval != 0) {
                    mLocalSocketManager.onError(LocalSocketErrno.ERRNO_GET_CLIENT_SOCKET_PEER_UID_FAILED
                        .getError(mLocalSocketRunConfig.getTitle(), JniResult.getErrorString(result)));
                    continue;
                }
                if (peer.uid < 0) {
                    mLocalSocketManager.onError(LocalSocketErrno.ERRNO_CLIENT_SOCKET_PEER_UID_INVALID
                        .getError(peer.uid, mLocalSocketRunConfig.getTitle()));
                    continue;
                }

                client = new LocalClientSocket(mLocalSocketManager, clientFD, peer);
                if (Logger.getLogLevel() >= Logger.LOG_LEVEL_VERBOSE)
                    Logger.logVerbose(LOG_TAG, "Client socket accept for \"" + mLocalSocketRunConfig.getTitle() + "\" server\n" + client.getLogString());
                if (peer.uid != mLocalSocketManager.getContext().getApplicationInfo().uid && peer.uid != 0) {
                    mLocalSocketManager.onDisallowedClientConnected(client,
                        LocalSocketErrno.ERRNO_CLIENT_SOCKET_PEER_UID_DISALLOWED.getError(peer.getMinimalString(),
                            mLocalSocketRunConfig.getTitle()));
                    continue;
                }
                if (!isAccepting()) break;
                accepted = true;
                return client;
            } finally {
                if (client == null) LocalClientSocket.closeClientSocket(mLocalSocketManager, clientFD);
                else if (!accepted) client.closeClientSocket(true);
            }
        }
        return null;
    }


    /** The {@link LocalClientSocket} listener {@link java.lang.Runnable} for {@link LocalServerSocket}. */
    protected class ClientSocketListener implements Runnable {
        private final int mOwnedFD;

        ClientSocketListener(int fd) {
            mOwnedFD = fd;
        }

        @Override
        public void run() {
            try {
                int delay = INITIAL_RETRY_MS;
                while (isAccepting()) {
                    LocalClientSocket client = null;
                    try {
                        client = accept();
                        if (client == null) break;
                        mLocalSocketManager.onClientAccepted(client);
                        delay = INITIAL_RETRY_MS;
                    } catch (RuntimeException | OutOfMemoryError e) {
                        if (!isAccepting()) break;
                        if (delay == INITIAL_RETRY_MS)
                            mLocalSocketManager.onError(client, LocalSocketErrno.ERRNO_CLIENT_SOCKET_LISTENER_FAILED_WITH_EXCEPTION
                                .getError(e, mLocalSocketRunConfig.getTitle(), e.getMessage()));
                        delay = backoff(delay);
                    }
                }
            } finally {
                synchronized (LocalServerSocket.this) {
                    mLocalSocketRunConfig.setFD(-1);
                    JniResult result = LocalSocketManager.closeSocket(
                        mLogTitle, mOwnedFD);
                    if (result == null || result.retval != 0)
                        Logger.logError(LOG_TAG, JniResult.getErrorString(result));
                }
            }

            Logger.logVerbose(LOG_TAG, "ClientSocketListener end");
        }

    }

}
