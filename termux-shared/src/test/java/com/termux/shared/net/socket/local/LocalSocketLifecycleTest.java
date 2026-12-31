package com.termux.shared.net.socket.local;

import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import com.termux.shared.errors.Errno;
import com.termux.shared.errors.Error;
import com.termux.shared.jni.models.JniResult;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, shadows = {LocalSocketLifecycleTest.NativeServer.class, LocalSocketLifecycleTest.TestHostStat.class})
public class LocalSocketLifecycleTest {
    private boolean libraryWasLoaded;

    @Before public void setUp() {
        NativeServer.reset();
        TestHostStat.socketFilePath = null;
        libraryWasLoaded = LocalSocketManager.localSocketLibraryLoaded;
        LocalSocketManager.localSocketLibraryLoaded = true;
    }

    @After public void restoreLibraryState() {
        LocalSocketManager.localSocketLibraryLoaded = libraryWasLoaded;
        TestHostStat.socketFilePath = null;
        NativeServer.reset();
    }

    private static LocalSocketManagerClientBase noopClient() {
        return new LocalSocketManagerClientBase() {
            @Override
            protected String getLogTag() {
                return "test";
            }
        };
    }

    private static void createSocketMarkerFile(Path sockFile) throws IOException {
        TestHostStat.socketFilePath = sockFile;
        Files.createFile(sockFile);
    }

    @Test public void abstractSocketAllows108BytesAndRejects109Bytes() throws Exception {
        String max108 = "\0" + "a".repeat(107);
        LocalSocketRunConfig okConfig = new LocalSocketRunConfig("abs108", max108, noopClient());
        LocalSocketManager okManager = new LocalSocketManager(RuntimeEnvironment.getApplication(), okConfig);

        NativeServer.createServer = () -> new JniResult(0, 0, null, 77);
        NativeServer.accept = () -> {
            okConfig.setFD(-1);
            return new JniResult(-1, 22, "closed");
        };

        LocalServerSocket socket = okManager.getServerSocket();
        assertNull(socket.start());
        Thread listener = socket.mClientSocketListener;
        try {
            assertArrayEquals(max108.getBytes(StandardCharsets.UTF_8), NativeServer.lastCreatePath);
        } finally {
            socket.stop();
            listener.join(TimeUnit.SECONDS.toMillis(5));
            assertFalse("Listener still running", listener.isAlive());
        }

        String tooLong109 = "\0" + "a".repeat(108);
        LocalSocketRunConfig badConfig = new LocalSocketRunConfig("abs109", tooLong109, noopClient());
        LocalSocketManager badManager = new LocalSocketManager(RuntimeEnvironment.getApplication(), badConfig);
        Error badErr = badManager.getServerSocket().start();
        assertNotNull(badErr);
        assertEquals(LocalSocketErrno.ERRNO_SERVER_SOCKET_PATH_TOO_LONG.getCode(), badErr.getCode().intValue());
    }

    @Test public void nullEmptyAndRelativePathsRejectedWithoutCrashOrCanonicalization() {
        record InvalidPath(String path, Errno errno) {}
        for (InvalidPath row : List.of(
                new InvalidPath(null, LocalSocketErrno.ERRNO_SERVER_SOCKET_PATH_NULL_OR_EMPTY),
                new InvalidPath("", LocalSocketErrno.ERRNO_SERVER_SOCKET_PATH_NULL_OR_EMPTY),
                new InvalidPath("tmp/foo.sock", LocalSocketErrno.ERRNO_SERVER_SOCKET_PATH_NOT_ABSOLUTE))) {
            LocalSocketRunConfig config = new LocalSocketRunConfig("invalid", row.path(), noopClient());
            Error error = new LocalSocketManager(RuntimeEnvironment.getApplication(), config).getServerSocket().start();
            assertEquals(String.valueOf(row.path()), row.errno().getCode(), error.getCode().intValue());
        }
    }

    @Test public void stopDeletesSocketFileOnCloseErrorAndAllowsRetry() throws Exception {
        Path root = Files.createTempDirectory(Path.of("/tmp"), "stoptest").toRealPath();
        Path sockFile = root.resolve("srv.sock");
        try {
            createSocketMarkerFile(sockFile);
            LocalSocketRunConfig config = new LocalSocketRunConfig("stop", sockFile.toString(), noopClient());
            LocalSocketManager manager = new LocalSocketManager(RuntimeEnvironment.getApplication(), config);

            // Simulate running manager with valid fd and failing shutdownSocket.
            config.setFD(88);
            manager.mState = LocalSocketManager.State.RUNNING;
            NativeServer.shutdown = () -> new JniResult(-1, 5, "EIO");

            Error firstStopErr = manager.stop();
            assertNotNull("stop() must return the close error", firstStopErr);
            assertTrue("Manager must remain CLOSED after failed stop", manager.isClosed());
            assertFalse("Socket file must still be deleted even when closeServerSocket failed", Files.exists(sockFile));

            // Starting after failed stop must still report ALREADY_CLOSED.
            Error restartErr = manager.start();
            assertNotNull(restartErr);
            assertEquals(LocalSocketErrno.ERRNO_SERVER_SOCKET_ALREADY_CLOSED.getCode(), restartErr.getCode().intValue());

            // Recreate socket file to prove retrying manager.stop() actually retries cleanup!
            createSocketMarkerFile(sockFile);
            assertTrue(Files.exists(sockFile));
            Error retryErr = manager.stop();
            assertNull("Retry stop() should succeed once cleanup completes", retryErr);
            assertFalse("Retry stop() must invoke deleteServerSocketFile()", Files.exists(sockFile));
        } finally {
            Files.deleteIfExists(sockFile);
            Files.deleteIfExists(root);
        }
    }

    @Test public void startDeletesSocketFileWhenListenerThreadCreationFails() throws Exception {
        Path root = Files.createTempDirectory(Path.of("/tmp"), "startfail").toRealPath();
        Path sockFile = root.resolve("srv.sock");
        try {
            LocalSocketRunConfig config = new LocalSocketRunConfig("startfail", sockFile.toString(),
                new LocalSocketManagerClientBase() {
                    @Override
                    protected String getLogTag() {
                        return "startfail";
                    }
                });
            LocalSocketManager manager = new LocalSocketManager(RuntimeEnvironment.getApplication(), config) {
                @Override
                public Thread.UncaughtExceptionHandler getLocalSocketManagerClientThreadUEH() {
                    throw new OutOfMemoryError("cannot attach UEH / start thread");
                }
            };

            NativeServer.createServer = () -> {
                try {
                    createSocketMarkerFile(sockFile);
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
                return new JniResult(0, 0, null, 91);
            };

            Error err = manager.getServerSocket().start();
            assertNotNull(err);
            assertEquals(LocalSocketErrno.ERRNO_CREATE_SERVER_SOCKET_FAILED.getCode(), err.getCode().intValue());
            assertEquals(-1, config.getFD().intValue());
            assertEquals(1, NativeServer.closeCount.get());
            assertFalse("Socket file must be deleted when listener startup fails", Files.exists(sockFile));
        } finally {
            Files.deleteIfExists(sockFile);
            Files.deleteIfExists(root);
        }
    }

    @Test public void throwingOnDisallowedClientConnectedDoesNotKillAcceptLoop() {
        AtomicInteger disallowedCalls = new AtomicInteger();
        LocalSocketRunConfig config = new LocalSocketRunConfig("disallow", "\0disallow",
            new LocalSocketManagerClientBase() {
                @Override
                protected String getLogTag() {
                    return "disallow";
                }

                @Override
                public void onDisallowedClientConnected(LocalSocketManager m, LocalClientSocket c, Error e) {
                    disallowedCalls.incrementAndGet();
                    throw new IllegalStateException("callback boom");
                }
            });
        config.setFD(99);
        LocalSocketManager manager = new LocalSocketManager(RuntimeEnvironment.getApplication(), config);
        int appUid = RuntimeEnvironment.getApplication().getApplicationInfo().uid;

        AtomicInteger acceptCalls = new AtomicInteger();
        NativeServer.accept = () -> {
            int n = acceptCalls.incrementAndGet();
            return new JniResult(0, 0, null, n == 1 ? 101 : 102);
        };
        NativeServer.peerCred = (fd, peer) -> {
            peer.pid = 1000 + fd;
            peer.uid = (fd == 101) ? (appUid + 999) : appUid;
            peer.gid = peer.uid;
            return new JniResult(0, 0, null);
        };

        LocalClientSocket accepted = manager.getServerSocket().accept();
        assertNotNull("accept() must continue to the next allowed client after throwing callback", accepted);
        assertEquals(102, accepted.getFD());
        assertEquals(1, disallowedCalls.get());
        assertEquals("Disallowed client fd 101 must be closed", 1, NativeServer.closeCount.get());
    }

    @Test public void allLocalSocketErrnoCodesAreUnique() throws Exception {
        Map<Integer, String> seen = new HashMap<>();
        for (Field field : LocalSocketErrno.class.getDeclaredFields()) {
            int mods = field.getModifiers();
            if (Modifier.isPublic(mods) && Modifier.isStatic(mods) && Modifier.isFinal(mods)
                && Errno.class.isAssignableFrom(field.getType())) {
                Errno errno = (Errno) field.get(null);
                assertNotNull(field.getName(), errno);
                assertNotNull(field.getName(), errno.getCode());
                String prior = seen.put(errno.getCode(), field.getName());
                assertNull("Duplicate LocalSocketErrno code " + errno.getCode() + " on " + field.getName() + " and " + prior, prior);
            }
        }
    }

    @FunctionalInterface
    interface PeerCredHandler {
        JniResult apply(int fd, PeerCred peer);
    }

    @Implements(value = LocalSocketManager.class, isInAndroidSdk = false)
    public static class NativeServer {
        static Supplier<JniResult> createServer;
        static Supplier<JniResult> accept;
        static Supplier<JniResult> shutdown;
        static PeerCredHandler peerCred;
        static byte[] lastCreatePath;
        static final AtomicInteger closeCount = new AtomicInteger();

        static void reset() {
            createServer = () -> new JniResult(0, 0, null, 10);
            accept = () -> new JniResult(-1, 22, "closed");
            shutdown = () -> new JniResult(0, 0, null);
            peerCred = (fd, peer) -> new JniResult(0, 0, null);
            lastCreatePath = null;
            closeCount.set(0);
        }

        @Implementation
        protected static JniResult createServerSocketNative(String title, byte[] path, int backlog) {
            lastCreatePath = path;
            return createServer.get();
        }

        @Implementation
        protected static JniResult closeSocketNative(String title, int fd) {
            closeCount.incrementAndGet();
            return new JniResult(0, 0, null);
        }

        @Implementation
        protected static JniResult shutdownSocketNative(String title, int fd) {
            return shutdown.get();
        }

        @Implementation
        protected static JniResult acceptNative(String title, int fd) {
            return accept.get();
        }

        @Implementation
        protected static JniResult getPeerCredNative(String title, int fd, PeerCred peer) {
            return peerCred.apply(fd, peer);
        }
    }

    @Implements(Os.class)
    public static class TestHostStat {
        static Path socketFilePath;

        @Implementation
        protected static StructStat stat(String path) throws ErrnoException {
            return read(Path.of(path));
        }

        @Implementation
        protected static StructStat lstat(String path) throws ErrnoException {
            return read(Path.of(path), LinkOption.NOFOLLOW_LINKS);
        }

        private static StructStat read(Path path, LinkOption... options) throws ErrnoException {
            try {
                int mode = (int) Files.getAttribute(path, "unix:mode", options);
                if (path.equals(socketFilePath)) {
                    mode = OsConstants.S_IFSOCK | 0600;
                }
                return new StructStat(0, 0, mode, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
            } catch (IOException e) {
                throw new ErrnoException("stat", OsConstants.ENOENT, e);
            }
        }
    }
}
