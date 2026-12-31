package com.termux.api.util;

import android.app.Application;
import android.app.Service;
import android.content.Intent;
import android.os.IBinder;
import android.os.Looper;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class)
public class ResultReturnerLifecycleTest extends ResultReturnerTestSupport {
    public static class DummySynchronousService extends Service implements ResultReturner.SynchronousWorker {
        @Override
        public IBinder onBind(Intent intent) {
            return null;
        }
    }

    @Test
    public void synchronousIntentServicePathInvokesOnFinishedExactlyOnceEvenWhenOnFinishedThrowsError() {
        DummySynchronousService intentService = Robolectric.buildService(DummySynchronousService.class).create().get();
        AtomicBoolean writerEntered = new AtomicBoolean(false);
        AtomicInteger onFinishedCalls = new AtomicInteger(0);

        FakeLocalSocket socket = new FakeLocalSocket();
        socket.connectError = new IOException("Connection refused");
        ResultReturner.socketFactory = () -> socket;
        Intent intent = new Intent().putExtra("socket_output", "sync-failure");

        AssertionError thrown = assertThrows(AssertionError.class, () ->
            ResultReturner.returnData(intentService, intent, out -> writerEntered.set(true), () -> {
                onFinishedCalls.incrementAndGet();
                throw new AssertionError("escaping sync completion error");
            }));

        assertEquals("escaping sync completion error", thrown.getMessage());
        assertFalse("Writer must never run when connect() fails", writerEntered.get());
        assertEquals("Synchronous runnable.run() finally alone must invoke onFinished exactly once even on Error",
            1, onFinishedCalls.get());
    }

    @Test
    public void activityFinishesOnMainLooperAndAlsoOnSetupFailure() throws Exception {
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

    @Test
    public void rejectionFinishesReceiverAndActivityAndUnblocksCli() throws Exception {
        ExecutorService unavailable = Executors.newSingleThreadExecutor();
        unavailable.shutdown();
        ResultReturner.resultExecutor = unavailable;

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

    @Test
    public void inputAndOutputSocketsReceiveTheReadTimeout() {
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
    }

    @Test
    public void stringInputAcceptsItsLimitAndRejectsTheNextByte() throws Exception {
        ResultReturner.maxStringInputBytes = 8;
        ResultReturner.WithStringInput capped = new ResultReturner.WithStringInput() {
            @Override
            public void writeResult(PrintWriter out) {}
        };
        capped.setInput(new ByteArrayInputStream("01234567".getBytes(StandardCharsets.UTF_8)));
        assertEquals("01234567", capped.inputString);
        assertThrows(IOException.class, () ->
            capped.setInput(new ByteArrayInputStream("012345678".getBytes(StandardCharsets.UTF_8))));
    }

    @Test
    public void deadlineAbortsBlockedSocketAndClearsWorkerInterrupt() throws Exception {
        FakeLocalSocket stuckSocket = new FakeLocalSocket();
        ResultReturner.socketFactory = () -> stuckSocket;
        ResultReturner.transportDeadlineMs = 250L;
        ExecutorService worker = Executors.newSingleThreadExecutor();
        ResultReturner.resultExecutor = worker;
        try {
            OrderedReceiverHarness harness = new OrderedReceiverHarness();
            CountDownLatch onFinished = new CountDownLatch(1);
            AtomicBoolean leakedInterrupt = new AtomicBoolean(true);
            ResultReturner.returnData(harness.receiver, app, new Intent().putExtra("socket_output", "stuck-out"),
                out -> stuckSocket.outputShutdown.join(), () -> {
                    // Observe the result worker before its executor can clear the interrupt flag.
                    leakedInterrupt.set(Thread.currentThread().isInterrupted());
                    onFinished.countDown();
                });

            assertTrue("Stuck transport must finish promptly after deadline", onFinished.await(3, TimeUnit.SECONDS));
            assertTrue(harness.isFinished());
            assertEquals("Timed-out transport must report failure code 1", 1, harness.resultCode());
            assertTrue("Deadline must shut down the stuck output socket", stuckSocket.outputShutdown.isDone());
            assertTrue("The timed-out output socket must close",
                stuckSocket.closedLatch.await(3, TimeUnit.SECONDS));
            assertFalse("Completion must not inherit the deadline's interrupt", leakedInterrupt.get());
        } finally {
            stuckSocket.outputShutdown.complete(null);
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(3, TimeUnit.SECONDS));
        }
    }

    @Test
    public void defaultResultQueueIsBoundedAndWorkersAreDaemons() {
        ThreadPoolExecutor pool = (ThreadPoolExecutor) ResultReturner.getDefaultExecutor();
        assertTrue("Workers must be bounded", pool.getMaximumPoolSize() < Integer.MAX_VALUE);
        assertTrue("Queue must be bounded", pool.getQueue().remainingCapacity() < Integer.MAX_VALUE);
        assertTrue("Worker threads must be daemons", pool.getThreadFactory().newThread(() -> {}).isDaemon());
    }
}
