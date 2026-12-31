package com.termux.app.api.file;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.PackageManager;

import com.termux.shared.termux.TermuxConstants.TERMUX_APP;
import com.termux.shared.termux.settings.properties.TermuxAppSharedProperties;

import org.junit.Assert;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Robolectric;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

@RunWith(RobolectricTestRunner.class)
@Config(application = android.app.Application.class)
public class FileReceiverActivityTest {

    @Test
    public void queuedComponentUpdateUsesOnlyApplicationContextAfterActivityDestruction() {
        Context app = RuntimeEnvironment.getApplication();
        var properties = TermuxAppSharedProperties.init(app);
        var packageManager = app.getPackageManager();
        var share = new ComponentName(app, TERMUX_APP.FILE_SHARE_RECEIVER_ACTIVITY_CLASS_NAME);
        var view = new ComponentName(app, TERMUX_APP.FILE_VIEW_RECEIVER_ACTIVITY_CLASS_NAME);
        int expectedShare = componentState(!properties.isFileShareReceiverDisabled());
        int expectedView = componentState(!properties.isFileViewReceiverDisabled());
        packageManager.setComponentEnabledSetting(share, componentState(properties.isFileShareReceiverDisabled()),
            PackageManager.DONT_KILL_APP);
        packageManager.setComponentEnabledSetting(view, componentState(properties.isFileViewReceiverDisabled()),
            PackageManager.DONT_KILL_APP);

        var worker = new ArrayDeque<Runnable>();
        Activity activity;
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            activity = controller.get();
            Context caller = new ContextWrapper(activity) {
                @Override public Context getApplicationContext() {
                    Assert.assertFalse("The caller has been destroyed", activity.isDestroyed());
                    return super.getApplicationContext();
                }

                @Override public PackageManager getPackageManager() {
                    throw new AssertionError("Component updates must not use the activity context");
                }
            };
            FileReceiverActivity.updateFileReceiverActivityComponentsState(caller, worker::add);
            Assert.assertNotEquals(expectedShare, packageManager.getComponentEnabledSetting(share));
            Assert.assertNotEquals(expectedView, packageManager.getComponentEnabledSetting(view));
        }
        Assert.assertTrue(activity.isDestroyed());
        worker.remove().run();
        Assert.assertEquals(expectedShare, packageManager.getComponentEnabledSetting(share));
        Assert.assertEquals(expectedView, packageManager.getComponentEnabledSetting(view));
    }

    private static int componentState(boolean enabled) {
        return enabled ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED : PackageManager.COMPONENT_ENABLED_STATE_DISABLED;
    }

    private static final class ReceivedInput extends InputStream {
        int closes;
        int reads;
        boolean fail;
        int remaining = 3;
        @Override public int read() throws IOException {
            reads++;
            if (fail) throw new IOException("Provider read failed");
            return remaining-- > 0 ? 42 : -1;
        }
        @Override public void close() { closes++; }
    }

    public static class InlineActivity extends FileReceiverActivity {
        @Override java.util.concurrent.Executor receiveExecutor() { return Runnable::run; }
    }

    public static class ReceivingActivity extends InlineActivity {
        final List<ReceivedInput> opened = new ArrayList<>();
        @Override File receiveDirectory() { return new File(getCacheDir(), "received"); }

        @Override void handleContentUri(android.net.Uri uri, String title) {
            ReceivedInput input = new ReceivedInput();
            opened.add(input);
            promptNameAndSave(input, title);
        }
    }

    @Test
    public void resumingKeepsOnePromptAndANewIntentReplacesItsOwnedInput() {
        android.content.Intent first = new android.content.Intent(android.content.Intent.ACTION_SEND)
            .setType("application/octet-stream")
            .putExtra(android.content.Intent.EXTRA_STREAM, android.net.Uri.parse("content://received/first"));
        ReceivingActivity activity;
        try (var controller = Robolectric.buildActivity(ReceivingActivity.class, first).create().start().resume()) {
            activity = controller.get();
            android.app.AlertDialog firstDialog = ShadowAlertDialog.getLatestAlertDialog();
            controller.pause().resume();
            Assert.assertEquals(1, activity.opened.size());
            Assert.assertSame(firstDialog, ShadowAlertDialog.getLatestAlertDialog());
            Assert.assertEquals(0, activity.opened.get(0).closes);

            android.content.Intent next = new android.content.Intent(first)
                .putExtra(android.content.Intent.EXTRA_STREAM, android.net.Uri.parse("content://received/next"));
            controller.pause().newIntent(next).resume();
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
            Assert.assertEquals(2, activity.opened.size());
            Assert.assertEquals(next, activity.getIntent());
            Assert.assertFalse(firstDialog.isShowing());
            Assert.assertNotSame(firstDialog, ShadowAlertDialog.getLatestAlertDialog());
            Assert.assertEquals(1, activity.opened.get(0).closes);
            Assert.assertEquals(0, activity.opened.get(1).closes);
            Assert.assertFalse(activity.isFinishing());
        }
        Assert.assertEquals(1, activity.opened.get(1).closes);
    }

    @Test
    public void receivedInputsCloseOnSaveValidationFailureAndReadFailure() throws IOException {
        try (var controller = Robolectric.buildActivity(ReceivingActivity.class).create()) {
            ReceivingActivity activity = controller.get();
            ReceivedInput invalid = new ReceivedInput();
            Assert.assertThrows(IOException.class, () -> activity.saveStreamWithName(invalid, "", () -> false));
            Assert.assertEquals(0, invalid.reads);
            Assert.assertEquals(1, invalid.closes);

            ReceivedInput saved = new ReceivedInput();
            File output = activity.saveStreamWithName(saved, "saved", () -> false);
            Assert.assertEquals(1, saved.closes);
            Assert.assertEquals(new File(activity.receiveDirectory(), "saved").getCanonicalFile(), output);
            Assert.assertEquals(3, output.length());

            ReceivedInput failed = new ReceivedInput();
            failed.fail = true;
            Assert.assertThrows(IOException.class, () -> activity.saveStreamWithName(failed, "failed", () -> false));
            Assert.assertEquals(1, failed.reads);
            Assert.assertEquals(1, failed.closes);

            for (String traversal : new String[]{"..", ".", "../escape", "sub/file", "sub\\file", "bad\0name"}) {
                ReceivedInput rejected = new ReceivedInput();
                Assert.assertThrows("Expected rejection for " + traversal, IOException.class,
                    () -> activity.saveStreamWithName(rejected, traversal, () -> false));
                Assert.assertEquals(0, rejected.reads);
                Assert.assertEquals(1, rejected.closes);
            }
            Assert.assertFalse(new File(activity.getCacheDir(), "escape").exists());
        }
    }

    @Test
    public void aFailedCopyDoesNotModifyAnExistingDownload() throws IOException {
        try (var controller = Robolectric.buildActivity(ReceivingActivity.class).create()) {
            ReceivingActivity activity = controller.get();
            java.nio.file.Path directory = activity.receiveDirectory().toPath();
            java.nio.file.Files.createDirectories(directory);
            java.nio.file.Path file = java.nio.file.Files.writeString(directory.resolve("existing"), "previous");
            InputStream interrupted = new InputStream() {
                private boolean read;
                @Override public int read() { throw new AssertionError("Expected buffered copy"); }
                @Override public int read(byte[] buffer, int offset, int length) throws IOException {
                    if (read) throw new IOException("Interrupted provider stream");
                    read = true;
                    buffer[offset] = 42;
                    return 1;
                }
            };
            Assert.assertThrows(IOException.class, () -> activity.saveStreamWithName(interrupted, "existing", () -> false));
            Assert.assertEquals("previous", java.nio.file.Files.readString(file));
            Assert.assertArrayEquals(new String[]{"existing"}, activity.receiveDirectory().list());
        }
    }

    @Test
    public void pendingInputsCloseOnceOnCancelDismissAndDestruction() {
        ReceivedInput cancelled = new ReceivedInput();
        try (var controller = Robolectric.buildActivity(InlineActivity.class).create()) {
            controller.get().promptNameAndSave(cancelled, "cancel");
            ShadowAlertDialog.getLatestAlertDialog().getButton(android.content.DialogInterface.BUTTON_NEGATIVE).performClick();
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
            Assert.assertEquals(1, cancelled.closes);
        }
        Assert.assertEquals(1, cancelled.closes);

        ReceivedInput destroyed = new ReceivedInput();
        android.app.AlertDialog dialog;
        try (var controller = Robolectric.buildActivity(InlineActivity.class).create()) {
            controller.get().promptNameAndSave(destroyed, "destroy");
            dialog = ShadowAlertDialog.getLatestAlertDialog();
        }
        dialog.dismiss();
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        Assert.assertEquals(1, destroyed.closes);
    }

    @Test
    public void testIsSharedTextAnUrl() {
        List<String> validUrls = new ArrayList<>();
        validUrls.add("http://example.com");
        validUrls.add("https://example.com");
        validUrls.add("https://example.com/path/parameter=foo");
        validUrls.add("magnet:?xt=urn:btih:d540fc48eb12f2833163eed6421d449dd8f1ce1f&dn=Ubuntu+desktop+19.04+%2864bit%29&tr=udp%3A%2F%2Ftracker.openbittorrent.com%3A80&tr=udp%3A%2F%2Ftracker.publicbt.com%3A80&tr=udp%3A%2F%2Ftracker.ccc.de%3A80");
        for (String url : validUrls) {
            Assert.assertTrue(FileReceiverActivity.isSharedTextAnUrl(url));
        }

        List<String> invalidUrls = new ArrayList<>();
        invalidUrls.add("a test with example.com");
        invalidUrls.add("");
        invalidUrls.add(null);
        for (String url : invalidUrls) {
            Assert.assertFalse(FileReceiverActivity.isSharedTextAnUrl(url));
        }
    }
}
