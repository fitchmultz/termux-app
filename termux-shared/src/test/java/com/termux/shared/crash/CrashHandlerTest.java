package com.termux.shared.crash;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.PackageManager;

import com.termux.shared.logger.Logger;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;

import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, manifest = Config.NONE)
public class CrashHandlerTest {
    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    @Test public void recursiveAndFailingCrashReporterStillDelegatesOncePerOriginalCrash() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread thread = Thread.currentThread();
        Throwable crash = new IllegalStateException("Original crash");
        AtomicReference<Throwable> delivered = new AtomicReference<>();
        AtomicInteger delegations = new AtomicInteger();
        AtomicInteger reports = new AtomicInteger();
        try {
            Thread.setDefaultUncaughtExceptionHandler((crashedThread, throwable) -> {
                assertSame(thread, crashedThread);
                delivered.set(throwable);
                delegations.incrementAndGet();
            });
            CrashHandler.setDefaultCrashHandler(context, new Client(temp.newFile()) {
                @Override public boolean onPreLogCrash(Context c, Thread t, Throwable e) {
                    if (reports.incrementAndGet() == 1)
                        Thread.getDefaultUncaughtExceptionHandler().uncaughtException(t, new LinkageError("Nested"));
                    throw new LinkageError("Reporter failed");
                }
            });
            var handler = Thread.getDefaultUncaughtExceptionHandler();
            handler.uncaughtException(thread, crash);
            assertEquals(1, reports.get());
            assertEquals(1, delegations.get());
            assertSame(crash, delivered.get());
            handler.uncaughtException(thread, crash);
            assertEquals(2, reports.get());
            assertEquals(2, delegations.get());

            Thread.setDefaultUncaughtExceptionHandler(null);
            CrashHandler.setDefaultCrashHandler(context, new Client(temp.newFile()) {
                @Override public boolean onPreLogCrash(Context c, Thread t, Throwable e) { return true; }
            });
            Thread.getDefaultUncaughtExceptionHandler().uncaughtException(thread, crash);
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous);
        }
    }

    @Test public void eitherDiagnosticsFailureLeavesTheCrashReportReadable() throws Exception {
        AtomicInteger deviceInfoAttempts = new AtomicInteger();
        Context context = RuntimeEnvironment.getApplication();
        File file = temp.newFile();
        Client appInfoFails = new Client(file) {
            @Override public String getAppInfoMarkdownString(Context c) { throw new LinkageError("App info unavailable"); }
        };
        Thread thread = Thread.currentThread();
        new CrashHandler(context, appInfoFails, false, c -> {
            deviceInfoAttempts.incrementAndGet();
            throw new LinkageError("Device info unavailable");
        }).logCrash(thread, new IllegalStateException("original fault"));
        String report = Files.readString(file.toPath());
        assertEquals(1, deviceInfoAttempts.get());
        assertTrue(report.contains("## Crash Details"));
        assertTrue(report.contains("IllegalStateException: original fault"));

        new CrashHandler(context, new Client(file), false, c -> {
            deviceInfoAttempts.incrementAndGet();
            throw new LinkageError("Device info unavailable");
        }).logCrash(thread, new IllegalStateException("next fault"));
        report = Files.readString(file.toPath());
        assertEquals(2, deviceInfoAttempts.get());
        assertTrue(report.contains("IllegalStateException: next fault"));
        assertTrue(report.contains("## App Info"));
    }

    @Test public void exhaustedRuntimeSkipsDiagnosticsAndKeepsTheWholeTaggedTraceInLogcat() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        File file = temp.newFile();
        AtomicInteger appInfoAttempts = new AtomicInteger();
        Client client = new Client(file) {
            @Override public String getAppInfoMarkdownString(Context c) {
                appInfoAttempts.incrementAndGet();
                return super.getAppInfoMarkdownString(c);
            }
        };
        CrashHandler handler = CrashHandler.getCrashHandler(context, client);
        for (Throwable exhausted : new Throwable[]{new OutOfMemoryError("Heap exhausted"), new StackOverflowError("Stack exhausted")}) {
            ShadowLog.clear();
            StackTraceElement[] frames = new StackTraceElement[400];
            Arrays.fill(frames, new StackTraceElement("com.termux.Recursive", "call", "Recursive.java", 42));
            frames[frames.length - 1] = new StackTraceElement("com.termux.Root", "entry", "Root.java", 7);
            exhausted.setStackTrace(frames);
            handler.logCrash(Thread.currentThread(), exhausted);

            String report = Files.readString(file.toPath());
            assertTrue(report.contains(exhausted.toString()));
            assertTrue(report.contains("com.termux.Root.entry"));
            assertFalse(report.contains("## Device Info"));
            assertFalse(ShadowLog.getLogs().stream().anyMatch(log -> log.msg.contains("/system/bin/getprop")));
            var chunks = ShadowLog.getLogsForTag(Logger.getFullTag("CrashUtils"));
            assertTrue(chunks.size() > 1);
            assertEquals(report, chunks.stream().map(log -> log.msg.substring(log.msg.indexOf('\n') + 1))
                .collect(Collectors.joining()));
        }
        assertEquals(0, appInfoAttempts.get());
    }

    private static class Client implements CrashHandler.CrashHandlerClient {
        private final File file;

        Client(File file) { this.file = file; }

        @Override public boolean onPreLogCrash(Context context, Thread thread, Throwable error) { return false; }
        @Override public void onPostLogCrash(Context context, Thread thread, Throwable error) {}
        @Override public String getCrashLogFilePath(Context context) { return file.getPath(); }
        @Override public String getAppInfoMarkdownString(Context context) { return "## App Info"; }
    }
}
