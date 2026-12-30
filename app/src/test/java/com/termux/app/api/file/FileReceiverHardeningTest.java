package com.termux.app.api.file;

import android.app.AlertDialog;
import android.app.Application;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.Uri;
import android.os.Looper;

import com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_SERVICE;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class)
public class FileReceiverHardeningTest {
    public static class QueuedActivity extends FileReceiverActivity {
        final ArrayDeque<Runnable> worker = new ArrayDeque<>();

        @Override File receiveDirectory() { return new File(getCacheDir(), "received"); }
        @Override Executor receiveExecutor() { return worker::add; }

        void runNextWorkerTask() throws Exception {
            var task = new FutureTask<Void>(worker.remove(), null);
            new Thread(task, "TestReceiveWorker").start();
            task.get(5, TimeUnit.SECONDS);
        }
    }

    public static class NullStreamProvider extends ContentProvider {
        @Override public boolean onCreate() { return true; }
        @Override public String getType(Uri uri) { return "application/octet-stream"; }
        @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) {
            assertNotEquals(Looper.getMainLooper(), Looper.myLooper());
            return null;
        }
        @Override public AssetFileDescriptor openAssetFile(Uri uri, String mode) {
            assertNotEquals(Looper.getMainLooper(), Looper.myLooper());
            return null;
        }
        @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
        @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { throw new UnsupportedOperationException(); }
        @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
    }

    @Test
    public void contentOpenAndSaveRunOnTheWorkerBeforeStartingTermuxOnMain() throws Exception {
        Uri uri = Uri.parse("content://files/note");
        try (var controller = Robolectric.buildActivity(QueuedActivity.class, share(uri)).create()) {
            QueuedActivity activity = controller.get();
            AtomicInteger workerCalls = new AtomicInteger();
            Shadows.shadowOf(activity.getContentResolver()).registerInputStreamSupplier(uri, () -> {
                assertNotEquals(Looper.getMainLooper(), Looper.myLooper());
                workerCalls.incrementAndGet();
                return new ByteArrayInputStream(new byte[]{1, 2, 3}) {
                    @Override public synchronized int read(byte[] buffer, int offset, int length) {
                        assertNotEquals(Looper.getMainLooper(), Looper.myLooper());
                        int count = super.read(buffer, offset, length);
                        if (count != -1) workerCalls.incrementAndGet();
                        return count;
                    }
                    @Override public void close() {
                        assertNotEquals(Looper.getMainLooper(), Looper.myLooper());
                        workerCalls.incrementAndGet();
                    }
                };
            });
            controller.start().resume();
            assertEquals(0, workerCalls.get());
            activity.runNextWorkerTask();
            assertEquals(1, workerCalls.get());
            mainIdle();

            AlertDialog name = ShadowAlertDialog.getLatestAlertDialog();
            assertTrue(name.isShowing());
            name.getButton(DialogInterface.BUTTON_NEUTRAL).performClick();
            mainIdle();
            assertFalse(name.isShowing());
            assertFalse(activity.isFinishing());
            assertEquals(1, workerCalls.get());
            activity.runNextWorkerTask();
            assertEquals(3, workerCalls.get());
            assertNull(Shadows.shadowOf(activity).getNextStartedService());
            mainIdle();
            assertTrue(activity.isFinishing());
            Intent service = Shadows.shadowOf(activity).getNextStartedService();
            assertEquals(TERMUX_SERVICE.ACTION_SERVICE_EXECUTE, service.getAction());
            assertEquals(activity.receiveDirectory().getCanonicalPath(), service.getStringExtra(TERMUX_SERVICE.EXTRA_WORKDIR));
            assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(activity.receiveDirectory().toPath().resolve("note")));
        }
    }

    @Test
    public void nullProviderStreamShowsOnlyAnErrorAndReplacementCannotFinishTheNewIntent() throws Exception {
        Uri uri = Uri.parse("content://files/missing");
        Robolectric.setupContentProvider(NullStreamProvider.class, uri.getAuthority());
        AlertDialog lastError;
        try (var controller = Robolectric.buildActivity(QueuedActivity.class, share(uri)).create()) {
            QueuedActivity activity = controller.get();
            controller.start().resume();
            activity.runNextWorkerTask();
            mainIdle();
            AlertDialog missing = ShadowAlertDialog.getLatestAlertDialog();
            assertTrue(missing.isShowing());
            assertTrue(Shadows.shadowOf(missing).getMessage().toString().contains("did not return a file stream"));
            assertEquals(android.view.View.GONE, missing.getButton(DialogInterface.BUTTON_NEUTRAL).getVisibility());

            controller.pause().newIntent(new Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TITLE, "replacement").putExtra(Intent.EXTRA_TEXT, "new draft")).resume();
            mainIdle();
            assertFalse(missing.isShowing());
            assertFalse(activity.isFinishing());
            AlertDialog replacement = ShadowAlertDialog.getLatestAlertDialog();
            assertTrue(replacement.isShowing());
            assertEquals(android.view.View.VISIBLE, replacement.getButton(DialogInterface.BUTTON_NEUTRAL).getVisibility());

            activity.promptNameAndSave(null, "invalid");
            mainIdle();
            assertFalse(replacement.isShowing());
            lastError = ShadowAlertDialog.getLatestAlertDialog();
            assertTrue(lastError.isShowing());
            assertTrue(Shadows.shadowOf(lastError).getMessage().toString().contains("no input stream"));
        }
        assertFalse(lastError.isShowing());
        mainIdle();
    }

    @Test
    public void aSupersededOpenClosesItsStreamWithoutReplacingTheNewPrompt() throws Exception {
        Uri uri = Uri.parse("content://files/late");
        try (var controller = Robolectric.buildActivity(QueuedActivity.class, share(uri)).create()) {
            QueuedActivity activity = controller.get();
            AtomicInteger closes = new AtomicInteger();
            Shadows.shadowOf(activity.getContentResolver()).registerInputStream(uri, new ByteArrayInputStream(new byte[0]) {
                @Override public void close() { closes.incrementAndGet(); }
            });
            controller.start().resume();
            activity.runNextWorkerTask(); // The stream has opened but the UI callback is still queued.
            controller.pause().newIntent(new Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TITLE, "new").putExtra(Intent.EXTRA_TEXT, "new draft")).resume();
            AlertDialog replacement = ShadowAlertDialog.getLatestAlertDialog();
            mainIdle();
            assertSame(replacement, ShadowAlertDialog.getLatestAlertDialog());
            assertTrue(replacement.isShowing());
            activity.runNextWorkerTask();
            assertEquals(1, closes.get());
            assertFalse(activity.isFinishing());
            replacement.dismiss();
            mainIdle();
            activity.runNextWorkerTask(); // Close the replacement's text stream as well.
        }
    }

    @Test
    public void publishingAFileReplacesADestinationLinkWithoutWritingToItsTarget() throws Exception {
        try (var controller = Robolectric.buildActivity(QueuedActivity.class).create()) {
            QueuedActivity activity = controller.get();
            Path directory = Files.createDirectories(activity.receiveDirectory().toPath());
            Path sentinel = Files.writeString(activity.getCacheDir().toPath().resolve("outside"), "untouched");
            Path destination = Files.createSymbolicLink(directory.resolve("note"), sentinel);
            activity.saveStreamWithName(new ByteArrayInputStream(new byte[]{9}), "note");
            assertFalse(Files.isSymbolicLink(destination));
            assertEquals("untouched", Files.readString(sentinel));
            assertArrayEquals(new byte[]{9}, Files.readAllBytes(destination));
        }
    }

    private static Intent share(Uri uri) {
        return new Intent(Intent.ACTION_SEND).setType("application/octet-stream").putExtra(Intent.EXTRA_STREAM, uri);
    }

    private static void mainIdle() {
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }
}
