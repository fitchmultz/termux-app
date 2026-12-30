package com.termux.terminal;

import android.app.Application;
import android.os.Looper;
import android.system.Os;

import org.junit.After;
import org.junit.Before;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.LooperMode;
import org.robolectric.util.ReflectionHelpers;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;

import static org.junit.Assert.*;

/** Queue/production-writer-loop tests; JNI and process signals are mocked, not native PTY evidence. */
@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, shadows = {
    TerminalSessionWriteFixture.NoPty.class, TerminalSessionWriteFixture.NoSignals.class})
@LooperMode(LooperMode.Mode.PAUSED)
public abstract class TerminalSessionWriteFixture {
    private final List<TerminalSession> created = new ArrayList<>();
    Client client;
    TerminalSession session;

    @Implements(value = JNI.class, isInAndroidSdk = false)
    public static class NoPty {
        static RuntimeException createFailure, closeFailure;
        static Runnable onCreateSubprocess;
        static int createCalls, returnedPid, returnedDescriptor;
        static CountDownLatch waited;
        static volatile Thread waiter;
        static final List<Integer> closed = Collections.synchronizedList(new ArrayList<>());
        static final List<Integer> waitedPids = Collections.synchronizedList(new ArrayList<>());
        static final List<Integer> resizedFds = Collections.synchronizedList(new ArrayList<>());
        @Implementation protected static void __staticInitializer__() {}
        @Implementation protected static int createSubprocess(String cmd, String cwd, String[] args,
                String[] env, int[] pid, int rows, int columns, int cellWidth, int cellHeight) {
            createCalls++;
            if (onCreateSubprocess != null) onCreateSubprocess.run();
            if (createFailure != null) throw createFailure;
            pid[0] = returnedPid;
            return returnedDescriptor;
        }
        @Implementation protected static void setPtyWindowSize(int fd, int rows, int cols, int cellWidth, int cellHeight) {
            resizedFds.add(fd);
        }
        @Implementation protected static void close(int fd) {
            closed.add(fd);
            if (closeFailure != null) throw closeFailure;
        }
        @Implementation protected static int waitFor(int pid) {
            waiter = Thread.currentThread();
            waitedPids.add(pid);
            waited.countDown();
            return 0;
        }
    }

    @Implements(Os.class)
    public static class NoSignals {
        static RuntimeException killFailure;
        static final List<Integer> killedPids = new ArrayList<>();
        static final List<Integer> signals = new ArrayList<>();
        @Implementation protected static void kill(int pid, int signal) {
            killedPids.add(pid);
            signals.add(signal);
            if (killFailure != null) throw killFailure;
        }
    }

    static class Client implements TerminalSessionClient {
        final List<TerminalSession.InputRejectionReason> rejected = new ArrayList<>();
        final List<TerminalSession> rejectedSessions = new ArrayList<>();
        final List<String> warnings = new ArrayList<>();
        RuntimeException pidFailure;
        boolean probeAtPid;
        Boolean probeAccepted;
        int finished;
        @Override public void onInputRejected(TerminalSession s, TerminalSession.InputRejectionReason reason) {
            assertSame(Looper.getMainLooper(), Looper.myLooper());
            assertFalse("Client callback must not run under the session lock", Thread.holdsLock(s));
            rejected.add(reason);
            rejectedSessions.add(s);
            TerminalSessionClient.super.onInputRejected(s, reason);
        }
        @Override public void setTerminalShellPid(TerminalSession s, int pid) {
            if (probeAtPid) probeAccepted = s.tryWrite("not-ready input");
            if (pidFailure != null) throw pidFailure;
        }
        @Override public void onTextChanged(TerminalSession s) {}
        @Override public void onTitleChanged(TerminalSession s) {}
        @Override public void onSessionFinished(TerminalSession s) { finished++; }
        @Override public void onCopyTextToClipboard(TerminalSession s, String text) {}
        @Override public void onPasteTextFromClipboard(TerminalSession s) {}
        @Override public void onBell(TerminalSession s) {}
        @Override public void onColorsChanged(TerminalSession s) {}
        @Override public void onTerminalCursorStateChange(boolean state) {}
        @Override public Integer getTerminalCursorStyle() { return null; }
        @Override public void logError(String tag, String message) {}
        @Override public void logWarn(String tag, String message) { warnings.add(message); }
        @Override public void logInfo(String tag, String message) {}
        @Override public void logDebug(String tag, String message) {}
        @Override public void logVerbose(String tag, String message) {}
        @Override public void logStackTraceWithMessage(String tag, String message, Exception e) {}
        @Override public void logStackTrace(String tag, Exception e) {}
    }

    TerminalSession fresh(Client c) {
        TerminalSession s = new TerminalSession("/unused", "/", new String[0], new String[0], 100, c);
        created.add(s);
        return s;
    }

    TerminalSession fixture(Client c) {
        TerminalSession s = fresh(c);
        s.mEmulator = new TerminalEmulator(s, 80, 24, 8, 16, 100, c);
        // Preserve the existing IME/pane fixture contract: no real child or transport worker.
        s.mShellPid = 1;
        ReflectionHelpers.setField(s, "mShellState", TerminalSession.ShellState.RUNNING);
        return s;
    }

    @Before public void setUp() {
        NoPty.createFailure = new IllegalStateException("mock native initialization failed");
        NoPty.createCalls = 0;
        NoPty.closeFailure = null;
        NoPty.onCreateSubprocess = null;
        NoSignals.killFailure = null;
        NoPty.returnedPid = 0;
        NoPty.returnedDescriptor = -1;
        NoPty.closed.clear();
        NoPty.waitedPids.clear();
        NoPty.resizedFds.clear();
        NoPty.waited = new CountDownLatch(1);
        NoPty.waiter = null;
        NoSignals.killedPids.clear();
        NoSignals.signals.clear();
        client = new Client();
        session = fixture(client);
    }

    @After public void tearDown() {
        for (TerminalSession s : created) s.cleanupResources(0);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    static byte[] drain(TerminalSession s) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] bytes = new byte[4096];
        int count;
        while ((count = s.mTerminalToProcessIOQueue.read(bytes, false)) > 0) output.write(bytes, 0, count);
        return output.toByteArray();
    }

    static void append(TerminalSession s, String output) {
        byte[] bytes = output.getBytes(StandardCharsets.UTF_8);
        s.mEmulator.append(bytes, bytes.length);
    }
}
