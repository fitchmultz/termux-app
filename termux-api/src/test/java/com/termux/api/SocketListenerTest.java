package com.termux.api;

import android.app.Application;
import android.content.Intent;
import android.net.Credentials;
import android.net.LocalSocket;

import com.termux.api.util.ResultReturner;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.BufferedWriter;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class)
public class SocketListenerTest {

    @After
    public void tearDown() {
        Thread.interrupted();
    }

    @Test
    public void acceptErrorBacksOffRateLimitsAndResetsOnSuccess() {
        List<Long> sleeps = new ArrayList<>();
        List<String> logged = new ArrayList<>();
        AtomicInteger acceptCalls = new AtomicInteger();

        SocketListener.AcceptSource source = () -> {
            int step = acceptCalls.incrementAndGet();
            if (step <= 7) {
                throw new IOException("accept failed");
            }
            if (step == 8) {
                throw new IOException("too many open files");
            }
            if (step == 9) {
                return new LocalSocket();
            }
            throw new IOException("accept failed again");
        };

        SocketListener.ConnectionHandler handler = con -> {
            throw new IOException("client broken pipe");
        };

        SocketListener.BackoffSleeper sleeper = millis -> {
            sleeps.add(millis);
            if (sleeps.size() >= 9) {
                throw new InterruptedException("stop test loop");
            }
        };

        SocketListener.ErrorLogger logger = (message, error) ->
            logged.add(message + ":" + error.getMessage());

        try {
            SocketListener.runAcceptLoop(source, handler, sleeper, logger);
            assertTrue("Loop must preserve interrupt flag on InterruptedException",
                Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }

        // 7 identical errors -> exponential backoff capped at 1000ms, 8th error -> 1000ms,
        // 9th call succeeds (client IO error triggers NO accept backoff), 10th error resets to 50ms.
        assertEquals(Arrays.asList(50L, 100L, 200L, 400L, 800L, 1000L, 1000L, 1000L, 50L), sleeps);
        assertEquals(Arrays.asList(
            "Connection accept error:accept failed",
            "Connection accept error:too many open files",
            "Connection error:client broken pipe",
            "Connection accept error:accept failed again"
        ), logged);
    }

    static class FakeClientSocket extends LocalSocket {
        final AtomicInteger soTimeoutMs = new AtomicInteger(-1);
        final AtomicInteger closeCalls = new AtomicInteger();
        final CountDownLatch closedLatch = new CountDownLatch(1);
        final ByteArrayOutputStream output = new ByteArrayOutputStream();
        private final InputStream input;
        private final int peerUid;

        FakeClientSocket() {
            this(new byte[0], -1);
        }

        FakeClientSocket(byte[] payload, int peerUid) {
            this.input = new ByteArrayInputStream(payload);
            this.peerUid = peerUid;
        }

        @Override
        public void setSoTimeout(int n) {
            soTimeoutMs.set(n);
        }

        @Override
        public Credentials getPeerCredentials() {
            return new Credentials(1234, peerUid, peerUid);
        }

        @Override
        public InputStream getInputStream() {
            return input;
        }

        @Override
        public OutputStream getOutputStream() {
            return output;
        }

        @Override
        public void close() {
            closeCalls.incrementAndGet();
            closedLatch.countDown();
        }
    }

    // R13-9: Finite setSoTimeout on accepted sockets and bounded worker executor preventing head-of-line blocking
    @Test
    public void r13_9_stalledClientDoesNotBlockSecondClientAndSocketTimeoutIsApplied() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        ExecutorService defaultWorkers = SocketListener.getClientWorkerExecutor();
        assertTrue(defaultWorkers instanceof ThreadPoolExecutor);
        ThreadPoolExecutor pool = (ThreadPoolExecutor) defaultWorkers;
        assertTrue("Worker queue must be bounded", pool.getQueue().remainingCapacity() < Integer.MAX_VALUE);
        assertTrue("Worker threads must be daemons", pool.getThreadFactory().newThread(() -> {}).isDaemon());

        // Verify handleClientConnection applies finite CLIENT_SOCKET_TIMEOUT_MS before reading.
        ByteArrayOutputStream framed = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(framed);
        byte[] cmd = "--es api_method \"BatteryStatus\"".getBytes(StandardCharsets.UTF_8);
        dos.writeShort(cmd.length);
        dos.write(cmd);
        FakeClientSocket timeoutProbe = new FakeClientSocket(framed.toByteArray(), app.getApplicationInfo().uid);
        SocketListener.handleClientConnection(app, timeoutProbe);
        assertEquals(SocketListener.CLIENT_SOCKET_TIMEOUT_MS, timeoutProbe.soTimeoutMs.get());
        assertArrayEquals(new byte[]{0}, timeoutProbe.output.toByteArray());

        // Verify a stalled client on worker 1 does NOT block client 2 from completing immediately.
        FakeClientSocket client1 = new FakeClientSocket();
        FakeClientSocket client2 = new FakeClientSocket();
        CountDownLatch client1Entered = new CountDownLatch(1);
        CountDownLatch releaseClient1 = new CountDownLatch(1);
        CountDownLatch client2Done = new CountDownLatch(1);
        AtomicInteger acceptStep = new AtomicInteger();

        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            SocketListener.runAcceptLoop(
                () -> {
                    int step = acceptStep.incrementAndGet();
                    if (step == 1) return client1;
                    if (step == 2) return client2;
                    return null;
                },
                con -> {
                    if (con == client1) {
                        client1Entered.countDown();
                        try {
                            releaseClient1.await(3, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    } else if (con == client2) {
                        client2Done.countDown();
                    }
                },
                workers,
                millis -> {},
                (msg, err) -> fail("Unexpected error: " + msg + ": " + err)
            );

            assertTrue(client1Entered.await(3, TimeUnit.SECONDS));
            assertTrue("Client 2 must complete while Client 1 is still stalled",
                client2Done.await(3, TimeUnit.SECONDS));
            assertTrue("Client 2 socket must be closed in finally", client2.closedLatch.await(3, TimeUnit.SECONDS));
            assertEquals("Client 1 must still be open before release", 0, client1.closeCalls.get());

            releaseClient1.countDown();
            assertTrue("Client 1 socket must close after release", client1.closedLatch.await(3, TimeUnit.SECONDS));
        } finally {
            releaseClient1.countDown();
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(3, TimeUnit.SECONDS));
        }

        // Verify RejectedExecutionException closes the accepted socket and logs rejection.
        FakeClientSocket rejectedClient = new FakeClientSocket();
        List<String> rejectedLogs = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger rejStep = new AtomicInteger();
        SocketListener.runAcceptLoop(
            () -> rejStep.incrementAndGet() == 1 ? rejectedClient : null,
            con -> fail("Handler must not run on rejection"),
            command -> { throw new RejectedExecutionException("full"); },
            millis -> {},
            (msg, err) -> rejectedLogs.add(msg)
        );
        assertEquals("Rejected socket must be closed", 1, rejectedClient.closeCalls.get());
        assertEquals(List.of("Connection rejected"), rejectedLogs);
    }

    // R13-10: Non-fatal Throwable / StackOverflowError isolated per connection; bind retries and static listener resets
    @Test
    public void r13_10_nonFatalThrowablesIsolateConnectionAndListenerResetsForRestart() throws Exception {
        FakeClientSocket badRuntime = new FakeClientSocket();
        FakeClientSocket badStackOverflow = new FakeClientSocket();
        FakeClientSocket healthy = new FakeClientSocket();
        List<String> logged = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger healthyHandled = new AtomicInteger();
        AtomicInteger step = new AtomicInteger();

        SocketListener.runAcceptLoop(
            () -> switch (step.incrementAndGet()) {
                case 1 -> badRuntime;
                case 2 -> badStackOverflow;
                case 3 -> healthy;
                default -> null;
            },
            con -> {
                if (con == badRuntime) throw new IllegalStateException("handler bug");
                if (con == badStackOverflow) throw new StackOverflowError("deep recursion");
                healthyHandled.incrementAndGet();
            },
            Runnable::run,
            millis -> {},
            (msg, err) -> logged.add(msg + ":" + err.getClass().getSimpleName())
        );

        assertEquals("Healthy client must still be served after RuntimeException and StackOverflowError",
            1, healthyHandled.get());
        assertEquals(1, badRuntime.closeCalls.get());
        assertEquals(1, badStackOverflow.closeCalls.get());
        assertEquals(1, healthy.closeCalls.get());
        assertEquals(Arrays.asList(
            "Connection error:IllegalStateException",
            "Connection error:StackOverflowError"
        ), logged);

        // Verify bind retries up to MAX_BIND_RETRIES, resets static listener to null, and allows restart.
        Application app = RuntimeEnvironment.getApplication();
        AtomicInteger bindAttempts = new AtomicInteger();
        List<Long> bindSleeps = Collections.synchronizedList(new ArrayList<>());
        SocketListener.createSocketListener(
            app,
            address -> {
                bindAttempts.incrementAndGet();
                throw new IOException("Address already in use");
            },
            Runnable::run,
            bindSleeps::add,
            (msg, err) -> {}
        );
        Thread firstListener = SocketListener.getListenerThreadForTesting();
        assertNotNull(firstListener);
        firstListener.join(3000);
        assertFalse(firstListener.isAlive());
        assertEquals(SocketListener.MAX_BIND_RETRIES, bindAttempts.get());
        assertEquals(SocketListener.MAX_BIND_RETRIES - 1, bindSleeps.size());
        assertNull("Static listener must be cleared in finally after exit", SocketListener.getListenerThreadForTesting());

        // Calling createSocketListener again must restart cleanly.
        CountDownLatch restartedBound = new CountDownLatch(1);
        SocketListener.createSocketListener(
            app,
            address -> {
                restartedBound.countDown();
                return new SocketListener.ServerSocketHandle() {
                    @Override public LocalSocket accept() { return null; }
                    @Override public void close() {}
                };
            },
            Runnable::run,
            millis -> {},
            (msg, err) -> {}
        );
        assertTrue("Listener must be restartable after bind failure", restartedBound.await(3, TimeUnit.SECONDS));
        Thread secondListener = SocketListener.getListenerThreadForTesting();
        if (secondListener != null) {
            secondListener.join(3000);
        }
        assertNull("Static listener must clear after clean exit", SocketListener.getListenerThreadForTesting());
    }

    // R13-11 + R13-7: Character-level scanner handles \\, \", \, across even/odd runs, rejects unterminated quotes, strips __return_data_called
    @Test
    public void r13_11_and_r13_7_scannerHandlesEscapesArraysUnterminatedQuotesAndStripsInternalExtra() throws Exception {
        Intent intent = new Intent();
        StringWriter errOut = new StringWriter();
        String cmdline =
            "-a com.termux.TEST "
            + "--es trailing_bs \"path\\\\\" "
            + "--es mixed \"say \\\"hi\\\" and \\\\\\\"ok\\\\\\\"\" "
            + "--es multiline \"line1\n--ei fake 99\nline2\" "
            + "--esa list \"a\\,b\\,c,d\\\\,e\\\\\\,f,g\\\"h\" "
            + "--ei -e 42 "
            + "--ez " + ResultReturner.__RETURN_DATA_CALLED_EXTRA + " true";

        boolean ok = SocketListener.parseCommandLine(cmdline, intent, new BufferedWriter(errOut));
        assertTrue("Expected valid parse, got error: " + errOut, ok);
        assertEquals("com.termux.TEST", intent.getAction());
        assertEquals("path\\", intent.getStringExtra("trailing_bs"));
        assertEquals("say \"hi\" and \\\"ok\\\"", intent.getStringExtra("mixed"));
        assertEquals("line1\n--ei fake 99\nline2", intent.getStringExtra("multiline"));
        assertFalse("Embedded --ei inside string must not be parsed", intent.hasExtra("fake"));
        assertArrayEquals(new String[]{"a,b,c", "d\\", "e\\,f", "g\"h"}, intent.getStringArrayExtra("list"));
        assertEquals(42, intent.getIntExtra("-e", -1));
        assertFalse("Untrusted __return_data_called must be stripped at ingress",
            intent.hasExtra(ResultReturner.__RETURN_DATA_CALLED_EXTRA));

        // Unterminated quotes and trailing garbage must be rejected.
        for (String malformed : new String[]{
            "--es k \"unterminated",
            "--es k \"unterminated\\\"",
            "--es k \"unterminated\\",
            "--esa arr \"a,b",
            "--es k \"ok\"garbage"
        }) {
            Intent badIntent = new Intent();
            StringWriter badErr = new StringWriter();
            BufferedWriter badWriter = new BufferedWriter(badErr);
            assertFalse("Must reject malformed cmdline: " + malformed,
                SocketListener.parseCommandLine(malformed, badIntent, badWriter));
            badWriter.flush();
            assertFalse("Error response must be written for: " + malformed, badErr.toString().isEmpty());
        }
    }
}
