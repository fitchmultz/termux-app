package com.termux.app.event;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.net.Uri;

import com.termux.app.TestApplication;
import com.termux.shared.errors.Error;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.file.TermuxFileUtils;
import com.termux.shared.termux.shell.command.environment.TermuxShellEnvironment;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = TestApplication.class)
public class SystemEventReceiverTest {

    @Implements(value = TermuxFileUtils.class, isInAndroidSdk = false)
    public static class AccessibleFilesShadow {
        @Implementation
        protected static Error isTermuxFilesDirectoryAccessible(Context context, boolean create, boolean permissions) {
            return null;
        }
    }

    @Implements(value = TermuxShellEnvironment.class, isInAndroidSdk = false)
    public static class EnvWriteShadow {
        static final AtomicInteger writeCount = new AtomicInteger();
        static final AtomicReference<Thread> lastThread = new AtomicReference<>();
        static final AtomicReference<Context> lastContext = new AtomicReference<>();
        static volatile Runnable onWrite;

        static void reset() {
            writeCount.set(0);
            lastThread.set(null);
            lastContext.set(null);
            onWrite = null;
        }

        @Implementation
        protected static void writeEnvironmentToFile(Context context) {
            writeCount.incrementAndGet();
            lastThread.set(Thread.currentThread());
            lastContext.set(context);
            Runnable hook = onWrite;
            if (hook != null) hook.run();
        }
    }

    @Before
    public void setUp() {
        EnvWriteShadow.reset();
    }

    private static Intent pluginPackageIntent(String action) {
        return new Intent(action, Uri.parse("package:" + TermuxConstants.TERMUX_API_PACKAGE_NAME));
    }

    @Test
    @Config(shadows = {AccessibleFilesShadow.class, EnvWriteShadow.class})
    public void onActionPackageUpdatedOffloadsToDaemonThreadWithApplicationContext() throws Exception {
        CountDownLatch written = new CountDownLatch(1);
        EnvWriteShadow.onWrite = written::countDown;

        Context appContext = RuntimeEnvironment.getApplication();
        Context activityLike = new ContextWrapper(appContext) {
            @Override public Context getApplicationContext() { return appContext; }
        };

        Thread callingThread = Thread.currentThread();
        SystemEventReceiver receiver = new SystemEventReceiver();
        receiver.onActionPackageUpdated(activityLike, pluginPackageIntent(Intent.ACTION_PACKAGE_ADDED));

        assertTrue("Environment update did not execute asynchronously", written.await(5, TimeUnit.SECONDS));
        assertEquals(1, EnvWriteShadow.writeCount.get());
        assertNotSame("Must not run writeEnvironmentToFile on broadcast main thread",
            callingThread, EnvWriteShadow.lastThread.get());
        assertTrue("Worker thread must be a daemon thread", EnvWriteShadow.lastThread.get().isDaemon());
        assertEquals("TermuxEnvUpdate", EnvWriteShadow.lastThread.get().getName());
        assertSame("Must use application context", appContext, EnvWriteShadow.lastContext.get());
    }

    @Test
    @Config(shadows = {AccessibleFilesShadow.class, EnvWriteShadow.class})
    public void onActionPackageUpdatedCoalescesQueuedAndInFlightBursts() throws Exception {
        Context appContext = RuntimeEnvironment.getApplication();

        // Phase 1: queued burst before worker starts collapses into a single submission and single write.
        List<Runnable> queued = new ArrayList<>();
        SystemEventReceiver queuedReceiver = new SystemEventReceiver(queued::add);
        for (int i = 0; i < 5; i++) {
            queuedReceiver.onActionPackageUpdated(appContext, pluginPackageIntent(Intent.ACTION_PACKAGE_REPLACED));
        }
        assertEquals("Queued burst must enqueue only one worker task", 1, queued.size());
        queued.get(0).run();
        assertEquals("Queued burst must coalesce into one environment write", 1, EnvWriteShadow.writeCount.get());

        // Phase 2: burst arriving while write #1 is in flight collapses into exactly one follow-up write.
        EnvWriteShadow.reset();
        ExecutorService singleWorker = Executors.newSingleThreadExecutor();
        AtomicInteger submissions = new AtomicInteger();
        SystemEventReceiver inFlightReceiver = new SystemEventReceiver(runnable -> {
            submissions.incrementAndGet();
            singleWorker.execute(runnable);
        });
        CountDownLatch enteredFirstWrite = new CountDownLatch(1);
        CountDownLatch releaseFirstWrite = new CountDownLatch(1);
        CountDownLatch secondWriteDone = new CountDownLatch(1);

        EnvWriteShadow.onWrite = () -> {
            int count = EnvWriteShadow.writeCount.get();
            if (count == 1) {
                enteredFirstWrite.countDown();
                try {
                    assertTrue(releaseFirstWrite.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            } else if (count == 2) {
                secondWriteDone.countDown();
            }
        };

        try {
            inFlightReceiver.onActionPackageUpdated(appContext, pluginPackageIntent(Intent.ACTION_PACKAGE_ADDED));
            assertTrue("First write did not start", enteredFirstWrite.await(5, TimeUnit.SECONDS));

            for (int i = 0; i < 4; i++) {
                inFlightReceiver.onActionPackageUpdated(appContext, pluginPackageIntent(Intent.ACTION_PACKAGE_REPLACED));
            }
            releaseFirstWrite.countDown();
            assertTrue("Coalesced follow-up write did not finish", secondWriteDone.await(5, TimeUnit.SECONDS));

            CountDownLatch drained = new CountDownLatch(1);
            singleWorker.execute(drained::countDown);
            assertTrue(drained.await(5, TimeUnit.SECONDS));

            assertEquals("Only one worker submission should be needed for the whole burst", 1, submissions.get());
            assertEquals("4 mid-flight updates must coalesce into 1 follow-up write (2 total)", 2, EnvWriteShadow.writeCount.get());
        } finally {
            singleWorker.shutdownNow();
        }
    }

    @Test
    @Config(shadows = {AccessibleFilesShadow.class, EnvWriteShadow.class})
    public void onActionPackageUpdatedIgnoresNonTermuxPackages() {
        List<Runnable> queued = new ArrayList<>();
        SystemEventReceiver receiver = new SystemEventReceiver(queued::add);
        receiver.onActionPackageUpdated(
            RuntimeEnvironment.getApplication(),
            new Intent(Intent.ACTION_PACKAGE_ADDED, Uri.parse("package:com.example.unrelated")));
        assertTrue(queued.isEmpty());
        assertEquals(0, EnvWriteShadow.writeCount.get());
    }
}
