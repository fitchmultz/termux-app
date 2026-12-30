package com.termux.app;

import android.app.Application;
import android.app.PendingIntent;
import android.content.Intent;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Looper;
import android.os.PowerManager;

import com.termux.app.event.SystemEventReceiver;
import com.termux.shared.data.IntentUtils;
import com.termux.shared.file.FileUtils;
import com.termux.shared.logger.Logger;
import com.termux.shared.shell.command.ExecutionCommand;
import com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_SERVICE;
import com.termux.shared.termux.settings.properties.TermuxAppSharedProperties;
import com.termux.shared.termux.shell.TermuxShellManager;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;
import com.termux.terminal.TerminalSession;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class)
public class TermuxServicePendingTest {
    private TermuxService service;
    private TermuxShellManager manager;

    @Before public void setUp() {
        service = Robolectric.buildService(TermuxService.class).get();
        manager = new TermuxShellManager(service);
        ReflectionHelpers.setField(service, "mShellManager", manager);
        ReflectionHelpers.setField(service, "mProperties", TermuxAppSharedProperties.init(service));
    }

    private PendingIntent resultIntent() {
        return PendingIntent.getBroadcast(service, 1, new Intent("test.pending.result"), 0);
    }

    private int results() {
        return Shadows.shadowOf(service.getApplication()).getBroadcastIntents().size();
    }

    private Intent request(ExecutionCommand.Runner runner) {
        return new Intent(TERMUX_SERVICE.ACTION_SERVICE_EXECUTE)
            .putExtra(TERMUX_SERVICE.EXTRA_RUNNER, runner.getName())
            .putExtra(TERMUX_SERVICE.EXTRA_PENDING_INTENT, resultIntent());
    }

    private void execute(Intent intent) {
        ReflectionHelpers.callInstanceMethod(service, "actionServiceExecute", ClassParameter.from(Intent.class, intent));
    }

    private void shutdown() {
        ReflectionHelpers.callInstanceMethod(service, "killAllTermuxExecutionCommands");
    }

    @Implements(value = FileUtils.class, isInAndroidSdk = false)
    public static class CleanupThread {
        static CompletableFuture<Thread> worker = new CompletableFuture<>();
        static CompletableFuture<BooleanSupplier> cancelled = new CompletableFuture<>();

        @Implementation protected static void deleteDirectoryContentsBefore(Path root, Instant cutoff, BooleanSupplier cancel) {
            worker.complete(Thread.currentThread());
            cancelled.complete(cancel);
        }
    }

    @Test @Config(shadows = CleanupThread.class)
    public void destroyWalksTemporaryFilesOffTheServiceThread() throws Exception {
        CleanupThread.worker = new CompletableFuture<>();
        CleanupThread.cancelled = new CompletableFuture<>();
        SystemEventReceiver.registerPackageUpdateEvents(service);
        service.onDestroy();
        assertNotSame(Thread.currentThread(), CleanupThread.worker.get(3, TimeUnit.SECONDS));
        BooleanSupplier cancel = CleanupThread.cancelled.get(3, TimeUnit.SECONDS);
        assertFalse(cancel.getAsBoolean());
        TermuxShellManager.init(service);
        Robolectric.buildService(TermuxService.class).create();
        assertTrue(cancel.getAsBoolean());
    }

    @Test public void newSessionRestoresForegroundAfterBoundServiceStopsItself() {
        service.onStartCommand(new Intent(), 0, 1);
        service.onBind(new Intent());
        TermuxSession first = service.createTermuxSession(null, null, null, "/", true, "first");
        service.requestSessionRemoval(first.getTerminalSession());
        assertTrue(Shadows.shadowOf(service).isStoppedBySelf());
        assertTrue(Shadows.shadowOf(service).isForegroundStopped());
        assertNull(Shadows.shadowOf(service).peekNextStartedService());

        assertNotNull(service.createTermuxSession(null, null, null, "/", true, "second"));
        assertFalse(Shadows.shadowOf(service).isForegroundStopped());
        service.onUnbind(new Intent());
        Intent restart = Shadows.shadowOf(service).peekNextStartedService();
        assertNotNull(restart);
        assertEquals(TermuxService.class.getName(), restart.getComponent().getClassName());
        service.onStartCommand(restart, 0, 2);
        assertEquals(1, Shadows.shadowOf(service).getAllStartedServices().size());
        assertFalse(Shadows.shadowOf(service).isForegroundStopped());
        assertFalse(service.wantsToStop());
        assertEquals("1 session", Shadows.shadowOf(service).getLastForegroundNotification()
            .extras.getCharSequence(android.app.Notification.EXTRA_TEXT));
        assertTrue(service.stopService(new Intent(service, TermuxService.class)));
    }

    @Test @Config(shadows = CleanupThread.class)
    public void latePluginExitCannotRestoreForegroundAfterDestruction() {
        SystemEventReceiver.registerPackageUpdateEvents(service);
        service.onStartCommand(new Intent(), 0, 1);
        for (int i = 0; i < 2; i++) {
            TermuxSession plugin = service.createTermuxSession(null, null, null, "/", true, "plugin");
            plugin.getExecutionCommand().isPluginExecutionCommand = true;
            plugin.getExecutionCommand().resultConfig.resultPendingIntent = resultIntent();
            ReflectionHelpers.setField(plugin.getTerminalSession(), "mShellState", TerminalSession.ShellState.STARTING);
        }
        service.onDestroy();
        assertEquals(2, manager.mTermuxSessions.size());
        TerminalSession first = manager.mTermuxSessions.get(0).getTerminalSession();
        ReflectionHelpers.setField(first, "mShellState", TerminalSession.ShellState.EXITED);
        service.onTerminalSessionFinished(first);
        assertEquals(1, manager.mTermuxSessions.size());
        assertTrue(Shadows.shadowOf(service).isForegroundStopped());
    }

    @Test public void rejectedAndCancelledFileResultsDrainInOrderBeforeExplicitExit() throws Exception {
        service.onStartCommand(new Intent(), 0, 1);
        Path file = service.getCacheDir().toPath().resolve("result.txt");
        Files.writeString(file, "previous");
        Executor writer = ReflectionHelpers.getStaticField(TermuxServiceResults.class, "RESULT_WRITER");
        CompletableFuture<Void> release = new CompletableFuture<>();
        writer.execute(release::join);
        try {
            Intent request = request(ExecutionCommand.Runner.APP_SHELL)
                .putExtra(TERMUX_SERVICE.EXTRA_RESULT_DIRECTORY, service.getCacheDir().getAbsolutePath())
                .putExtra(TERMUX_SERVICE.EXTRA_RESULT_SINGLE_FILE, true)
                .putExtra(TERMUX_SERVICE.EXTRA_RESULT_FILE_BASENAME, "result.txt")
                .putExtra(TERMUX_SERVICE.EXTRA_RESULT_FILE_ERROR_FORMAT, "rejected");
            execute(request.putExtra(TERMUX_SERVICE.EXTRA_SHELL_CREATE_MODE, "invalid"));
            execute(request.putExtra(TERMUX_SERVICE.EXTRA_SHELL_CREATE_MODE,
                ExecutionCommand.ShellCreateMode.NO_SHELL_WITH_NAME.getMode()));
            execute(request.putExtra(TERMUX_SERVICE.EXTRA_RUNNER, "invalid"));
            ExecutionCommand pending = new ExecutionCommand(42);
            pending.isPluginExecutionCommand = true;
            pending.resultConfig.resultDirectoryPath = service.getCacheDir().getAbsolutePath();
            pending.resultConfig.resultSingleFile = true;
            pending.resultConfig.resultFileBasename = "result.txt";
            pending.resultConfig.resultFileErrorFormat = "cancelled";
            manager.trackPending(pending);
            service.onStartCommand(new Intent(TERMUX_SERVICE.ACTION_STOP_SERVICE), 0, 2);
            assertEquals(4, results(service).pendingFileResults());
            assertEquals(0, results());
            assertEquals("previous", Files.readString(file));
            assertFalse(Shadows.shadowOf(service).isStoppedBySelf());
            assertFalse(Shadows.shadowOf(service).isForegroundStopped());
        } finally {
            release.complete(null);
            CompletableFuture.runAsync(() -> {}, writer).get(5, TimeUnit.SECONDS);
        }
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        assertEquals(3, results());
        assertEquals("cancelled", Files.readString(file));
        assertTrue(Shadows.shadowOf(service).isForegroundStopped());
        assertTrue(Shadows.shadowOf(service).isStoppedBySelf());
    }

    @Test public void rejectedCreateModesRetireBothRunnersBeforeShutdown() {
        for (ExecutionCommand.Runner runner : ExecutionCommand.Runner.values()) {
            assertRejectedCreateModeRetiresBeforeShutdown(runner, "invalid");
        }
        assertRejectedCreateModeRetiresBeforeShutdown(ExecutionCommand.Runner.TERMINAL_SESSION,
            ExecutionCommand.ShellCreateMode.NO_SHELL_WITH_NAME.getMode());
    }

    private void assertRejectedCreateModeRetiresBeforeShutdown(ExecutionCommand.Runner runner, String mode) {
        String scenario = runner + " create mode " + mode;
        int before = results();
        execute(request(runner).putExtra(TERMUX_SERVICE.EXTRA_SHELL_CREATE_MODE, mode));
        assertTrue(scenario, manager.mPendingPluginExecutionCommands.isEmpty());
        assertEquals(scenario, before + 1, results());
        shutdown();
        assertEquals(scenario, before + 1, results());
    }

    @Test public void failedBackgroundStartIsNotCancelledAgain() {
        Intent intent = request(ExecutionCommand.Runner.APP_SHELL);
        intent.setData(Uri.parse("file:///missing-test-command"));
        execute(intent);
        assertTrue(manager.mTermuxTasks.isEmpty());
        assertTrue(manager.mPendingPluginExecutionCommands.isEmpty());
        int delivered = results();
        assertEquals(1, delivered);
        shutdown();
        assertEquals(delivered, results());
    }

    @Test public void namedSessionReuseRetiresOnlyTheNewRequest() throws Exception {
        ExecutionCommand original = new ExecutionCommand(100);
        original.shellName = "existing";
        TerminalSession terminal = new TerminalSession("/unused", "/", new String[0], new String[0], 100,
            service.getTermuxTerminalSessionClient());
        Constructor<TermuxSession> constructor = TermuxSession.class.getDeclaredConstructor(
            TerminalSession.class, ExecutionCommand.class, TermuxSession.TermuxSessionClient.class, boolean.class);
        constructor.setAccessible(true);
        TermuxSession existing = constructor.newInstance(terminal, original, service, false);
        manager.trackSession(existing);
        execute(request(ExecutionCommand.Runner.TERMINAL_SESSION)
            .putExtra(TERMUX_SERVICE.EXTRA_SHELL_NAME, "existing")
            .putExtra(TERMUX_SERVICE.EXTRA_SHELL_CREATE_MODE, ExecutionCommand.ShellCreateMode.NO_SHELL_WITH_NAME.getMode())
            .putExtra(TERMUX_SERVICE.EXTRA_SESSION_ACTION, Integer.toString(
                TERMUX_SERVICE.VALUE_EXTRA_SESSION_ACTION_KEEP_CURRENT_SESSION_AND_DONT_OPEN_ACTIVITY)));
        assertTrue(manager.mPendingPluginExecutionCommands.isEmpty());
        assertEquals(1, manager.mTermuxSessions.size());
        assertSame(existing, manager.mTermuxSessions.get(0));
        assertSame(original, existing.getExecutionCommand());
        manager.untrackSession(existing);
        shutdown();
        assertEquals(0, results());
    }

    @Test public void shutdownDrainsPendingOnceIncludingRequestsWithoutResults() {
        ExecutionCommand pending = new ExecutionCommand(1);
        pending.isPluginExecutionCommand = true;
        pending.resultConfig.resultPendingIntent = resultIntent();
        manager.trackPending(pending);
        manager.trackPending(new ExecutionCommand(2));
        shutdown();
        assertTrue(manager.mPendingPluginExecutionCommands.isEmpty());
        assertEquals(1, results());
        shutdown();
        assertTrue(manager.mPendingPluginExecutionCommands.isEmpty());
        assertEquals(1, results());
    }

    @Test public void noOpAndRejectedStartsStopOrphanForegroundService() {
        Intent[] starts = {
            new Intent(TERMUX_SERVICE.ACTION_WAKE_UNLOCK),
            request(ExecutionCommand.Runner.APP_SHELL).setData(Uri.parse("file:///missing-boot-script")),
            new Intent(TERMUX_SERVICE.ACTION_SERVICE_EXECUTE)
                .putExtra(TERMUX_SERVICE.EXTRA_RUNNER, "invalid-runner"),
            new Intent("com.termux.ACTION_UNKNOWN_TEST")
        };
        for (int i = 0; i < starts.length; i++) {
            // Each start must stop its own service, with no stop flags carried from the previous case.
            if (i != 0) setUp();
            Intent start = starts[i];
            String scenario = start.toString();
            service.onStartCommand(start, 0, 1);
            var shadow = Shadows.shadowOf(service);
            assertTrue(scenario, manager.mTermuxTasks.isEmpty());
            assertTrue(scenario, shadow.isForegroundStopped());
            assertTrue(scenario, shadow.isStoppedBySelf());
            assertTrue(scenario, service.wantsToStop());
        }
    }

    @Test public void noOpWakeUnlockKeepsForegroundWhenSessionActive() {
        service.onStartCommand(new Intent(), 0, 1);
        assertNotNull(service.createTermuxSession(null, null, null, "/", true, "active"));
        service.onStartCommand(new Intent(TERMUX_SERVICE.ACTION_WAKE_UNLOCK), 0, 2);
        assertFalse(Shadows.shadowOf(service).isForegroundStopped());
        assertFalse(Shadows.shadowOf(service).isStoppedBySelf());
        assertFalse(service.wantsToStop());
    }

    @Test public void activityStartupKeepsEmptyBootstrapBoundButLastUnbindStopsIt() {
        Intent start = new Intent().putExtra(TermuxService.EXTRA_ACTIVITY_START, true);
        service.onStartCommand(start, 0, 1);
        var main = Shadows.shadowOf(Looper.getMainLooper());
        var shadow = Shadows.shadowOf(service);
        main.idle();
        assertFalse(shadow.isStoppedBySelf()); // Start arrives before Activity's bind.
        service.onBind(start);
        service.onStartCommand(null, 0, 2);
        service.onStartCommand(new Intent(TermuxService.ACTION_RECONCILE_IDLE), 0, 3);
        main.idle();
        assertFalse(shadow.isForegroundStopped());
        service.onUnbind(start);
        assertTrue(shadow.isForegroundStopped());
        assertTrue(shadow.isStoppedBySelf());
    }

    @Test public void anUnboundNullActionStartRetiresAnEmptyForegroundService() {
        service.onStartCommand(new Intent(), 0, 1);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertTrue(Shadows.shadowOf(service).isForegroundStopped());
        assertTrue(Shadows.shadowOf(service).isStoppedBySelf());
    }

    @Test public void notificationExitReleasesBothLocksBeforeTheActivityUnbinds() throws Exception {
        service.onBind(new Intent());
        var power = service.getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "test");
        var wifi = service.getSystemService(WifiManager.class).createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "test");
        power.acquire();
        wifi.acquire();
        Class<?> type = Class.forName(TermuxService.class.getName() + "$WakeLocks");
        ReflectionHelpers.setField(service, "mWakeLocks", ReflectionHelpers.callConstructor(type,
            ClassParameter.from(PowerManager.WakeLock.class, power), ClassParameter.from(WifiManager.WifiLock.class, wifi)));
        try {
            service.onStartCommand(new Intent(TERMUX_SERVICE.ACTION_STOP_SERVICE), 0, 1);
            assertFalse(power.isHeld());
            assertFalse(wifi.isHeld());
            assertTrue((boolean) ReflectionHelpers.getField(service, "mActivityBound"));
        } finally {
            if (power.isHeld()) power.release();
            if (wifi.isHeld()) wifi.release();
        }
    }

    @Test public void aNewStartOrSessionClearsExitWhileFileResultsAreDraining() throws Exception {
        service.onBind(new Intent());
        var release = new CompletableFuture<Void>();
        ExecutionCommand command = new ExecutionCommand(100);
        command.resultConfig.resultDirectoryPath = service.getCacheDir().getAbsolutePath();
        injectDelivery(command, release::join);
        try {
            Intent exit = new Intent(TERMUX_SERVICE.ACTION_STOP_SERVICE);
            service.onStartCommand(exit, 0, 1);
            assertTrue(service.wantsToStop());
            service.onStartCommand(new Intent(), 0, 2);
            assertFalse(service.wantsToStop());
            service.onStartCommand(exit, 0, 3);
            assertTrue(service.wantsToStop());
            assertNotNull(service.createTermuxSession(null, null, null, "/", true, "restart"));
            assertFalse(service.wantsToStop());
        } finally {
            release.complete(null);
            drainResultWriter();
        }
        assertFalse(Shadows.shadowOf(service).isForegroundStopped());
    }

    @Implements(value = IntentUtils.class, isInAndroidSdk = false)
    public static class IntentSerialization {
        static int calls;
        @Implementation protected static String getIntentString(Intent intent) {
            calls++;
            return intent.toString();
        }
    }

    @Test @Config(shadows = IntentSerialization.class)
    public void startLoggingSerializesIntentOnlyAtVerboseLevel() {
        int previous = Logger.getLogLevel();
        try {
            Intent start = new Intent().putExtra(TERMUX_SERVICE.EXTRA_ARGUMENTS, new String[]{"arg"})
                .putExtra(TERMUX_SERVICE.EXTRA_STDIN, "stdin");
            Logger.setLogLevel(service, Logger.LOG_LEVEL_NORMAL);
            service.onStartCommand(start, 0, 1);
            assertEquals(0, IntentSerialization.calls);
            Logger.setLogLevel(service, Logger.LOG_LEVEL_VERBOSE);
            service.onStartCommand(start, 0, 2);
            assertEquals(1, IntentSerialization.calls);
        } finally {
            Logger.setLogLevel(service, previous);
        }
    }

    @Test public void deliveryExceptionsKeepMainAndTheSameWriterThreadAliveAndRetireTheRequest() throws Exception {
        ExecutionCommand command = new ExecutionCommand(101);
        var failure = new java.util.concurrent.atomic.AtomicReference<Thread>();
        injectDelivery(command, () -> { throw new IllegalStateException("direct result failed"); });
        command.resultConfig.resultDirectoryPath = service.getCacheDir().getAbsolutePath();
        injectDelivery(command, () -> {
            failure.set(Thread.currentThread());
            throw new IllegalStateException("file result failed");
        });
        var next = new CompletableFuture<Thread>();
        injectDelivery(command, () -> next.complete(Thread.currentThread()));
        assertSame(next.get(5, TimeUnit.SECONDS), failure.get());
        drainResultWriter();
        assertEquals(0, results(service).pendingFileResults());
    }

    @Test public void aFullResultWriterRejectsWithoutKeepingTheServiceAlive() throws Exception {
        ThreadPoolExecutor writer = ReflectionHelpers.getStaticField(TermuxServiceResults.class, "RESULT_WRITER");
        var release = new CompletableFuture<Void>();
        var blocked = new CompletableFuture<Void>();
        var lastAccepted = new CompletableFuture<Void>();
        writer.execute(() -> {
            blocked.complete(null);
            release.join();
        });
        var written = new java.util.concurrent.atomic.AtomicInteger();
        try {
            blocked.get(5, TimeUnit.SECONDS);
            ExecutionCommand command = new ExecutionCommand(102);
            command.resultConfig.resultDirectoryPath = service.getCacheDir().getAbsolutePath();
            for (int i = 0; i < 256; i++) injectDelivery(command, () -> {
                if (written.incrementAndGet() == 256) lastAccepted.complete(null);
            });
            injectDelivery(command, () -> written.incrementAndGet());
            assertEquals(256, writer.getQueue().size());
            assertEquals(256, results(service).pendingFileResults());
        } finally {
            release.complete(null);
        }
        lastAccepted.get(5, TimeUnit.SECONDS);
        drainResultWriter();
        assertEquals(256, written.get());
        assertEquals(0, results(service).pendingFileResults());
    }

    private static TermuxServiceResults results(TermuxService service) {
        return ReflectionHelpers.getField(service, "mResults");
    }

    private void injectDelivery(ExecutionCommand command, Runnable delivery) {
        ReflectionHelpers.callInstanceMethod(results(service), "deliver", ClassParameter.from(ExecutionCommand.class, command),
            ClassParameter.from(Runnable.class, delivery));
    }

    private void drainResultWriter() throws Exception {
        Executor writer = ReflectionHelpers.getStaticField(TermuxServiceResults.class, "RESULT_WRITER");
        CompletableFuture.runAsync(() -> {}, writer).get(5, TimeUnit.SECONDS);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    @Test public void failedServiceExecuteWithPendingFileResultWaitsBeforeStopping() throws Exception {
        Executor writer = ReflectionHelpers.getStaticField(TermuxServiceResults.class, "RESULT_WRITER");
        CompletableFuture<Void> release = new CompletableFuture<>();
        writer.execute(release::join);
        try {
            Intent invalidRunner = request(ExecutionCommand.Runner.APP_SHELL)
                .putExtra(TERMUX_SERVICE.EXTRA_RUNNER, "invalid")
                .putExtra(TERMUX_SERVICE.EXTRA_RESULT_DIRECTORY, service.getCacheDir().getAbsolutePath())
                .putExtra(TERMUX_SERVICE.EXTRA_RESULT_SINGLE_FILE, true)
                .putExtra(TERMUX_SERVICE.EXTRA_RESULT_FILE_BASENAME, "orphan-check.txt")
                .putExtra(TERMUX_SERVICE.EXTRA_RESULT_FILE_ERROR_FORMAT, "failed");
            service.onStartCommand(invalidRunner, 0, 1);
            assertEquals(1, results(service).pendingFileResults());
            assertFalse(Shadows.shadowOf(service).isForegroundStopped());
            assertFalse(Shadows.shadowOf(service).isStoppedBySelf());
        } finally {
            release.complete(null);
            CompletableFuture.runAsync(() -> {}, writer).get(5, TimeUnit.SECONDS);
        }
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        assertTrue(Shadows.shadowOf(service).isForegroundStopped());
        assertTrue(Shadows.shadowOf(service).isStoppedBySelf());
    }

    @Implements(android.app.Service.class)
    public static class QueuedStartServiceShadow extends org.robolectric.shadows.ShadowService {
        static int rejectStartId = -1;

        @Implementation
        @Override
        protected boolean stopSelfResult(int startId) {
            if (startId == rejectStartId) {
                return false;
            }
            return super.stopSelfResult(startId);
        }
    }

    @Test @Config(shadows = QueuedStartServiceShadow.class)
    public void automaticRetirementKeepsForegroundWhenNewerStartIsQueued() {
        QueuedStartServiceShadow.rejectStartId = 1;
        try {
            Intent missingExecutable = request(ExecutionCommand.Runner.APP_SHELL);
            missingExecutable.setData(Uri.parse("file:///missing-boot-script-1"));
            service.onStartCommand(missingExecutable, 0, 1);

            assertFalse("Must NOT demote foreground when stopSelfResult(1) reports a newer queued start",
                Shadows.shadowOf(service).isForegroundStopped());
            assertFalse("Must NOT mark stopped when stopSelfResult(1) returns false",
                Shadows.shadowOf(service).isStoppedBySelf());
            assertFalse(service.wantsToStop());

            // Explicit Exit must still stop unconditionally.
            service.onStartCommand(new Intent(TERMUX_SERVICE.ACTION_STOP_SERVICE), 0, 2);
            assertTrue(Shadows.shadowOf(service).isForegroundStopped());
            assertTrue(Shadows.shadowOf(service).isStoppedBySelf());
        } finally {
            QueuedStartServiceShadow.rejectStartId = -1;
        }
    }
}
