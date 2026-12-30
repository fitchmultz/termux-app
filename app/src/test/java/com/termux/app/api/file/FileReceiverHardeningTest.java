package com.termux.app.api.file;

import android.app.AlertDialog;
import android.app.Application;
import android.content.ContentProvider;
import android.content.ClipData;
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
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CountDownLatch;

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
            activity.saveStreamWithName(new ByteArrayInputStream(new byte[]{9}), "note", () -> false);
            assertFalse(Files.isSymbolicLink(destination));
            assertEquals("untouched", Files.readString(sentinel));
            assertArrayEquals(new byte[]{9}, Files.readAllBytes(destination));
        }
    }

    @Test public void sharesAcceptClipDataAndSanitizeTextNamesBeforeSaving() throws Exception {
        Uri uri = Uri.parse("content://files/clip-note");
        Intent clip = new Intent(Intent.ACTION_SEND).setType("application/octet-stream");
        clip.setClipData(ClipData.newRawUri("clip-note", uri));
        try (var controller = Robolectric.buildActivity(QueuedActivity.class, clip).create()) {
            var activity = controller.get();
            Shadows.shadowOf(activity.getContentResolver()).registerInputStream(uri, new ByteArrayInputStream(new byte[]{8}));
            controller.start().resume();
            activity.runNextWorkerTask();
            mainIdle();
            ShadowAlertDialog.getLatestAlertDialog().getButton(DialogInterface.BUTTON_NEUTRAL).performClick();
            mainIdle();
            activity.runNextWorkerTask();
            assertArrayEquals(new byte[]{8}, Files.readAllBytes(activity.receiveDirectory().toPath().resolve("clip-note")));
            mainIdle();
        }
        for (String extra : new String[]{Intent.EXTRA_SUBJECT, Intent.EXTRA_TITLE}) {
            Intent text = new Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, "a plain note").putExtra(extra, "../folder\\note");
            try (var controller = Robolectric.buildActivity(QueuedActivity.class, text).create().start().resume()) {
                var activity = controller.get();
                ShadowAlertDialog.getLatestAlertDialog().getButton(DialogInterface.BUTTON_NEUTRAL).performClick();
                mainIdle();
                activity.runNextWorkerTask();
                assertEquals("a plain note", Files.readString(activity.receiveDirectory().toPath().resolve(".._folder_note.txt")));
                mainIdle();
            }
        }
    }

    @Test public void fileViewsRejectPrivateTargetsAndFifosWithoutReadingThem() throws Exception {
        Path outside = Files.createTempDirectory("termux-file-view-");
        Path alias = outside.resolve("alias");
        Path fifo = outside.resolve("pipe");
        Path regular = Files.writeString(outside.resolve("note.txt"), "readable");
        try (var controller = Robolectric.buildActivity(QueuedActivity.class).create()) {
            var activity = controller.get();
            Path secret = Files.writeString(activity.getFilesDir().toPath().resolve("private.txt"), "private");
            Files.createSymbolicLink(alias, secret);
            assertEquals(0, new ProcessBuilder("mkfifo", fifo.toString()).start().waitFor());
            // Keep a writer present so a regression reports an unexpected prompt rather than hanging.
            try (var open = FileChannel.open(fifo, java.nio.file.StandardOpenOption.READ, java.nio.file.StandardOpenOption.WRITE)) {
                assertTrue(open.isOpen());
                activity.setIntent(new Intent(Intent.ACTION_VIEW, Uri.fromFile(alias.toFile())));
                controller.start().resume();
                activity.runNextWorkerTask();
                mainIdle();
                assertTrue(Shadows.shadowOf(ShadowAlertDialog.getLatestAlertDialog()).getMessage().toString().contains("private Termux file"));
                controller.pause().newIntent(new Intent(Intent.ACTION_VIEW, Uri.fromFile(fifo.toFile()))).resume();
                activity.runNextWorkerTask();
                mainIdle();
                assertTrue(Shadows.shadowOf(ShadowAlertDialog.getLatestAlertDialog()).getMessage().toString().contains("Not a regular file"));
            }
            controller.pause().newIntent(new Intent(Intent.ACTION_VIEW, Uri.fromFile(regular.toFile()))).resume();
            activity.runNextWorkerTask();
            mainIdle();
            var name = ShadowAlertDialog.getLatestAlertDialog();
            assertEquals(android.view.View.VISIBLE, name.getButton(DialogInterface.BUTTON_NEUTRAL).getVisibility());
            name.dismiss();
            mainIdle();
            activity.runNextWorkerTask(); // Close the regular file before deleting the fixture.
        } finally {
            Files.deleteIfExists(alias);
            Files.deleteIfExists(fifo);
            Files.deleteIfExists(regular);
            Files.delete(outside);
        }
    }

    @Test public void fileSharesApplyTheSamePrivateFileAndFifoChecksToStreamAndClipData() throws Exception {
        Path outside = Files.createTempDirectory("termux-file-share-");
        Path fifo = outside.resolve("pipe");
        try (var controller = Robolectric.buildActivity(QueuedActivity.class).create()) {
            var activity = controller.get();
            // Sandbox equivalent of /data/data/com.termux/shared_prefs/com.termux_preferences.xml.
            Path prefs = Files.createDirectories(activity.getDataDir().toPath().resolve("shared_prefs"));
            Path secret = Files.writeString(prefs.resolve("com.termux_preferences.xml"), "<map/>");
            activity.setIntent(share(Uri.fromFile(secret.toFile())));
            controller.start().resume();
            activity.runNextWorkerTask();
            mainIdle();
            assertTrue(Shadows.shadowOf(ShadowAlertDialog.getLatestAlertDialog()).getMessage().toString().contains("private Termux file"));

            assertEquals(0, new ProcessBuilder("mkfifo", fifo.toString()).start().waitFor());
            try (var open = FileChannel.open(fifo, java.nio.file.StandardOpenOption.READ, java.nio.file.StandardOpenOption.WRITE)) {
                assertTrue(open.isOpen());
                Intent clip = new Intent(Intent.ACTION_SEND).setType("application/octet-stream");
                clip.setClipData(ClipData.newRawUri("pipe", Uri.fromFile(fifo.toFile())));
                controller.pause().newIntent(clip).resume();
                activity.runNextWorkerTask();
                mainIdle();
                assertTrue(Shadows.shadowOf(ShadowAlertDialog.getLatestAlertDialog()).getMessage().toString().contains("Not a regular file"));
            }
        } finally {
            Files.deleteIfExists(fifo);
            Files.delete(outside);
        }
    }

    @Test public void replacingTheIntentDuringAReadDoesNotPublishTheOldFile() throws Exception {
        var firstRead = new CountDownLatch(1);
        var resumeRead = new CountDownLatch(1);
        var reads = new AtomicInteger();
        var closes = new AtomicInteger();
        Uri uri = Uri.parse("content://files/replace");
        try (var controller = Robolectric.buildActivity(QueuedActivity.class, share(uri)).create()) {
            var activity = controller.get();
            Path directory = Files.createDirectories(activity.receiveDirectory().toPath());
            Path destination = Files.writeString(directory.resolve("replace"), "existing");
            Shadows.shadowOf(activity.getContentResolver()).registerInputStream(uri, new InputStream() {
                @Override public int read() { throw new AssertionError("Expected a bulk read"); }
                @Override public int read(byte[] buffer, int offset, int length) {
                    if (reads.incrementAndGet() != 1) return -1;
                    firstRead.countDown();
                    try {
                        assertTrue(resumeRead.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        throw new AssertionError(e);
                    }
                    buffer[offset] = 9;
                    return 1;
                }
                @Override public void close() { closes.incrementAndGet(); }
            });
            controller.start().resume();
            activity.runNextWorkerTask();
            mainIdle();
            ShadowAlertDialog.getLatestAlertDialog().getButton(DialogInterface.BUTTON_NEUTRAL).performClick();
            mainIdle();
            var save = new FutureTask<Void>(activity.worker.remove(), null);
            new Thread(save, "TestSupersededSave").start();
            try {
                assertTrue(firstRead.await(5, TimeUnit.SECONDS));
                controller.pause().newIntent(new Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, "replacement")).resume();
            } finally {
                resumeRead.countDown();
            }
            save.get(5, TimeUnit.SECONDS);
            assertEquals(1, reads.get());
            assertEquals(1, closes.get());
            assertEquals("existing", Files.readString(destination));
            try (var files = Files.list(directory)) { assertEquals(1, files.count()); }
            mainIdle();
            assertFalse(activity.isFinishing());
            assertNull(Shadows.shadowOf(activity).getNextStartedService());
        }
    }

    private static Intent share(Uri uri) {
        return new Intent(Intent.ACTION_SEND).setType("application/octet-stream").putExtra(Intent.EXTRA_STREAM, uri);
    }

    private static void mainIdle() {
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }
}
