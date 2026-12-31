package com.termux.shared.net.socket.local;

import android.app.Application;

import com.termux.shared.jni.models.JniResult;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.util.ReflectionHelpers;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, shadows = LocalSocketListenerLifetimeTest.NativeListener.class)
public class LocalSocketListenerLifetimeTest {
    private static final int SERVER_FD = 101;

    @Test
    public void stopRetainsDescriptorUntilTheListenersLastAcceptReturns() throws Exception {
        LocalSocketRunConfig config = new LocalSocketRunConfig("socket regression", "\0listener-lifetime",
            new LocalSocketManagerClientBase() {
                @Override
                protected String getLogTag() {
                    return "LocalSocketListenerLifetimeTest";
                }
            });
        LocalSocketManager manager = new LocalSocketManager(RuntimeEnvironment.getApplication(), config);
        boolean libraryLoaded = ReflectionHelpers.getStaticField(LocalSocketManager.class,
            "localSocketLibraryLoaded");
        NativeListener.accepting = new CountDownLatch(1);
        NativeListener.releaseAccept = new CountDownLatch(1);
        NativeListener.closed = new CountDownLatch(1);
        NativeListener.closeCalls = new AtomicInteger();
        NativeListener.createCalls = 0;
        NativeListener.shutdownFD = -1;
        ReflectionHelpers.setStaticField(LocalSocketManager.class, "localSocketLibraryLoaded", true);
        boolean started = false;
        try {
            assertNull(manager.start());
            started = true;
            assertTrue(NativeListener.accepting.await(5, TimeUnit.SECONDS));
            assertNull(manager.start());
            assertEquals("A running manager must not replace its listener's FD", 1,
                NativeListener.createCalls);

            assertNull(manager.stop());
            assertEquals(-1, config.getFD().intValue());
            assertEquals(SERVER_FD, NativeListener.shutdownFD);
            assertEquals("An accept still owns this integer descriptor", 0,
                NativeListener.closeCalls.get());
        } finally {
            try {
                manager.stop();
            } finally {
                NativeListener.releaseAccept.countDown();
                try {
                    if (started) assertTrue(NativeListener.closed.await(5, TimeUnit.SECONDS));
                } finally {
                    ReflectionHelpers.setStaticField(LocalSocketManager.class,
                        "localSocketLibraryLoaded", libraryLoaded);
                }
            }
        }
        assertEquals(1, NativeListener.closeCalls.get());
        assertEquals(SERVER_FD, NativeListener.closedFD);
    }

    @Implements(value = LocalSocketManager.class, isInAndroidSdk = false)
    public static class NativeListener {
        static CountDownLatch accepting;
        static CountDownLatch releaseAccept;
        static CountDownLatch closed;
        static AtomicInteger closeCalls;
        static int createCalls;
        static volatile int shutdownFD;
        static volatile int closedFD;

        @Implementation
        protected static JniResult createServerSocketNative(String title, byte[] path, int backlog) {
            createCalls++;
            return new JniResult(0, 0, null, SERVER_FD);
        }

        @Implementation
        protected static JniResult acceptNative(String title, int fd) {
            accepting.countDown();
            boolean interrupted = false;
            while (true) {
                try {
                    releaseAccept.await();
                    break;
                } catch (InterruptedException e) {
                    // Real native accept does not observe Java Thread.interrupt().
                    interrupted = true;
                }
            }
            if (interrupted) Thread.currentThread().interrupt();
            return new JniResult(-1, 22, "shutdown", 0);
        }

        @Implementation
        protected static JniResult shutdownSocketNative(String title, int fd) {
            shutdownFD = fd;
            return new JniResult(0, 0, null, 0);
        }

        @Implementation
        protected static JniResult closeSocketNative(String title, int fd) {
            closedFD = fd;
            closeCalls.incrementAndGet();
            closed.countDown();
            return new JniResult(0, 0, null, 0);
        }
    }
}
