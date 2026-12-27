// The shared socket package gives test-only fakes access to package-private constructors.
package com.termux.shared.net.socket.local;

import android.app.Application;
import android.content.Context;

import com.termux.shared.errors.Error;
import com.termux.shared.jni.models.JniResult;
import com.termux.shared.shell.am.AmSocketServer;
import com.termux.shared.shell.am.AmSocketServerRunConfig;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.util.ReflectionHelpers;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** Real Java socket wrappers and AM response framing, with no native sockets or AM execution. */
@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, shadows = {
    SharedSocketRegressionTest.NativeAvailability.class,
    SharedSocketRegressionTest.AmExecution.class
})
public class SharedSocketRegressionTest {
    private static final int SERVER_FD = 101;
    private static final int CLIENT_FD = 202;
    private static final String COMMAND = "start -n example/.Main";

    private AmSocketServerRunConfig config;
    private LocalSocketManager manager;

    @Before
    public void setUp() {
        NativeAvailability.calls = 0;
        NativeAvailability.fd = -1;
        NativeAvailability.title = null;
        NativeAvailability.result = new JniResult(0, 0, null, 37);
        NativeAvailability.failure = null;
        NativeAvailability.sentChunks = new java.io.ByteArrayOutputStream();
        AmExecution.calls = 0;
        AmExecution.context = null;
        AmExecution.arguments = null;
        AmExecution.checkDisplayPermission = false;
        AmExecution.stdout = "";
        AmExecution.stderr = "";
        AmExecution.error = null;

        config = new AmSocketServerRunConfig("socket regression", "\0shared-regression",
            new LocalSocketManagerClientBase() {
                @Override
                protected String getLogTag() {
                    return "SharedSocketRegressionTest";
                }
            });
        config.setFD(SERVER_FD);
        manager = new LocalSocketManager(RuntimeEnvironment.getApplication(), config);
        // Construct only: never start the manager, load JNI, or allocate an OS socket.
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
        assertEquals(0, NativeAvailability.calls);

        NativeAvailability.fragments = new java.util.ArrayDeque<>();
        NativeAvailability.fragments.add(new byte[]{'A', 0});
        NativeAvailability.fragments.add(new byte[]{(byte) 0xff});
        assertEquals(2, in.read(buffer, 1, 4));
        assertArrayEquals(new byte[]{1, 'A', 0, 4, 5, 6}, buffer);
        assertEquals(1, NativeAvailability.calls);
        assertEquals(client.getCreationTime() + 5000L, NativeAvailability.deadline);
        assertEquals(255, in.read());
        assertEquals(-1, in.read(buffer));
        out.write(buffer, 1, 3);
        assertArrayEquals(new byte[]{'A', 0, 4}, NativeAvailability.sent);
        assertEquals(4, NativeAvailability.calls);
        assertEquals(client.getCreationTime() + 5000L, NativeAvailability.deadline);
    }

    @Test
    public void readerDecodesSplitUtf8AndStopsAtNulWithoutEof() {
        NativeAvailability.fragments = new java.util.ArrayDeque<>();
        NativeAvailability.fragments.add(new byte[]{'a', (byte) 0xc3});
        NativeAvailability.fragments.add(new byte[]{(byte) 0xa9, 0});
        StringBuilder text = new StringBuilder();
        assertNull(client(CLIENT_FD).readDataOnInputStream(text, true));
        assertEquals("aé", text.toString());
        assertTrue(NativeAvailability.fragments.isEmpty());
    }

    @Test
    public void readerBuffersLargeStreamsAndStopsAtFirstNul() {
        String prefix = "x".repeat(8190) + "é";
        byte[] prefixBytes = prefix.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] tail = new byte[]{'A', 0, 'B', 'C'};
        byte[] combined = new byte[prefixBytes.length + tail.length];
        System.arraycopy(prefixBytes, 0, combined, 0, prefixBytes.length);
        System.arraycopy(tail, 0, combined, prefixBytes.length, tail.length);

        NativeAvailability.fragments = new java.util.ArrayDeque<>();
        NativeAvailability.fragments.add(combined);
        NativeAvailability.useFragmentAvailability = true;
        try {
            StringBuilder text = new StringBuilder();
            assertNull(client(CLIENT_FD).readDataOnInputStream(text, true));
            assertEquals(prefix + "A", text.toString());
            assertEquals("8193-byte message takes two 8192-byte reads", 2, NativeAvailability.calls);

            // Peer keeps socket open after NUL-terminated frame: must return without a second read.
            NativeAvailability.calls = 0;
            NativeAvailability.fragments = new java.util.ArrayDeque<>();
            NativeAvailability.fragments.add("open-peer-é\0".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            NativeAvailability.failReadAfter = 1;
            StringBuilder openFrame = new StringBuilder();
            assertNull(client(CLIENT_FD).readDataOnInputStream(openFrame, true));
            assertEquals("open-peer-é", openFrame.toString());
            assertEquals(1, NativeAvailability.calls);
            NativeAvailability.failReadAfter = -1;

            // Leading NUL appends nothing and stops immediately.
            NativeAvailability.calls = 0;
            NativeAvailability.fragments = new java.util.ArrayDeque<>();
            NativeAvailability.fragments.add(new byte[]{0, 'Y'});
            StringBuilder empty = new StringBuilder();
            assertNull(client(CLIENT_FD).readDataOnInputStream(empty, true));
            assertEquals("", empty.toString());
            assertEquals(1, NativeAvailability.calls);

            // EOF without NUL appends all bytes.
            NativeAvailability.calls = 0;
            NativeAvailability.fragments = new java.util.ArrayDeque<>();
            NativeAvailability.fragments.add(new byte[]{'o', 'k'});
            StringBuilder eof = new StringBuilder();
            assertNull(client(CLIENT_FD).readDataOnInputStream(eof, true));
            assertEquals("ok", eof.toString());
            assertEquals(2, NativeAvailability.calls);
        } finally {
            NativeAvailability.useFragmentAvailability = false;
            NativeAvailability.failReadAfter = -1;
        }
    }

    @Test
    public void readerUsesCharByCharReaderLoopWhenKeepingStreamOpen() {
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
    public void readerKeepsNextCharOnPlainReaderWhenStreamStaysOpen() throws Exception {
        java.io.InputStreamReader plainReader = new java.io.InputStreamReader(
            new java.io.ByteArrayInputStream("one-é\0two".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
            java.nio.charset.StandardCharsets.UTF_8);
        LocalClientSocket customClient = new LocalClientSocket(manager, CLIENT_FD, new TestPeerCred()) {
            @Override
            public java.io.InputStreamReader getInputStreamReader() {
                return plainReader;
            }
        };

        StringBuilder first = new StringBuilder();
        assertNull(customClient.readDataOnInputStream(first, false));
        assertEquals("one-é", first.toString());
        assertEquals('t', plainReader.read());
    }

    @Test
    public void readerUsesCharByCharReaderLoopForCustomReaderSubclassWhenClosing() {
        boolean[] closed = {false};
        java.io.InputStreamReader subclassReader = new java.io.InputStreamReader(
            new java.io.ByteArrayInputStream("one-é\0two".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
            java.nio.charset.StandardCharsets.UTF_8) {
            @Override
            public int read(char[] cbuf, int offset, int length) {
                throw new AssertionError("Must not bulk-read a custom InputStreamReader subclass");
            }

            @Override
            public void close() {
                closed[0] = true;
            }
        };
        LocalClientSocket customClient = new LocalClientSocket(manager, CLIENT_FD, new TestPeerCred()) {
            @Override
            public java.io.InputStreamReader getInputStreamReader() {
                return subclassReader;
            }
        };

        StringBuilder first = new StringBuilder();
        assertNull(customClient.readDataOnInputStream(first, true));
        assertEquals("one-é", first.toString());
        assertTrue(closed[0]);
    }

    @Test
    public void sendDataToOutputStreamHonorsCloseStreamOnFinishFlag() {
        // Exercise the real LocalClientSocket output stream & persistent OutputStreamWriter across chunks,
        // including a UTF-16 surrogate pair split across chunk boundaries and post-close write rejection.
        LocalClientSocket realClient = client(CLIENT_FD);
        assertNull(realClient.sendDataToOutputStream("first-\uD83D", false));
        assertNull(realClient.sendDataToOutputStream("\uDE00-second", true));
        assertEquals("first-\uD83D\uDE00-second",
            NativeAvailability.sentChunks.toString(java.nio.charset.StandardCharsets.UTF_8));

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
        NativeAvailability.closed = new CountDownLatch(1);
        NativeAvailability.closeCalls = new AtomicInteger();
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
    public void availableQueriesConnectedClientFdAndCopiesNativeIntData() {
        LocalClientSocket client = client(CLIENT_FD);
        LocalClientSocket.MutableInt available = new LocalClientSocket.MutableInt(-99);

        assertNull(client.available(available));

        assertEquals(37, available.value);
        assertEquals(1, NativeAvailability.calls);
        assertEquals("Must query the connected client, not the listening server", CLIENT_FD,
            NativeAvailability.fd);
        assertEquals(config.getLogTitle() + " (client)", NativeAvailability.title);
        assertEquals(SERVER_FD, config.getFD().intValue());
    }

    @Test
    public void stopRetainsDescriptorUntilTheListenersLastAcceptReturns() throws Exception {
        boolean libraryLoaded = ReflectionHelpers.getStaticField(LocalSocketManager.class,
            "localSocketLibraryLoaded");
        NativeAvailability.accepting = new CountDownLatch(1);
        NativeAvailability.releaseAccept = new CountDownLatch(1);
        NativeAvailability.closed = new CountDownLatch(1);
        NativeAvailability.closeCalls = new AtomicInteger();
        NativeAvailability.createCalls = 0;
        NativeAvailability.shutdownFD = -1;
        config.setFD(-1);
        ReflectionHelpers.setStaticField(LocalSocketManager.class, "localSocketLibraryLoaded", true);
        try {
            assertNull(manager.start());
            assertTrue(NativeAvailability.accepting.await(5, TimeUnit.SECONDS));
            assertNull(manager.start());
            assertEquals("A running manager must not replace its listener's FD", 1,
                NativeAvailability.createCalls);

            assertNull(manager.stop());
            assertEquals(-1, config.getFD().intValue());
            assertEquals(SERVER_FD, NativeAvailability.shutdownFD);
            assertEquals("An accept still owns this integer descriptor", 0,
                NativeAvailability.closeCalls.get());
        } finally {
            try {
                manager.stop();
            } finally {
                NativeAvailability.releaseAccept.countDown();
                ReflectionHelpers.setStaticField(LocalSocketManager.class,
                    "localSocketLibraryLoaded", libraryLoaded);
            }
        }
        assertTrue(NativeAvailability.closed.await(5, TimeUnit.SECONDS));
        assertEquals(1, NativeAvailability.closeCalls.get());
        assertEquals(SERVER_FD, NativeAvailability.closedFD);
    }

    @Test
    public void availableAcceptsZeroAsAValidClientFd() {
        LocalClientSocket.MutableInt available = new LocalClientSocket.MutableInt(-99);

        assertNull(client(0).available(available));

        assertEquals(37, available.value);
        assertEquals(1, NativeAvailability.calls);
        assertEquals(0, NativeAvailability.fd);
    }

    @Test
    public void inputStreamAvailableUsesRealWrapperAndReturnsZeroNativeCount() throws Exception {
        NativeAvailability.result = new JniResult(0, 0, null, 0);

        assertEquals(0, client(CLIENT_FD).getInputStream().available());

        assertEquals(1, NativeAvailability.calls);
        assertEquals(CLIENT_FD, NativeAvailability.fd);
    }

    @Test
    public void availableRejectsInvalidClientFdWithoutCallingNative() {
        LocalClientSocket.MutableInt available = new LocalClientSocket.MutableInt(-99);

        Error error = client(-1).available(available);

        assertNotNull(error);
        assertEquals(LocalSocketErrno.ERRNO_USING_CLIENT_SOCKET_WITH_INVALID_FD.getCode(),
            error.getCode().intValue());
        assertEquals(0, available.value);
        assertEquals(0, NativeAvailability.calls);
    }

    @Test
    public void availableNativeFailureResetsCountAndPreservesDiagnostic() {
        NativeAvailability.result = new JniResult(-1, 9, "simulated bad descriptor", 999);
        LocalClientSocket.MutableInt available = new LocalClientSocket.MutableInt(-99);

        Error error = client(CLIENT_FD).available(available);

        assertAvailabilityError(error, available);
        assertTrue(error.getMessage().contains("simulated bad descriptor"));
        assertEquals(1, NativeAvailability.calls);
        assertEquals(CLIENT_FD, NativeAvailability.fd);
    }

    @Test
    public void availableNullNativeResultIsAnErrorNotStaleData() {
        NativeAvailability.result = null;
        LocalClientSocket.MutableInt available = new LocalClientSocket.MutableInt(-99);

        Error error = client(CLIENT_FD).available(available);

        assertAvailabilityError(error, available);
        assertTrue(error.getMessage().contains("null"));
        assertEquals(1, NativeAvailability.calls);
    }

    @Test
    public void availableNativeLinkageFailureIsConvertedToAnError() {
        NativeAvailability.failure = new UnsatisfiedLinkError("simulated native failure");
        LocalClientSocket.MutableInt available = new LocalClientSocket.MutableInt(-99);

        Error error = client(CLIENT_FD).available(available);

        assertAvailabilityError(error, available);
        assertTrue(error.getMessage().contains("Exception in availableNative()"));
        assertTrue(error.getMessage().contains("simulated native failure"));
        assertEquals(1, NativeAvailability.calls);
    }

    @Test
    public void expiredDeadlineReportsNoBytesWithoutCallingNative() {
        LocalClientSocket client = client(CLIENT_FD);
        expireDeadline(client);
        LocalClientSocket.MutableInt available = new LocalClientSocket.MutableInt(-99);

        assertNull(client.available(available));

        assertEquals(0, available.value);
        assertEquals(0, NativeAvailability.calls);
    }

    @Test
    public void explicitDeadlineBypassStillQueriesClientFd() {
        LocalClientSocket client = client(CLIENT_FD);
        expireDeadline(client);
        LocalClientSocket.MutableInt available = new LocalClientSocket.MutableInt(-99);

        assertNull(client.available(available, false));

        assertEquals(37, available.value);
        assertEquals(1, NativeAvailability.calls);
        assertEquals(CLIENT_FD, NativeAvailability.fd);
    }

    @Test
    public void amExecutionFailureSendsOneFailureAndPreservesStdoutAndStderr() {
        RecordingClient client = new RecordingClient(manager);
        AmExecution.stdout = "partial output\n";
        AmExecution.stderr = "original diagnostic\n";
        AmExecution.error = new Error(1, "execution failed");

        AmSocketServer.processAmClient(manager, client);

        assertOnlyResponse(client, "1\0partial output\n\0original diagnostic\n\n\n"
            + AmExecution.error);
        assertEquals(1, AmExecution.calls);
        assertArrayEquals(new String[]{"start", "-n", "example/.Main"}, AmExecution.arguments);
    }

    @Test
    public void amExecutionFailureWithoutStderrSendsOnlyTheErrorDiagnostic() {
        RecordingClient client = new RecordingClient(manager);
        AmExecution.error = new Error(1, "execution failed without stderr");

        AmSocketServer.processAmClient(manager, client);

        assertOnlyResponse(client, "1\0\0" + AmExecution.error);
        assertEquals(1, AmExecution.calls);
    }

    @Test
    public void amExecutionSuccessSendsOneSuccessWithBothOutputStreams() {
        RecordingClient client = new RecordingClient(manager);
        AmExecution.stdout = "command output\n";
        AmExecution.stderr = "non-fatal diagnostic\n";

        AmSocketServer.processAmClient(manager, client);

        assertOnlyResponse(client, "0\0command output\n\0non-fatal diagnostic\n");
        assertEquals(1, AmExecution.calls);
        assertSame(manager.getContext(), AmExecution.context);
        assertTrue(AmExecution.checkDisplayPermission);
    }

    @Test
    public void amReadFailureSendsOneFailureWithoutRunningCommand() {
        RecordingClient client = new RecordingClient(manager);
        client.readError = new Error(1, "input read failed");

        AmSocketServer.processAmClient(manager, client);

        assertOnlyResponse(client, "1\0\0" + client.readError);
        assertEquals(0, AmExecution.calls);
    }

    private LocalClientSocket client(int fd) {
        return new LocalClientSocket(manager, fd, new TestPeerCred());
    }

    private void expireDeadline(LocalClientSocket client) {
        config.setDeadline(1L);
        // The deadline uses wall time. Avoid sleeps or dependence on the virtual looper clock.
        ReflectionHelpers.setField(client, "mCreationTime", System.currentTimeMillis() - 60_000L);
    }

    private void assertAvailabilityError(Error error, LocalClientSocket.MutableInt available) {
        assertNotNull(error);
        assertEquals(LocalSocketErrno.ERRNO_CHECK_AVAILABLE_DATA_ON_CLIENT_SOCKET_FAILED.getCode(),
            error.getCode().intValue());
        assertEquals(0, available.value);
    }

    private void assertOnlyResponse(RecordingClient client, String expected) {
        // Compare the entire list: observing a failure frame alone would miss a second success.
        assertEquals(Collections.singletonList(expected), client.responses);
        assertEquals(Collections.singletonList(true), client.closeOutputRequests);
        assertEquals(1, client.readCalls);
        assertTrue(client.closeInputRequested);
    }

    private static class TestPeerCred extends PeerCred {
        @Override
        public void fillPeerCred(Context context) {
            // Identity lookup is unrelated to framing or FD selection; never inspect host users.
        }
    }

    private static class RecordingClient extends LocalClientSocket {
        final List<String> responses = new ArrayList<>();
        final List<Boolean> closeOutputRequests = new ArrayList<>();
        Error readError;
        int readCalls;
        boolean closeInputRequested;

        RecordingClient(LocalSocketManager manager) {
            super(manager, CLIENT_FD, new TestPeerCred());
        }

        @Override
        public Error readDataOnInputStream(StringBuilder data, boolean closeStreamOnFinish) {
            readCalls++;
            closeInputRequested = closeStreamOnFinish;
            if (readError == null) data.append(COMMAND);
            return readError;
        }

        @Override
        public Error sendDataToOutputStream(String data, boolean closeStreamOnFinish) {
            // Record every send, even after close, so a duplicate response cannot be hidden.
            responses.add(data);
            closeOutputRequests.add(closeStreamOnFinish);
            return null;
        }
    }

    /** Shadow only JNI, leaving LocalClientSocket.available and the manager wrapper real. */
    @Implements(value = LocalSocketManager.class, isInAndroidSdk = false)
    public static class NativeAvailability {
        static int calls;
        static int fd;
        static String title;
        static JniResult result;
        static LinkageError failure;
        static CountDownLatch accepting;
        static CountDownLatch releaseAccept;
        static CountDownLatch closed;
        static AtomicInteger closeCalls;
        static int createCalls;
        static volatile int shutdownFD;
        static volatile int closedFD;
        static java.util.Queue<byte[]> fragments;
        static boolean useFragmentAvailability;
        static int failReadAfter = -1;
        static long deadline;
        static byte[] sent;
        static java.io.ByteArrayOutputStream sentChunks = new java.io.ByteArrayOutputStream();

        @Implementation
        protected static JniResult readNative(String title, int socket, byte[] data, int offset,
                                            int length, long timeout, boolean readAll) {
            calls++;
            assertEquals(CLIENT_FD, socket);
            assertTrue(!readAll);
            deadline = timeout;
            if (failReadAfter >= 0 && calls > failReadAfter) {
                throw new AssertionError("Unexpected read past NUL-terminated frame");
            }
            byte[] next = fragments.poll();
            if (next == null) return new JniResult(0, 0, null, 0);
            if (next.length > length) {
                System.arraycopy(next, 0, data, offset, length);
                byte[] remainder = java.util.Arrays.copyOfRange(next, length, next.length);
                ((java.util.ArrayDeque<byte[]>) fragments).addFirst(remainder);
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
            title = serverTitle;
            fd = socketFd;
            if (failure != null) throw failure;
            return result;
        }
    }

    /** Shadow only command execution; parsing, processAmClient and result framing stay real. */
    @Implements(value = AmSocketServer.class, isInAndroidSdk = false)
    public static class AmExecution {
        static int calls;
        static Context context;
        static String[] arguments;
        static boolean checkDisplayPermission;
        static String stdout;
        static String stderr;
        static Error error;

        @Implementation
        protected static Error runAmCommand(Context commandContext, String[] commandArguments,
                                            StringBuilder commandStdout, StringBuilder commandStderr,
                                            boolean checkDisplayOverAppsPermission) {
            calls++;
            context = commandContext;
            arguments = commandArguments.clone();
            checkDisplayPermission = checkDisplayOverAppsPermission;
            commandStdout.append(stdout);
            commandStderr.append(stderr);
            return error;
        }
    }
}
