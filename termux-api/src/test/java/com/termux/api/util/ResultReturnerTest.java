package com.termux.api.util;

import android.app.Activity;
import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Intent;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Bundle;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.util.JsonWriter;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowBroadcastPendingResult;
import org.robolectric.shadows.ShadowParcelFileDescriptor;
import org.robolectric.util.ReflectionHelpers;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = ResultReturnerTest.FakePfdShadow.class)
public class ResultReturnerTest {

    private static final ExecutorService DIRECT_EXECUTOR = new AbstractExecutorService() {
        @Override public void shutdown() {}
        @Override public List<Runnable> shutdownNow() { return List.of(); }
        @Override public boolean isShutdown() { return false; }
        @Override public boolean isTerminated() { return false; }
        @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
        @Override public void execute(Runnable command) { command.run(); }
    };

    private Application app;
    private final List<String> notifications = Collections.synchronizedList(new ArrayList<>());

    @Before
    public void setUp() {
        app = RuntimeEnvironment.getApplication();
        ResultReturner.resetTestHooks();
        FakePfdShadow.events.clear();
        notifications.clear();
        ResultReturner.errorNotifier = (ctx, logTag, title, header, message, t) ->
            notifications.add(t.getClass().getSimpleName() + ":" + t.getMessage());
    }

    @After
    public void tearDown() {
        ResultReturner.resetTestHooks();
        FakePfdShadow.events.clear();
        notifications.clear();
        Thread.interrupted();
    }

    @Implements(ParcelFileDescriptor.class)
    public static class FakePfdShadow extends ShadowParcelFileDescriptor {
        static final List<String> events = Collections.synchronizedList(new ArrayList<>());
        private int fd;

        @Implementation
        protected static ParcelFileDescriptor fromFd(int original) {
            events.add("fromFd:" + original);
            ParcelFileDescriptor pfd = Shadow.newInstanceOf(ParcelFileDescriptor.class);
            ((FakePfdShadow) Shadow.extract(pfd)).fd = original + 100;
            return pfd;
        }

        @Implementation
        protected static ParcelFileDescriptor adoptFd(int fd) {
            events.add("adoptFd:" + fd);
            ParcelFileDescriptor pfd = Shadow.newInstanceOf(ParcelFileDescriptor.class);
            ((FakePfdShadow) Shadow.extract(pfd)).fd = fd;
            return pfd;
        }

        @Implementation
        protected FileDescriptor getFileDescriptor() {
            return new FileDescriptor();
        }

        @Implementation
        protected void close() {
            events.add("close:" + fd);
        }
    }

    static class FakeLocalSocket extends LocalSocket {
        final ByteArrayOutputStream output = new ByteArrayOutputStream();
        final List<FileDescriptor[]> sentFdCalls = Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger setSoTimeoutValue = new AtomicInteger(-1);
        final AtomicInteger closeCalls = new AtomicInteger();
        final CountDownLatch closedLatch = new CountDownLatch(1);
        volatile IOException connectError;
        volatile IOException writeError;
        volatile IOException closeError;
        volatile InputStream inputStream = new ByteArrayInputStream(new byte[0]);
        volatile boolean closeWriterThrows;

        @Override
        public void connect(LocalSocketAddress endpoint) throws IOException {
            if (connectError != null) throw connectError;
        }

        @Override
        public void setSoTimeout(int n) {
            setSoTimeoutValue.set(n);
        }

        @Override
        public void setFileDescriptorsForSend(FileDescriptor[] fds) {
            sentFdCalls.add(fds);
        }

        @Override
        public OutputStream getOutputStream() {
            return new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    if (writeError != null) throw writeError;
                    output.write(b);
                }

                @Override
                public void flush() throws IOException {
                    if (writeError != null) throw writeError;
                }

                @Override
                public void close() throws IOException {
                    if (closeWriterThrows) throw new IOException("writer close failed");
                }
            };
        }

        @Override
        public InputStream getInputStream() {
            return inputStream;
        }

        @Override
        public void shutdownInput() {}

        @Override
        public void shutdownOutput() {}

        @Override
        public void close() throws IOException {
            closeCalls.incrementAndGet();
            closedLatch.countDown();
            if (closeError != null) throw closeError;
        }
    }

    public static class TrackingActivity extends Activity {
        final AtomicBoolean finishOnMain = new AtomicBoolean(false);
        final AtomicInteger finishCalls = new AtomicInteger();

        @Override
        public void finish() {
            finishOnMain.set(Looper.myLooper() == Looper.getMainLooper());
            finishCalls.incrementAndGet();
            super.finish();
        }
    }

    static final class OrderedReceiverHarness {
        final BroadcastReceiver receiver;
        final BroadcastReceiver.PendingResult pendingResult;
        final ShadowBroadcastPendingResult shadowPending;

        OrderedReceiverHarness() {
            this.receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(android.content.Context context, Intent intent) {}
            };
            this.pendingResult = ReflectionHelpers.callStaticMethod(
                ShadowBroadcastPendingResult.class, "create",
                ReflectionHelpers.ClassParameter.from(int.class, -99),
                ReflectionHelpers.ClassParameter.from(String.class, null),
                ReflectionHelpers.ClassParameter.from(Bundle.class, null),
                ReflectionHelpers.ClassParameter.from(boolean.class, true)
            );
            ReflectionHelpers.setField(this.receiver, "mPendingResult", this.pendingResult);
            this.shadowPending = Shadow.extract(this.pendingResult);
        }

        boolean isFinished() {
            return shadowPending.getFuture().isDone();
        }

        int resultCode() {
            return pendingResult.getResultCode();
        }
    }

    // R13-1: WithAncillaryFd checks outputSocket, borrows via fromFd, clears FDs in finally, idempotent cleanup
    @Test
    public void r13_1_withAncillaryFdBorrowsClearsInFinallyAndCleansUpOnWriterException() throws Exception {
        ResultReturner.WithAncillaryFd noSocketWriter = new ResultReturner.WithAncillaryFd() {
            @Override
            public void writeResult(PrintWriter out) {}
        };
        assertThrows(IllegalStateException.class, () -> noSocketWriter.sendFd(new PrintWriter(new StringWriter()), 5));
        assertTrue("Must not duplicate FD when outputSocket is null", FakePfdShadow.events.isEmpty());

        FakeLocalSocket socket = new FakeLocalSocket();
        ResultReturner.socketFactory = () -> socket;
        ResultReturner.resultExecutor = DIRECT_EXECUTOR;

        AtomicReference<ResultReturner.WithAncillaryFd> writerRef = new AtomicReference<>();
        Intent intent = new Intent().putExtra("socket_output", "ancillary-test");
        ResultReturner.WithAncillaryFd throwingWriter = new ResultReturner.WithAncillaryFd() {
            @Override
            public void writeResult(PrintWriter out) throws Exception {
                sendFd(out, 11);
                throw new RuntimeException("boom after sendFd");
            }
        };
        writerRef.set(throwingWriter);

        ResultReturner.returnData(app, intent, throwingWriter);

        assertEquals(2, socket.sentFdCalls.size());
        assertNotNull("First call must set FD array", socket.sentFdCalls.get(0));
        assertNull("finally must clear FD array with null", socket.sentFdCalls.get(1));
        assertEquals(List.of("fromFd:11", "close:111"), FakePfdShadow.events);
        assertFalse("Must never call adoptFd", FakePfdShadow.events.stream().anyMatch(e -> e.startsWith("adoptFd")));

        // Calling cleanupFds again must be idempotent (no double-close).
        writerRef.get().cleanupFds();
        assertEquals(List.of("fromFd:11", "close:111"), FakePfdShadow.events);
    }

    // R13-2: PrintWriter.checkError() failure detected and writer/socket closed independently
    @Test
    public void r13_2_printWriterCheckErrorFailsCommandAndClosesSocketEvenWhenWriterCloseThrows() {
        FakeLocalSocket socket = new FakeLocalSocket();
        socket.writeError = new IOException("Broken pipe");
        socket.closeWriterThrows = true;
        ResultReturner.socketFactory = () -> socket;
        ResultReturner.resultExecutor = DIRECT_EXECUTOR;

        OrderedReceiverHarness harness = new OrderedReceiverHarness();
        Intent intent = new Intent().putExtra("socket_output", "write-err-test");

        ResultReturner.returnData(harness.receiver, app, intent, out -> out.print("payload"));

        assertTrue("PendingResult must be finished", harness.isFinished());
        assertEquals("checkError() must fail the result with code 1", 1, harness.resultCode());
        assertEquals("outputSocket must still close even if writer.close() throws", 1, socket.closeCalls.get());
        assertTrue("Writer failure must notify",
            notifications.stream().anyMatch(n -> n.contains("Failed to write command result")));
    }

    // R13-2 (review fix): Handlers calling out.flush(); out.close(); succeed cleanly while real I/O errors still fail
    @Test
    public void r13_2_handlerClosingPrintWriterSucceedsOnHealthySocketAndFailsOnBrokenPipe() {
        FakeLocalSocket healthySocket = new FakeLocalSocket();
        ResultReturner.socketFactory = () -> healthySocket;
        ResultReturner.resultExecutor = DIRECT_EXECUTOR;

        OrderedReceiverHarness okHarness = new OrderedReceiverHarness();
        ResultReturner.returnData(okHarness.receiver, app, new Intent().putExtra("socket_output", "close-ok"), out -> {
            out.print("sensor-ok");
            out.flush();
            out.close();
        });

        assertTrue(okHarness.isFinished());
        assertEquals("Handler calling out.close() must succeed with code 0", 0, okHarness.resultCode());
        assertTrue("No spurious error notification expected: " + notifications, notifications.isEmpty());
        assertEquals("sensor-ok", healthySocket.output.toString(StandardCharsets.UTF_8));
        assertEquals(1, healthySocket.closeCalls.get());

        // Broken pipe must still fail even when the handler calls out.close().
        FakeLocalSocket brokenSocket = new FakeLocalSocket();
        brokenSocket.writeError = new IOException("Broken pipe");
        ResultReturner.socketFactory = () -> brokenSocket;

        OrderedReceiverHarness failHarness = new OrderedReceiverHarness();
        ResultReturner.returnData(failHarness.receiver, app, new Intent().putExtra("socket_output", "close-fail"), out -> {
            out.print("sensor-ok");
            out.flush();
            out.close();
        });

        assertTrue(failHarness.isFinished());
        assertEquals("Underlying broken pipe must still fail with code 1", 1, failHarness.resultCode());
        assertTrue("Broken pipe must notify",
            notifications.stream().anyMatch(n -> n.contains("Failed to write command result")));
    }

    // R13-3: ResultJsonWriter uses non-closing FilterWriter and flushes before println()
    @Test
    public void r13_3_resultJsonWriterKeepsPrintWriterOpenEvenWhenSubclassClosesJsonWriter() {
        FakeLocalSocket socket = new FakeLocalSocket();
        ResultReturner.socketFactory = () -> socket;
        ResultReturner.resultExecutor = DIRECT_EXECUTOR;

        OrderedReceiverHarness harness = new OrderedReceiverHarness();
        Intent intent = new Intent().putExtra("socket_output", "json-test");

        ResultReturner.returnData(harness.receiver, app, intent, new ResultReturner.ResultJsonWriter() {
            @Override
            public void writeJson(JsonWriter out) throws Exception {
                out.beginObject().name("ok").value(true).endObject();
                // Mirrors VolumeAPI calling out.close() on JsonWriter
                out.close();
            }
        });

        assertTrue(harness.isFinished());
        assertEquals("Must succeed with result code 0 (no checkError from closed PrintWriter)", 0, harness.resultCode());
        assertTrue("No error notification expected: " + notifications, notifications.isEmpty());
        String written = socket.output.toString(StandardCharsets.UTF_8);
        assertTrue("Output must contain JSON and trailing newline", written.contains("\"ok\": true") && written.endsWith("\n"));
    }

    // R13-4: Activity setResult/finish posted onto main looper and called on setup failure
    @Test
    public void r13_4_activityFinishRunsOnMainLooperAndAlsoOnSetupFailure() throws Exception {
        FakeLocalSocket socket = new FakeLocalSocket();
        ResultReturner.socketFactory = () -> socket;
        ExecutorService singleWorker = Executors.newSingleThreadExecutor();
        ResultReturner.resultExecutor = singleWorker;

        try {
            TrackingActivity activity = Robolectric.buildActivity(TrackingActivity.class).create().get();
            CountDownLatch done = new CountDownLatch(1);
            Intent intent = new Intent().putExtra("socket_output", "activity-test");

            ResultReturner.returnData(activity, intent, out -> out.print("ok"), done::countDown);
            assertTrue(done.await(3, TimeUnit.SECONDS));

            // Before main looper drains, worker thread must NOT have mutated Activity directly.
            assertEquals("Activity.finish() must be posted to main looper", 0, activity.finishCalls.get());
            shadowOf(Looper.getMainLooper()).idle();

            assertEquals(1, activity.finishCalls.get());
            assertEquals(0, shadowOf(activity).getResultCode());
            assertTrue("finish must execute on main looper", activity.finishOnMain.get());

            // Setup failure (null intent) must also finish the Activity and invoke onFinished.
            TrackingActivity failedActivity = Robolectric.buildActivity(TrackingActivity.class).create().get();
            AtomicInteger finishedCount = new AtomicInteger();
            assertThrows(IllegalArgumentException.class, () ->
                ResultReturner.returnData(failedActivity, null, out -> {}, finishedCount::incrementAndGet));
            assertEquals(1, failedActivity.finishCalls.get());
            assertEquals(1, shadowOf(failedActivity).getResultCode());
            assertEquals(1, finishedCount.get());
        } finally {
            singleWorker.shutdownNow();
            assertTrue(singleWorker.awaitTermination(3, TimeUnit.SECONDS));
        }
    }

    // R13-5: Bounded daemon ExecutorService and RejectedExecutionException cleanup + socket unblock
    @Test
    public void r13_5_defaultExecutorIsBoundedDaemonPoolAndRejectionCleansUpOwner() throws Exception {
        ExecutorService defaultExec = ResultReturner.getDefaultExecutor();
        assertTrue(defaultExec instanceof ThreadPoolExecutor);
        ThreadPoolExecutor pool = (ThreadPoolExecutor) defaultExec;
        assertTrue("Queue must be bounded", pool.getQueue().remainingCapacity() < Integer.MAX_VALUE);
        assertTrue("Max pool size must be bounded", pool.getMaximumPoolSize() <= 32);
        Thread sample = pool.getThreadFactory().newThread(() -> {});
        assertTrue("Worker threads must be daemons", sample.isDaemon());

        ResultReturner.resultExecutor = new AbstractExecutorService() {
            @Override public void shutdown() {}
            @Override public List<Runnable> shutdownNow() { return List.of(); }
            @Override public boolean isShutdown() { return false; }
            @Override public boolean isTerminated() { return false; }
            @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
            @Override public void execute(Runnable command) {
                throw new RejectedExecutionException("pool saturated");
            }
        };

        FakeLocalSocket receiverRejectSocket = new FakeLocalSocket();
        ResultReturner.socketFactory = () -> receiverRejectSocket;
        OrderedReceiverHarness harness = new OrderedReceiverHarness();
        CountDownLatch receiverFinished = new CountDownLatch(1);
        AtomicInteger onFinishedCalls = new AtomicInteger();
        ResultReturner.returnData(harness.receiver, app, new Intent().putExtra("socket_output", "rej-test"),
            out -> fail("Writer must not execute when rejected"), () -> {
                onFinishedCalls.incrementAndGet();
                receiverFinished.countDown();
            });

        assertTrue("Fallback rejection cleanup must complete off-main", receiverFinished.await(3, TimeUnit.SECONDS));
        assertTrue("PendingResult must finish on rejection", harness.isFinished());
        assertEquals(1, harness.resultCode());
        assertEquals(1, onFinishedCalls.get());
        assertEquals("Rejected request must connect and close socket_output so CLI does not hang",
            1, receiverRejectSocket.closeCalls.get());
        assertTrue("Rejected request must write JSON error to socket_output",
            receiverRejectSocket.output.toString(StandardCharsets.UTF_8).contains("Too many concurrent API requests"));
        assertTrue("Rejection must notify user via errorNotifier",
            notifications.stream().anyMatch(n -> n.contains("RejectedExecutionException")));

        notifications.clear();
        FakeLocalSocket activityRejectSocket = new FakeLocalSocket();
        ResultReturner.socketFactory = () -> activityRejectSocket;
        TrackingActivity activity = Robolectric.buildActivity(TrackingActivity.class).create().get();
        CountDownLatch actFinishedLatch = new CountDownLatch(1);
        AtomicInteger actFinished = new AtomicInteger();
        ResultReturner.returnData(activity, new Intent().putExtra("socket_output", "rej-act"),
            out -> fail("Writer must not execute when rejected"), () -> {
                actFinished.incrementAndGet();
                actFinishedLatch.countDown();
            });

        assertTrue(actFinishedLatch.await(3, TimeUnit.SECONDS));
        shadowOf(Looper.getMainLooper()).idle();

        assertEquals(1, shadowOf(activity).getResultCode());
        assertEquals(1, activity.finishCalls.get());
        assertEquals(1, actFinished.get());
        assertEquals(1, activityRejectSocket.closeCalls.get());
        assertTrue(activityRejectSocket.output.toString(StandardCharsets.UTF_8).contains("Too many concurrent API requests"));
        assertTrue("Activity rejection must notify user via errorNotifier",
            notifications.stream().anyMatch(n -> n.contains("RejectedExecutionException")));
    }

    // R13-6: Socket timeout set, transport deadline aborts stuck socket, WithStringInput caps size
    @Test
    public void r13_6_socketTimeoutDeadlineAndStringInputCap() throws Exception {
        FakeLocalSocket outputSocket = new FakeLocalSocket();
        FakeLocalSocket inputSocket = new FakeLocalSocket();
        inputSocket.inputStream = new ByteArrayInputStream("hello".getBytes(StandardCharsets.UTF_8));
        AtomicInteger socketIndex = new AtomicInteger();
        ResultReturner.socketFactory = () -> socketIndex.getAndIncrement() == 0 ? outputSocket : inputSocket;
        ResultReturner.resultExecutor = DIRECT_EXECUTOR;
        ResultReturner.socketTimeoutMs = 12_345;

        Intent okIntent = new Intent()
            .putExtra("socket_output", "out-1")
            .putExtra("socket_input", "in-1");
        ResultReturner.returnData(app, okIntent, new ResultReturner.WithStringInput() {
            @Override
            public void writeResult(PrintWriter out) {
                out.print(inputString);
            }
        });
        assertEquals(12_345, outputSocket.setSoTimeoutValue.get());
        assertEquals(12_345, inputSocket.setSoTimeoutValue.get());
        assertEquals("hello", outputSocket.output.toString(StandardCharsets.UTF_8));

        // Oversize stdin rejected by WithStringInput
        ResultReturner.maxStringInputBytes = 8;
        ResultReturner.WithStringInput capped = new ResultReturner.WithStringInput() {
            @Override
            public void writeResult(PrintWriter out) {}
        };
        assertThrows(IOException.class, () ->
            capped.setInput(new ByteArrayInputStream("0123456789".getBytes(StandardCharsets.UTF_8))));

        // Transport deadline closes stuck output socket and fails cleanly
        FakeLocalSocket stuckSocket = new FakeLocalSocket();
        ResultReturner.socketFactory = () -> stuckSocket;
        ResultReturner.transportDeadlineMs = 60L;
        ExecutorService worker = Executors.newSingleThreadExecutor();
        ResultReturner.resultExecutor = worker;
        try {
            OrderedReceiverHarness harness = new OrderedReceiverHarness();
            CountDownLatch onFinished = new CountDownLatch(1);
            ResultReturner.returnData(harness.receiver, app, new Intent().putExtra("socket_output", "stuck-out"), out -> {
                // Block until the transport deadline closes the socket or interrupts us.
                if (!stuckSocket.closedLatch.await(3, TimeUnit.SECONDS)) {
                    throw new AssertionError("Deadline never closed stuck socket");
                }
            }, onFinished::countDown);

            assertTrue("Stuck transport must finish promptly after deadline", onFinished.await(3, TimeUnit.SECONDS));
            assertTrue(harness.isFinished());
            assertEquals("Timed-out transport must report failure code 1", 1, harness.resultCode());
            assertTrue("Deadline must close stuck socket", stuckSocket.closeCalls.get() >= 1);

            // Reusing the same pooled worker thread after a deadline timeout (or near-deadline finish)
            // must never observe a leaked interrupt flag.
            AtomicBoolean leakedInterrupt = new AtomicBoolean(true);
            CountDownLatch nextTaskDone = new CountDownLatch(1);
            worker.execute(() -> {
                leakedInterrupt.set(Thread.currentThread().isInterrupted());
                nextTaskDone.countDown();
            });
            assertTrue(nextTaskDone.await(3, TimeUnit.SECONDS));
            assertFalse("Reused pooled worker thread must not be left interrupted", leakedInterrupt.get());
        } finally {
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(3, TimeUnit.SECONDS));
        }

        // Near-deadline completion race: completing right around the deadline must never leave
        // a reused worker thread interrupted after the task exits.
        ExecutorService raceWorker = Executors.newSingleThreadExecutor();
        ResultReturner.resultExecutor = raceWorker;
        ResultReturner.transportDeadlineMs = 1L;
        try {
            for (int i = 0; i < 15; i++) {
                FakeLocalSocket fastSocket = new FakeLocalSocket();
                ResultReturner.socketFactory = () -> fastSocket;
                CountDownLatch done = new CountDownLatch(1);
                ResultReturner.returnData(app, new Intent().putExtra("socket_output", "race-" + i), out -> {
                    out.print("fast");
                }, done::countDown);
                assertTrue(done.await(3, TimeUnit.SECONDS));
            }
            // Wait past any scheduled 1ms deadline callbacks, then verify worker thread is clean.
            Thread.sleep(30);
            AtomicBoolean workerInterrupted = new AtomicBoolean(true);
            CountDownLatch checkDone = new CountDownLatch(1);
            raceWorker.execute(() -> {
                workerInterrupted.set(Thread.currentThread().isInterrupted());
                checkDone.countDown();
            });
            assertTrue(checkDone.await(3, TimeUnit.SECONDS));
            assertFalse("Late deadline callback must never interrupt a reused worker thread", workerInterrupted.get());
        } finally {
            raceWorker.shutdownNow();
            assertTrue(raceWorker.awaitTermination(3, TimeUnit.SECONDS));
        }
    }

    // R13-7: Untrusted __return_data_called extra is ignored & stripped; real duplicate Intent rejected
    @Test
    public void r13_7_untrustedReturnDataCalledIgnoredAndStrippedWhileRealDuplicateRejected() {
        FakeLocalSocket socket = new FakeLocalSocket();
        ResultReturner.socketFactory = () -> socket;
        ResultReturner.resultExecutor = DIRECT_EXECUTOR;

        Intent spoofed = new Intent()
            .putExtra("socket_output", "spoof-test")
            .putExtra(ResultReturner.__RETURN_DATA_CALLED_EXTRA, true);

        Intent copied = new Intent();
        ResultReturner.copyIntentExtras(spoofed, copied);
        assertFalse("copyIntentExtras must not copy __return_data_called",
            copied.hasExtra(ResultReturner.__RETURN_DATA_CALLED_EXTRA));

        OrderedReceiverHarness harness = new OrderedReceiverHarness();
        ResultReturner.returnData(harness.receiver, app, spoofed, out -> out.print("first"));
        assertTrue(harness.isFinished());
        assertEquals("First call with spoofed extra must succeed", 0, harness.resultCode());
        assertFalse("__return_data_called must be stripped from intent",
            spoofed.hasExtra(ResultReturner.__RETURN_DATA_CALLED_EXTRA));
        assertTrue(notifications.isEmpty());

        // Second call with the exact same Intent instance MUST be caught as a duplicate.
        ResultReturner.returnData(harness.receiver, app, spoofed, out -> out.print("second"));
        assertTrue("Duplicate call on same Intent must trigger IllegalStateException notification",
            notifications.stream().anyMatch(n -> n.contains("IllegalStateException")));
    }

    // R13-8: Connect-phase ECONNREFUSED/ENOENT suppressed when client is not alive; write-phase always notifies
    @Test
    public void r13_8_connectPhaseSuppressionVsPostConnectNotifications() {
        ResultReturner.resultExecutor = DIRECT_EXECUTOR;

        // 1) Connect-phase ENOENT when client is dead -> suppressed
        FakeLocalSocket enoentConnect = new FakeLocalSocket();
        enoentConnect.connectError = new IOException("No such file or directory");
        ResultReturner.socketFactory = () -> enoentConnect;
        ResultReturner.apiServerAliveChecker = (ctx, intent, log) -> false;
        ResultReturner.returnData(app, new Intent().putExtra("socket_output", "s1"), out -> {});
        assertTrue("Connect-phase ENOENT with dead server must suppress notification", notifications.isEmpty());

        // 2) Connect-phase ECONNREFUSED when alive state is unknown (null) -> suppressed
        FakeLocalSocket refusedConnect = new FakeLocalSocket();
        refusedConnect.connectError = new IOException("Connection refused");
        ResultReturner.socketFactory = () -> refusedConnect;
        ResultReturner.apiServerAliveChecker = (ctx, intent, log) -> null;
        ResultReturner.returnData(app, new Intent().putExtra("socket_output", "s2"), out -> {});
        assertTrue("Connect-phase ECONNREFUSED with null alive state must suppress notification", notifications.isEmpty());

        // 3) Connect-phase ENOENT when server IS alive -> notify
        FakeLocalSocket enoentAlive = new FakeLocalSocket();
        enoentAlive.connectError = new IOException("No such file or directory");
        ResultReturner.socketFactory = () -> enoentAlive;
        ResultReturner.apiServerAliveChecker = (ctx, intent, log) -> true;
        ResultReturner.returnData(app, new Intent().putExtra("socket_output", "s3"), out -> {});
        assertEquals("Connect-phase ENOENT with alive server must notify", 1, notifications.size());

        // 4) Post-connect writer IOException("Connection refused") when server is dead -> MUST still notify!
        notifications.clear();
        FakeLocalSocket postConnect = new FakeLocalSocket();
        ResultReturner.socketFactory = () -> postConnect;
        ResultReturner.apiServerAliveChecker = (ctx, intent, log) -> false;
        ResultReturner.returnData(app, new Intent().putExtra("socket_output", "s4"), out -> {
            throw new IOException("Connection refused");
        });
        assertEquals("Post-connect writer error must NOT be suppressed", 1, notifications.size());
    }
}
