package com.termux.shared.shell;

import android.app.Application;
import android.app.PendingIntent;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.res.Resources;
import android.os.Bundle;
import android.system.Os;

import androidx.annotation.NonNull;

import com.termux.shared.data.DataUtils;
import com.termux.shared.errors.Errno;
import com.termux.shared.logger.Logger;
import com.termux.shared.shell.command.ExecutionCommand;
import com.termux.shared.shell.command.environment.IShellEnvironment;
import com.termux.shared.shell.command.result.ResultConfig;
import com.termux.shared.shell.command.result.ResultSender;
import com.termux.shared.shell.command.runner.app.AppShell;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowLooper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = {
    AppShellAndGobblerHardeningTest.RecordingSignals.class
})
public class AppShellAndGobblerHardeningTest {

    private int savedLogLevel;

    @Before
    public void setUp() {
        savedLogLevel = Logger.getLogLevel();
        Logger.setLogLevel(null, Logger.LOG_LEVEL_NORMAL);
        RecordingSignals.reset();
    }

    @After
    public void tearDown() {
        Logger.setLogLevel(null, savedLogLevel);
        RecordingSignals.reset();
        Thread.interrupted(); // clear any residual interrupt flag on test thread
    }

    // --- S16-1: ShellUtils.getPid uses Process.pid() without reflection; AppShell.kill guards pid <= 0 ---

    @Test
    public void getPidUsesNativeProcessPidAndRejectsInvalidValues() throws Exception {
        assertEquals(-1, ShellUtils.getPid(null));

        Process live = new ProcessBuilder("/bin/sh", "-c", "sleep 5").start();
        try {
            assertEquals(Math.toIntExact(live.pid()), ShellUtils.getPid(live));
        } finally {
            live.destroyForcibly();
            live.waitFor(5, TimeUnit.SECONDS);
        }

        assertEquals(-1, ShellUtils.getPid(new StubProcess(true, 0L)));
        assertEquals(-1, ShellUtils.getPid(new StubProcess(false, Long.MAX_VALUE)));
        assertEquals(-1, ShellUtils.getPid(new StubProcess(false, 0L)));
        assertEquals(-1, ShellUtils.getPid(new StubProcess(false, -1L)));
        assertEquals(4242, ShellUtils.getPid(new StubProcess(false, 4242L)));
    }

    @Test
    public void appShellKillUsesDestroyForciblyWithoutRawOsKillAndRespectsReapedState() throws Exception {
        StubProcess fakeProcess = new StubProcess(false, 4242L);
        ExecutionCommand cmd = new ExecutionCommand(1, "/bin/true", null, null, "/",
            ExecutionCommand.Runner.APP_SHELL.getName(), false);
        var ctor = AppShell.class.getDeclaredConstructor(Process.class, ExecutionCommand.class, AppShell.AppShellClient.class);
        ctor.setAccessible(true);
        AppShell shell = ctor.newInstance(fakeProcess, cmd, null);

        shell.kill();

        assertTrue("AppShell.kill() must never invoke raw Os.kill", RecordingSignals.killedPids.isEmpty());
        assertTrue("AppShell.kill() must use Process.destroyForcibly()", fakeProcess.destroyedForcibly.get());

        // Once mProcessReaped is true, kill() must not touch the process again.
        StubProcess reapedProcess = new StubProcess(false, 4243L);
        AppShell reapedShell = ctor.newInstance(reapedProcess, cmd, null);
        var reapedField = AppShell.class.getDeclaredField("mProcessReaped");
        reapedField.setAccessible(true);
        reapedField.setBoolean(reapedShell, true);
        reapedShell.kill();

        assertTrue("Os.kill must not be called for reaped process", RecordingSignals.killedPids.isEmpty());
        assertFalse("destroyForcibly() must not be called after mProcessReaped is true",
            reapedProcess.destroyedForcibly.get());
    }

    // --- S16-2: AppShell.kill never signals already-reaped PID while gobblers block on grandchild pipe ---

    @Test
    public void killIfExecutingAfterChildReapedNeverSignalsRecycledPid() throws Exception {
        // Direct child exits immediately after spawning a grandchild that writes periodically to stdout
        // so it dies immediately on SIGPIPE once AppShell closes stdout (no stray background process).
        ExecutionCommand command = new ExecutionCommand(2, "/bin/sh",
            new String[]{"-c", "(while printf 'x'; do sleep 0.05; done) & printf 'ready\\n'"},
            null, "/", ExecutionCommand.Runner.APP_SHELL.getName(), false);
        CountDownLatch exited = new CountDownLatch(1);
        Context context = contextWithStrings();
        AppShell shell = AppShell.execute(context, command,
            completed -> exited.countDown(), HOST_ENVIRONMENT, null, false);
        assertNotNull(shell);
        try {
            // Wait until the direct child process has exited (reaped by waitFor), while grandchild keeps pipe open.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (shell.getProcess().isAlive() && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertFalse("Direct child should have exited while grandchild holds pipe", shell.getProcess().isAlive());
            // Give worker thread a brief moment to pass waitFor() and enter STDOUT.join().
            Thread.sleep(30);

            shell.killIfExecuting(context, true);

            assertTrue("Os.kill must NEVER be invoked on an already-reaped PID, got: " + RecordingSignals.killedPids,
                RecordingSignals.killedPids.isEmpty());
            assertTrue("Worker must finish once streams are closed", exited.await(5, TimeUnit.SECONDS));
        } finally {
            shell.getProcess().destroyForcibly();
        }
    }

    // --- S16-3: Interruption during AppShell.execute cleans up process/streams, sets ERRNO_CANCELLED & 137, restores interrupt ---

    @Test
    public void synchronousExecuteInterruptionCleansUpRecordsCancelledAndRestoresInterrupt() throws Exception {
        ExecutionCommand command = new ExecutionCommand(3, "/bin/sh",
            new String[]{"-c", "printf 'started\\n'; sleep 30"},
            null, "/", ExecutionCommand.Runner.APP_SHELL.getName(), false);
        CountDownLatch callbackInvoked = new CountDownLatch(1);
        AtomicBoolean interruptRestored = new AtomicBoolean(false);
        AtomicReference<AppShell> shellRef = new AtomicReference<>();

        Context context = contextWithStrings();
        Thread worker = new Thread(() -> {
            AppShell shell = AppShell.execute(context, command,
                completed -> callbackInvoked.countDown(), HOST_ENVIRONMENT, null, true);
            shellRef.set(shell);
            interruptRestored.set(Thread.currentThread().isInterrupted());
        }, "AppShell-Interrupt-Test");

        worker.start();
        // Wait until process has actually started executing.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (command.mPid <= 0 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue("Process should have started", command.mPid > 0);
        worker.interrupt();
        worker.join(5000);

        assertFalse("Worker thread must exit promptly after interruption", worker.isAlive());
        assertTrue("Interrupt flag must be restored on returning thread", interruptRestored.get());
        assertTrue("onAppShellExited must be invoked when mProcessResultOnExit is true",
            callbackInvoked.await(1, TimeUnit.SECONDS));
        assertNotNull(shellRef.get());
        assertFalse("Child process must be terminated on interruption", shellRef.get().getProcess().isAlive());
        assertTrue("Command must be marked failed", command.isStateFailed());
        assertEquals(Errno.ERRNO_CANCELLED.getCode(), command.resultData.getErrCode());
        assertEquals(Integer.valueOf(137), command.resultData.exitCode);
    }

    // --- S16-7: PendingIntent-only background command caps heap retention and preserves exact original length ---

    @Test
    public void pendingIntentOnlyBackgroundCommandCapsHeapAndReportsExactOriginalLength() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        PendingIntent pi = PendingIntent.getBroadcast(app, 7, new Intent("com.termux.TEST_CAPPED_RESULT"),
            PendingIntent.FLAG_MUTABLE);

        // Emit 160,000 'A' chars to stdout and 160,000 'B' chars to stderr (> 100KB UTF-16 budget).
        int emittedCount = 160_000;
        ExecutionCommand command = new ExecutionCommand(7, "/bin/sh",
            new String[]{"-c", "head -c " + emittedCount + " /dev/zero | tr '\\0' 'A'; head -c " + emittedCount + " /dev/zero | tr '\\0' 'B' >&2"},
            null, "/", ExecutionCommand.Runner.APP_SHELL.getName(), false);
        command.backgroundCustomLogLevel = 0;
        ResultConfig cfg = command.resultConfig;
        cfg.resultPendingIntent = pi;
        cfg.resultBundleKey = "result";
        cfg.resultStdoutKey = "stdout";
        cfg.resultStderrKey = "stderr";
        cfg.resultStdoutOriginalLengthKey = "stdout_original_length";
        cfg.resultStderrOriginalLengthKey = "stderr_original_length";
        cfg.resultExitCodeKey = "exitCode";
        cfg.resultErrCodeKey = "err";
        cfg.resultErrmsgKey = "errmsg";

        CountDownLatch exited = new CountDownLatch(1);
        AppShell shell = AppShell.execute(app, command, new AppShell.AppShellClient() {
            @Override public boolean needsOutput() { return false; }
            @Override public void onAppShellExited(AppShell completed) { exited.countDown(); }
        }, HOST_ENVIRONMENT, null, false);
        assertNotNull(shell);
        try {
            assertTrue("Background command must finish", exited.await(10, TimeUnit.SECONDS));
            int maxChars = DataUtils.TRANSACTION_SIZE_LIMIT_IN_BYTES / 2;
            assertTrue("Retained stdout must be capped to <= " + maxChars + ", got " + command.resultData.stdout.length(),
                command.resultData.stdout.length() <= maxChars);
            assertTrue("Retained stderr must be capped to <= " + maxChars + ", got " + command.resultData.stderr.length(),
                command.resultData.stderr.length() <= maxChars);
            assertEquals(Long.valueOf(emittedCount), command.resultData.stdoutOriginalLength);
            assertEquals(Long.valueOf(emittedCount), command.resultData.stderrOriginalLength);

            assertNull(ResultSender.sendCommandResultDataWithPendingIntent(app, "Test", "cap-test", cfg, command.resultData, false));
            ShadowLooper.idleMainLooper();
            List<Intent> broadcasts = Shadows.shadowOf(app).getBroadcastIntents();
            assertFalse("PendingIntent broadcast should have been sent", broadcasts.isEmpty());
            Bundle resultBundle = broadcasts.get(broadcasts.size() - 1).getBundleExtra("result");
            assertNotNull(resultBundle);
            assertEquals(String.valueOf(emittedCount), resultBundle.getString("stdout_original_length"));
            assertEquals(String.valueOf(emittedCount), resultBundle.getString("stderr_original_length"));
            int totalUtf16Bytes = (resultBundle.getString("stdout", "").length() +
                resultBundle.getString("stderr", "").length()) * 2;
            assertTrue("Combined UTF-16 bytes must fit within limit: " + totalUtf16Bytes,
                totalUtf16Bytes <= DataUtils.TRANSACTION_SIZE_LIMIT_IN_BYTES);
        } finally {
            shell.getProcess().destroyForcibly();
        }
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

    // --- S16-12: StreamGobbler preserves exact bytes/terminators without synthetic trailing \n ---

    @Test
    public void stringWriterPreservesExactOutputWithoutSyntheticNewlineOrCrStripping() {
        String[] samples = {
            "",
            "no-trailing-newline",
            "line1\r\nline2\rline3",
            "multi-chunk-" + "x".repeat(20_000) + "-end",
            "utf8-🚀-é-日本語"
        };
        // Verify both logging-disabled and logging-enabled modes preserve exact string output.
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

    // --- S16-13: StreamGobbler concurrency: waitForSuspend EOF, onLine throws -> onStreamClosed, suspend/resume, conditionalJoin ---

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
        assertEquals(Collections.singletonList("first"), new ArrayList<>(lines));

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
            Collections.singletonList("first"), new ArrayList<>(lines));

        gobbler.resumeGobbling();
        assertTrue(secondLineRead.await(5, TimeUnit.SECONDS));
        gobbler.join(5000);
        assertEquals(List.of("first", "second"), lines);
    }

    @SuppressWarnings("deprecation")
    private static Context contextWithStrings() {
        Application app = RuntimeEnvironment.getApplication();
        Resources base = app.getResources();
        Resources stubResources = new Resources(base.getAssets(), base.getDisplayMetrics(), base.getConfiguration()) {
            @NonNull @Override public String getString(int id) {
                return "res#" + id;
            }
            @NonNull @Override public String getString(int id, Object... formatArgs) {
                return "res#" + id + ":" + java.util.Arrays.toString(formatArgs);
            }
        };
        return new ContextWrapper(app) {
            @Override public Resources getResources() {
                return stubResources;
            }
        };
    }

    private static final IShellEnvironment HOST_ENVIRONMENT = new IShellEnvironment() {
        @Override public String getDefaultWorkingDirectoryPath() { return "/"; }
        @Override public String getDefaultBinPath() { return "/bin"; }
        @Override public String[] setupShellCommandArguments(String executable, String[] arguments) {
            return ShellUtils.setupShellCommandArguments(executable, arguments);
        }
        @Override public HashMap<String, String> setupShellCommandEnvironment(
            Context context, ExecutionCommand command) {
            return new HashMap<>();
        }
    };

    private static final class StubProcess extends Process {
        private final boolean throwOnPid;
        private final long pidValue;
        final AtomicBoolean destroyedForcibly = new AtomicBoolean(false);

        StubProcess(boolean throwOnPid, long pidValue) {
            this.throwOnPid = throwOnPid;
            this.pidValue = pidValue;
        }

        @Override public long pid() {
            if (throwOnPid) throw new UnsupportedOperationException("no pid");
            return pidValue;
        }
        @Override public boolean isAlive() { return !destroyedForcibly.get(); }
        @Override public Process destroyForcibly() { destroyedForcibly.set(true); return this; }
        @Override public OutputStream getOutputStream() { return OutputStream.nullOutputStream(); }
        @Override public InputStream getInputStream() { return InputStream.nullInputStream(); }
        @Override public InputStream getErrorStream() { return InputStream.nullInputStream(); }
        @Override public int waitFor() { return 0; }
        @Override public int exitValue() { return 0; }
        @Override public void destroy() { destroyedForcibly.set(true); }
    }

    @Implements(Os.class)
    public static class RecordingSignals {
        static final List<Integer> killedPids = new CopyOnWriteArrayList<>();

        static void reset() {
            killedPids.clear();
        }

        @Implementation
        protected static void kill(int pid, int signal) {
            killedPids.add(pid);
        }
    }
}
