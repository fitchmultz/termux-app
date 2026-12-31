package com.termux.shared.net.socket.local;

import android.app.Application;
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
import org.robolectric.util.ReflectionHelpers;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, shadows = LocalClientSocketIoTest.NativeIo.class)
public class LocalClientSocketIoTest {
    private static final int SERVER_FD = 101;
    private static final int CLIENT_FD = 202;

    private LocalSocketRunConfig config;
    private LocalSocketManager manager;

    @Before
    public void setUp() {
        NativeIo.calls = 0;
        NativeIo.fd = -1;
        NativeIo.result = new JniResult(0, 0, null, 37);
        NativeIo.failure = null;
        NativeIo.resetStreams();
        config = new LocalSocketRunConfig("socket regression", "\0" + getClass().getSimpleName(),
            new LocalSocketManagerClientBase() {
                @Override
                protected String getLogTag() {
                    return "SocketTest";
                }
            });
        config.setFD(SERVER_FD);
        manager = new LocalSocketManager(RuntimeEnvironment.getApplication(), config);
    }

    @Test
    public void bulkStreamsRespectSlicesShortReadsAndDeadlines() throws Exception {
        config.setDeadline(5000L);
        LocalClientSocket client = client(CLIENT_FD);
        var in = client.getInputStream();
        var out = client.getOutputStream();
        byte[] buffer = {1, 2, 3, 4, 5, 6};
        assertEquals(0, in.read(buffer, 6, 0));
        out.write(buffer, 6, 0);
        assertThrows(IndexOutOfBoundsException.class, () -> in.read(buffer, -1, 1));
        assertThrows(IndexOutOfBoundsException.class, () -> out.write(buffer, 2, Integer.MAX_VALUE));
        assertEquals(0, NativeIo.calls);

        NativeIo.fragments.add(new byte[]{'A', 0});
        NativeIo.fragments.add(new byte[]{(byte) 0xff});
        assertEquals(2, in.read(buffer, 1, 4));
        assertArrayEquals(new byte[]{1, 'A', 0, 4, 5, 6}, buffer);
        assertEquals(1, NativeIo.calls);
        assertEquals(client.getCreationTime() + 5000L, NativeIo.deadline);
        assertEquals(255, in.read());
        assertEquals(-1, in.read(buffer));
        out.write(buffer, 1, 3);
        assertArrayEquals(new byte[]{'A', 0, 4}, NativeIo.sent);
        assertEquals(4, NativeIo.calls);
        assertEquals(client.getCreationTime() + 5000L, NativeIo.deadline);
    }

    @Test
    public void readerBuffersLargeStreamsAndStopsAtFirstNul() {
        // The two bytes of é straddle the 8192-byte read boundary.
        String prefix = "x".repeat(8191) + "é";
        NativeIo.fragments.add((prefix + "A\0BC").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        NativeIo.useFragmentAvailability = true;
        try {
            StringBuilder text = new StringBuilder();
            assertNull(client(CLIENT_FD).readDataOnInputStream(text, true));
            assertEquals(prefix + "A", text.toString());

            // Peer keeps socket open after NUL-terminated frame: must return without a second read.
            NativeIo.calls = 0;
            NativeIo.fragments.add("open-peer-é\0".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            NativeIo.failReadAfter = 1;
            StringBuilder openFrame = new StringBuilder();
            assertNull(client(CLIENT_FD).readDataOnInputStream(openFrame, true));
            assertEquals("open-peer-é", openFrame.toString());
            assertEquals(1, NativeIo.calls);
            NativeIo.failReadAfter = -1;

            // Leading NUL appends nothing and stops immediately.
            NativeIo.calls = 0;
            NativeIo.fragments.add(new byte[]{0, 'Y'});
            StringBuilder empty = new StringBuilder();
            assertNull(client(CLIENT_FD).readDataOnInputStream(empty, true));
            assertEquals("", empty.toString());
            NativeIo.fragments.clear();

            // EOF without NUL appends all bytes.
            NativeIo.calls = 0;
            NativeIo.fragments.add(new byte[]{'o', 'k'});
            StringBuilder eof = new StringBuilder();
            assertNull(client(CLIENT_FD).readDataOnInputStream(eof, true));
            assertEquals("ok", eof.toString());
        } finally {
            NativeIo.useFragmentAvailability = false;
            NativeIo.failReadAfter = -1;
        }
    }

    @Test
    public void readerLeavesTheNextFrameAvailableWhenKeepingStreamOpen() {
        byte[] framed = "one-é\0two\0".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        java.io.InputStream noEof = new java.io.ByteArrayInputStream(framed) {
            @Override
            public int read() {
                if (pos >= count) throw new AssertionError("Unexpected read at EOF");
                return super.read();
            }

            @Override
            public int read(byte[] b, int off, int len) {
                if (pos >= count) throw new AssertionError("Unexpected read at EOF");
                return super.read(b, off, len);
            }
        };
        java.io.InputStreamReader plainReader = new java.io.InputStreamReader(
            noEof, java.nio.charset.StandardCharsets.UTF_8);
        LocalClientSocket customClient = new LocalClientSocket(manager, CLIENT_FD, new TestPeerCred()) {
            @Override
            public java.io.InputStreamReader getInputStreamReader() {
                return plainReader;
            }
        };

        StringBuilder first = new StringBuilder();
        StringBuilder second = new StringBuilder();
        assertNull(customClient.readDataOnInputStream(first, false));
        assertEquals("one-é", first.toString());
        assertNull(customClient.readDataOnInputStream(second, false));
        assertEquals("two", second.toString());
    }

    @Test
    public void sendDataToOutputStreamHonorsCloseStreamOnFinishFlag() {
        // Exercise the real LocalClientSocket output stream & persistent OutputStreamWriter across chunks,
        // including a UTF-16 surrogate pair split across chunk boundaries and post-close write rejection.
        LocalClientSocket realClient = client(CLIENT_FD);
        assertNull(realClient.sendDataToOutputStream("first-\uD83D", false));
        assertNull(realClient.sendDataToOutputStream("\uDE00-second", true));
        assertEquals("first-\uD83D\uDE00-second",
            NativeIo.sentChunks.toString(java.nio.charset.StandardCharsets.UTF_8));

        Error afterClose = realClient.sendDataToOutputStream("third", false);
        assertNotNull("Writes after closeStreamOnFinish=true must fail cleanly", afterClose);
        assertThrows(java.io.IOException.class, () -> realClient.getOutputStream().write('x'));
        Error sendBytesAfterClose = realClient.send(new byte[]{'z'});
        assertNotNull("client.send(byte[]) after closeStreamOnFinish=true must fail cleanly",
            sendBytesAfterClose);

        // Closing the raw output stream directly must reject even a lone high surrogate immediately.
        LocalClientSocket rawClosedClient = client(CLIENT_FD);
        try {
            rawClosedClient.getOutputStream().close();
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
        Error surrogateAfterRawClose = rawClosedClient.sendDataToOutputStream("\uD83D", false);
        assertNotNull("Lone high surrogate after raw output stream close must fail immediately",
            surrogateAfterRawClose);

        // Closing the LocalClientSocket itself must also reject a lone high surrogate immediately.
        LocalClientSocket socketClosedClient = client(CLIENT_FD);
        try {
            socketClosedClient.close();
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
        Error surrogateAfterSocketClose = socketClosedClient.sendDataToOutputStream("\uD83D", false);
        assertNotNull("Lone high surrogate after client.close() must fail immediately",
            surrogateAfterSocketClose);

        java.io.OutputStreamWriter failingCloseWriter = new java.io.OutputStreamWriter(
            new java.io.ByteArrayOutputStream(), java.nio.charset.StandardCharsets.UTF_8) {
            @Override
            public void close() throws java.io.IOException {
                throw new java.io.IOException("simulated close failure");
            }
        };
        LocalClientSocket failingCloseClient = new LocalClientSocket(manager, CLIENT_FD, new TestPeerCred()) {
            @Override
            public java.io.OutputStreamWriter getOutputStreamWriter() {
                return failingCloseWriter;
            }
        };
        Error closeError = failingCloseClient.sendDataToOutputStream("payload", true);
        assertNotNull("Close IOException must be reported when closeStreamOnFinish is true", closeError);
        assertTrue(closeError.getMessage().contains("simulated close failure"));
    }

    @Test
    public void availableQueriesAndDeadline() throws Exception {
        LocalClientSocket client = client(CLIENT_FD);
        LocalClientSocket.MutableInt available = new LocalClientSocket.MutableInt(-99);
        assertNull(client.available(available));
        assertEquals(37, available.value);
        assertEquals(1, NativeIo.calls);
        assertEquals("Must query the connected client, not the listening server", CLIENT_FD,
            NativeIo.fd);
        assertEquals(SERVER_FD, config.getFD().intValue());

        NativeIo.result = new JniResult(0, 0, null, 0);
        assertEquals(0, client.getInputStream().available());
        assertEquals(2, NativeIo.calls);
        assertEquals(CLIENT_FD, NativeIo.fd);

        expireDeadline(client);
        available.value = -99;
        assertNull(client.available(available));
        assertEquals(0, available.value);
        assertEquals("An expired deadline must not query native availability", 2, NativeIo.calls);
    }

    @Test
    public void availableErrorContracts() {
        LocalClientSocket.MutableInt available = new LocalClientSocket.MutableInt(-99);
        Error invalidFd = client(-1).available(available);
        assertNotNull(invalidFd);
        assertEquals(LocalSocketErrno.ERRNO_USING_CLIENT_SOCKET_WITH_INVALID_FD.getCode(),
            invalidFd.getCode().intValue());
        assertEquals(0, available.value);
        assertEquals(0, NativeIo.calls);

        LocalClientSocket client = client(CLIENT_FD);
        NativeIo.result = new JniResult(-1, 9, "simulated bad descriptor", 999);
        assertTrue(assertAvailabilityError(client).getMessage().contains("simulated bad descriptor"));
        assertEquals(1, NativeIo.calls);
        assertEquals(CLIENT_FD, NativeIo.fd);

        NativeIo.result = null;
        assertTrue(assertAvailabilityError(client).getMessage().contains("null"));
        assertEquals(2, NativeIo.calls);

        NativeIo.failure = new UnsatisfiedLinkError("simulated native failure");
        String linkageDiagnostic = assertAvailabilityError(client).getMessage();
        assertTrue(linkageDiagnostic.contains("Exception in availableNative()"));
        assertTrue(linkageDiagnostic.contains("simulated native failure"));
        assertEquals(3, NativeIo.calls);
    }

    private LocalClientSocket client(int fd) {
        return new LocalClientSocket(manager, fd, new TestPeerCred());
    }

    private void expireDeadline(LocalClientSocket client) {
        config.setDeadline(1L);
        // The deadline uses wall time. Avoid sleeps or dependence on the virtual looper clock.
        ReflectionHelpers.setField(client, "mCreationTime", System.currentTimeMillis() - 60_000L);
    }

    private Error assertAvailabilityError(LocalClientSocket client) {
        LocalClientSocket.MutableInt available = new LocalClientSocket.MutableInt(-99);
        Error error = client.available(available);
        assertNotNull(error);
        assertEquals(LocalSocketErrno.ERRNO_CHECK_AVAILABLE_DATA_ON_CLIENT_SOCKET_FAILED.getCode(),
            error.getCode().intValue());
        assertEquals(0, available.value);
        return error;
    }

    private static class TestPeerCred extends PeerCred {
        @Override
        public void fillPeerCred(Context context) {
            // Identity lookup is unrelated to framing or FD selection; never inspect host users.
        }
    }

    /** Shadow only JNI, leaving LocalClientSocket.available and the manager wrapper real. */
    @Implements(value = LocalSocketManager.class, isInAndroidSdk = false)
    public static class NativeIo {
        static int calls;
        static int fd;
        static JniResult result;
        static LinkageError failure;
        static final java.util.ArrayDeque<byte[]> fragments = new java.util.ArrayDeque<>();
        static boolean useFragmentAvailability;
        static int failReadAfter = -1;
        static long deadline;
        static byte[] sent;
        static java.io.ByteArrayOutputStream sentChunks;

        static void resetStreams() {
            fragments.clear();
            useFragmentAvailability = false;
            failReadAfter = -1;
            deadline = 0;
            sent = null;
            sentChunks = new java.io.ByteArrayOutputStream();
        }

        @Implementation
        protected static JniResult readNative(String title, int socket, byte[] data, int offset,
                                            int length, long timeout, boolean readAll) {
            calls++;
            assertEquals(CLIENT_FD, socket);
            assertFalse(readAll);
            deadline = timeout;
            if (failReadAfter >= 0 && calls > failReadAfter) {
                throw new AssertionError("Unexpected read past NUL-terminated frame");
            }
            byte[] next = fragments.poll();
            if (next == null) return new JniResult(0, 0, null, 0);
            if (next.length > length) {
                System.arraycopy(next, 0, data, offset, length);
                byte[] remainder = java.util.Arrays.copyOfRange(next, length, next.length);
                fragments.addFirst(remainder);
                return new JniResult(0, 0, null, length);
            }
            System.arraycopy(next, 0, data, offset, next.length);
            return new JniResult(0, 0, null, next.length);
        }

        @Implementation
        protected static JniResult sendNative(String title, int socket, byte[] data, int offset,
                                            int length, long timeout) {
            calls++;
            assertEquals(CLIENT_FD, socket);
            deadline = timeout;
            sent = java.util.Arrays.copyOfRange(data, offset, offset + length);
            if (sentChunks != null) sentChunks.write(data, offset, length);
            return new JniResult(0, 0, null, 0);
        }

        @Implementation
        protected static JniResult closeSocketNative(String title, int fd) {
            assertEquals(CLIENT_FD, fd);
            return new JniResult(0, 0, null, 0);
        }

        @Implementation
        protected static JniResult availableNative(String serverTitle, int socketFd) {
            if (useFragmentAvailability) {
                int remaining = 0;
                if (fragments != null) {
                    for (byte[] chunk : fragments) remaining += chunk.length;
                }
                return new JniResult(0, 0, null, remaining);
            }
            calls++;
            fd = socketFd;
            if (failure != null) throw failure;
            return result;
        }
    }
}
