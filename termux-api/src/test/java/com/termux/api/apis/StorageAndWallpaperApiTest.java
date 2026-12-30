package com.termux.api.apis;

import android.app.Activity;
import android.app.Application;
import android.app.WallpaperManager;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Bundle;
import android.os.Looper;

import com.termux.api.util.ResultReturner;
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
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowActivity;
import org.robolectric.shadows.ShadowWallpaperManager;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = StorageAndWallpaperApiTest.SyncResultReturner.class)
public class StorageAndWallpaperApiTest {

    private static final String STORAGE_FILE_EXTRA = TermuxConstants.TERMUX_API_PACKAGE_NAME + ".storage.file";

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    private Application app;

    @Implements(value = ResultReturner.class, isInAndroidSdk = false)
    public static class SyncResultReturner {
        static final List<String> outputs = Collections.synchronizedList(new ArrayList<>());

        static void reset() {
            outputs.clear();
        }

        @Implementation
        protected static void returnData(Object context, Intent intent, ResultReturner.ResultWriter writer)
                throws Exception {
            returnData(context, intent, writer, null);
        }

        @Implementation
        protected static void returnData(Object context, Intent intent,
                                         ResultReturner.ResultWriter writer, Runnable onFinished) throws Exception {
            try {
                StringWriter output = new StringWriter();
                if (writer != null) {
                    writer.writeResult(new PrintWriter(output));
                }
                outputs.add(output.toString());
            } finally {
                if (onFinished != null) {
                    onFinished.run();
                }
            }
        }
    }

    @Implements(WallpaperManager.class)
    public static class TrackingWallpaperManagerShadow extends ShadowWallpaperManager {
        static final AtomicReference<Bitmap> lastSetBitmap = new AtomicReference<>();
        static final AtomicBoolean throwOnSetBitmap = new AtomicBoolean(false);
        static int lastWidth = -1;
        static int lastHeight = -1;

        static void resetTracking() {
            lastSetBitmap.set(null);
            throwOnSetBitmap.set(false);
            lastWidth = -1;
            lastHeight = -1;
        }

        @SuppressWarnings("unchecked")
        private static <E extends Throwable> void sneakyThrow(Throwable t) throws E {
            throw (E) t;
        }

        @Implementation
        @Override
        public int setBitmap(Bitmap fullImage, Rect visibleCropHint, boolean allowBackup, int which) {
            lastSetBitmap.set(fullImage);
            lastWidth = fullImage != null ? fullImage.getWidth() : -1;
            lastHeight = fullImage != null ? fullImage.getHeight() : -1;
            if (throwOnSetBitmap.get()) {
                sneakyThrow(new IOException("simulated wallpaper write failure"));
            }
            return 1;
        }
    }

    public static class TestableStorageActivity extends StorageGetAPI.StorageActivity {
        static ExecutorService testExecutor;
        static final AtomicBoolean ranOnMainThread = new AtomicBoolean(true);
        static volatile CountDownLatch copyEnteredLatch;
        static volatile CountDownLatch copyProceedGate;
        static volatile CountDownLatch copyFinishedLatch;

        static void reset() {
            if (testExecutor != null) {
                testExecutor.shutdownNow();
                testExecutor = null;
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

    public static class ConfigurableWallpaperService extends WallpaperAPI.WallpaperService {
        static final Map<String, HttpURLConnection> connections = new ConcurrentHashMap<>();
        static final List<ExecutorService> ioExecutors = Collections.synchronizedList(new ArrayList<>());
        static ExecutorService coordinatorExecutor;
        static volatile int maxWallpaperDimension = 4096;
        static volatile int maxDownloadBytes = 20 * 1024 * 1024;
        static volatile long customTimeoutMillis = 30_000L;
        static volatile IOException openConnectionException;
        static volatile CountDownLatch resultLatch;
        static volatile CountDownLatch beforeCreateDownloadExecutorGate;
        static volatile CountDownLatch downloadExecutorEnteredLatch;
        static volatile WallpaperAPI.WallpaperResult lastHandledResult;
        static volatile boolean throwOomOnDecode = false;
        static final AtomicInteger openConnectionCalls = new AtomicInteger();

        static void reset() {
            connections.clear();
            ioExecutors.clear();
            coordinatorExecutor = null;
            maxWallpaperDimension = 4096;
            maxDownloadBytes = 20 * 1024 * 1024;
            customTimeoutMillis = 30_000L;
            openConnectionException = null;
            resultLatch = null;
            beforeCreateDownloadExecutorGate = null;
            downloadExecutorEnteredLatch = null;
            lastHandledResult = null;
            throwOomOnDecode = false;
            openConnectionCalls.set(0);
        }

        @Override
        protected int getMaxWallpaperDimension() {
            return maxWallpaperDimension;
        }

        @Override
        protected int getMaxDownloadBytes() {
            return maxDownloadBytes;
        }

        @Override
        protected long getDownloadTimeoutMillis() {
            return customTimeoutMillis;
        }

        @Override
        protected ExecutorService createCoordinatorExecutor() {
            coordinatorExecutor = super.createCoordinatorExecutor();
            return coordinatorExecutor;
        }

        @Override
        protected ExecutorService createDownloadExecutor() {
            CountDownLatch entered = downloadExecutorEnteredLatch;
            if (entered != null) {
                entered.countDown();
            }
            CountDownLatch gate = beforeCreateDownloadExecutorGate;
            if (gate != null) {
                try {
                    gate.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            ExecutorService executor = super.createDownloadExecutor();
            ioExecutors.add(executor);
            return executor;
        }

        @Override
        protected Bitmap decodeFileWithOptions(String file, BitmapFactory.Options options) {
            if (throwOomOnDecode && !options.inJustDecodeBounds) {
                throw new OutOfMemoryError("simulated OOM during file decode");
            }
            return super.decodeFileWithOptions(file, options);
        }

        @Override
        protected HttpURLConnection openConnection(String contentUrl) throws IOException {
            openConnectionCalls.incrementAndGet();
            IOException exc = openConnectionException;
            if (exc != null) {
                throw exc;
            }
            HttpURLConnection conn = connections.get(contentUrl);
            if (conn == null) {
                throw new IOException("No stub connection for " + contentUrl);
            }
            return conn;
        }

        @Override
        protected void onWallpaperResult(Intent intent, WallpaperAPI.WallpaperResult result) {
            lastHandledResult = result;
            super.onWallpaperResult(intent, result);
        }

        @Override
        protected void postWallpaperResult(android.content.Context context, Intent intent,
                                           WallpaperAPI.WallpaperResult result) {
            super.postWallpaperResult(context, intent, result);
            CountDownLatch latch = resultLatch;
            if (latch != null) {
                latch.countDown();
            }
        }
    }

    static class StubHttpConnection extends HttpURLConnection {
        private final int statusCode;
        private final String statusMessage;
        private final String contentType;
        private final long contentLength;
        private final byte[] body;
        final AtomicBoolean disconnected = new AtomicBoolean(false);

        StubHttpConnection(String url, int statusCode, String statusMessage, String contentType,
                           long contentLength, byte[] body) throws IOException {
            super(new URL(url));
            this.statusCode = statusCode;
            this.statusMessage = statusMessage;
            this.contentType = contentType;
            this.contentLength = contentLength;
            this.body = body;
        }

        @Override
        public void connect() {}

        @Override
        public int getResponseCode() {
            return statusCode;
        }

        @Override
        public String getResponseMessage() {
            return statusMessage;
        }

        @Override
        public long getContentLengthLong() {
            return contentLength;
        }

        @Override
        public String getHeaderField(String name) {
            if ("Content-Type".equalsIgnoreCase(name)) {
                return contentType;
            }
            return null;
        }

        @Override
        public InputStream getInputStream() {
            return new ByteArrayInputStream(body);
        }

        @Override
        public void disconnect() {
            disconnected.set(true);
        }

        @Override
        public boolean usingProxy() {
            return false;
        }
    }

    private static byte[] createPngBytes(int width, int height) {
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(0xFF336699);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, baos));
        bitmap.recycle();
        return baos.toByteArray();
    }

    @Before
    public void setUp() {
        app = RuntimeEnvironment.getApplication();
        SyncResultReturner.reset();
        TrackingWallpaperManagerShadow.resetTracking();
        TestableStorageActivity.reset();
        ConfigurableWallpaperService.reset();
    }

    @After
    public void tearDown() throws Exception {
        TestableStorageActivity.reset();
        if (ConfigurableWallpaperService.coordinatorExecutor != null) {
            ConfigurableWallpaperService.coordinatorExecutor.shutdownNow();
            ConfigurableWallpaperService.coordinatorExecutor.awaitTermination(2, TimeUnit.SECONDS);
        }
        for (ExecutorService io : ConfigurableWallpaperService.ioExecutors) {
            io.shutdownNow();
            io.awaitTermination(2, TimeUnit.SECONDS);
        }
        ConfigurableWallpaperService.reset();
        SyncResultReturner.reset();
        TrackingWallpaperManagerShadow.resetTracking();
        Thread.interrupted();
    }

    // -------------------------------------------------------------------------
    // S24-13: StorageActivity onCreate picker launch & state restoration
    // -------------------------------------------------------------------------

    @Test
    public void storageActivityLaunchesPickerOnceInOnCreateAndRestoresOutputFileAcrossRecreation() throws Exception {
        File target = new File(tempFolder.getRoot(), "downloaded.bin");
        Intent launch = new Intent().putExtra(STORAGE_FILE_EXTRA, target.getAbsolutePath());

        ActivityController<TestableStorageActivity> controller =
            Robolectric.buildActivity(TestableStorageActivity.class, launch);
        TestableStorageActivity activity = controller.create().resume().pause().resume().get();

        ShadowActivity.IntentForResult firstLaunch = shadowOf(activity).getNextStartedActivityForResult();
        assertNotNull("StorageActivity must launch ACTION_OPEN_DOCUMENT in onCreate", firstLaunch);
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, firstLaunch.intent.getAction());
        assertEquals(42, firstLaunch.requestCode);
        assertNull("onResume() must NOT relaunch ACTION_OPEN_DOCUMENT",
            shadowOf(activity).getNextStartedActivityForResult());

        // Save instance state and recreate without intent extra -> must restore outputFile and NOT relaunch picker
        Bundle savedState = new Bundle();
        controller.saveInstanceState(savedState);

        ActivityController<TestableStorageActivity> recreatedController =
            Robolectric.buildActivity(TestableStorageActivity.class, new Intent());
        TestableStorageActivity recreated = recreatedController.create(savedState).resume().get();
        assertFalse("Restored outputFile must keep recreated activity alive", recreated.isFinishing());
        assertNull("Recreated StorageActivity must NOT relaunch picker",
            shadowOf(recreated).getNextStartedActivityForResult());

        // Missing outputFile extra -> finishes immediately without launching picker
        ActivityController<TestableStorageActivity> missingExtraController =
            Robolectric.buildActivity(TestableStorageActivity.class, new Intent());
        TestableStorageActivity missingExtra = missingExtraController.create().get();
        assertTrue("Missing FILE_EXTRA must finish activity immediately", missingExtra.isFinishing());
        assertNull(shadowOf(missingExtra).getNextStartedActivityForResult());
    }

    // -------------------------------------------------------------------------
    // S24-14: StorageActivity background copy, read != -1, atomic replace & guards
    // -------------------------------------------------------------------------

    @Test
    public void storageActivityCopiesOffMainThreadHandlesZeroByteReadAndAtomicallyReplacesFile() throws Exception {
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
                    // Simulate a transient 0-byte read that must NOT terminate the copy loop!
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
        activity.onActivityResult(42, Activity.RESULT_OK, new Intent().setData(pickedUri));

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
    public void storageActivityPreservesExistingFileAndCleansTempFileOnCopyFailure() throws Exception {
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
        activity.onActivityResult(42, Activity.RESULT_OK, new Intent().setData(failingUri));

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
    public void storageActivityGuardsInvalidResultsAndNullInputs() throws Exception {
        File target = new File(tempFolder.getRoot(), "untouched.txt");
        Files.writeString(target.toPath(), "keep-me");
        Intent launch = new Intent().putExtra(STORAGE_FILE_EXTRA, target.getAbsolutePath());

        // Wrong requestCode -> ignored without crashing or finishing
        TestableStorageActivity wrongReq = Robolectric.buildActivity(TestableStorageActivity.class, launch)
            .create().get();
        wrongReq.onActivityResult(99, Activity.RESULT_OK, null);
        assertFalse("Unrelated requestCode must be ignored", wrongReq.isFinishing());

        // RESULT_OK with null resultData -> must not throw NPE
        TestableStorageActivity nullIntent = Robolectric.buildActivity(TestableStorageActivity.class, launch)
            .create().get();
        nullIntent.onActivityResult(42, Activity.RESULT_OK, null);
        assertTrue(nullIntent.isFinishing());

        // RESULT_OK with null URI -> must not throw NPE
        TestableStorageActivity nullUri = Robolectric.buildActivity(TestableStorageActivity.class, launch)
            .create().get();
        nullUri.onActivityResult(42, Activity.RESULT_OK, new Intent());
        assertTrue(nullUri.isFinishing());

        assertEquals("keep-me", Files.readString(target.toPath()));
    }

    @Test
    public void storageActivityReconnectsRecreatedInstanceToInFlightCopyAndFinishesWhenCompleted() throws Exception {
        // Case 1: Configuration-change recreation mid-copy retains CopyState -> replacement stays alive until copy
        // completes, then finishes.
        File targetMidCopy = new File(tempFolder.getRoot(), "recreated-mid-copy.txt");
        Uri uriMidCopy = Uri.parse("content://com.termux.api.test.storage/recreated-mid-copy");
        byte[] payloadMidCopy = "copied-across-recreation".getBytes(StandardCharsets.UTF_8);
        shadowOf(app.getContentResolver()).registerInputStream(uriMidCopy, new ByteArrayInputStream(payloadMidCopy));

        CountDownLatch copyEntered = new CountDownLatch(1);
        CountDownLatch copyProceed = new CountDownLatch(1);
        CountDownLatch copyDone = new CountDownLatch(1);
        TestableStorageActivity.copyEnteredLatch = copyEntered;
        TestableStorageActivity.copyProceedGate = copyProceed;
        TestableStorageActivity.copyFinishedLatch = copyDone;

        Intent launch = new Intent().putExtra(STORAGE_FILE_EXTRA, targetMidCopy.getAbsolutePath());
        ActivityController<TestableStorageActivity> controller =
            Robolectric.buildActivity(TestableStorageActivity.class, launch);
        TestableStorageActivity original = controller.setup().get();
        assertNotNull("Original activity must launch picker once",
            shadowOf(original).getNextStartedActivityForResult());
        original.onActivityResult(42, Activity.RESULT_OK, new Intent().setData(uriMidCopy));

        assertTrue("Copy must enter background executor", copyEntered.await(3, TimeUnit.SECONDS));
        assertFalse(original.isFinishing());

        // Trigger an unhandled configuration change (e.g. locale/density) while copy is still in flight.
        Configuration updatedConfig = new Configuration(original.getResources().getConfiguration());
        updatedConfig.fontScale += 0.25f;
        controller.configurationChange(updatedConfig);
        TestableStorageActivity recreated = controller.get();
        assertNotSame("Configuration change must create a replacement StorageActivity instance", original, recreated);
        assertNull("Recreated activity must NOT relaunch picker",
            shadowOf(recreated).getNextStartedActivityForResult());
        assertFalse("Replacement activity must stay alive while in-flight copy is still running",
            recreated.isFinishing());

        copyProceed.countDown();
        assertTrue("Background copy must complete", copyDone.await(3, TimeUnit.SECONDS));
        shadowOf(Looper.getMainLooper()).idle();

        assertTrue("Replacement activity must finish once in-flight copy completes", recreated.isFinishing());
        assertEquals("copied-across-recreation", Files.readString(targetMidCopy.toPath()));

        // Case 2: Configuration-change recreation after copy already completed (before main-thread finish runs) ->
        // replacement receives completed retained CopyState and finishes immediately in onCreate.
        File targetAfterCopy = new File(tempFolder.getRoot(), "recreated-after-copy.txt");
        Uri uriAfterCopy = Uri.parse("content://com.termux.api.test.storage/recreated-after-copy");
        byte[] payloadAfterCopy = "completed-before-recreation".getBytes(StandardCharsets.UTF_8);
        shadowOf(app.getContentResolver()).registerInputStream(uriAfterCopy, new ByteArrayInputStream(payloadAfterCopy));

        CountDownLatch copyEntered2 = new CountDownLatch(1);
        CountDownLatch copyProceed2 = new CountDownLatch(1);
        CountDownLatch copyDone2 = new CountDownLatch(1);
        TestableStorageActivity.copyEnteredLatch = copyEntered2;
        TestableStorageActivity.copyProceedGate = copyProceed2;
        TestableStorageActivity.copyFinishedLatch = copyDone2;

        Intent launch2 = new Intent().putExtra(STORAGE_FILE_EXTRA, targetAfterCopy.getAbsolutePath());
        ActivityController<TestableStorageActivity> controller2 =
            Robolectric.buildActivity(TestableStorageActivity.class, launch2);
        TestableStorageActivity original2 = controller2.setup().get();
        assertNotNull("Original activity must launch picker once",
            shadowOf(original2).getNextStartedActivityForResult());
        original2.onActivityResult(42, Activity.RESULT_OK, new Intent().setData(uriAfterCopy));

        assertTrue(copyEntered2.await(3, TimeUnit.SECONDS));
        // Let the background copy complete before configurationChange runs (without draining main looper yet).
        copyProceed2.countDown();
        assertTrue(copyDone2.await(3, TimeUnit.SECONDS));

        Configuration updatedConfig2 = new Configuration(original2.getResources().getConfiguration());
        updatedConfig2.fontScale += 0.25f;
        controller2.configurationChange(updatedConfig2);
        TestableStorageActivity recreatedAfterComplete = controller2.get();
        assertNotSame(original2, recreatedAfterComplete);
        assertTrue("Replacement activity recreated with completed CopyState must finish immediately in onCreate",
            recreatedAfterComplete.isFinishing());
        assertNull("Replacement activity must NOT relaunch picker",
            shadowOf(recreatedAfterComplete).getNextStartedActivityForResult());
        assertEquals("completed-before-recreation", Files.readString(targetAfterCopy.toPath()));

        // Case 3: Process death recreation (savedInstanceState has copying=true, getLastNonConfigurationInstance() is
        // null) -> replacement finishes immediately in onCreate without relaunching picker.
        File targetProcessDeath = new File(tempFolder.getRoot(), "recreated-process-death.txt");
        Uri uriProcessDeath = Uri.parse("content://com.termux.api.test.storage/recreated-process-death");
        byte[] payloadProcessDeath = "process-death-payload".getBytes(StandardCharsets.UTF_8);
        shadowOf(app.getContentResolver()).registerInputStream(
            uriProcessDeath, new ByteArrayInputStream(payloadProcessDeath));

        CountDownLatch copyEntered3 = new CountDownLatch(1);
        CountDownLatch copyProceed3 = new CountDownLatch(1);
        CountDownLatch copyDone3 = new CountDownLatch(1);
        TestableStorageActivity.copyEnteredLatch = copyEntered3;
        TestableStorageActivity.copyProceedGate = copyProceed3;
        TestableStorageActivity.copyFinishedLatch = copyDone3;

        Intent launch3 = new Intent().putExtra(STORAGE_FILE_EXTRA, targetProcessDeath.getAbsolutePath());
        ActivityController<TestableStorageActivity> controller3 =
            Robolectric.buildActivity(TestableStorageActivity.class, launch3);
        TestableStorageActivity original3 = controller3.create().resume().get();
        assertNotNull("Original activity must launch picker once",
            shadowOf(original3).getNextStartedActivityForResult());
        original3.onActivityResult(42, Activity.RESULT_OK, new Intent().setData(uriProcessDeath));

        assertTrue(copyEntered3.await(3, TimeUnit.SECONDS));
        Bundle savedState3 = new Bundle();
        controller3.saveInstanceState(savedState3).destroy();
        copyProceed3.countDown();
        assertTrue(copyDone3.await(3, TimeUnit.SECONDS));
        shadowOf(Looper.getMainLooper()).idle();

        // Fresh ActivityController simulates process death where no non-configuration instance is retained.
        ActivityController<TestableStorageActivity> processDeathController =
            Robolectric.buildActivity(TestableStorageActivity.class, new Intent());
        TestableStorageActivity recreatedAfterProcessDeath = processDeathController.create(savedState3).get();
        assertTrue("Activity restored after process death while copying must finish immediately in onCreate",
            recreatedAfterProcessDeath.isFinishing());
        assertNull("Activity restored after process death must NOT relaunch picker",
            shadowOf(recreatedAfterProcessDeath).getNextStartedActivityForResult());
    }

    // -------------------------------------------------------------------------
    // S24-15: WallpaperAPI bounded decoding, OOM catch & bitmap recycle in finally
    // -------------------------------------------------------------------------

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(shadows = { SyncResultReturner.class, TrackingWallpaperManagerShadow.class })
    public void wallpaperServiceDownsamplesOversizedFileAndRecyclesBitmapEvenOnSetError() throws Exception {
        File pngFile = tempFolder.newFile("large.png");
        try (FileOutputStream fos = new FileOutputStream(pngFile)) {
            fos.write(createPngBytes(64, 64));
        }

        ConfigurableWallpaperService.maxWallpaperDimension = 16;
        ConfigurableWallpaperService.resultLatch = new CountDownLatch(1);
        ConfigurableWallpaperService service = Robolectric.buildService(ConfigurableWallpaperService.class)
            .create().get();
        service.onStartCommand(new Intent().putExtra("file", pngFile.getAbsolutePath()), 0, 1);

        assertTrue(ConfigurableWallpaperService.resultLatch.await(3, TimeUnit.SECONDS));
        assertTrue("Downsampled width must fit maxWallpaperDimension",
            TrackingWallpaperManagerShadow.lastWidth > 0 && TrackingWallpaperManagerShadow.lastWidth <= 16);
        assertTrue("Downsampled height must fit maxWallpaperDimension",
            TrackingWallpaperManagerShadow.lastHeight > 0 && TrackingWallpaperManagerShadow.lastHeight <= 16);
        Bitmap decoded = TrackingWallpaperManagerShadow.lastSetBitmap.get();
        assertNotNull(decoded);
        assertTrue("Bitmap must be recycled in onWallpaperResult finally", decoded.isRecycled());
        assertNull("result.wallpaper must be nulled out after recycle",
            ConfigurableWallpaperService.lastHandledResult.wallpaper);

        // Even when WallpaperManager.setBitmap throws IOException, bitmap must still be recycled in finally!
        TrackingWallpaperManagerShadow.resetTracking();
        TrackingWallpaperManagerShadow.throwOnSetBitmap.set(true);
        ConfigurableWallpaperService.resultLatch = new CountDownLatch(1);
        service.onStartCommand(new Intent().putExtra("file", pngFile.getAbsolutePath()), 0, 2);

        assertTrue(ConfigurableWallpaperService.resultLatch.await(3, TimeUnit.SECONDS));
        Bitmap failedBitmap = TrackingWallpaperManagerShadow.lastSetBitmap.get();
        assertNotNull(failedBitmap);
        assertTrue("Bitmap must still be recycled when setBitmap throws IOException", failedBitmap.isRecycled());
        assertNull(ConfigurableWallpaperService.lastHandledResult.wallpaper);
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(shadows = { SyncResultReturner.class, TrackingWallpaperManagerShadow.class })
    public void wallpaperServiceBoundsUrlDownloadBytesAndDownsamplesDownloadedBitmap() throws Exception {
        byte[] pngBytes = createPngBytes(64, 64);
        ConfigurableWallpaperService.maxWallpaperDimension = 16;
        ConfigurableWallpaperService.maxDownloadBytes = 1024 * 1024;
        ConfigurableWallpaperService.connections.put(
            "https://example.com/valid.png",
            new StubHttpConnection("https://example.com/valid.png", 200, "OK", "IMAGE/PNG", pngBytes.length, pngBytes)
        );
        ConfigurableWallpaperService.resultLatch = new CountDownLatch(1);

        ConfigurableWallpaperService service = Robolectric.buildService(ConfigurableWallpaperService.class)
            .create().get();
        service.onStartCommand(new Intent().putExtra("url", "https://example.com/valid.png"), 0, 1);

        assertTrue(ConfigurableWallpaperService.resultLatch.await(3, TimeUnit.SECONDS));
        assertTrue(SyncResultReturner.outputs.get(0).contains("Wallpaper set successfully!"));
        assertTrue(TrackingWallpaperManagerShadow.lastWidth <= 16);
        assertTrue(TrackingWallpaperManagerShadow.lastHeight <= 16);
        assertTrue(TrackingWallpaperManagerShadow.lastSetBitmap.get().isRecycled());

        // Oversized download (chunked / Content-Length = -1) must be rejected when exceeding maxDownloadBytes
        SyncResultReturner.reset();
        ConfigurableWallpaperService.maxDownloadBytes = 32;
        ConfigurableWallpaperService.connections.put(
            "https://example.com/huge.png",
            new StubHttpConnection("https://example.com/huge.png", 200, "OK", "image/png", -1L, pngBytes)
        );
        ConfigurableWallpaperService.resultLatch = new CountDownLatch(1);
        service.onStartCommand(new Intent().putExtra("url", "https://example.com/huge.png"), 0, 2);

        assertTrue(ConfigurableWallpaperService.resultLatch.await(3, TimeUnit.SECONDS));
        assertTrue("Oversized download must report size-limit error, got: " + SyncResultReturner.outputs.get(0),
            SyncResultReturner.outputs.get(0).toLowerCase().contains("size"));
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void wallpaperServiceCatchesOutOfMemoryErrorDuringDecode() throws Exception {
        File pngFile = tempFolder.newFile("oom.png");
        try (FileOutputStream fos = new FileOutputStream(pngFile)) {
            fos.write(createPngBytes(16, 16));
        }

        ConfigurableWallpaperService.throwOomOnDecode = true;
        ConfigurableWallpaperService.resultLatch = new CountDownLatch(1);
        ConfigurableWallpaperService service = Robolectric.buildService(ConfigurableWallpaperService.class)
            .create().get();
        service.onStartCommand(new Intent().putExtra("file", pngFile.getAbsolutePath()), 0, 1);

        assertTrue("OOM must be caught and reported instead of killing coordinator thread",
            ConfigurableWallpaperService.resultLatch.await(3, TimeUnit.SECONDS));
        assertTrue(SyncResultReturner.outputs.get(0).contains("too large"));
    }

    // -------------------------------------------------------------------------
    // S24-16: WallpaperService HTTP status, timeout override, real error & onDestroy race
    // -------------------------------------------------------------------------

    @Test
    public void wallpaperServiceChecksHttpStatusUsesTimeoutOverrideAndReportsRealErrorCause() throws Exception {
        ConfigurableWallpaperService.customTimeoutMillis = 1234L;
        StubHttpConnection notFound = new StubHttpConnection(
            "https://example.com/missing.png", 404, "Not Found", "image/png", 0, new byte[0]);
        ConfigurableWallpaperService.connections.put("https://example.com/missing.png", notFound);
        ConfigurableWallpaperService.resultLatch = new CountDownLatch(1);

        ConfigurableWallpaperService service = Robolectric.buildService(ConfigurableWallpaperService.class)
            .create().get();
        service.onStartCommand(new Intent().putExtra("url", "https://example.com/missing.png"), 0, 1);

        assertTrue(ConfigurableWallpaperService.resultLatch.await(3, TimeUnit.SECONDS));
        assertEquals("setConnectTimeout must use getDownloadTimeoutMillis()", 1234, notFound.getConnectTimeout());
        assertEquals("setReadTimeout must use getDownloadTimeoutMillis()", 1234, notFound.getReadTimeout());
        assertTrue("HTTP 404 must be reported instead of decoding error page, got: " + SyncResultReturner.outputs.get(0),
            SyncResultReturner.outputs.get(0).contains("404"));

        // Invalid HTTP response (-1) must also be rejected rather than falling through to body decoding.
        SyncResultReturner.reset();
        StubHttpConnection invalidStatus = new StubHttpConnection(
            "https://example.com/malformed.png", -1, null, "image/png", 4, new byte[]{1, 2, 3, 4});
        ConfigurableWallpaperService.connections.put("https://example.com/malformed.png", invalidStatus);
        ConfigurableWallpaperService.resultLatch = new CountDownLatch(1);
        service.onStartCommand(new Intent().putExtra("url", "https://example.com/malformed.png"), 0, 2);

        assertTrue(ConfigurableWallpaperService.resultLatch.await(3, TimeUnit.SECONDS));
        assertTrue("HTTP -1 must be rejected as an error, got: " + SyncResultReturner.outputs.get(0),
            SyncResultReturner.outputs.get(0).contains("HTTP error -1"));

        // IOException cause must be surfaced instead of hardcoded "Unknown host!"
        SyncResultReturner.reset();
        ConfigurableWallpaperService.openConnectionException = new IOException("TLS handshake failed");
        ConfigurableWallpaperService.resultLatch = new CountDownLatch(1);
        service.onStartCommand(new Intent().putExtra("url", "https://example.com/tls.png"), 0, 3);

        assertTrue(ConfigurableWallpaperService.resultLatch.await(3, TimeUnit.SECONDS));
        String errorOutput = SyncResultReturner.outputs.get(0);
        assertTrue("Real IOException message must be reported, got: " + errorOutput,
            errorOutput.contains("TLS handshake failed"));
        assertFalse("Must not hardcode 'Unknown host!' for non-DNS IOExceptions",
            errorOutput.contains("Unknown host!"));
    }

    @Test
    public void wallpaperServiceOnDestroyRaceBeforeActiveCancellerSetCancelsDownload() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ConfigurableWallpaperService.downloadExecutorEnteredLatch = entered;
        ConfigurableWallpaperService.beforeCreateDownloadExecutorGate = release;
        ConfigurableWallpaperService.resultLatch = new CountDownLatch(1);

        ConfigurableWallpaperService service = Robolectric.buildService(ConfigurableWallpaperService.class)
            .create().get();
        service.onStartCommand(new Intent().putExtra("url", "https://example.com/race.png"), 0, 1);

        // Wait until coordinator is inside runSequentialUrlDownload() BEFORE activeRequestCanceller.set(...)
        assertTrue(entered.await(3, TimeUnit.SECONDS));

        // Call onDestroy() BEFORE activeRequestCanceller is published
        service.onDestroy();

        // Release coordinator to publish activeRequestCanceller and check destroyed flag
        release.countDown();

        assertTrue(ConfigurableWallpaperService.resultLatch.await(3, TimeUnit.SECONDS));
        assertEquals("Destroyed service must not open a new network connection after onDestroy()",
            0, ConfigurableWallpaperService.openConnectionCalls.get());
        assertEquals(1, ConfigurableWallpaperService.ioExecutors.size());
        assertTrue("ioExecutor must be shut down when destroyed flag is observed",
            ConfigurableWallpaperService.ioExecutors.get(0).isShutdown());
        assertTrue(ConfigurableWallpaperService.ioExecutors.get(0).awaitTermination(3, TimeUnit.SECONDS));
    }
}
