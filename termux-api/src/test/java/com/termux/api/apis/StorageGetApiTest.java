package com.termux.api.apis;

import android.app.Activity;
import android.app.Application;
import android.content.Intent;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.Bundle;
import android.os.Looper;

import com.termux.shared.termux.TermuxConstants;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowActivity;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class)
public class StorageGetApiTest {

    private static final String STORAGE_FILE_EXTRA = TermuxConstants.TERMUX_API_PACKAGE_NAME + ".storage.file";

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    private Application app;

    public static class TestableStorageActivity extends StorageGetAPI.StorageActivity {
        static ExecutorService testExecutor;
        static final AtomicBoolean ranOnMainThread = new AtomicBoolean(true);
        static volatile CountDownLatch copyEnteredLatch;
        static volatile CountDownLatch copyProceedGate;
        static volatile CountDownLatch copyFinishedLatch;

        static void reset() throws InterruptedException {
            ExecutorService executor = testExecutor;
            testExecutor = null;
            if (executor != null) {
                executor.shutdownNow();
                executor.awaitTermination(2, TimeUnit.SECONDS);
            }
            ranOnMainThread.set(true);
            copyEnteredLatch = null;
            copyProceedGate = null;
            copyFinishedLatch = null;
        }

        @Override
        protected Executor getCopyExecutor() {
            if (testExecutor == null) {
                testExecutor = Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "TestStorageCopy");
                    t.setDaemon(true);
                    return t;
                });
            }
            return command -> testExecutor.execute(() -> {
                ranOnMainThread.set(Looper.getMainLooper().isCurrentThread());
                CountDownLatch entered = copyEnteredLatch;
                if (entered != null) {
                    entered.countDown();
                }
                CountDownLatch gate = copyProceedGate;
                if (gate != null) {
                    try {
                        if (!gate.await(5, TimeUnit.SECONDS)) {
                            throw new AssertionError("Test copyProceedGate was never released");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                try {
                    command.run();
                } finally {
                    CountDownLatch latch = copyFinishedLatch;
                    if (latch != null) {
                        latch.countDown();
                    }
                }
            });
        }
    }

    private record InFlightCopy(
        File target,
        ActivityController<TestableStorageActivity> controller,
        TestableStorageActivity original,
        CountDownLatch proceed,
        CountDownLatch done
    ) {}

    private record InvalidResultCase(int resultCode, Intent data) {}

    @Before
    public void setUp() throws InterruptedException {
        app = RuntimeEnvironment.getApplication();
        TestableStorageActivity.reset();
    }

    @After
    public void tearDown() throws InterruptedException {
        TestableStorageActivity.reset();
        Thread.interrupted();
    }

    private InFlightCopy startInFlightCopy(String name, String payload, boolean setupLifecycle) throws Exception {
        File target = new File(tempFolder.getRoot(), name);
        Uri uri = Uri.parse("content://com.termux.api.test.storage/" + name);
        shadowOf(app.getContentResolver()).registerInputStream(
            uri, new ByteArrayInputStream(payload.getBytes(StandardCharsets.UTF_8)));

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch proceed = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        TestableStorageActivity.copyEnteredLatch = entered;
        TestableStorageActivity.copyProceedGate = proceed;
        TestableStorageActivity.copyFinishedLatch = done;

        Intent launch = new Intent().putExtra(STORAGE_FILE_EXTRA, target.getAbsolutePath());
        ActivityController<TestableStorageActivity> controller =
            Robolectric.buildActivity(TestableStorageActivity.class, launch);
        TestableStorageActivity original = setupLifecycle
            ? controller.setup().get()
            : controller.create().resume().get();
        assertNotNull("Original activity must launch picker once",
            shadowOf(original).getNextStartedActivityForResult());
        original.handleDocumentResult(Activity.RESULT_OK, new Intent().setData(uri));
        assertTrue("Copy must enter background executor", entered.await(3, TimeUnit.SECONDS));
        return new InFlightCopy(target, controller, original, proceed, done);
    }

    @Test
    public void launchesPickerOnceInOnCreateAndRestoresOutputFileAcrossRecreation() {
        File target = new File(tempFolder.getRoot(), "downloaded.bin");
        Intent launch = new Intent().putExtra(STORAGE_FILE_EXTRA, target.getAbsolutePath());

        ActivityController<TestableStorageActivity> controller =
            Robolectric.buildActivity(TestableStorageActivity.class, launch);
        TestableStorageActivity activity = controller.create().resume().pause().resume().get();

        ShadowActivity.IntentForResult firstLaunch = shadowOf(activity).getNextStartedActivityForResult();
        assertNotNull("StorageActivity must launch ACTION_OPEN_DOCUMENT in onCreate", firstLaunch);
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, firstLaunch.intent.getAction());
        assertNull("onResume() must NOT relaunch ACTION_OPEN_DOCUMENT",
            shadowOf(activity).getNextStartedActivityForResult());

        Bundle savedState = new Bundle();
        controller.saveInstanceState(savedState);

        TestableStorageActivity recreated = Robolectric.buildActivity(TestableStorageActivity.class, new Intent())
            .create(savedState).resume().get();
        assertFalse("Restored outputFile must keep recreated activity alive", recreated.isFinishing());
        assertNull("Recreated StorageActivity must NOT relaunch picker",
            shadowOf(recreated).getNextStartedActivityForResult());

        TestableStorageActivity missingExtra = Robolectric.buildActivity(TestableStorageActivity.class, new Intent())
            .create().get();
        assertTrue("Missing FILE_EXTRA must finish activity immediately", missingExtra.isFinishing());
        assertNull(shadowOf(missingExtra).getNextStartedActivityForResult());
    }

    @Test
    public void copiesOffMainThreadHandlesZeroByteReadAndAtomicallyReplacesFile() throws Exception {
        File target = new File(tempFolder.getRoot(), "picked.sh");
        Files.writeString(target.toPath(), "stale-data");
        Files.setPosixFilePermissions(target.toPath(), PosixFilePermissions.fromString("rwxr-xr-x"));

        Uri pickedUri = Uri.parse("content://com.termux.api.test.storage/zero-read-file");
        byte[] payload = "complete-payload-after-zero-read".getBytes(StandardCharsets.UTF_8);
        InputStream zeroReadStream = new InputStream() {
            int stage = 0;

            @Override
            public int read() {
                return -1;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                if (stage == 0) {
                    stage = 1;
                    System.arraycopy(payload, 0, b, off, 8);
                    return 8;
                } else if (stage == 1) {
                    stage = 2;
                    return 0;
                } else if (stage == 2) {
                    stage = 3;
                    int remaining = payload.length - 8;
                    System.arraycopy(payload, 8, b, off, remaining);
                    return remaining;
                }
                return -1;
            }
        };
        shadowOf(app.getContentResolver()).registerInputStream(pickedUri, zeroReadStream);

        CountDownLatch copyEntered = new CountDownLatch(1);
        CountDownLatch copyProceed = new CountDownLatch(1);
        CountDownLatch copyDone = new CountDownLatch(1);
        TestableStorageActivity.copyEnteredLatch = copyEntered;
        TestableStorageActivity.copyProceedGate = copyProceed;
        TestableStorageActivity.copyFinishedLatch = copyDone;

        Intent launch = new Intent().putExtra(STORAGE_FILE_EXTRA, target.getAbsolutePath());
        TestableStorageActivity activity = Robolectric.buildActivity(TestableStorageActivity.class, launch)
            .create().get();
        activity.handleDocumentResult(Activity.RESULT_OK, new Intent().setData(pickedUri));

        assertTrue("Background copy task must enter executor", copyEntered.await(3, TimeUnit.SECONDS));
        assertFalse("Activity must stay alive until background copy completes so temporary URI grant is not revoked",
            activity.isFinishing());

        copyProceed.countDown();
        assertTrue("Background copy must complete", copyDone.await(3, TimeUnit.SECONDS));
        shadowOf(Looper.getMainLooper()).idle();
        assertTrue("Activity must finish after background copy completes", activity.isFinishing());
        assertFalse("File copy must execute off the main thread", TestableStorageActivity.ranOnMainThread.get());
        assertEquals("Full payload must survive a 0-byte read() return",
            "complete-payload-after-zero-read", Files.readString(target.toPath()));
        assertEquals("Existing 0755 permissions must be preserved across atomic temp-file replace",
            PosixFilePermissions.fromString("rwxr-xr-x"), Files.getPosixFilePermissions(target.toPath()));

        File[] leftovers = tempFolder.getRoot().listFiles((dir, name) -> name.endsWith(".tmp"));
        assertNotNull(leftovers);
        assertEquals("No temp files may remain after atomic move", 0, leftovers.length);
    }

    @Test
    public void preservesExistingFileAndCleansTempFileOnCopyFailure() throws Exception {
        File target = new File(tempFolder.getRoot(), "important.txt");
        Files.writeString(target.toPath(), "original-intact-data");

        Uri failingUri = Uri.parse("content://com.termux.api.test.storage/failing-file");
        InputStream failingStream = new InputStream() {
            boolean firstChunk = true;

            @Override
            public int read() {
                return -1;
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                if (firstChunk) {
                    firstChunk = false;
                    byte[] partial = "partial-corrupt".getBytes(StandardCharsets.UTF_8);
                    System.arraycopy(partial, 0, b, off, partial.length);
                    return partial.length;
                }
                throw new IOException("simulated read failure mid-stream");
            }
        };
        shadowOf(app.getContentResolver()).registerInputStream(failingUri, failingStream);

        CountDownLatch copyDone = new CountDownLatch(1);
        TestableStorageActivity.copyFinishedLatch = copyDone;

        Intent launch = new Intent().putExtra(STORAGE_FILE_EXTRA, target.getAbsolutePath());
        TestableStorageActivity activity = Robolectric.buildActivity(TestableStorageActivity.class, launch)
            .create().get();
        activity.handleDocumentResult(Activity.RESULT_OK, new Intent().setData(failingUri));

        assertTrue(copyDone.await(3, TimeUnit.SECONDS));
        shadowOf(Looper.getMainLooper()).idle();
        assertTrue("Activity must finish after failed background copy", activity.isFinishing());
        assertEquals("Existing output file must remain intact on mid-stream IOException",
            "original-intact-data", Files.readString(target.toPath()));

        File[] leftovers = tempFolder.getRoot().listFiles((dir, name) -> name.endsWith(".tmp"));
        assertNotNull(leftovers);
        assertEquals("Temp file must be deleted on failure", 0, leftovers.length);
    }

    @Test
    public void guardsInvalidResultsAndNullInputs() throws Exception {
        File target = new File(tempFolder.getRoot(), "untouched.txt");
        Files.writeString(target.toPath(), "keep-me");
        Intent launch = new Intent().putExtra(STORAGE_FILE_EXTRA, target.getAbsolutePath());
        Uri ignoredUri = Uri.parse("content://com.termux.api.test.storage/cancelled");

        List<InvalidResultCase> invalidCases = List.of(
            new InvalidResultCase(Activity.RESULT_OK, null),
            new InvalidResultCase(Activity.RESULT_OK, new Intent()),
            new InvalidResultCase(Activity.RESULT_CANCELED, new Intent().setData(ignoredUri))
        );
        for (InvalidResultCase testCase : invalidCases) {
            TestableStorageActivity activity = Robolectric.buildActivity(TestableStorageActivity.class, launch)
                .create().get();
            activity.handleDocumentResult(testCase.resultCode(), testCase.data());
            assertTrue(activity.isFinishing());
        }
        assertEquals("keep-me", Files.readString(target.toPath()));
    }

    @Test
    public void reconnectsRecreatedInstanceToInFlightCopyAcrossConfigChangesAndProcessDeath() throws Exception {
        // Case 1: Config change mid-copy retains CopyState; replacement stays alive until copy completes.
        InFlightCopy midCopy = startInFlightCopy("recreated-mid-copy.txt", "copied-across-recreation", true);
        assertFalse(midCopy.original().isFinishing());

        Configuration updatedConfig = new Configuration(midCopy.original().getResources().getConfiguration());
        updatedConfig.fontScale += 0.25f;
        midCopy.controller().configurationChange(updatedConfig);
        TestableStorageActivity recreatedMid = midCopy.controller().get();
        assertNotSame(midCopy.original(), recreatedMid);
        assertNull("Recreated activity must NOT relaunch picker",
            shadowOf(recreatedMid).getNextStartedActivityForResult());
        assertFalse("Replacement activity must stay alive while in-flight copy is still running",
            recreatedMid.isFinishing());

        midCopy.proceed().countDown();
        assertTrue(midCopy.done().await(3, TimeUnit.SECONDS));
        shadowOf(Looper.getMainLooper()).idle();
        assertTrue("Replacement activity must finish once in-flight copy completes", recreatedMid.isFinishing());
        assertEquals("copied-across-recreation", Files.readString(midCopy.target().toPath()));

        // Case 2: Config change after background copy already completed finishes immediately in onCreate.
        InFlightCopy afterCopy = startInFlightCopy("recreated-after-copy.txt", "completed-before-recreation", true);
        afterCopy.proceed().countDown();
        assertTrue(afterCopy.done().await(3, TimeUnit.SECONDS));

        Configuration updatedConfig2 = new Configuration(afterCopy.original().getResources().getConfiguration());
        updatedConfig2.fontScale += 0.25f;
        afterCopy.controller().configurationChange(updatedConfig2);
        TestableStorageActivity recreatedAfter = afterCopy.controller().get();
        assertNotSame(afterCopy.original(), recreatedAfter);
        assertTrue("Replacement activity recreated with completed CopyState must finish immediately in onCreate",
            recreatedAfter.isFinishing());
        assertNull("Replacement activity must NOT relaunch picker",
            shadowOf(recreatedAfter).getNextStartedActivityForResult());
        assertEquals("completed-before-recreation", Files.readString(afterCopy.target().toPath()));

        // Case 3: Process death recreation (STATE_COPYING=true, no retained ViewModel) finishes immediately.
        InFlightCopy processDeath = startInFlightCopy("recreated-process-death.txt", "process-death-payload", false);
        Bundle savedState = new Bundle();
        processDeath.controller().saveInstanceState(savedState).destroy();
        processDeath.proceed().countDown();
        assertTrue(processDeath.done().await(3, TimeUnit.SECONDS));
        shadowOf(Looper.getMainLooper()).idle();

        TestableStorageActivity recreatedAfterDeath = Robolectric.buildActivity(
            TestableStorageActivity.class, new Intent()).create(savedState).get();
        assertTrue("Activity restored after process death while copying must finish immediately in onCreate",
            recreatedAfterDeath.isFinishing());
        assertNull("Activity restored after process death must NOT relaunch picker",
            shadowOf(recreatedAfterDeath).getNextStartedActivityForResult());
    }
}
