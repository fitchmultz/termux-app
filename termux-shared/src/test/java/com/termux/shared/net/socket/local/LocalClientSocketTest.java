package com.termux.shared.net.socket.local;

import android.content.Context;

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
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, shadows = LocalClientSocketTest.NativeIo.class)
public class LocalClientSocketTest {
    @Before public void resetNativeIo() {
        NativeIo.reset();
    }

    private static LocalSocketManagerClientBase noopClient() {
        return new LocalSocketManagerClientBase() {
            @Override
            protected String getLogTag() {
                return "test";
            }
        };
    }

    private static LocalClientSocket newClient(LocalSocketManager manager, int fd) {
        PeerCred peer = new PeerCred() {
            @Override
            public void fillPeerCred(Context context) {}
        };
        return new LocalClientSocket(manager, fd, peer);
    }

    @Test
    public void preservesTwoUtf8FramesFromOneNativeRead() throws Exception {
        LocalSocketRunConfig config = new LocalSocketRunConfig("frames", "\0frames", noopClient());
        LocalSocketManager manager = new LocalSocketManager(RuntimeEnvironment.getApplication(), config);
        LocalClientSocket client = newClient(manager, 51);

        byte[] twoFrames = "hello \uD83C\uDF0D\0world \uD83D\uDE80\0".getBytes(StandardCharsets.UTF_8);
        AtomicInteger readCalls = new AtomicInteger();
        NativeIo.read = (data, offset, length, deadline, readAll) -> {
            if (readCalls.getAndIncrement() == 0) {
                int n = Math.min(length, twoFrames.length);
                System.arraycopy(twoFrames, 0, data, offset, n);
                return new JniResult(0, 0, null, n);
            }
            return new JniResult(0, 0, null, 0);
        };

        StringBuilder frame1 = new StringBuilder();
        assertNull(client.readDataOnInputStream(frame1, false));
        assertEquals("hello \uD83C\uDF0D", frame1.toString());

        StringBuilder frame2 = new StringBuilder();
        assertNull(client.readDataOnInputStream(frame2, false));
        assertEquals("Second buffered NUL-delimited frame must not be discarded", "world \uD83D\uDE80", frame2.toString());
        assertEquals("Both frames should have been decoded from the single buffered socket read", 1, readCalls.get());

        client.close();
        assertNotNull(client.readDataOnInputStream(new StringBuilder(), false));
    }

    @Test
    public void socketInputStreamCloseRejectsSubsequentReadsAndAvailable() throws Exception {
        LocalSocketRunConfig config = new LocalSocketRunConfig("inclose", "\0inclose", noopClient());
        LocalSocketManager manager = new LocalSocketManager(RuntimeEnvironment.getApplication(), config);
        LocalClientSocket client = newClient(manager, 52);

        client.getInputStream().close();

        var stream = client.getInputStream();
        assertThrows(IOException.class, stream::read);
        assertThrows(IOException.class, () -> stream.read(new byte[4], 0, 4));
        assertThrows(IOException.class, () -> stream.read(new byte[4], 0, 0));
        assertThrows(IOException.class, stream::available);

        assertEquals(0, NativeIo.readCount.get());
        assertEquals(0, NativeIo.availableCount.get());

        // LocalClientSocket.close() must also close mInputStream.
        LocalClientSocket client2 = newClient(manager, 53);
        client2.close();
        assertThrows(IOException.class, client2.getInputStream()::read);
        assertThrows(IOException.class, client2.getInputStream()::available);
    }

    @Test
    public void partialReadAndSendProgressPropagatedOnFailure() {
        LocalSocketRunConfig config = new LocalSocketRunConfig("partial", "\0partial", noopClient());
        LocalSocketManager manager = new LocalSocketManager(RuntimeEnvironment.getApplication(), config);
        LocalClientSocket client = newClient(manager, 54);

        NativeIo.read = (data, offset, length, deadline, readAll) ->
            new JniResult(-1, 0, "readNative(): Deadline timeout", 5);
        LocalClientSocket.MutableInt bytesRead = new LocalClientSocket.MutableInt(-1);
        Error readErr = client.read(new byte[16], bytesRead);
        assertNotNull(readErr);
        assertEquals("Partial bytesRead must be copied on error", 5, bytesRead.value);

        NativeIo.send = (data, offset, length, deadline) ->
            new JniResult(-1, 0, "sendNative(): Deadline timeout", 7);
        LocalClientSocket.MutableInt bytesSent = new LocalClientSocket.MutableInt(-1);
        Error sendErr = client.send(new byte[16], bytesSent);
        assertNotNull(sendErr);
        assertEquals("Partial bytesSent must be copied on error", 7, bytesSent.value);

        NativeIo.send = (data, offset, length, deadline) ->
            new JniResult(0, 0, null, length);
        assertNull(client.send(new byte[10], bytesSent));
        assertEquals(10, bytesSent.value);
    }

    @Test
    public void largeDeadlineSaturatesInsteadOfOverflowingNegative() {
        LocalSocketRunConfig config = new LocalSocketRunConfig("sat", "\0sat", noopClient());
        config.setDeadline(Long.MAX_VALUE);
        LocalSocketManager manager = new LocalSocketManager(RuntimeEnvironment.getApplication(), config);
        LocalClientSocket client = newClient(manager, 55);

        NativeIo.read = (data, offset, length, deadline, readAll) -> new JniResult(0, 0, null, 0);
        NativeIo.send = (data, offset, length, deadline) -> new JniResult(0, 0, null, length);
        NativeIo.available = () -> new JniResult(0, 0, null, 123);

        assertNull(client.read(new byte[4], new LocalClientSocket.MutableInt(0)));
        assertEquals("read deadline must saturate to Long.MAX_VALUE", Long.MAX_VALUE, NativeIo.lastReadDeadline);

        assertNull(client.send(new byte[4]));
        assertEquals("send deadline must saturate to Long.MAX_VALUE", Long.MAX_VALUE, NativeIo.lastSendDeadline);

        LocalClientSocket.MutableInt avail = new LocalClientSocket.MutableInt(0);
        assertNull(client.available(avail, true));
        assertEquals("available() must not expire when deadline saturates to Long.MAX_VALUE", 123, avail.value);
        assertEquals(1, NativeIo.availableCount.get());
    }

    @FunctionalInterface
    interface ReadHandler {
        JniResult apply(byte[] data, int offset, int length, long deadline, boolean readAll);
    }

    @FunctionalInterface
    interface SendHandler {
        JniResult apply(byte[] data, int offset, int length, long deadline);
    }

    @Implements(value = LocalSocketManager.class, isInAndroidSdk = false)
    public static class NativeIo {
        static Supplier<JniResult> available;
        static ReadHandler read;
        static SendHandler send;
        static long lastReadDeadline;
        static long lastSendDeadline;
        static final AtomicInteger readCount = new AtomicInteger();
        static final AtomicInteger availableCount = new AtomicInteger();

        static void reset() {
            available = () -> new JniResult(0, 0, null, 0);
            read = (data, offset, length, deadline, readAll) -> new JniResult(0, 0, null, 0);
            send = (data, offset, length, deadline) -> new JniResult(0, 0, null, length);
            lastReadDeadline = -1;
            lastSendDeadline = -1;
            readCount.set(0);
            availableCount.set(0);
        }

        @Implementation protected static JniResult closeSocketNative(String title, int fd) {
            return new JniResult(0, 0, null);
        }

        @Implementation protected static JniResult shutdownSocketNative(String title, int fd) {
            return new JniResult(0, 0, null);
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
    }
}
