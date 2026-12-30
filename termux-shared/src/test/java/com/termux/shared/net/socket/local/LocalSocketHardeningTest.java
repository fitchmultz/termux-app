package com.termux.shared.net.socket.local;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import com.termux.shared.errors.Errno;
import com.termux.shared.errors.Error;
import com.termux.shared.jni.models.JniResult;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, manifest = Config.NONE, shadows = {
    LocalSocketHardeningTest.MockNativeSocket.class,
    LocalSocketHardeningTest.TestHostStat.class
})
public class LocalSocketHardeningTest {

    @Before
    public void setUp() {
        MockNativeSocket.reset();
        TestHostStat.socketFilePath = null;
        LocalSocketManager.localSocketLibraryLoaded = true;
    }

    private static LocalSocketManagerClientBase noopClient() {
        return new LocalSocketManagerClientBase() {
            @Override
            protected String getLogTag() {
                return "LocalSocketHardeningTest";
            }
        };
    }

    private static void createSocketMarkerFile(Path sockFile) throws IOException {
        TestHostStat.socketFilePath = sockFile;
        Files.createFile(sockFile);
    }

    private static LocalClientSocket newClient(LocalSocketManager manager, int fd) {
        PeerCred peer = new PeerCred() {
            @Override
            public void fillPeerCred(Context context) {}
        };
        return new LocalClientSocket(manager, fd, peer);
    }

    // --- R07-3: 108-byte abstract paths allowed, 109 rejected; 107-byte fs allowed, 108 rejected ---

    @Test
    public void abstractSocketAllows108BytesAndRejects109Bytes() throws Exception {
        String max108 = "\0" + "a".repeat(107);
        assertEquals(108, max108.getBytes(StandardCharsets.UTF_8).length);
        LocalSocketRunConfig okConfig = new LocalSocketRunConfig("abs108", max108, noopClient());
        LocalSocketManager okManager = new LocalSocketManager(RuntimeEnvironment.getApplication(), okConfig);

        MockNativeSocket.createServer = () -> new JniResult(0, 0, null, 77);
        MockNativeSocket.accept = () -> {
            okConfig.setFD(-1);
            return new JniResult(-1, 22, "closed");
        };

        Error err = okManager.getServerSocket().start();
        assertNull("108-byte abstract socket should be allowed", err);
        assertNotNull(MockNativeSocket.lastCreatePath);
        assertEquals(108, MockNativeSocket.lastCreatePath.length);
        okManager.getServerSocket().stop();

        String tooLong109 = "\0" + "a".repeat(108);
        assertEquals(109, tooLong109.getBytes(StandardCharsets.UTF_8).length);
        LocalSocketRunConfig badConfig = new LocalSocketRunConfig("abs109", tooLong109, noopClient());
        LocalSocketManager badManager = new LocalSocketManager(RuntimeEnvironment.getApplication(), badConfig);
        Error badErr = badManager.getServerSocket().start();
        assertNotNull(badErr);
        assertEquals(LocalSocketErrno.ERRNO_SERVER_SOCKET_PATH_TOO_LONG.getCode(), badErr.getCode().intValue());
    }

    // --- R07-4: Persistent UTF-8 InputStreamReader preserves buffered NUL-delimited frames ---

    @Test
    public void persistentUtf8InputStreamReaderPreservesBufferedFramesAndResetsOnClose() throws Exception {
        LocalSocketRunConfig config = new LocalSocketRunConfig("frames", "\0frames", noopClient());
        LocalSocketManager manager = new LocalSocketManager(RuntimeEnvironment.getApplication(), config);
        LocalClientSocket client = newClient(manager, 51);

        byte[] twoFrames = "hello \uD83C\uDF0D\0world \uD83D\uDE80\0".getBytes(StandardCharsets.UTF_8);
        AtomicInteger readCalls = new AtomicInteger();
        MockNativeSocket.read = (data, offset, length, deadline, readAll) -> {
            if (readCalls.getAndIncrement() == 0) {
                int n = Math.min(length, twoFrames.length);
                System.arraycopy(twoFrames, 0, data, offset, n);
                return new JniResult(0, 0, null, n);
            }
            return new JniResult(0, 0, null, 0);
        };

        InputStreamReader reader1 = client.getInputStreamReader();
        InputStreamReader reader2 = client.getInputStreamReader();
        assertSame("getInputStreamReader() must return cached persistent instance", reader1, reader2);
        assertEquals("UTF8", reader1.getEncoding());

        StringBuilder frame1 = new StringBuilder();
        assertNull(client.readDataOnInputStream(frame1, false));
        assertEquals("hello \uD83C\uDF0D", frame1.toString());

        StringBuilder frame2 = new StringBuilder();
        assertNull(client.readDataOnInputStream(frame2, false));
        assertEquals("Second buffered NUL-delimited frame must not be discarded", "world \uD83D\uDE80", frame2.toString());
        assertEquals("Both frames should have been decoded from the single buffered socket read", 1, readCalls.get());

        client.close();
        InputStreamReader afterClose = client.getInputStreamReader();
        assertNotSame("close() must reset cached InputStreamReader", reader1, afterClose);
    }

    // --- R07-5: SocketInputStream.close() sets mClosed and rejects subsequent reads/available ---

    @Test
    public void socketInputStreamCloseRejectsSubsequentReadsAndAvailable() throws Exception {
        LocalSocketRunConfig config = new LocalSocketRunConfig("inclose", "\0inclose", noopClient());
        LocalSocketManager manager = new LocalSocketManager(RuntimeEnvironment.getApplication(), config);
        LocalClientSocket client = newClient(manager, 52);

        client.getInputStream().close();

        IOException e1 = assertThrows(IOException.class, () -> client.getInputStream().read());
        assertEquals("Stream closed", e1.getMessage());

        IOException e2 = assertThrows(IOException.class, () -> client.getInputStream().read(new byte[4], 0, 4));
        assertEquals("Stream closed", e2.getMessage());

        IOException e3 = assertThrows(IOException.class, () -> client.getInputStream().read(new byte[4], 0, 0));
        assertEquals("Stream closed", e3.getMessage());

        IOException e4 = assertThrows(IOException.class, () -> client.getInputStream().available());
        assertEquals("Stream closed", e4.getMessage());

        assertEquals(0, MockNativeSocket.readCount.get());
        assertEquals(0, MockNativeSocket.availableCount.get());

        // LocalClientSocket.close() must also close mInputStream.
        LocalClientSocket client2 = newClient(manager, 53);
        client2.close();
        IOException e5 = assertThrows(IOException.class, () -> client2.getInputStream().read());
        assertEquals("Stream closed", e5.getMessage());
        IOException e6 = assertThrows(IOException.class, () -> client2.getInputStream().available());
        assertEquals("Stream closed", e6.getMessage());
    }

    // --- R07-6 & R07-7: Partial bytesRead and bytesSent propagated on error ---

    @Test
    public void partialReadAndSendProgressPropagatedOnFailure() {
        LocalSocketRunConfig config = new LocalSocketRunConfig("partial", "\0partial", noopClient());
        LocalSocketManager manager = new LocalSocketManager(RuntimeEnvironment.getApplication(), config);
        LocalClientSocket client = newClient(manager, 54);

        MockNativeSocket.read = (data, offset, length, deadline, readAll) ->
            new JniResult(-1, 0, "readNative(): Deadline timeout", 5);
        LocalClientSocket.MutableInt bytesRead = new LocalClientSocket.MutableInt(-1);
        Error readErr = client.read(new byte[16], bytesRead);
        assertNotNull(readErr);
        assertEquals("Partial bytesRead must be copied on error", 5, bytesRead.value);

        MockNativeSocket.send = (data, offset, length, deadline) ->
            new JniResult(-1, 0, "sendNative(): Deadline timeout", 7);
        LocalClientSocket.MutableInt bytesSent = new LocalClientSocket.MutableInt(-1);
        Error sendErr = client.send(new byte[16], bytesSent);
        assertNotNull(sendErr);
        assertEquals("Partial bytesSent must be copied on error", 7, bytesSent.value);

        MockNativeSocket.send = (data, offset, length, deadline) ->
            new JniResult(0, 0, null, length);
        assertNull(client.send(new byte[10], bytesSent));
        assertEquals(10, bytesSent.value);
        // Existing single-arg overload remains source-compatible.
        assertNull(client.send(new byte[10]));
    }

    // --- R07-8: Saturating addition for large deadlines in deadline() and available() ---

    @Test
    public void largeDeadlineSaturatesInsteadOfOverflowingNegative() {
        LocalSocketRunConfig config = new LocalSocketRunConfig("sat", "\0sat", noopClient());
        config.setDeadline(Long.MAX_VALUE);
        LocalSocketManager manager = new LocalSocketManager(RuntimeEnvironment.getApplication(), config);
        LocalClientSocket client = newClient(manager, 55);

        MockNativeSocket.read = (data, offset, length, deadline, readAll) -> new JniResult(0, 0, null, 0);
        MockNativeSocket.send = (data, offset, length, deadline) -> new JniResult(0, 0, null, length);
        MockNativeSocket.available = () -> new JniResult(0, 0, null, 123);

        assertNull(client.read(new byte[4], new LocalClientSocket.MutableInt(0)));
        assertEquals("read deadline must saturate to Long.MAX_VALUE", Long.MAX_VALUE, MockNativeSocket.lastReadDeadline);

        assertNull(client.send(new byte[4]));
        assertEquals("send deadline must saturate to Long.MAX_VALUE", Long.MAX_VALUE, MockNativeSocket.lastSendDeadline);

        LocalClientSocket.MutableInt avail = new LocalClientSocket.MutableInt(0);
        assertNull(client.available(avail, true));
        assertEquals("available() must not expire when deadline saturates to Long.MAX_VALUE", 123, avail.value);
        assertEquals(1, MockNativeSocket.availableCount.get());
    }

    // --- R07-9 & R07-10: Null/empty paths and relative paths rejected cleanly ---

    @Test
    public void nullEmptyAndRelativePathsRejectedWithoutCrashOrCanonicalization() {
        LocalSocketRunConfig nullConfig = new LocalSocketRunConfig("null", null, noopClient());
        assertNull(nullConfig.getPath());
        assertFalse(nullConfig.isAbstractNamespaceSocket());
        Error nullErr = new LocalSocketManager(RuntimeEnvironment.getApplication(), nullConfig).getServerSocket().start();
        assertNotNull(nullErr);
        assertEquals(LocalSocketErrno.ERRNO_SERVER_SOCKET_PATH_NULL_OR_EMPTY.getCode(), nullErr.getCode().intValue());

        LocalSocketRunConfig emptyConfig = new LocalSocketRunConfig("empty", "", noopClient());
        assertEquals("", emptyConfig.getPath());
        assertFalse(emptyConfig.isAbstractNamespaceSocket());
        Error emptyErr = new LocalSocketManager(RuntimeEnvironment.getApplication(), emptyConfig).getServerSocket().start();
        assertNotNull(emptyErr);
        assertEquals(LocalSocketErrno.ERRNO_SERVER_SOCKET_PATH_NULL_OR_EMPTY.getCode(), emptyErr.getCode().intValue());

        LocalSocketRunConfig relConfig = new LocalSocketRunConfig("rel", "tmp/foo.sock", noopClient());
        assertEquals("tmp/foo.sock", relConfig.getPath());
        assertFalse(relConfig.isAbstractNamespaceSocket());
        Error relErr = new LocalSocketManager(RuntimeEnvironment.getApplication(), relConfig).getServerSocket().start();
        assertNotNull(relErr);
        assertEquals(LocalSocketErrno.ERRNO_SERVER_SOCKET_PATH_NOT_ABSOLUTE.getCode(), relErr.getCode().intValue());
    }

    // --- R07-12: stop() deletes socket file even when closeServerSocket fails, and retries cleanly ---

    @Test
    public void stopDeletesSocketFileOnCloseErrorAndAllowsRetry() throws Exception {
        Path root = Files.createTempDirectory(Path.of("/tmp"), "stoptest").toRealPath();
        Path sockFile = root.resolve("srv.sock");
        try {
            createSocketMarkerFile(sockFile);
            LocalSocketRunConfig config = new LocalSocketRunConfig("stop", sockFile.toString(), noopClient());
            LocalSocketManager manager = new LocalSocketManager(RuntimeEnvironment.getApplication(), config);

            // Simulate running manager with valid fd and failing shutdownSocket.
            config.setFD(88);
            manager.mState = LocalSocketManager.State.RUNNING;
            MockNativeSocket.shutdown = () -> new JniResult(-1, 5, "EIO");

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

    // --- R07-13: LocalServerSocket.start() deletes socket file if listener thread start fails ---

    @Test
    public void startDeletesSocketFileWhenListenerThreadCreationFails() throws Exception {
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

            MockNativeSocket.createServer = () -> {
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
            assertEquals(1, MockNativeSocket.closeCount.get());
            assertFalse("Socket file must be deleted when listener startup fails", Files.exists(sockFile));
        } finally {
            Files.deleteIfExists(sockFile);
            Files.deleteIfExists(root);
        }
    }

    // --- R07-14: Throwing onDisallowedClientConnected does not unwind out of accept() ---

    @Test
    public void throwingOnDisallowedClientConnectedDoesNotKillAcceptLoop() {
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
        MockNativeSocket.accept = () -> {
            int n = acceptCalls.incrementAndGet();
            return new JniResult(0, 0, null, n == 1 ? 101 : 102);
        };
        MockNativeSocket.peerCred = (fd, peer) -> {
            peer.pid = 1000 + fd;
            peer.uid = (fd == 101) ? (appUid + 999) : appUid;
            peer.gid = peer.uid;
            return new JniResult(0, 0, null);
        };

        LocalClientSocket accepted = manager.getServerSocket().accept();
        assertNotNull("accept() must continue to the next allowed client after throwing callback", accepted);
        assertEquals(102, accepted.getFD());
        assertEquals(1, disallowedCalls.get());
        assertEquals("Disallowed client fd 101 must be closed", 1, MockNativeSocket.closeCount.get());
    }

    // --- R07-15: Every LocalSocketErrno constant has a unique numeric code ---

    @Test
    public void allLocalSocketErrnoCodesAreUnique() throws Exception {
        assertEquals(158, LocalSocketErrno.ERRNO_GET_CLIENT_SOCKET_PEER_UID_FAILED.getCode());
        assertEquals(159, LocalSocketErrno.ERRNO_CLIENT_SOCKET_PEER_UID_INVALID.getCode());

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
        assertTrue("Expected at least 20 LocalSocketErrno constants", seen.size() >= 20);
    }

    @FunctionalInterface
    interface ReadHandler {
        JniResult apply(byte[] data, int offset, int length, long deadline, boolean readAll);
    }

    @FunctionalInterface
    interface SendHandler {
        JniResult apply(byte[] data, int offset, int length, long deadline);
    }

    @FunctionalInterface
    interface PeerCredHandler {
        JniResult apply(int fd, PeerCred peer);
    }

    @Implements(value = LocalSocketManager.class, isInAndroidSdk = false)
    public static class MockNativeSocket {
        static Supplier<JniResult> createServer;
        static Supplier<JniResult> accept;
        static Supplier<JniResult> shutdown;
        static Supplier<JniResult> available;
        static ReadHandler read;
        static SendHandler send;
        static PeerCredHandler peerCred;
        static byte[] lastCreatePath;
        static long lastReadDeadline;
        static long lastSendDeadline;
        static final AtomicInteger readCount = new AtomicInteger();
        static final AtomicInteger availableCount = new AtomicInteger();
        static final AtomicInteger closeCount = new AtomicInteger();

        static void reset() {
            createServer = () -> new JniResult(0, 0, null, 10);
            accept = () -> new JniResult(-1, 22, "closed");
            shutdown = () -> new JniResult(0, 0, null);
            available = () -> new JniResult(0, 0, null, 0);
            read = (data, offset, length, deadline, readAll) -> new JniResult(0, 0, null, 0);
            send = (data, offset, length, deadline) -> new JniResult(0, 0, null, length);
            peerCred = (fd, peer) -> new JniResult(0, 0, null);
            lastCreatePath = null;
            lastReadDeadline = -1;
            lastSendDeadline = -1;
            readCount.set(0);
            availableCount.set(0);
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
        protected static JniResult readNative(String title, int fd, byte[] data, int offset, int length,
                                              long deadline, boolean readAll) {
            readCount.incrementAndGet();
            lastReadDeadline = deadline;
            return read.apply(data, offset, length, deadline, readAll);
        }

        @Implementation
        protected static JniResult sendNative(String title, int fd, byte[] data, int offset, int length,
                                              long deadline) {
            lastSendDeadline = deadline;
            return send.apply(data, offset, length, deadline);
        }

        @Implementation
        protected static JniResult availableNative(String title, int fd) {
            availableCount.incrementAndGet();
            return available.get();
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
