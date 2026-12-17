package com.termux.shared.net.socket.local;

import android.content.Context;
import android.system.OsConstants;

import com.termux.shared.errors.Error;
import com.termux.shared.jni.models.JniResult;
import com.termux.shared.shell.am.AmSocketServer;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, manifest = Config.NONE, shadows = LocalServerSocketTest.NativeSocket.class)
public class LocalServerSocketTest {
    private final CountDownLatch failed = new CountDownLatch(1);
    private final AtomicReference<Throwable> uncaught = new AtomicReference<>();
    private LocalSocketRunConfig config;
    private int reports;
    private Thread reporter;

    @Before public void setUp() {
        NativeSocket.closeCalls = 0;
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
        assertEquals(1, NativeSocket.closeCalls);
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
        assertEquals(1, NativeSocket.closeCalls);
    }

    @Test public void throwingAmHandlerReleasesClientBeforeUncaughtCallback() throws Exception {
        LocalSocketManager manager = new LocalSocketManager(RuntimeEnvironment.getApplication(), config);
        LocalClientSocket client = new Client(manager);
        manager.onClientAccepted(client);
        assertTrue(failed.await(5, TimeUnit.SECONDS));
        assertEquals("read failed", uncaught.get().getMessage());
        assertEquals(-1, client.getFD());
        assertEquals(1, NativeSocket.closeCalls);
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
        static int closeCalls;

        @Implementation protected static JniResult acceptNative(String title, int fd) {
            return accept.get();
        }

        @Implementation protected static JniResult closeSocketNative(String title, int fd) {
            if (fd == 42) closeCalls++;
            return new JniResult(0, 0, null);
        }
    }
}
