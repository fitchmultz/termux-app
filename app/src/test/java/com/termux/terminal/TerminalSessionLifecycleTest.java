package com.termux.terminal;

import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.system.OsConstants;

import org.junit.Test;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowParcelFileDescriptor;
import org.robolectric.util.ReflectionHelpers;

import java.io.File;
import java.io.FileInputStream;
import java.util.Collections;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;
public class TerminalSessionLifecycleTest extends TerminalSessionWriteFixture {
    @Test public void finishingBeforeStartNotifiesOnceAndCannotStartLater() {
        TerminalSession cancelled = fresh(client);
        cancelled.finishIfRunning();
        assertFalse(cancelled.isRunning());
        assertEquals(137, cancelled.getExitStatus());
        assertEquals(1, client.finished);
        assertTrue(NoSignals.killedPids.isEmpty());
        assertFalse(cancelled.tryWrite("ignored"));
        cancelled.finishIfRunning();
        cancelled.updateSize(80, 24, 8, 16);
        cancelled.initializeEmulator(80, 24, 8, 16);
        assertEquals(1, client.finished);
        assertEquals(0, NoPty.createCalls);
        assertNull(cancelled.getEmulator());
    }

    @Test public void neverStartedSessionDoesNotAdmitOrCloseDescriptorZero() {
        Client neverClient = new Client();
        TerminalSession never = fresh(neverClient);
        assertFalse(never.tryWrite("not started"));
        assertEquals(0, never.mTerminalToProcessIOQueue.read(new byte[1], false));
        never.cleanupResources(0);
        never.cleanupResources(0);
        assertTrue(NoPty.closed.isEmpty());
        assertEquals(0, NoPty.createCalls);
        assertEquals(Collections.singletonList(TerminalSession.InputRejectionReason.CLOSED), neverClient.rejected);
    }

    @Test public void nativeInitializationFailureClosesBothQueuesAndPreservesOriginalException() {
        TerminalSession failed = fresh(client);
        RuntimeException original = NoPty.createFailure;
        try {
            failed.initializeEmulator(80, 24, 8, 16);
            fail("Expected initialization failure");
        } catch (RuntimeException expected) {
            assertSame(original, expected);
        }
        assertFalse(failed.isRunning());
        assertFalse(failed.tryWrite("after failed initialization"));
        assertEquals(-1, failed.mTerminalToProcessIOQueue.read(new byte[1], false));
        assertEquals(-1, failed.mProcessToTerminalIOQueue.read(new byte[1], false));
        assertTrue(NoPty.closed.isEmpty());
        assertTrue(NoPty.waitedPids.isEmpty());
    }

    @Test public void invalidReturnedPidClosesOnlyReturnedDescriptorOnce() {
        NoPty.createFailure = null;
        NoPty.returnedDescriptor = 24;
        NoPty.returnedPid = 0;
        TerminalSession failed = fresh(client);
        try {
            failed.initializeEmulator(80, 24, 8, 16);
            fail("Expected invalid PID failure");
        } catch (IllegalStateException expected) {
            assertEquals("Terminal subprocess did not start", expected.getMessage());
        }
        failed.cleanupResources(0);
        assertEquals(Collections.singletonList(24), NoPty.closed);
        assertEquals(-1, (int) ReflectionHelpers.<Integer>getField(failed, "mTerminalFileDescriptor"));
        assertTrue(NoSignals.killedPids.isEmpty());
    }

    /** Bridge adoption only; the existing PFD shadow closes a real host RandomAccessFile. */
    @Implements(ParcelFileDescriptor.class)
    public static class OpenFileAdoption extends ShadowParcelFileDescriptor {
        private static ParcelFileDescriptor owner;

        @Implementation protected static ParcelFileDescriptor adoptFd(int descriptor) {
            assertEquals(owner.getFd(), descriptor);
            return owner;
        }
    }

    @Config(shadows = OpenFileAdoption.class)
    @Test public void adoptedDescriptorCleanupInvalidatesTheBorrowedJavaDescriptor() throws Exception {
        File file = File.createTempFile("terminal-pty", ".test");
        try (ParcelFileDescriptor owner = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE)) {
            // Back the adopted integer with a real file rather than mocking close.
            OpenFileAdoption.owner = owner;
            int descriptor = owner.getFd();
            TerminalPty pty = new TerminalPty(descriptor);
            java.io.FileDescriptor borrowed = pty.getFileDescriptor();
            assertSame(owner.getFileDescriptor(), borrowed);
            assertTrue(borrowed.valid());
            ReflectionHelpers.setField(session, "mPty", pty);
            ReflectionHelpers.setField(session, "mTerminalFileDescriptor", descriptor);
            session.cleanupResources(0);
            session.cleanupResources(0);
            assertFalse(borrowed.valid());
            assertTrue("Adopted descriptors must not also use raw JNI.close", NoPty.closed.isEmpty());
        } finally {
            OpenFileAdoption.owner = null;
            file.delete();
        }
    }

    @Test public void postNativeClientFailureRejectsReentrantInputAndHandsChildToExistingWaiter() throws Exception {
        NoPty.createFailure = null;
        NoPty.returnedDescriptor = 24;
        NoPty.returnedPid = 444;
        client.probeAtPid = true;
        client.pidFailure = new IllegalStateException("mock PID client failed");
        TerminalSession failed = fresh(client);
        try {
            failed.initializeEmulator(80, 24, 8, 16);
            fail("Expected client failure");
        } catch (RuntimeException expected) {
            assertSame(client.pidFailure, expected);
        }
        assertEquals(Boolean.FALSE, client.probeAccepted);
        assertEquals(Collections.singletonList(444), NoSignals.killedPids);
        assertEquals(Collections.singletonList(OsConstants.SIGKILL), NoSignals.signals);
        assertTrue(NoPty.waited.await(5, TimeUnit.SECONDS));
        NoPty.waiter.join(5000);
        assertFalse(NoPty.waiter.isAlive());
        assertEquals(Collections.singletonList(444), NoPty.waitedPids);
        assertEquals(Collections.singletonList(24), NoPty.closed);
        assertFalse(failed.isRunning());
        assertEquals(-1, failed.mTerminalToProcessIOQueue.read(new byte[1], false));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(0, client.finished);
    }

    @Test public void secondaryFailuresDoNotSkipAdmissionCleanupOrReplaceOriginal() throws Exception {
        NoPty.createFailure = null;
        NoPty.returnedDescriptor = 24;
        NoPty.returnedPid = 445;
        client.pidFailure = new IllegalStateException("mock PID client failed");
        RuntimeException killFailure = new SecurityException("mock signal denied");
        RuntimeException closeFailure = new IllegalStateException("mock native close failed");
        NoSignals.killFailure = killFailure;
        NoPty.closeFailure = closeFailure;
        TerminalSession failed = fresh(client);
        try {
            failed.initializeEmulator(80, 24, 8, 16);
            fail("Expected original client failure");
        } catch (RuntimeException expected) {
            assertSame(client.pidFailure, expected);
            assertArrayEquals(new Throwable[]{killFailure, closeFailure}, expected.getSuppressed());
        }
        assertEquals(Collections.singletonList(445), NoSignals.killedPids);
        assertEquals(Collections.singletonList(24), NoPty.closed); // Close was attempted, not a real-fd claim.
        assertEquals(-1, failed.mTerminalToProcessIOQueue.read(new byte[1], false));
        assertEquals(-1, failed.mProcessToTerminalIOQueue.read(new byte[1], false));
        assertTrue(NoPty.waited.await(5, TimeUnit.SECONDS));
        NoPty.waiter.join(5000);
        assertFalse(NoPty.waiter.isAlive());
        assertEquals(Collections.singletonList(445), NoPty.waitedPids);
    }

    @Config(shadows = OpenFileAdoption.class)
    @Test public void activeReaderDefersMasterCloseUntilReleaseAndStopsPollingOnClose() throws Exception {
        File file = File.createTempFile("terminal-pty-reader", ".test");
        try (ParcelFileDescriptor owner = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE)) {
            OpenFileAdoption.owner = owner;
            int descriptor = owner.getFd();
            TerminalPty pty = new TerminalPty(descriptor);
            pty.prepareReader();
            pty.markReaderStarted();
            java.io.FileDescriptor borrowed = pty.getFileDescriptor();
            assertTrue(borrowed.valid());

            // R06-2: setWindowSize works while open.
            pty.setWindowSize(24, 80, 8, 16);
            assertEquals(Collections.singletonList(descriptor), NoPty.resizedFds);

            // R06-1: close() while readerStarted keeps master open until releaseReader(),
            // stops setWindowSize(), and makes read() return -1 without blocking in Os.poll(-1).
            pty.close();
            assertTrue("Master FD must stay valid until releaseReader()", borrowed.valid());
            pty.setWindowSize(30, 100, 8, 16);
            assertEquals(1, NoPty.resizedFds.size());
            FileInputStream in = new FileInputStream(borrowed);
            try {
                assertEquals(-1, pty.read(in, new byte[64]));
                assertTrue("Master FD must remain valid right before releaseReader()", borrowed.valid());
                pty.releaseReader();
                assertFalse("releaseReader() must close master once close() was called", borrowed.valid());
            } finally {
                in.close();
            }
            // Idempotent repeat calls.
            pty.close();
            pty.releaseReader();
        } finally {
            OpenFileAdoption.owner = null;
            file.delete();
        }
    }

    @Config(shadows = OpenFileAdoption.class)
    @Test public void updateSizeOnlyUpdatesPtyWhileStartingOrRunning() throws Exception {
        File file = File.createTempFile("terminal-pty-resize", ".test");
        try (ParcelFileDescriptor owner = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE)) {
            OpenFileAdoption.owner = owner;
            int descriptor = owner.getFd();
            TerminalPty pty = new TerminalPty(descriptor);
            ReflectionHelpers.setField(session, "mPty", pty);
            ReflectionHelpers.setField(session, "mTerminalFileDescriptor", descriptor);

            session.updateSize(90, 30, 8, 16);
            assertEquals(Collections.singletonList(descriptor), NoPty.resizedFds);
            assertEquals(90, session.getEmulator().mColumns);
            assertEquals(30, session.getEmulator().mRows);

            for (TerminalSession.ShellState state : new TerminalSession.ShellState[]{
                TerminalSession.ShellState.DRAINING,
                TerminalSession.ShellState.EXITED,
                TerminalSession.ShellState.FAILED,
                TerminalSession.ShellState.CANCELLED
            }) {
                ReflectionHelpers.setField(session, "mShellState", state);
                session.updateSize(70, 20, 8, 16);
            }
            assertEquals("Exited/draining/failed/cancelled sessions must not resize PTY",
                1, NoPty.resizedFds.size());
            assertEquals(70, session.getEmulator().mColumns);
            assertEquals(20, session.getEmulator().mRows);
            pty.close();
        } finally {
            OpenFileAdoption.owner = null;
            file.delete();
        }
    }

    @Test public void initializeEmulatorIsNoopOutsideCreatedState() {
        for (TerminalSession.ShellState state : new TerminalSession.ShellState[]{
            TerminalSession.ShellState.STARTING,
            TerminalSession.ShellState.RUNNING,
            TerminalSession.ShellState.DRAINING,
            TerminalSession.ShellState.EXITED,
            TerminalSession.ShellState.FAILED,
            TerminalSession.ShellState.CANCELLED
        }) {
            TerminalSession s = fresh(client);
            ReflectionHelpers.setField(s, "mShellState", state);
            s.initializeEmulator(80, 24, 8, 16);
        }
        assertEquals(0, NoPty.createCalls);
    }

    @Test public void finishIfRunningDuringStartingCancelsKillsCleansUpAndNotifiesOnce() throws Exception {
        NoPty.createFailure = null;
        NoPty.returnedDescriptor = 24;
        NoPty.returnedPid = 555;
        TerminalSession starting = fresh(client);
        NoPty.onCreateSubprocess = () -> {
            // Arrives while mShellState == STARTING and mShellPid == 0.
            starting.finishIfRunning();
            assertTrue("Must not signal pid 0 before subprocess returns", NoSignals.killedPids.isEmpty());
            assertEquals(0, client.finished);
        };

        starting.initializeEmulator(80, 24, 8, 16);

        assertFalse(starting.isRunning());
        assertEquals(128 + OsConstants.SIGKILL, starting.getExitStatus());
        assertEquals(Collections.singletonList(555), NoSignals.killedPids);
        assertEquals(Collections.singletonList(OsConstants.SIGKILL), NoSignals.signals);
        assertEquals(Collections.singletonList(24), NoPty.closed);
        assertEquals(1, client.finished);
        assertTrue(NoPty.waited.await(5, TimeUnit.SECONDS));
        NoPty.waiter.join(5000);
        assertFalse(NoPty.waiter.isAlive());
        assertEquals(Collections.singletonList(555), NoPty.waitedPids);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals("Waiter exit after STARTING cancellation must not fire a second onSessionFinished",
            1, client.finished);
    }

    @Test public void nullClientAndDetachedClientNeverThrowNpe() {
        TerminalSession nullClientSession = fresh(null);
        nullClientSession.mEmulator = new TerminalEmulator(nullClientSession, 80, 24, 8, 16, 100, null);
        nullClientSession.notifyScreenUpdate();
        nullClientSession.titleChanged("old", "new");
        nullClientSession.onBell();
        nullClientSession.onColorsChanged();
        nullClientSession.onCopyTextToClipboard("text");
        nullClientSession.onPasteTextFromClipboard();
        assertFalse(nullClientSession.tryWrite("closed"));
        nullClientSession.finishIfRunning();
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        Client first = new Client();
        Client second = new Client();
        TerminalSession swapped = fresh(first);
        swapped.updateTerminalSessionClient(null);
        swapped.onBell();
        swapped.finishIfRunning();
        assertEquals(0, first.finished);
        swapped.updateTerminalSessionClient(second);
        swapped.titleChanged("a", "b");
    }

    @Test public void constructingSessionOnWorkerThreadBindsHandlerToMainLooper() throws Exception {
        AtomicReference<TerminalSession> created = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                assertNull(Looper.myLooper());
                created.set(new TerminalSession("/unused", "/", new String[0], new String[0], 100, client));
            } catch (Throwable t) {
                failure.set(t);
            }
        }, "session-constructor-worker");
        worker.start();
        worker.join(5000);
        assertNull(failure.get());
        assertNotNull(created.get());
        assertSame(Looper.getMainLooper(), created.get().mMainThreadHandler.getLooper());
        assertNull(created.get().getCwd());
        created.get().cleanupResources(0);
    }
}
