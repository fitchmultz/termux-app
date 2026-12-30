package com.termux.shared.shell;

import android.app.Application;
import android.app.PendingIntent;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.res.Resources;
import android.os.Bundle;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import androidx.annotation.NonNull;

import com.termux.shared.data.DataUtils;
import com.termux.shared.errors.Errno;
import com.termux.shared.logger.Logger;
import com.termux.shared.shell.command.ExecutionCommand;
import com.termux.shared.shell.command.environment.IShellEnvironment;
import com.termux.shared.shell.command.result.ResultConfig;
import com.termux.shared.shell.command.result.ResultSender;
import com.termux.shared.shell.command.runner.app.AppShell;
import com.termux.shared.termux.plugins.TermuxPluginUtils;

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
import org.robolectric.shadows.ShadowLog;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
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

    @Test
    public void alreadyFailedCommandStillKillsAndClosesItsLiveProcess() throws Exception {
        AtomicInteger closes = new AtomicInteger();
        InputStream pipe = new ByteArrayInputStream(new byte[0]) {
            @Override public void close() { closes.incrementAndGet(); }
        };
        StubProcess process = new StubProcess(false, 4242) {
            @Override public InputStream getInputStream() { return pipe; }
            @Override public InputStream getErrorStream() { return pipe; }
        };
        ExecutionCommand command = shellCommand("true");
        command.setState(ExecutionCommand.ExecutionState.EXECUTING);
        command.setStateFailed(Errno.ERRNO_CANCELLED.getCode(), "earlier failure");

        createAppShell(process, command, null).killIfExecuting(contextWithStrings(), true);

        assertTrue(process.destroyedForcibly.get());
        assertEquals(2, closes.get());
        assertEquals(Errno.ERRNO_CANCELLED.getCode(), command.resultData.getErrCode());
    }

    @Test
    public void abnormalExitPublishesSnapshotEvenIfReaderOutlivesJoinTimeout() throws Exception {
        var readerBlocked = new CountDownLatch(1);
        var releaseReader = new CompletableFuture<Void>();
        var consumedLateOutput = new CountDownLatch(1);
        InputStream slowPipe = new InputStream() {
            private int reads;

            @Override public int read() { throw new AssertionError("Expected bulk pipe reads"); }
            @Override public int read(byte[] bytes, int offset, int length) {
                String output;
                switch (reads++) {
                    case 0 -> output = "first\n";
                    case 1 -> {
                        readerBlocked.countDown();
                        releaseReader.join();
                        output = "late\n";
                    }
                    default -> {
                        consumedLateOutput.countDown();
                        return -1;
                    }
                }
                byte[] utf8 = output.getBytes(StandardCharsets.UTF_8);
                System.arraycopy(utf8, 0, bytes, offset, utf8.length);
                return utf8.length;
            }
        };
        StubProcess process = new StubProcess(false, 4242) {
            @Override public InputStream getInputStream() { return slowPipe; }
            @Override public int waitFor() throws InterruptedException {
                assertTrue(readerBlocked.await(5, TimeUnit.SECONDS));
                throw new InterruptedException("worker cancelled");
            }
        };
        ExecutionCommand command = shellCommand("true");
        command.setState(ExecutionCommand.ExecutionState.EXECUTING);
        command.backgroundCustomLogLevel = 0;
        AtomicReference<String> delivered = new AtomicReference<>();
        AppShell shell = createAppShell(process, command,
            completed -> delivered.set(completed.getExecutionCommand().resultData.stdout.toString()));

        try {
            executeInner(shell, true);
            assertTrue(Thread.interrupted());
            assertEquals("first\n", delivered.get());
            assertEquals(1, consumedLateOutput.getCount());
        } finally {
            releaseReader.complete(null);
        }

        assertTrue(consumedLateOutput.await(5, TimeUnit.SECONDS));
        assertEquals("first\n", command.resultData.stdout.toString());
        assertEquals(Errno.ERRNO_CANCELLED.getCode(), command.resultData.getErrCode());
    }

    @Test
    public void rejectsNullArgumentBeforeExecutionAndHandlesExecArgumentException() {
        Context context = contextWithStrings();
        String[] bad = {"good", null};
        assertThrows(IllegalArgumentException.class, () -> ShellUtils.setupShellCommandArguments("/bin/sh", bad));
        ExecutionCommand invalidInput = shellCommand("true");
        invalidInput.arguments = bad;
        assertNull(AppShell.execute(context, invalidInput, null, HOST_ENVIRONMENT, null, true));
        assertTrue(invalidInput.isStateFailed());
        assertTrue(invalidInput.toString().contains("good"));
        assertFalse(invalidInput.claimResultDelivery());

        // A shell environment can also build an invalid argv even when the caller's input is valid.
        ExecutionCommand invalidArgv = shellCommand("true");
        assertNull(AppShell.execute(context, invalidArgv, null, new HostEnvironment() {
            @Override public String[] setupShellCommandArguments(String executable, String[] arguments) {
                return new String[]{executable, null};
            }
        }, null, true));
        assertTrue(invalidArgv.isStateFailed());
        assertFalse(invalidArgv.claimResultDelivery());
    }

    @Test
    public void childClosingStdinEarlyKeepsSuccessfulOutputAndExitCode() {
        ExecutionCommand command = shellCommand("exec head -n 1");
        command.stdin = "first line\n" + "discarded".repeat(250_000);

        assertNotNull(AppShell.execute(contextWithStrings(), command, null, HOST_ENVIRONMENT, null, true));

        assertTrue(command.isSuccessful());
        assertEquals(Integer.valueOf(0), command.resultData.exitCode);
        assertEquals("first line\n", command.resultData.stdout.toString());
    }

    @Test
    public void recognisesEarlyStdinClosureFromMessagesAndErrnoCause() throws Exception {
        for (IOException closed : List.of(
            new IOException("ePiPe"), new IOException("bRoKeN pIpE"), new IOException("STREAM CLOSED"),
            new IOException("write failed", new ErrnoException("write", OsConstants.EPIPE)))) {
            StubProcess process = new StubProcess(false, 4242) {
                @Override public OutputStream getOutputStream() {
                    return new OutputStream() {
                        @Override public void write(int value) throws IOException { throw closed; }
                    };
                }
            };
            ExecutionCommand command = shellCommand("true");
            command.stdin = "input";
            command.setState(ExecutionCommand.ExecutionState.EXECUTING);

            executeInner(createAppShell(process, command, null), true);

            assertTrue(closed.toString(), command.isSuccessful());
            assertEquals(Integer.valueOf(0), command.resultData.exitCode);
        }
    }

    @Test
    public void verboseLifecycleOnlyCommandLogsBoundedLineWithoutCapturingOutput() throws Exception {
        Logger.setLogLevel(null, Logger.LOG_LEVEL_VERBOSE);
        ExecutionCommand command = shellCommand("head -c 65536 /dev/zero | tr '\\0' 'Z'");
        command.resultConfig.resultDirectoryPath = "";
        var exited = new CountDownLatch(1);
        AppShell shell = AppShell.execute(contextWithStrings(), command, new AppShell.AppShellClient() {
            @Override public boolean needsOutput() { return false; }
            @Override public void onAppShellExited(AppShell completed) { exited.countDown(); }
        }, HOST_ENVIRONMENT, null, false);
        assertNotNull(shell);

        assertTrue(exited.await(5, TimeUnit.SECONDS));
        assertEquals(0, command.resultData.stdout.length());
        assertEquals(0, command.resultData.stderr.length());
        assertEquals(Integer.valueOf(0), command.resultData.exitCode);
        var messages = ShadowLog.getLogsForTag(Logger.getDefaultLogTag() + "Command").stream()
            .map(item -> item.msg)
            .filter(message -> message.startsWith("[" + command.mPid + "-stdout] "))
            .toList();
        assertEquals(List.of("[" + command.mPid + "-stdout] " + "Z".repeat(4096)), messages);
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

    @Test
    public void cancellationAfterReapingClosesInheritedPipesAndReleasesWorker() throws Exception {
        // The host JDK may drain pipes on reaping. Model a grandchild holding them open until close.
        var reading = new CountDownLatch(2);
        class InheritedPipe extends InputStream {
            final CompletableFuture<Void> closed = new CompletableFuture<>();

            @Override public int read() {
                reading.countDown();
                closed.join();
                return -1;
            }

            @Override public void close() { closed.complete(null); }
        }
        var stdout = new InheritedPipe();
        var stderr = new InheritedPipe();
        var process = new StubProcess(false, 4242) {
            @Override public boolean isAlive() { return false; }
            @Override public InputStream getInputStream() { return stdout; }
            @Override public InputStream getErrorStream() { return stderr; }
            @Override public void destroy() {}
        };
        var command = shellCommand("true");
        command.setState(ExecutionCommand.ExecutionState.EXECUTING);
        var callback = new CountDownLatch(1);
        var shell = createAppShell(process, command, completed -> callback.countDown());
        var reaped = AppShell.class.getDeclaredField("mProcessReaped");
        reaped.setAccessible(true);
        var execution = new FutureTask<Void>(() -> {
            executeInner(shell, true);
            return null;
        });
        var worker = new Thread(execution, "AppShell-inherited-pipes");
        worker.start();

        try {
            assertTrue("Both inherited pipes must be held open", reading.await(5, TimeUnit.SECONDS));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (true) {
                synchronized (shell) {
                    if (reaped.getBoolean(shell)) break;
                }
                assertTrue("AppShell must reap its direct child", System.nanoTime() < deadline);
                TimeUnit.MILLISECONDS.sleep(1);
            }
            assertFalse(execution.isDone());

            shell.killIfExecuting(contextWithStrings(), true);

            assertTrue("Cancellation must explicitly close stdout", stdout.closed.isDone());
            assertTrue("Cancellation must explicitly close stderr", stderr.closed.isDone());
            execution.get(5, TimeUnit.SECONDS);
            assertEquals(0, callback.getCount());
            assertTrue(command.isStateFailed());
            assertEquals(Integer.valueOf(137), command.resultData.exitCode);
            assertFalse(process.destroyedForcibly.get());
            assertTrue(RecordingSignals.killedPids.isEmpty());
        } finally {
            stdout.close();
            stderr.close();
            worker.join(5000);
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
    public void pendingIntentOnlyPluginCommandCapturesCappedOutputBeforeBundleKeyIsSet() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        PendingIntent pi = PendingIntent.getBroadcast(app, 7, new Intent("com.termux.TEST_CAPPED_RESULT"),
            PendingIntent.FLAG_MUTABLE);

        // Emit 160,000 'A' chars to stdout and 160,000 'B' chars to stderr (> 100KB UTF-16 budget).
        int emittedCount = 160_000;
        ExecutionCommand command = new ExecutionCommand(7, "/bin/sh",
            new String[]{"-c", "head -c " + emittedCount + " /dev/zero | tr '\\0' 'A'; head -c " + emittedCount + " /dev/zero | tr '\\0' 'B' >&2"},
            null, "/", ExecutionCommand.Runner.APP_SHELL.getName(), false);
        command.backgroundCustomLogLevel = 0;
        command.isPluginExecutionCommand = true;
        ResultConfig cfg = command.resultConfig;
        cfg.resultDirectoryPath = "";
        cfg.resultPendingIntent = pi;
        assertNull(cfg.resultBundleKey);
        assertTrue(cfg.isCommandWithPendingResult());
        assertTrue(command.isPluginExecutionCommandWithPendingResult());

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
            assertEquals("A".repeat(maxChars), command.resultData.stdout.toString());
            assertEquals("B".repeat(maxChars), command.resultData.stderr.toString());

            TermuxPluginUtils.setPluginResultPendingIntentVariables(command);
            assertNull(ResultSender.sendCommandResultDataWithPendingIntent(app, "Test", "cap-test", cfg, command.resultData, false));
            ShadowLooper.idleMainLooper();
            List<Intent> broadcasts = Shadows.shadowOf(app).getBroadcastIntents();
            assertFalse("PendingIntent broadcast should have been sent", broadcasts.isEmpty());
            Bundle resultBundle = broadcasts.get(broadcasts.size() - 1).getBundleExtra(cfg.resultBundleKey);
            assertNotNull(resultBundle);
            assertEquals(String.valueOf(emittedCount), resultBundle.getString(cfg.resultStdoutOriginalLengthKey));
            assertEquals(String.valueOf(emittedCount), resultBundle.getString(cfg.resultStderrOriginalLengthKey));
            int totalUtf16Bytes = (resultBundle.getString(cfg.resultStdoutKey, "").length() +
                resultBundle.getString(cfg.resultStderrKey, "").length()) * 2;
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

    private static Context contextWithStrings() {
        Application app = RuntimeEnvironment.getApplication();
        Resources base = app.getResources();
        // A Resources subclass supplies strings without loading app resources.
        @SuppressWarnings("deprecation")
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

    private static ExecutionCommand shellCommand(String script) {
        return new ExecutionCommand(42, "/bin/sh", new String[]{"-c", script}, null, "/",
            ExecutionCommand.Runner.APP_SHELL.getName(), false);
    }

    private static AppShell createAppShell(Process process, ExecutionCommand command,
                                           AppShell.AppShellClient client) throws Exception {
        var constructor = AppShell.class.getDeclaredConstructor(Process.class, ExecutionCommand.class, AppShell.AppShellClient.class);
        constructor.setAccessible(true);
        return constructor.newInstance(process, command, client);
    }

    private static void executeInner(AppShell shell, boolean capture) throws Exception {
        var method = AppShell.class.getDeclaredMethod("executeInner", Context.class, boolean.class, int.class);
        method.setAccessible(true);
        method.invoke(shell, contextWithStrings(), capture, 0);
    }

    private static final IShellEnvironment HOST_ENVIRONMENT = new HostEnvironment();

    private static class HostEnvironment implements IShellEnvironment {
        @Override public String getDefaultWorkingDirectoryPath() { return "/"; }
        @Override public String getDefaultBinPath() { return "/bin"; }
        @Override public String[] setupShellCommandArguments(String executable, String[] arguments) {
            return ShellUtils.setupShellCommandArguments(executable, arguments);
        }
        @Override public HashMap<String, String> setupShellCommandEnvironment(
            Context context, ExecutionCommand command) {
            return new HashMap<>();
        }
    }

    private static class StubProcess extends Process {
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
        @Override public int waitFor() throws InterruptedException { return 0; }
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
