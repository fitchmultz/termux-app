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
import org.robolectric.shadows.ShadowLog;
import org.robolectric.shadows.ShadowLooper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = {
    AppShellTest.RecordingSignals.class
})
public class AppShellTest {

    private int savedLogLevel;

    @Before
    public void setUp() {
        savedLogLevel = Logger.getLogLevel();
        Logger.setLogLevel(null, Logger.LOG_LEVEL_NORMAL);
        RecordingSignals.reset();
        ShadowLog.clear();
    }

    @After
    public void tearDown() {
        Logger.setLogLevel(null, savedLogLevel);
        RecordingSignals.reset();
        ShadowLog.clear();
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
        try {
            assertTrue(exited.await(5, TimeUnit.SECONDS));
            assertEquals(0, command.resultData.stdout.length());
            assertEquals(0, command.resultData.stderr.length());
            assertEquals(Integer.valueOf(0), command.resultData.exitCode);
            var messages = ShadowLog.getLogsForTag(Logger.getDefaultLogTag() + "Command").stream()
                .map(item -> item.msg)
                .filter(message -> message.startsWith("[" + command.mPid + "-stdout] "))
                .toList();
            assertEquals(List.of("[" + command.mPid + "-stdout] " + "Z".repeat(4096)), messages);
        } finally {
            shell.getProcess().destroyForcibly();
        }
    }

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
        for (long invalidPid : new long[]{Long.MAX_VALUE, 0L, -1L}) {
            assertEquals("Expected -1 for invalid pid " + invalidPid,
                -1, ShellUtils.getPid(new StubProcess(false, invalidPid)));
        }
        assertEquals(4242, ShellUtils.getPid(new StubProcess(false, 4242L)));
    }

    @Test
    public void appShellKillUsesDestroyForciblyWithoutRawOsKillAndRespectsReapedState() throws Exception {
        StubProcess fakeProcess = new StubProcess(false, 4242L);
        ExecutionCommand cmd = shellCommand("true");
        AppShell shell = createAppShell(fakeProcess, cmd, null);

        shell.kill();

        assertTrue("AppShell.kill() must never invoke raw Os.kill", RecordingSignals.killedPids.isEmpty());
        assertTrue("AppShell.kill() must use Process.destroyForcibly()", fakeProcess.destroyedForcibly.get());

        // Once mProcessReaped is true, kill() must not touch the process again.
        StubProcess reapedProcess = new StubProcess(false, 4243L);
        AppShell reapedShell = createAppShell(reapedProcess, cmd, null);
        var reapedField = AppShell.class.getDeclaredField("mProcessReaped");
        reapedField.setAccessible(true);
        reapedField.setBoolean(reapedShell, true);
        reapedShell.kill();

        assertTrue("Os.kill must not be called for reaped process", RecordingSignals.killedPids.isEmpty());
        assertFalse("destroyForcibly() must not be called after mProcessReaped is true",
            reapedProcess.destroyedForcibly.get());
    }

    @Test
    public void killIfExecutingAfterChildReapedNeverSignalsRecycledPid() throws Exception {
        // Direct child exits immediately after spawning a grandchild that writes periodically to stdout
        // so it dies immediately on SIGPIPE once AppShell closes stdout (no stray background process).
        ExecutionCommand command = shellCommand("(while printf 'x'; do sleep 0.05; done) & printf 'ready\\n'");
        CountDownLatch exited = new CountDownLatch(1);
        Context context = contextWithStrings();
        AppShell shell = AppShell.execute(context, command,
            completed -> exited.countDown(), HOST_ENVIRONMENT, null, false);
        assertNotNull(shell);
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (shell.getProcess().isAlive() && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertFalse("Direct child should have exited while grandchild holds pipe", shell.getProcess().isAlive());
            Thread.sleep(30);

            shell.killIfExecuting(context, true);

            assertTrue("Os.kill must NEVER be invoked on an already-reaped PID, got: " + RecordingSignals.killedPids,
                RecordingSignals.killedPids.isEmpty());
            assertTrue("Worker must finish once streams are closed", exited.await(5, TimeUnit.SECONDS));
        } finally {
            shell.killIfExecuting(context, false);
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

    @Test
    public void synchronousExecuteInterruptionCleansUpRecordsCancelledAndRestoresInterrupt() throws Exception {
        ExecutionCommand command = shellCommand("printf 'started\\n'; exec sleep 30");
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
        try {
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
        } finally {
            AppShell started = shellRef.get();
            if (started != null) started.getProcess().destroyForcibly();
        }
    }

    @Test
    public void pendingIntentOnlyPluginCommandCapturesCappedOutputBeforeBundleKeyIsSet() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        PendingIntent pi = PendingIntent.getBroadcast(app, 7, new Intent("com.termux.TEST_CAPPED_RESULT"),
            PendingIntent.FLAG_MUTABLE);

        // Emit 160,000 'A' chars to stdout and 160,000 'B' chars to stderr (> 100KB UTF-16 budget).
        int emittedCount = 160_000;
        ExecutionCommand command = shellCommand(
            "head -c " + emittedCount + " /dev/zero | tr '\\0' 'A'; head -c " + emittedCount + " /dev/zero | tr '\\0' 'B' >&2");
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
            Bundle resultBundle = broadcasts.getLast().getBundleExtra(cfg.resultBundleKey);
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
