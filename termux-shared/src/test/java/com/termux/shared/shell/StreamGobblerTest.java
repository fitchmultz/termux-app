package com.termux.shared.shell;

import android.app.Application;

import com.termux.shared.logger.Logger;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class)
public class StreamGobblerTest {

    private int savedLogLevel;

    @Before
    public void setUp() {
        savedLogLevel = Logger.getLogLevel();
        Logger.setLogLevel(null, Logger.LOG_LEVEL_NORMAL);
    }

    @After
    public void tearDown() {
        Logger.setLogLevel(null, savedLogLevel);
        Thread.interrupted(); // clear any residual interrupt flag on test thread
    }

    @Test
    public void unconsumedOutputBypassesLineDecodingAndClosesOnce() {
        var bytes = new ByteArrayInputStream(new byte[1024 * 1024]) {
            int transfers;
            int closes;
            @Override public long transferTo(OutputStream out) throws IOException {
                transfers++;
                return super.transferTo(out);
            }
            @Override public void close() { closes++; }
        };
        new StreamGobbler("discard", bytes, (StringBuilder) null, 0).run();
        assertEquals(0, bytes.available());
        assertEquals(1, bytes.transfers);
        assertEquals(1, bytes.closes);
    }

    @Test
    public void cappedStreamGobblerNeverSplitsSurrogatePairsAndReportsExactCount() {
        // 5000 rockets = 10,000 UTF-16 chars; odd cap 15 forces boundary onto a low surrogate.
        String input = "🚀".repeat(5000);
        StringBuilder out = new StringBuilder();
        AtomicLong totalChars = new AtomicLong(-1);
        StreamGobbler gobbler = new StreamGobbler("surrogate",
            new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
            out, 0, 15, totalChars::set);
        gobbler.run();

        assertEquals(10_000L, totalChars.get());
        assertEquals(14, out.length());
        assertEquals("🚀".repeat(7), out.toString());
        assertFalse(Character.isLowSurrogate(out.charAt(0)));
        assertFalse(Character.isHighSurrogate(out.charAt(out.length() - 1)));
    }

    @Test
    public void stringWriterPreservesExactOutputWithoutSyntheticNewlineOrCrStripping() {
        String[] samples = {
            "",
            "no-trailing-newline",
            "line1\r\nline2\rline3",
            "multi-chunk-" + "x".repeat(20_000) + "-end",
            "utf8-🚀-é-日本語"
        };
        for (int logLevel : new int[]{0, Logger.LOG_LEVEL_VERBOSE}) {
            Logger.setLogLevel(null, logLevel);
            for (String sample : samples) {
                StringBuilder out = new StringBuilder();
                StreamGobbler gobbler = new StreamGobbler("exact",
                    new ByteArrayInputStream(sample.getBytes(StandardCharsets.UTF_8)),
                    out, logLevel);
                gobbler.run();
                assertEquals("logLevel=" + logLevel + " corrupted output", sample, out.toString());
            }
        }
    }

    @Test
    public void waitForSuspendReturnsAfterEofWithoutHanging() throws Exception {
        StreamGobbler gobbler = new StreamGobbler("eof",
            new ByteArrayInputStream("hello\n".getBytes(StandardCharsets.UTF_8)),
            line -> {}, () -> {}, 0);
        gobbler.start();
        gobbler.join(5000);

        Thread waiter = new Thread(gobbler::waitForSuspend, "waitForSuspend-EOF");
        waiter.start();
        waiter.join(2000);
        assertFalse("waitForSuspend() must not hang after gobbler finished", waiter.isAlive());
    }

    @Test
    public void waitForSuspendReturnsWhenCaptureCompletionCallbackThrows() throws Exception {
        var failure = new IllegalStateException("capture consumer failed");
        var uncaught = new AtomicReference<Throwable>();
        StreamGobbler gobbler = new StreamGobbler("test", new ByteArrayInputStream(new byte[]{'x'}),
            new StringBuilder(), 0, 42, count -> { throw failure; });
        gobbler.setUncaughtExceptionHandler((thread, throwable) -> uncaught.set(throwable));
        var waiter = new Thread(gobbler::waitForSuspend);
        waiter.setDaemon(true);
        waiter.start();
        try {
            gobbler.start();
            gobbler.join(5000);
            waiter.join(1000);
            assertSame(failure, uncaught.get());
            assertFalse("A failed callback must still mark the reader finished", waiter.isAlive());
        } finally {
            gobbler.suspendGobbling();
            waiter.join(1000);
        }
    }

    @Test
    public void streamClosedCallbackStillRunsWhenOnLineThrows() throws Exception {
        AtomicInteger closeCount = new AtomicInteger();
        AtomicReference<Throwable> uncaught = new AtomicReference<>();
        StreamGobbler gobbler = new StreamGobbler("throw",
            new ByteArrayInputStream("boom\nsecond\n".getBytes(StandardCharsets.UTF_8)),
            line -> { throw new IllegalStateException("listener failed"); },
            closeCount::incrementAndGet, 0);
        gobbler.setUncaughtExceptionHandler((t, e) -> uncaught.set(e));
        gobbler.start();
        gobbler.join(5000);

        assertNotNull("Listener exception should surface", uncaught.get());
        assertEquals("onStreamClosed() must run exactly once even if onLine() throws", 1, closeCount.get());
    }

    @Test
    public void conditionalJoinWaitsForOnStreamClosedFromExternalThreadAndDoesNotDeadlockInsideCallback() throws Exception {
        CountDownLatch inCloseCallback = new CountDownLatch(1);
        CountDownLatch releaseCloseCallback = new CountDownLatch(1);
        AtomicBoolean closeFinished = new AtomicBoolean(false);
        AtomicBoolean selfJoinReturned = new AtomicBoolean(false);
        AtomicReference<StreamGobbler> gobblerRef = new AtomicReference<>();

        StreamGobbler gobbler = new StreamGobbler("condjoin",
            new ByteArrayInputStream("line\n".getBytes(StandardCharsets.UTF_8)),
            line -> {},
            () -> {
                inCloseCallback.countDown();
                try {
                    // Calling conditionalJoin from inside onStreamClosed must not deadlock.
                    gobblerRef.get().conditionalJoin();
                    selfJoinReturned.set(true);
                    releaseCloseCallback.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    closeFinished.set(true);
                }
            }, 0);
        gobblerRef.set(gobbler);
        gobbler.start();

        try {
            assertTrue(inCloseCallback.await(5, TimeUnit.SECONDS));

            AtomicBoolean externalJoinSawFinished = new AtomicBoolean(false);
            Thread externalJoiner = new Thread(() -> {
                try {
                    gobbler.conditionalJoin();
                    externalJoinSawFinished.set(closeFinished.get());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            externalJoiner.start();
            // Give externalJoiner time to enter conditionalJoin while onStreamClosed is still running.
            Thread.sleep(50);
            assertTrue("External conditionalJoin must block until onStreamClosed completes", externalJoiner.isAlive());

            releaseCloseCallback.countDown();
            externalJoiner.join(5000);
            assertFalse(externalJoiner.isAlive());
            assertTrue("Callback's own conditionalJoin must return immediately", selfJoinReturned.get());
            assertTrue("External conditionalJoin must only return after onStreamClosed completes",
                externalJoinSawFinished.get());
        } finally {
            releaseCloseCallback.countDown();
            gobbler.join(5000);
        }
    }

    @Test
    public void suspendAndResumeGobblingSynchronizeProperly() throws Exception {
        List<String> lines = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch secondLineRead = new CountDownLatch(1);
        AtomicReference<StreamGobbler> gobblerRef = new AtomicReference<>();
        StreamGobbler gobbler = new StreamGobbler("suspend",
            new ByteArrayInputStream("first\nsecond\n".getBytes(StandardCharsets.UTF_8)),
            line -> {
                lines.add(line);
                if ("first".equals(line)) {
                    gobblerRef.get().suspendGobbling();
                } else if ("second".equals(line)) {
                    secondLineRead.countDown();
                }
            }, null, 0);
        gobblerRef.set(gobbler);
        gobbler.start();

        gobbler.waitForSuspend();
        assertTrue(gobbler.isSuspended());
        assertFalse(Thread.currentThread().isInterrupted());
        assertEquals(List.of("first"), new ArrayList<>(lines));

        gobbler.resumeGobbling();
        assertTrue(secondLineRead.await(5, TimeUnit.SECONDS));
        gobbler.join(5000);
        assertEquals(List.of("first", "second"), lines);
    }

    @Test
    public void interruptingSuspendedGobblerNeverReadsWhileSuspendedAndWaitForSuspendPreservesInterrupt() throws Exception {
        List<String> lines = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch secondLineRead = new CountDownLatch(1);
        CountDownLatch allowFirstLine = new CountDownLatch(1);
        AtomicReference<StreamGobbler> gobblerRef = new AtomicReference<>();

        InputStream gatedStream = new ByteArrayInputStream("first\nsecond\n".getBytes(StandardCharsets.UTF_8)) {
            private boolean gated = false;
            @Override
            public synchronized int read(byte[] b, int off, int len) {
                if (!gated) {
                    gated = true;
                    try {
                        allowFirstLine.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return super.read(b, off, len);
            }
        };

        StreamGobbler gobbler = new StreamGobbler("suspend-interrupt",
            gatedStream,
            line -> {
                lines.add(line);
                if ("first".equals(line)) {
                    gobblerRef.get().suspendGobbling();
                } else if ("second".equals(line)) {
                    secondLineRead.countDown();
                }
            }, null, 0);
        gobblerRef.set(gobbler);
        gobbler.start();

        try {
            // Interrupting waitForSuspend() while still RUNNING must keep waiting until suspended,
            // and restore the interrupt flag upon returning.
            AtomicBoolean waiterSawSuspended = new AtomicBoolean(false);
            AtomicBoolean waiterInterruptRestored = new AtomicBoolean(false);
            Thread waiter = new Thread(() -> {
                gobbler.waitForSuspend();
                waiterSawSuspended.set(gobbler.isSuspended());
                waiterInterruptRestored.set(Thread.currentThread().isInterrupted());
            }, "waitForSuspend-interrupt");
            waiter.start();
            Thread.sleep(40);
            waiter.interrupt();
            Thread.sleep(40);
            assertTrue("waitForSuspend() must not return while gobbler is still RUNNING", waiter.isAlive());

            allowFirstLine.countDown();
            waiter.join(5000);
            assertFalse(waiter.isAlive());
            assertTrue("waitForSuspend() must only return once suspended", waiterSawSuspended.get());
            assertTrue("waitForSuspend() must restore interrupt status", waiterInterruptRestored.get());

            // Interrupting the gobbler while suspended must NOT resume reading from the stream.
            gobbler.interrupt();
            Thread.sleep(100);
            assertTrue("Gobbler must remain suspended after interrupt", gobbler.isSuspended());
            assertEquals("Gobbler must not read while suspended even if interrupted",
                List.of("first"), new ArrayList<>(lines));

            gobbler.resumeGobbling();
            assertTrue(secondLineRead.await(5, TimeUnit.SECONDS));
            gobbler.join(5000);
            assertEquals(List.of("first", "second"), lines);
        } finally {
            allowFirstLine.countDown();
            gobbler.resumeGobbling();
            gobbler.join(5000);
        }
    }
}
