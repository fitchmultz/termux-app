package com.termux.app;

import android.app.Application;
import android.app.PendingIntent;
import android.content.Intent;
import android.os.Looper;

import com.termux.shared.shell.command.ExecutionCommand;
import com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_SERVICE;
import com.termux.shared.termux.settings.properties.TermuxAppSharedProperties;
import com.termux.shared.termux.shell.TermuxShellManager;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class)
public class TermuxServiceFileResultsTest {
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

    @Test public void rejectedAndCancelledFileResultsDrainInOrderBeforeExplicitExit() throws Exception {
        service.onStartCommand(new Intent(), 0, 1);
        Path file = service.getCacheDir().toPath().resolve("result.txt");
        Files.writeString(file, "previous");
        CompletableFuture<Void> release = pauseResultWriter();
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
            drainResultWriter();
        }
        assertEquals(3, results());
        assertEquals("cancelled", Files.readString(file));
        assertTrue(Shadows.shadowOf(service).isForegroundStopped());
        assertTrue(Shadows.shadowOf(service).isStoppedBySelf());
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
        try {
            assertSame(next.get(5, TimeUnit.SECONDS), failure.get());
        } finally {
            drainResultWriter();
        }
        assertEquals(0, results(service).pendingFileResults());
    }

    @Test public void aFullResultWriterRejectsWithoutKeepingTheServiceAlive() throws Exception {
        var release = pauseResultWriter();
        var firstAccepted = new CompletableFuture<Void>();
        var written = new java.util.concurrent.atomic.AtomicInteger();
        boolean queued = false;
        try {
            ExecutionCommand command = new ExecutionCommand(102);
            command.resultConfig.resultDirectoryPath = service.getCacheDir().getAbsolutePath();
            injectDelivery(command, () -> {
                written.incrementAndGet();
                firstAccepted.complete(null);
            });
            queued = results(service).pendingFileResults() > 0;
            for (int i = 1; i < 256; i++) injectDelivery(command, written::incrementAndGet);
            injectDelivery(command, () -> written.incrementAndGet());
            assertEquals(256, results(service).pendingFileResults());
        } finally {
            release.complete(null);
            // Wait for a queue slot before posting the drain marker, even on assertion failure.
            if (queued) firstAccepted.get(5, TimeUnit.SECONDS);
            drainResultWriter();
        }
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

    private static Executor resultWriter() {
        return ReflectionHelpers.getStaticField(TermuxServiceResults.class, "RESULT_WRITER");
    }

    private static CompletableFuture<Void> pauseResultWriter() throws Exception {
        var release = new CompletableFuture<Void>();
        var started = new CompletableFuture<Void>();
        resultWriter().execute(() -> {
            started.complete(null);
            release.join();
        });
        try {
            started.get(5, TimeUnit.SECONDS);
            return release;
        } catch (Exception failure) {
            release.complete(null);
            throw failure;
        }
    }

    private static void drainResultWriter() throws Exception {
        CompletableFuture.runAsync(() -> {}, resultWriter()).get(5, TimeUnit.SECONDS);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    @Test public void failedServiceExecuteWithPendingFileResultWaitsBeforeStopping() throws Exception {
        CompletableFuture<Void> release = pauseResultWriter();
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
            drainResultWriter();
        }
        assertTrue(Shadows.shadowOf(service).isForegroundStopped());
        assertTrue(Shadows.shadowOf(service).isStoppedBySelf());
    }
}
