package com.termux.api.apis;

import android.app.Application;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.service.notification.StatusBarNotification;
import android.util.JsonWriter;

import com.termux.api.TermuxApiReceiver;
import com.termux.api.util.ResultReturner;
import com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_SERVICE;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowClipboardManager;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static android.os.Process.myUserHandle;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(
    sdk = 37,
    application = Application.class,
    shadows = {
        NotificationAndClipboardHardeningTest.SyncCommandIO.class,
        NotificationAndClipboardHardeningTest.CountingClipboardShadow.class
    }
)
public class NotificationAndClipboardHardeningTest {

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    private final Application app = RuntimeEnvironment.getApplication();

    @Implements(value = ResultReturner.class, isInAndroidSdk = false)
    public static class SyncCommandIO {
        static String stdin = "";
        static String stdout;
        static Runnable beforeWrite;

        @Implementation
        protected static void returnData(BroadcastReceiver receiver, Context context, Intent intent,
                ResultReturner.ResultWriter writer, Runnable onFinished) throws Exception {
            if (writer instanceof ResultReturner.WithInput input) {
                input.setInput(new ByteArrayInputStream(stdin.getBytes(StandardCharsets.UTF_8)));
            }
            StringWriter output = new StringWriter();
            if (writer != null) {
                if (beforeWrite != null) beforeWrite.run();
                writer.writeResult(new PrintWriter(output));
            }
            stdout = output.toString();
            if (onFinished != null) onFinished.run();
        }
    }

    @Implements(ClipboardManager.class)
    public static class CountingClipboardShadow extends ShadowClipboardManager {
        static final AtomicInteger getPrimaryClipCalls = new AtomicInteger();

        @Implementation
        @Override
        protected ClipData getPrimaryClip() {
            getPrimaryClipCalls.incrementAndGet();
            return super.getPrimaryClip();
        }
    }

    @Before
    public void setUp() {
        SyncCommandIO.stdin = "";
        SyncCommandIO.stdout = null;
        SyncCommandIO.beforeWrite = null;
        CountingClipboardShadow.getPrimaryClipCalls.set(0);
    }

    @After
    public void tearDown() {
        var listener = NotificationListAPI.NotificationService.get();
        if (listener != null) listener.onListenerDisconnected();
    }

    private static String runPosixSh(String[] shArgs, File workingDir) throws Exception {
        List<String> command = new ArrayList<>(shArgs.length + 1);
        command.add("/bin/sh");
        Collections.addAll(command, shArgs);
        ProcessBuilder pb = new ProcessBuilder(command).redirectErrorStream(true);
        if (workingDir != null) {
            pb.directory(workingDir);
        }
        Process process = pb.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue("/bin/sh command timed out", process.waitFor(10, TimeUnit.SECONDS));
        assertEquals("Unexpected /bin/sh exit status, output: " + output, 0, process.exitValue());
        return output;
    }

    // S23-1: Keep reply text out of shell program by passing it via argv positional parameter
    @Test
    public void notificationReplyPassesReplyViaArgvForDoubleQuotedTemplate() throws Exception {
        String template = "printf '%s|%s' \"$#\" \"$REPLY\"";
        String hostileReply = "$(echo INJECTED) `echo BACKTICK` \"; echo SEMI; \" 'single' \\\\ $HOME";
        Intent options = new Intent()
            .putExtra("id", "quoted-reply-test")
            .putExtra("button_text_1", "Reply")
            .putExtra("button_action_1", template);

        Notification notification = NotificationAPI.buildNotification(app, options).first.build();
        Notification.Action replyAction = notification.actions[0];
        Intent replyIntent = new Intent(shadowOf(replyAction.actionIntent).getSavedIntent());

        Bundle results = new Bundle();
        results.putCharSequence(replyAction.getRemoteInputs()[0].getResultKey(), hostileReply);
        RemoteInput.addResultsToIntent(replyAction.getRemoteInputs(), replyIntent, results);

        NotificationAPI.onReceiveReplyToNotification(new TermuxApiReceiver(), app, replyIntent);

        Intent started = shadowOf(app).getNextStartedService();
        assertNotNull(started);
        String[] args = started.getStringArrayExtra(TERMUX_SERVICE.EXTRA_ARGUMENTS);
        assertArrayEquals(
            new String[]{"-c", "REPLY=$1; shift; " + template, "_", hostileReply},
            args
        );
        assertEquals("0|" + hostileReply, runPosixSh(args, null));
    }

    @Test
    public void notificationReplyPreservesMultiwordWildcardReplyAsSingleArgument() throws Exception {
        tempFolder.newFile("alpha.txt");
        tempFolder.newFile("beta.txt");
        String template = "check() { printf '%d:%s' \"$#\" \"$1\"; }; check \"$REPLY\"";
        String replyText = "On my way *";
        Intent options = new Intent()
            .putExtra("id", "wildcard-reply-test")
            .putExtra("button_text_1", "Reply")
            .putExtra("button_action_1", template);

        Notification notification = NotificationAPI.buildNotification(app, options).first.build();
        Notification.Action replyAction = notification.actions[0];
        Intent replyIntent = new Intent(shadowOf(replyAction.actionIntent).getSavedIntent());

        Bundle results = new Bundle();
        results.putCharSequence(replyAction.getRemoteInputs()[0].getResultKey(), replyText);
        RemoteInput.addResultsToIntent(replyAction.getRemoteInputs(), replyIntent, results);

        NotificationAPI.onReceiveReplyToNotification(new TermuxApiReceiver(), app, replyIntent);

        Intent started = shadowOf(app).getNextStartedService();
        assertNotNull(started);
        String[] args = started.getStringArrayExtra(TERMUX_SERVICE.EXTRA_ARGUMENTS);
        assertArrayEquals(
            new String[]{"-c", "REPLY=$1; shift; " + template, "_", replyText},
            args
        );
        assertEquals("1:On my way *", runPosixSh(args, tempFolder.getRoot()));
    }

    @Test
    public void notificationReplyPreventsCommandInjectionForUnquotedTemplate() throws Exception {
        File marker = new File(tempFolder.getRoot(), "injected.marker");
        String template = "printf '%s\\n' $REPLY";
        String hostileReply = "$(touch " + marker.getAbsolutePath() + ") "
            + "`touch " + marker.getAbsolutePath() + "` "
            + "\";touch_" + marker.getAbsolutePath() + ";\"";
        Intent options = new Intent()
            .putExtra("id", "bare-reply-test")
            .putExtra("button_text_1", "Reply")
            .putExtra("button_action_1", template);

        Notification notification = NotificationAPI.buildNotification(app, options).first.build();
        Notification.Action replyAction = notification.actions[0];
        Intent replyIntent = new Intent(shadowOf(replyAction.actionIntent).getSavedIntent());

        Bundle results = new Bundle();
        results.putCharSequence(replyAction.getRemoteInputs()[0].getResultKey(), hostileReply);
        RemoteInput.addResultsToIntent(replyAction.getRemoteInputs(), replyIntent, results);

        NotificationAPI.onReceiveReplyToNotification(new TermuxApiReceiver(), app, replyIntent);

        Intent started = shadowOf(app).getNextStartedService();
        assertNotNull(started);
        String[] args = started.getStringArrayExtra(TERMUX_SERVICE.EXTRA_ARGUMENTS);
        assertArrayEquals(
            new String[]{"-c", "REPLY=$1; shift; " + template, "_", hostileReply},
            args
        );
        String output = runPosixSh(args, tempFolder.getRoot());
        assertFalse("Hostile reply must never execute shell commands", marker.exists());
        assertTrue(output.contains("$(touch"));
        assertTrue(output.contains("`touch"));
    }

    // S23-2: Each notification reply button gets a unique PendingIntent identity + explicit FLAG_MUTABLE
    @Test
    public void replyButtonsAcrossNotificationsHaveUniqueMutablePendingIntents() {
        Intent notifA = new Intent()
            .putExtra("id", "notif-a")
            .putExtra("button_text_1", "Reply A")
            .putExtra("button_action_1", "reply-a \"$REPLY\"");
        Intent notifB = new Intent()
            .putExtra("id", "notif-b")
            .putExtra("button_text_1", "Reply B")
            .putExtra("button_action_1", "reply-b \"$REPLY\"");

        Notification builtA = NotificationAPI.buildNotification(app, notifA).first.build();
        Notification builtB = NotificationAPI.buildNotification(app, notifB).first.build();

        PendingIntent piA = builtA.actions[0].actionIntent;
        PendingIntent piB = builtB.actions[0].actionIntent;

        assertNotEquals("Different notifications must not share a reply PendingIntent", piA, piB);
        assertFalse("Reply PendingIntent must be mutable for RemoteInput", piA.isImmutable());
        assertFalse("Reply PendingIntent must be mutable for RemoteInput", piB.isImmutable());

        int expectedFlags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE;
        assertEquals(expectedFlags, shadowOf(piA).getFlags() & expectedFlags);
        assertEquals(expectedFlags, shadowOf(piB).getFlags() & expectedFlags);

        Intent savedA = shadowOf(piA).getSavedIntent();
        Intent savedB = shadowOf(piB).getSavedIntent();
        assertEquals("notif-a:1", savedA.getIdentifier());
        assertEquals("notif-b:1", savedB.getIdentifier());
        assertEquals("notif-a", savedA.getStringExtra("id"));
        assertEquals("notif-b", savedB.getStringExtra("id"));
    }

    // S23-6: Reply action extra does not overwrite ongoing notification's content tap "action"
    @Test
    public void ongoingNotificationReplyPreservesContentTapAction() {
        NotificationManager manager = app.getSystemService(NotificationManager.class);
        Intent options = new Intent()
            .putExtra("id", "ongoing-chat")
            .putExtra("ongoing", true)
            .putExtra("action", "open-chat")
            .putExtra("button_text_1", "Reply")
            .putExtra("button_action_1", "send-msg \"$REPLY\"")
            .putExtra("socket_input", "stale-input")
            .putExtra("socket_output", "stale-output")
            .putExtra("api_server_pid", 123)
            .putExtra("api_server_uid", 456)
            .putExtra("api_server_starttime", 789L)
            .putExtra("__return_data_called", true);

        SyncCommandIO.stdin = "New message\nSecond line";
        NotificationAPI.onReceiveShowNotification(new TermuxApiReceiver(), app, options);

        Notification initial = manager.getActiveNotifications()[0].getNotification();
        Notification.Action replyAction = initial.actions[0];
        Intent savedReply = shadowOf(replyAction.actionIntent).getSavedIntent();
        assertEquals("send-msg \"$REPLY\"", savedReply.getStringExtra("reply_action"));
        assertEquals("open-chat", savedReply.getStringExtra("action"));
        assertFalse(savedReply.getExtras().keySet().stream().anyMatch(key ->
            key.startsWith("socket_") || key.startsWith("api_server_") || "__return_data_called".equals(key)));
        assertEquals("stale-input", options.getStringExtra("socket_input"));

        Intent replyBroadcast = new Intent(savedReply);
        Bundle results = new Bundle();
        results.putCharSequence(replyAction.getRemoteInputs()[0].getResultKey(), "On my way");
        RemoteInput.addResultsToIntent(replyAction.getRemoteInputs(), replyBroadcast, results);
        manager.deleteNotificationChannel(initial.getChannelId());

        NotificationAPI.onReceiveReplyToNotification(new TermuxApiReceiver(), app, replyBroadcast);

        Intent executed = shadowOf(app).getNextStartedService();
        assertNotNull(executed);
        assertArrayEquals(
            new String[]{"-c", "REPLY=$1; shift; send-msg \"$REPLY\"", "_", "On my way"},
            executed.getStringArrayExtra(TERMUX_SERVICE.EXTRA_ARGUMENTS)
        );

        Notification reissued = manager.getActiveNotifications()[0].getNotification();
        assertNotNull(manager.getNotificationChannel(reissued.getChannelId()));
        assertEquals(Notification.BigTextStyle.class.getName(), reissued.extras.getString(Notification.EXTRA_TEMPLATE));
        assertEquals(SyncCommandIO.stdin, reissued.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString());
        assertNull(shadowOf(reissued.actions[0].actionIntent).getSavedIntent().getClipData());
        assertNotNull("Re-issued ongoing notification must retain contentIntent", reissued.contentIntent);
        assertArrayEquals(
            new String[]{"-c", "open-chat"},
            shadowOf(reissued.contentIntent).getSavedIntent().getStringArrayExtra(TERMUX_SERVICE.EXTRA_ARGUMENTS)
        );
    }

    // S23-7: Multiline stdin must not overwrite BigPictureStyle or MediaStyle
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void multilineContentPreservesBigPictureStyle() throws Exception {
        File image = tempFolder.newFile("photo.png");
        Bitmap bitmap = Bitmap.createBitmap(6, 6, Bitmap.Config.ARGB_8888);
        try (FileOutputStream out = new FileOutputStream(image)) {
            bitmap.eraseColor(0xff1188cc);
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out));
        }

        SyncCommandIO.stdin = "Caption line 1\nCaption line 2";
        NotificationAPI.onReceiveShowNotification(
            new TermuxApiReceiver(),
            app,
            new Intent().putExtra("id", "pic-1").putExtra("image-path", image.getAbsolutePath())
        );

        NotificationManager manager = app.getSystemService(NotificationManager.class);
        Notification shown = manager.getActiveNotifications()[0].getNotification();
        assertEquals(
            Notification.BigPictureStyle.class.getName(),
            shown.extras.getString(Notification.EXTRA_TEMPLATE)
        );
        assertEquals("Caption line 1\nCaption line 2", shown.extras.getString(Notification.EXTRA_TEXT));
    }

    @Test
    public void multilineContentPreservesMediaStyle() {
        SyncCommandIO.stdin = "Track Title\nArtist Name";
        Intent mediaIntent = new Intent()
            .putExtra("id", "media-1")
            .putExtra("type", "media")
            .putExtra("media-previous", "prev")
            .putExtra("media-pause", "pause")
            .putExtra("media-play", "play")
            .putExtra("media-next", "next");

        NotificationAPI.onReceiveShowNotification(new TermuxApiReceiver(), app, mediaIntent);

        NotificationManager manager = app.getSystemService(NotificationManager.class);
        Notification shown = manager.getActiveNotifications()[0].getNotification();
        assertEquals(
            Notification.MediaStyle.class.getName(),
            shown.extras.getString(Notification.EXTRA_TEMPLATE)
        );
        assertArrayEquals(new int[]{0, 1, 3}, shown.extras.getIntArray(Notification.EXTRA_COMPACT_ACTIONS));
        assertEquals("Track Title\nArtist Name", shown.extras.getString(Notification.EXTRA_TEXT));
    }

    // S23-5: NotificationListAPI returns immediately after writing API_ERROR object
    @Test
    public void notificationListReturnsCleanApiErrorObjectWithoutFallingThroughToBeginArray() throws Exception {
        new NotificationListAPI.NotificationService() {
            @Override
            public StatusBarNotification[] getActiveNotifications() {
                throw new SecurityException("missing notification listener permission");
            }
        }.onListenerConnected();

        StringWriter sw = new StringWriter();
        JsonWriter writer = new JsonWriter(sw);
        NotificationListAPI.listNotifications(app, writer);
        writer.flush();

        JSONObject parsed = new JSONObject(sw.toString());
        assertTrue(parsed.has("API_ERROR"));
        assertTrue(parsed.getString("API_ERROR").contains("missing notification listener permission"));
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void notificationDecodesInResultWriterAndDownsamplesOversizedPicture() throws Exception {
        File staged = tempFolder.newFile("staged.png");
        File path = new File(tempFolder.getRoot(), "published.png");
        Bitmap source = Bitmap.createBitmap(2300, 116, Bitmap.Config.ARGB_8888);
        source.eraseColor(0xff1188cc);
        try (FileOutputStream out = new FileOutputStream(staged)) {
            assertTrue(source.compress(Bitmap.CompressFormat.PNG, 100, out));
        }
        SyncCommandIO.beforeWrite = () -> assertTrue(staged.renameTo(path));
        NotificationAPI.onReceiveShowNotification(new TermuxApiReceiver(), app,
            new Intent().putExtra("image-path", path.getAbsolutePath()));

        Bitmap picture = app.getSystemService(NotificationManager.class).getActiveNotifications()[0]
            .getNotification().extras.getParcelable(Notification.EXTRA_PICTURE, Bitmap.class);
        assertNotNull(picture);
        assertEquals(0xff1188cc, picture.getPixel(0, 0));
        // Android further resizes the displayed picture. Check the actual decode size separately.
        Bitmap decoded = NotificationAPI.decodeNotificationImage(path.getAbsolutePath());
        assertEquals(575, decoded.getWidth());
        assertEquals(29, decoded.getHeight());
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void undecodableImageKeepsMultilineTextStyle() throws Exception {
        File corrupt = tempFolder.newFile("invalid.png");
        Files.writeString(corrupt.toPath(), "Not a PNG");
        SyncCommandIO.stdin = "First line\nSecond line";
        NotificationAPI.onReceiveShowNotification(new TermuxApiReceiver(), app,
            new Intent().putExtra("image-path", corrupt.getAbsolutePath()));

        Notification notification = app.getSystemService(NotificationManager.class).getActiveNotifications()[0].getNotification();
        assertNull(notification.getLargeIcon());
        assertEquals(Notification.BigTextStyle.class.getName(), notification.extras.getString(Notification.EXTRA_TEMPLATE));
        assertEquals(SyncCommandIO.stdin, notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString());
    }

    @Test
    public void postingResolvesEmptyChannelAndReportsMissingCustomChannel() {
        NotificationManager manager = app.getSystemService(NotificationManager.class);
        var receiver = new TermuxApiReceiver();
        Intent custom = new Intent().putExtra("channel", "chat");
        NotificationAPI.onReceiveShowNotification(receiver, app, custom);
        assertTrue(SyncCommandIO.stdout.contains("Notification channel does not exist: chat"));
        assertEquals(0, manager.getActiveNotifications().length);
        assertTrue(manager.getNotificationChannels().isEmpty());

        manager.createNotificationChannel(new NotificationChannel("chat", "Chat", NotificationManager.IMPORTANCE_LOW));
        NotificationAPI.onReceiveShowNotification(receiver, app, custom);
        assertEquals("", SyncCommandIO.stdout);
        assertEquals("chat", manager.getActiveNotifications()[0].getNotification().getChannelId());
        assertNull(manager.getNotificationChannel("termux-notification"));

        NotificationAPI.onReceiveShowNotification(receiver, app, new Intent().putExtra("channel", ""));
        assertNotNull(manager.getNotificationChannel("termux-notification"));
        assertEquals(2, manager.getActiveNotifications().length);
    }

    @Test
    public void ongoingReplyRetainsOnlyThePlatformSizedBody() {
        NotificationManager manager = app.getSystemService(NotificationManager.class);
        SyncCommandIO.stdin = "start\n" + "x".repeat(1017) + "🚀" + "tail".repeat(1000);
        NotificationAPI.onReceiveShowNotification(new TermuxApiReceiver(), app, new Intent()
            .putExtra("ongoing", true).putExtra("button_text_1", "Reply").putExtra("button_action_1", "echo \"$REPLY\""));

        Notification initial = manager.getActiveNotifications()[0].getNotification();
        Intent reply = shadowOf(initial.actions[0].actionIntent).getSavedIntent();
        String expected = SyncCommandIO.stdin.substring(0, 1023);
        assertEquals(expected, reply.getStringExtra("notification_body"));
        NotificationAPI.onReceiveReplyToNotification(new TermuxApiReceiver(), app, new Intent(reply));
        Notification reissued = manager.getActiveNotifications()[0].getNotification();
        assertEquals(expected, reissued.extras.getString(Notification.EXTRA_BIG_TEXT));
    }

    @Test
    public void replyWithoutIdCannotReplaceOrCancelAnUntaggedNotification() {
        NotificationManager manager = app.getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel("chat", "Chat", NotificationManager.IMPORTANCE_LOW));
        manager.notify(0, new Notification.Builder(app, "chat")
            .setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle("Unrelated").build());
        for (boolean ongoing : new boolean[]{true, false}) {
            NotificationAPI.onReceiveReplyToNotification(new TermuxApiReceiver(), app,
                new Intent().putExtra("channel", "chat").putExtra("ongoing", ongoing));
            StatusBarNotification[] notifications = manager.getActiveNotifications();
            assertEquals(1, notifications.length);
            assertEquals("Unrelated", notifications[0].getNotification().extras.getString(Notification.EXTRA_TITLE));
        }
    }

    // StatusBarNotification has no non-deprecated public constructor for unit tests.
    @SuppressWarnings("deprecation")
    @Test
    public void notificationListSurvivesAbsentExtrasAndNullLineEntries() throws Exception {
        Notification bare = new Notification();
        bare.extras = null;
        Notification chat = new Notification();
        chat.extras.putCharSequenceArray(Notification.EXTRA_TEXT_LINES, new CharSequence[]{"first", null, "last"});
        chat.extras.putCharSequence(Notification.EXTRA_BIG_TEXT, "Expanded");
        chat.when = 1_700_000_000_000L;
        new NotificationListAPI.NotificationService() {
            @Override public StatusBarNotification[] getActiveNotifications() {
                return new StatusBarNotification[]{
                    new StatusBarNotification("chat", "chat", 1, null, 1, 1, 0, bare, myUserHandle(), 1),
                    new StatusBarNotification("chat", "chat", 2, null, 1, 1, 0, chat, myUserHandle(), 2)
                };
            }
        }.onListenerConnected();
        Locale previous = Locale.getDefault();
        StringWriter output = new StringWriter();
        try {
            Locale.setDefault(Locale.forLanguageTag("ar-EG"));
            NotificationListAPI.listNotifications(app, new JsonWriter(output));
        } finally {
            Locale.setDefault(previous);
        }

        JSONArray notifications = new JSONArray(output.toString());
        assertEquals(2, notifications.length());
        assertEquals("", notifications.getJSONObject(0).getString("content"));
        JSONObject rendered = notifications.getJSONObject(1);
        assertEquals("Expanded", rendered.getString("content"));
        assertEquals("[\"first\",\"last\"]", rendered.getJSONArray("lines").toString());
        assertTrue(rendered.getString("when").matches("2023-[0-9]{2}-[0-9]{2} [0-9:]{8}"));
    }

    @Test
    public void staleListenerDisconnectCannotClearNewConnection() {
        var previous = new NotificationListAPI.NotificationService();
        var replacement = new NotificationListAPI.NotificationService();
        previous.onListenerConnected();
        replacement.onListenerConnected();
        previous.onListenerDisconnected();
        assertSame(replacement, NotificationListAPI.NotificationService.get());
        replacement.onListenerDisconnected();
        assertNull(NotificationListAPI.NotificationService.get());
    }

    @Test
    public void interruptedListenerWaitPreservesInterruptFlag() throws Exception {
        var wait = new FutureTask<>(() -> {
            Thread.currentThread().interrupt();
            var error = assertThrows(IllegalStateException.class,
                () -> NotificationListAPI.NotificationService.getNotificationListenerService(app));
            assertTrue(error.getCause() instanceof InterruptedException);
            return Thread.currentThread().isInterrupted();
        });
        new Thread(wait).start();
        assertTrue(wait.get(2, TimeUnit.SECONDS));
    }

    // S23-8: ClipboardAPI does not call getPrimaryClip() on set operations
    @Test
    public void clipboardSetDoesNotReadPrimaryClip() {
        TermuxApiReceiver receiver = new TermuxApiReceiver();

        SyncCommandIO.stdin = "copied-v2";
        ClipboardAPI.onReceive(receiver, app, new Intent()
            .putExtra("api_version", "2")
            .putExtra("set", true));
        assertEquals("v2 set must not call getPrimaryClip()", 0,
            CountingClipboardShadow.getPrimaryClipCalls.get());

        ClipboardAPI.onReceive(receiver, app, new Intent().putExtra("text", "copied-v1"));
        assertEquals("v1 set must not call getPrimaryClip()", 0,
            CountingClipboardShadow.getPrimaryClipCalls.get());

        ClipboardAPI.onReceive(receiver, app, new Intent()
            .putExtra("api_version", "2")
            .putExtra("set", false));
        assertEquals("v2 get must call getPrimaryClip() once", 1,
            CountingClipboardShadow.getPrimaryClipCalls.get());
        assertEquals("copied-v1", SyncCommandIO.stdout);
    }
}
