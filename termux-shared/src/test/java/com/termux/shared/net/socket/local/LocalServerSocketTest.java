package com.termux.shared.net.socket.local;

import android.content.Context;
import android.system.OsConstants;

import com.termux.shared.errors.Error;
import com.termux.shared.jni.models.JniResult;
import com.termux.shared.shell.am.AmSocketServer;

import org.junit.Before;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, shadows = LocalServerSocketTest.NativeSocket.class)
public class LocalServerSocketTest {
    private final CountDownLatch failed = new CountDownLatch(1);
    private final AtomicReference<Throwable> uncaught = new AtomicReference<>();
    private LocalSocketRunConfig config;
    private int reports;
    private Thread reporter;

    @Before public void setUp() {
        NativeSocket.closeCalls.set(0);
        config = new LocalSocketRunConfig("test", "\0test", new AmSocketServer.AmSocketServerClient() {
            @Override protected String getLogTag() { return "test"; }

            @Override public void onError(LocalSocketManager manager, LocalClientSocket client, Error error) {
                reports++;
                reporter = Thread.currentThread();
            }

            @Override public Thread.UncaughtExceptionHandler getLocalSocketManagerClientThreadUEH(LocalSocketManager manager) {
                return (thread, failure) -> {
                    uncaught.set(failure);
                    failed.countDown();
                };
            }
        });
        config.setFD(21);
    }

    @After public void resetNativeState() {
        NativeSocket.accept = null;
        NativeSocket.inFlight = null;
        NativeSocket.releaseRead = null;
        NativeSocket.releaseSend = null;
        NativeSocket.shutdownFD = -1;
        NativeSocket.closeCalls.set(0);
    }

    @Test public void rejects108ByteSocketPathBeforeCreatingParents() throws Exception {
        Path root = Files.createTempDirectory(Path.of("/tmp"), "socket").toRealPath();
        Path parent = root.resolve("missing");
        try {
            String prefix = parent + "/é";
            String path = prefix + "x".repeat(108 - prefix.getBytes(StandardCharsets.UTF_8).length);
            LocalSocketRunConfig file = new LocalSocketRunConfig("test", path, config.getLocalSocketManagerClient());
            LocalSocketManager manager = new LocalSocketManager(RuntimeEnvironment.getApplication(), file);
            Error error = manager.getServerSocket().start();
            assertEquals(LocalSocketErrno.ERRNO_SERVER_SOCKET_PATH_TOO_LONG.getCode(), error.getCode().intValue());
            assertFalse(Files.exists(parent));
        } finally {
            Files.deleteIfExists(parent);
            Files.delete(root);
        }
    }

    @Test public void closeKeepsDescriptorUntilBothReadAndSendReturn() throws Exception {
        LocalClientSocket client = new Client(new LocalSocketManager(RuntimeEnvironment.getApplication(), config));
        NativeSocket.inFlight = new CountDownLatch(2);
        NativeSocket.releaseRead = new CompletableFuture<>();
        NativeSocket.releaseSend = new CompletableFuture<>();
        NativeSocket.shutdownFD = -1;
        CompletableFuture<Error> read = CompletableFuture.supplyAsync(() ->
            client.read(new byte[1], new LocalClientSocket.MutableInt(0)));
        CompletableFuture<Error> send = CompletableFuture.supplyAsync(() -> client.send(new byte[1]));
        try {
            assertTrue(NativeSocket.inFlight.await(5, TimeUnit.SECONDS));
            client.close();
            assertEquals(-1, client.getFD());
            assertEquals(42, NativeSocket.shutdownFD);
            assertEquals(0, NativeSocket.closeCalls.get());
            NativeSocket.releaseRead.complete(null);
            assertNull(read.get(5, TimeUnit.SECONDS));
            client.close();
            assertEquals(0, NativeSocket.closeCalls.get());
            assertNotNull(client.read(new byte[1], new LocalClientSocket.MutableInt(0)));
        } finally {
            NativeSocket.releaseRead.complete(null);
            NativeSocket.releaseSend.complete(null);
        }
        assertNull(send.get(5, TimeUnit.SECONDS));
        assertEquals(1, NativeSocket.closeCalls.get());
    }

    @Test public void exhaustionBacksOffAndReportsOnceOnListenerUntilClosed() {
        LocalSocketManager manager = new LocalSocketManager(RuntimeEnvironment.getApplication(), config);
        int[] calls = {0};
        NativeSocket.accept = () -> {
            if (++calls[0] == 4) config.setFD(-1);
            return new JniResult(-1, OsConstants.EMFILE, "no descriptors");
        };
        long start = System.nanoTime();
        assertNull(manager.getServerSocket().accept());
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) >= 100);
        assertEquals(4, calls[0]);
        assertEquals(1, reports);
        assertSame(Thread.currentThread(), reporter);
    }

    @Test public void closeDuringAcceptDoesNotReportOrLeakLateClient() {
        LocalSocketManager manager = new LocalSocketManager(RuntimeEnvironment.getApplication(), config);
        NativeSocket.accept = () -> {
            config.setFD(-1);
            return new JniResult(0, 0, null, 42);
        };
        assertNull(manager.getServerSocket().accept());
        assertEquals(0, reports);
        assertEquals(1, NativeSocket.closeCalls.get());
    }

    @Test public void failedDispatchClosesClientExactlyOnce() {
        LocalSocketManager manager = new LocalSocketManager(RuntimeEnvironment.getApplication(), config) {
            @Override public void startLocalSocketManagerClientThread(Runnable runnable) {
                throw new OutOfMemoryError("cannot start worker");
            }
        };
        LocalClientSocket client = new Client(manager);
        assertThrows(OutOfMemoryError.class, () -> manager.onClientAccepted(client));
        assertEquals(-1, client.getFD());
        assertEquals(1, NativeSocket.closeCalls.get());
    }

    @Test public void throwingAmHandlerReleasesClientBeforeUncaughtCallback() throws Exception {
        LocalSocketManager manager = new LocalSocketManager(RuntimeEnvironment.getApplication(), config);
        LocalClientSocket client = new Client(manager);
        manager.onClientAccepted(client);
        assertTrue(failed.await(5, TimeUnit.SECONDS));
        assertEquals("read failed", uncaught.get().getMessage());
        assertEquals(-1, client.getFD());
        assertEquals(1, NativeSocket.closeCalls.get());
    }

    private static class Client extends LocalClientSocket {
        Client(LocalSocketManager manager) {
            super(manager, 42, new PeerCred() {
                @Override public void fillPeerCred(Context context) {}
            });
        }

        @Override public Error setReadTimeout() { return null; }
        @Override public Error setWriteTimeout() { return null; }

        @Override public Error readDataOnInputStream(StringBuilder data, boolean close) {
            throw new IllegalStateException("read failed");
        }
    }

    @Implements(value = LocalSocketManager.class, isInAndroidSdk = false)
    public static class NativeSocket {
        static Supplier<JniResult> accept;
        static final AtomicInteger closeCalls = new AtomicInteger();
        static int shutdownFD;
        static CountDownLatch inFlight;
        static CompletableFuture<Void> releaseRead, releaseSend;

        @Implementation protected static JniResult readNative(String title, int fd, byte[] data,
                int offset, int length, long deadline, boolean readAll) throws Exception {
            inFlight.countDown();
            releaseRead.get(5, TimeUnit.SECONDS);
            return new JniResult(0, 0, null, 0);
        }

        @Implementation protected static JniResult sendNative(String title, int fd, byte[] data,
                int offset, int length, long deadline) throws Exception {
            inFlight.countDown();
            releaseSend.get(5, TimeUnit.SECONDS);
            return new JniResult(0, 0, null);
        }

        @Implementation protected static JniResult shutdownSocketNative(String title, int fd) {
            shutdownFD = fd;
            return new JniResult(0, 0, null);
        }

        @Implementation protected static JniResult acceptNative(String title, int fd) {
            return accept.get();
        }

        @Implementation protected static JniResult closeSocketNative(String title, int fd) {
            if (fd == 42) closeCalls.incrementAndGet();
            return new JniResult(0, 0, null);
        }
    }
}
