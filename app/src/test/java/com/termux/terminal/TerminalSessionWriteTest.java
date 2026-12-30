package com.termux.terminal;

import android.os.Looper;

import org.junit.Test;
import org.robolectric.Shadows;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;
public class TerminalSessionWriteTest extends TerminalSessionWriteFixture {
    private static void stop(ExecutorService workers) throws InterruptedException {
        workers.shutdownNow();
        assertTrue("Test worker watchdog", workers.awaitTermination(5, TimeUnit.SECONDS));
    }

    @Test public void sanitizedFramedPasteKeyAndTerminalReplyShareOneFifo() {
        append(session, "\033[?2004h");
        session.mEmulator.paste("A\033B\u0080C\r\n汉🙂\nD");
        assertTrue(session.tryWriteCodePoint(true, 'é'));
        assertTrue(session.tryWriteCodePoint(false, '\r'));
        assertTrue(session.tryWriteCodePoint(false, '\n'));
        assertTrue(session.tryWriteCodePoint(true, 0x1f642));
        append(session, "\033[6n");
        assertArrayEquals("\033[200~ABC\r汉🙂\rD\033[201~\033é\r\n\033🙂\033[1;1R"
            .getBytes(StandardCharsets.UTF_8), drain(session));
        assertTrue(client.rejected.isEmpty());
    }

    @Test public void largePasteFitsSourceBackedCapacityWithoutWriterOrConsumer() {
        String text = "汉🙂".repeat(256 * 1024);
        append(session, "\033[?2004h");
        session.mEmulator.paste(text);
        assertArrayEquals(("\033[200~" + text + "\033[201~").getBytes(StandardCharsets.UTF_8), drain(session));
        assertEquals(0, NoPty.createCalls);
        assertTrue(client.rejected.isEmpty());
    }

    @Test public void bracketedPasteRejectionIsAtomicEvenWhenPrefixWouldFit() {
        byte[] pending = new byte[TerminalSession.MAX_PENDING_INPUT_BYTES - 8];
        Arrays.fill(pending, (byte) 'P');
        assertTrue(session.tryWrite(pending, 0, pending.length));
        append(session, "\033[?2004h");
        session.mEmulator.paste("ok"); // 14 framed bytes; eight free bytes would fit an orphan prefix.
        assertArrayEquals(pending, drain(session));
        assertEquals(Collections.singletonList(TerminalSession.InputRejectionReason.FULL), client.rejected);

        assertTrue(session.tryWrite("kept"));
        session.mEmulator.paste("x".repeat(TerminalSession.MAX_PENDING_INPUT_BYTES));
        assertArrayEquals("kept".getBytes(StandardCharsets.UTF_8), drain(session));
        assertEquals(Arrays.asList(TerminalSession.InputRejectionReason.FULL,
            TerminalSession.InputRejectionReason.FULL), client.rejected);
    }

    @Test public void closedSessionAcceptsEmptyAndNullWritesAsNoops() {
        session.cleanupResources(0);
        assertTrue(session.tryWrite(""));
        assertTrue(session.tryWrite((String) null));
        assertTrue(client.rejected.isEmpty());
    }

    @Test public void fullQueueReceiptsAndCoalescingRearmAfterSuccessWithoutPayloadLogs() {
        byte[] pending = new byte[TerminalSession.MAX_PENDING_INPUT_BYTES];
        assertTrue(session.tryWrite(pending, 0, pending.length));
        assertFalse(session.tryWrite("PRIVATE_REJECTED_TEXT"));
        assertFalse(session.tryWriteCodePoint(true, 0x1f642));
        session.writeCodePoint(false, 'z');
        assertEquals(1, client.rejected.size());
        assertFalse(client.warnings.get(0).contains("PRIVATE_REJECTED_TEXT"));
        assertEquals(1, session.mTerminalToProcessIOQueue.read(new byte[1], false));
        assertTrue(session.tryWrite("a"));
        assertFalse(session.tryWrite("b"));
        assertEquals(2, client.rejected.size());
        byte[] accepted = drain(session);
        assertEquals(TerminalSession.MAX_PENDING_INPUT_BYTES, accepted.length);
        assertEquals('a', accepted[accepted.length - 1]);
    }

    @Test public void successRearmsWhilePriorNotificationIsStillQueued() throws Exception {
        byte[] pending = new byte[TerminalSession.MAX_PENDING_INPUT_BYTES];
        assertTrue(session.tryWrite(pending, 0, pending.length));
        ExecutorService producer = Executors.newSingleThreadExecutor();
        try {
            assertFalse(producer.submit(() -> session.tryWrite("first rejection")).get(5, TimeUnit.SECONDS));
            assertTrue(client.rejected.isEmpty());
            assertEquals(1, session.mTerminalToProcessIOQueue.read(new byte[1], false));
            assertTrue(session.tryWrite("a"));
            assertFalse(session.tryWrite("second rejection"));
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertEquals(Arrays.asList(TerminalSession.InputRejectionReason.FULL,
                TerminalSession.InputRejectionReason.FULL), client.rejected);
        } finally {
            session.mTerminalToProcessIOQueue.close();
            stop(producer);
        }
    }

    @Test public void blockedPtyConsumerDoesNotBlockFullSessionAdmission() throws Exception {
        CountDownLatch inWrite = new CountDownLatch(1), allowWrite = new CountDownLatch(1);
        OutputStream blocked = new OutputStream() {
            @Override public void write(int value) { throw new AssertionError("Use the byte-array writer"); }
            @Override public void write(byte[] data, int offset, int count) throws IOException {
                inWrite.countDown();
                try {
                    if (!allowWrite.await(10, TimeUnit.SECONDS)) throw new IOException("Consumer watchdog");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
            }
        };
        byte[] pending = new byte[TerminalSession.MAX_PENDING_INPUT_BYTES];
        assertTrue(session.tryWrite(pending, 0, pending.length));
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<?> writer = workers.submit(() -> { session.writeInputTo(blocked); return null; });
            assertTrue(inWrite.await(5, TimeUnit.SECONDS));
            assertTrue(session.tryWrite(new byte[TerminalSession.PTY_WRITE_BUFFER_SIZE], 0, TerminalSession.PTY_WRITE_BUFFER_SIZE));
            Future<Boolean> admission = workers.submit(() -> session.tryWrite("rejected while PTY is blocked"));
            assertFalse(admission.get(5, TimeUnit.SECONDS));
            assertEquals(1, allowWrite.getCount());
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertEquals(Collections.singletonList(TerminalSession.InputRejectionReason.FULL), client.rejected);
            assertSame(session, client.rejectedSessions.get(0));
            session.mTerminalToProcessIOQueue.close();
            allowWrite.countDown();
            writer.get(5, TimeUnit.SECONDS);
        } finally {
            // Release both waits even if the regression accidentally blocks admission under its lock.
            allowWrite.countDown();
            session.mTerminalToProcessIOQueue.close();
            session.cleanupResources(0);
            stop(workers);
        }
    }

    @Test public void closedQueueWakesIdleProductionWriterLoop() throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        FutureTask<Void> done = new FutureTask<>(() -> {
            session.writeInputTo(output);
            return null;
        });
        Thread writer = new Thread(done, "idle PTY writer");
        writer.start();
        try {
            TestThreads.awaitWaiting(writer);
            session.cleanupResources(0);
            done.get(5, TimeUnit.SECONDS);
            assertEquals(0, output.size());
            assertFalse(session.tryWrite("after close"));
            assertEquals(Collections.singletonList(TerminalSession.InputRejectionReason.CLOSED), client.rejected);
        } finally {
            session.mTerminalToProcessIOQueue.close();
            writer.join(5000);
            assertFalse("Writer did not exit", writer.isAlive());
        }
    }

    @Test public void writerFailureClosesAdmissionAndReportsWithoutNativeProcess() throws Exception {
        IOException original = new IOException("mock output failed");
        assertTrue(session.tryWrite("queued"));
        try {
            session.writeInputTo(new OutputStream() {
                @Override public void write(int value) throws IOException { throw original; }
            });
            fail("Expected the original output failure");
        } catch (IOException expected) {
            assertSame(original, expected);
        }
        assertFalse(session.tryWrite("later"));
        assertEquals(-1, session.mTerminalToProcessIOQueue.read(new byte[1], false));
        assertEquals(Collections.singletonList(TerminalSession.InputRejectionReason.CLOSED), client.rejected);
    }

    @Test public void negativeSurrogateAndOutOfRangeCodePointsThrowWithoutWriting() {
        for (int bad : new int[]{-1, Integer.MIN_VALUE, 0xD800, 0xDFFF, 1114112}) {
            try {
                session.tryWriteCodePoint(false, bad);
                fail("Expected IllegalArgumentException for code point " + bad);
            } catch (IllegalArgumentException expected) {
                // Expected.
            }
            try {
                session.tryWriteCodePointAndReserveRelease(true, bad, 4);
                fail("Expected IllegalArgumentException for reserved code point " + bad);
            } catch (IllegalArgumentException expected) {
                // Expected.
            }
        }
        assertEquals(0, drain(session).length);
    }
}
