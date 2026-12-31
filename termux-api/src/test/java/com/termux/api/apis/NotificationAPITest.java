package com.termux.api.apis;

import android.app.Application;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.Intent;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.provider.Settings;
import android.service.notification.StatusBarNotification;

import com.termux.api.TermuxApiReceiver;
import com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_SERVICE;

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

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = CapturingResultReturner.class)
public class NotificationAPITest {

    @Rule
    public final TemporaryFolder files = new TemporaryFolder();

    private Application app;
    private TermuxApiReceiver receiver;

    @Before
    public void setUp() {
        app = RuntimeEnvironment.getApplication();
        receiver = new TermuxApiReceiver();
        CapturingResultReturner.reset();
    }

    @After
    public void tearDown() {
        CapturingResultReturner.reset();
    }

    // Verifies legacy Notification.priority CLI mapping alongside channel importance.
    @SuppressWarnings("deprecation")
    @Test
    public void notificationMapsPriorityFlagsAndActions() {
        Intent options = new Intent()
            .putExtra("id", "task-1")
            .putExtra("priority", "high")
            .putExtra("ongoing", true)
            .putExtra("alert-once", true)
            .putExtra("action", "open job")
            .putExtra("on_delete_action", "dismiss job")
            .putExtra("button_text_1", "Run again")
            .putExtra("button_action_1", "run job")
            .putExtra("button_text_2", "Reply")
            .putExtra("button_action_2", "reply \"$REPLY\"");

        var result = NotificationAPI.buildNotification(app, options);
        Notification notification = result.first.build();
        assertEquals("task-1", result.second);
        assertEquals(Notification.PRIORITY_HIGH, notification.priority);
        int flags = Notification.FLAG_ONGOING_EVENT | Notification.FLAG_ONLY_ALERT_ONCE | Notification.FLAG_AUTO_CANCEL;
        assertEquals(flags, notification.flags & flags);
        assertAction("open job", notification.contentIntent);
        assertAction("dismiss job", notification.deleteIntent);

        assertEquals(2, notification.actions.length);
        assertEquals("Run again", notification.actions[0].title);
        assertAction("run job", notification.actions[0].actionIntent);
        Notification.Action reply = notification.actions[1];
        assertEquals("Reply", reply.title);
        assertTrue(reply.getAllowGeneratedReplies());
        RemoteInput[] inputs = reply.getRemoteInputs();
        assertEquals(1, inputs.length);
        assertEquals("TERMUX_TEXT_REPLY", inputs[0].getResultKey());
        assertEquals("Reply", inputs[0].getLabel());
        assertFalse(reply.actionIntent.isImmutable());
        Intent replyIntent = shadowOf(reply.actionIntent).getSavedIntent();
        assertEquals("NotificationReply", replyIntent.getStringExtra("api_method"));
        assertEquals("reply \"$REPLY\"", replyIntent.getStringExtra("reply_action"));
        assertEquals("open job", replyIntent.getStringExtra("action"));
        assertEquals("task-1", replyIntent.getStringExtra("id"));
    }

    @Test
    public void mediaStylePreservesTransportActionsAndMultilineText() {
        CapturingResultReturner.stdin = "Track Title\nArtist Name";
        Intent options = new Intent()
            .putExtra("id", "media-1")
            .putExtra("type", "media")
            .putExtra("media-previous", "previous")
            .putExtra("media-pause", "pause")
            .putExtra("media-play", "play")
            .putExtra("media-next", "next");

        NotificationAPI.onReceiveShowNotification(receiver, app, options);

        Notification media = app.getSystemService(NotificationManager.class).getActiveNotifications()[0]
            .getNotification();
        assertEquals("termux-notification", media.getChannelId());
        assertEquals(Notification.MediaStyle.class.getName(), media.extras.getString(Notification.EXTRA_TEMPLATE));
        assertArrayEquals(new int[]{0, 1, 3}, media.extras.getIntArray(Notification.EXTRA_COMPACT_ACTIONS));
        assertEquals(android.R.drawable.ic_media_play, media.getSmallIcon().getResId());
        assertEquals("Track Title\nArtist Name", media.extras.getString(Notification.EXTRA_TEXT));
        List<String> actions = List.of("previous", "pause", "play", "next");
        assertEquals(actions, Arrays.stream(media.actions).map(action -> action.title.toString()).toList());
        for (int i = 0; i < actions.size(); i++) {
            assertAction(actions.get(i), media.actions[i].actionIntent);
        }
    }

    // Verifies legacy Notification alert fields and channel precedence clearing.
    @SuppressWarnings("deprecation")
    @Test
    public void soundVibrationAndLightsKeepChannelPrecedence() {
        Intent options = new Intent().putExtra("led-color", "a1b2c3")
            .putExtra("led-on", 123).putExtra("led-off", 456)
            .putExtra("vibrate", new long[]{40, 50}).putExtra("sound", true);
        Notification channelled = NotificationAPI.buildNotification(app, options).first.build();
        assertNull(channelled.sound);
        assertNull(channelled.vibrate);
        // The platform retains this flag, even though a channel overrides the LED timing and color.
        assertEquals(Notification.FLAG_SHOW_LIGHTS, channelled.flags & Notification.FLAG_SHOW_LIGHTS);
        assertEquals(0, channelled.ledARGB);
        assertEquals(0, channelled.ledOnMS);
        assertEquals(0, channelled.ledOffMS);

        // Compat only clears per-notification alert values for nonempty channel IDs.
        Notification withoutChannel = NotificationAPI.buildNotification(app,
            options.putExtra("channel", "")).first.build();
        assertEquals(Settings.System.DEFAULT_NOTIFICATION_URI, withoutChannel.sound);
        assertArrayEquals(new long[]{0, 40, 50}, withoutChannel.vibrate);
        assertEquals(Notification.FLAG_SHOW_LIGHTS, withoutChannel.flags & Notification.FLAG_SHOW_LIGHTS);
        assertEquals(0xffa1b2c3, withoutChannel.ledARGB);
        assertEquals(123, withoutChannel.ledOnMS);
        assertEquals(456, withoutChannel.ledOffMS);
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void imageSetsLargeIconAndPreservesBigPictureStyleWithMultilineText() throws Exception {
        File image = files.newFile("notification.png");
        Bitmap bitmap = ApiTestBitmaps.writeSolidPng(image, 8, 5, 0xff237ab3);
        try {
            CapturingResultReturner.stdin = "Caption line 1\nCaption line 2";
            NotificationAPI.onReceiveShowNotification(receiver, app,
                new Intent().putExtra("id", "pic-1").putExtra("image-path", image.getAbsolutePath()));

            Notification notification = app.getSystemService(NotificationManager.class).getActiveNotifications()[0]
                .getNotification();
            assertTrue(bitmap.sameAs(shadowOf(notification.getLargeIcon()).getBitmap()));
            assertEquals(Notification.BigPictureStyle.class.getName(),
                notification.extras.getString(Notification.EXTRA_TEMPLATE));
            assertEquals("Caption line 1\nCaption line 2", notification.extras.getString(Notification.EXTRA_TEXT));
            // API 37 stores bitmap-backed picture icons as Bitmaps under EXTRA_PICTURE.
            Bitmap picture = notification.extras.getParcelable(Notification.EXTRA_PICTURE, Bitmap.class);
            assertTrue(bitmap.sameAs(picture));
        } finally {
            bitmap.recycle();
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void decodesInResultWriterAndDownsamplesOversizedPicture() throws Exception {
        File staged = files.newFile("staged.png");
        File path = new File(files.getRoot(), "published.png");
        ApiTestBitmaps.writePngFile(staged, 2300, 116, 0xff1188cc);
        CapturingResultReturner.beforeWrite = () -> assertTrue(staged.renameTo(path));

        NotificationAPI.onReceiveShowNotification(receiver, app,
            new Intent().putExtra("image-path", path.getAbsolutePath()));

        Bitmap picture = app.getSystemService(NotificationManager.class).getActiveNotifications()[0]
            .getNotification().extras.getParcelable(Notification.EXTRA_PICTURE, Bitmap.class);
        assertNotNull(picture);
        assertEquals(0xff1188cc, picture.getPixel(0, 0));
        // Android further resizes the displayed picture. Check the actual decode size separately.
        Bitmap decoded = NotificationAPI.decodeNotificationImage(path.getAbsolutePath());
        assertNotNull(decoded);
        try {
            assertEquals(575, decoded.getWidth());
            assertEquals(29, decoded.getHeight());
        } finally {
            decoded.recycle();
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void undecodableImageKeepsMultilineTextStyle() throws Exception {
        File corrupt = files.newFile("invalid.png");
        Files.writeString(corrupt.toPath(), "Not a PNG");
        CapturingResultReturner.stdin = "First line\nSecond line";
        NotificationAPI.onReceiveShowNotification(receiver, app,
            new Intent().putExtra("image-path", corrupt.getAbsolutePath()));

        Notification notification = app.getSystemService(NotificationManager.class).getActiveNotifications()[0]
            .getNotification();
        assertNull(notification.getLargeIcon());
        assertEquals(Notification.BigTextStyle.class.getName(),
            notification.extras.getString(Notification.EXTRA_TEMPLATE));
        assertEquals(CapturingResultReturner.stdin,
            notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString());
    }

    @Test
    public void replyPassesTextViaArgvAndPreventsShellInjectionAndGlobbing() throws Exception {
        // Double-quoted template with hostile metacharacters keeps reply literal and shifts $1.
        String quotedTemplate = "printf '%s|%s' \"$#\" \"$REPLY\"";
        String hostileQuoted = "$(echo INJECTED) `echo BACKTICK` \"; echo SEMI; \" 'single' \\\\ $HOME";
        String[] quotedArgs = dispatchReplyArgs("quoted-reply-test", quotedTemplate, hostileQuoted);
        assertEquals("0|" + hostileQuoted, runPosixSh(quotedArgs, null));

        // Double-quoted template preserves spaces and wildcards as one literal argument.
        files.newFile("alpha.txt");
        files.newFile("beta.txt");
        String wildcardTemplate = "check() { printf '%d:%s' \"$#\" \"$1\"; }; check \"$REPLY\"";
        String[] wildcardArgs = dispatchReplyArgs("wildcard-reply-test", wildcardTemplate, "On my way *");
        assertEquals("1:On my way *", runPosixSh(wildcardArgs, files.getRoot()));

        // Unquoted template still cannot execute shell commands from hostile reply text.
        File marker = new File(files.getRoot(), "injected.marker");
        String unquotedTemplate = "printf '%s\\n' $REPLY";
        String hostileUnquoted = "$(touch " + marker.getAbsolutePath() + ") "
            + "`touch " + marker.getAbsolutePath() + "` "
            + "\";touch_" + marker.getAbsolutePath() + ";\"";
        String[] unquotedArgs = dispatchReplyArgs("bare-reply-test", unquotedTemplate, hostileUnquoted);
        String output = runPosixSh(unquotedArgs, files.getRoot());
        assertFalse("Hostile reply must never execute shell commands", marker.exists());
        assertTrue(output.contains("$(touch"));
        assertTrue(output.contains("`touch"));
    }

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

        PendingIntent piA = NotificationAPI.buildNotification(app, notifA).first.build().actions[0].actionIntent;
        PendingIntent piB = NotificationAPI.buildNotification(app, notifB).first.build().actions[0].actionIntent;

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

    @Test
    public void replyPreservesContentTapForOngoingAndCancelsNonOngoingNotification() {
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

        CapturingResultReturner.stdin = "New message\nSecond line";
        NotificationAPI.onReceiveShowNotification(receiver, app, options);

        Notification initial = manager.getActiveNotifications()[0].getNotification();
        Notification.Action replyAction = initial.actions[0];
        Intent savedReply = shadowOf(replyAction.actionIntent).getSavedIntent();
        assertEquals("send-msg \"$REPLY\"", savedReply.getStringExtra("reply_action"));
        assertEquals("open-chat", savedReply.getStringExtra("action"));
        assertFalse(savedReply.getExtras().keySet().stream().anyMatch(key ->
            key.startsWith("socket_") || key.startsWith("api_server_") || "__return_data_called".equals(key)));
        assertEquals("stale-input", options.getStringExtra("socket_input"));

        manager.deleteNotificationChannel(initial.getChannelId());
        sendReply(replyAction, "On my way");

        Intent executed = shadowOf(app).getNextStartedService();
        assertNotNull(executed);
        assertArrayEquals(
            new String[]{"-c", "REPLY=$1; shift; send-msg \"$REPLY\"", "_", "On my way"},
            executed.getStringArrayExtra(TERMUX_SERVICE.EXTRA_ARGUMENTS)
        );

        Notification reissued = manager.getActiveNotifications()[0].getNotification();
        assertNotNull(manager.getNotificationChannel(reissued.getChannelId()));
        assertEquals(Notification.BigTextStyle.class.getName(), reissued.extras.getString(Notification.EXTRA_TEMPLATE));
        assertEquals(CapturingResultReturner.stdin,
            reissued.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString());
        assertNull(shadowOf(reissued.actions[0].actionIntent).getSavedIntent().getClipData());
        assertNotNull("Re-issued ongoing notification must retain contentIntent", reissued.contentIntent);
        assertArrayEquals(
            new String[]{"-c", "open-chat"},
            shadowOf(reissued.contentIntent).getSavedIntent().getStringArrayExtra(TERMUX_SERVICE.EXTRA_ARGUMENTS)
        );

        // Non-ongoing notification must be cancelled after reply instead of re-issued.
        CapturingResultReturner.reset();
        NotificationAPI.onReceiveShowNotification(receiver, app, new Intent()
            .putExtra("id", "one-shot-chat")
            .putExtra("button_text_1", "Reply")
            .putExtra("button_action_1", "send-msg \"$REPLY\""));
        Notification oneShot = Arrays.stream(manager.getActiveNotifications())
            .filter(n -> "one-shot-chat".equals(n.getTag()))
            .findFirst().orElseThrow().getNotification();
        sendReply(oneShot.actions[0], "Done");

        Intent oneShotExecuted = shadowOf(app).getNextStartedService();
        assertNotNull(oneShotExecuted);
        assertArrayEquals(
            new String[]{"-c", "REPLY=$1; shift; send-msg \"$REPLY\"", "_", "Done"},
            oneShotExecuted.getStringArrayExtra(TERMUX_SERVICE.EXTRA_ARGUMENTS)
        );
        assertTrue("Non-ongoing notification must be cancelled after reply",
            Arrays.stream(manager.getActiveNotifications()).noneMatch(n -> "one-shot-chat".equals(n.getTag())));
    }

    @Test
    public void postingResolvesEmptyChannelAndReportsMissingCustomChannel() {
        NotificationManager manager = app.getSystemService(NotificationManager.class);
        Intent custom = new Intent().putExtra("channel", "chat");
        NotificationAPI.onReceiveShowNotification(receiver, app, custom);
        assertTrue(CapturingResultReturner.singleOutput().contains("Notification channel does not exist: chat"));
        assertEquals(0, manager.getActiveNotifications().length);
        assertTrue(manager.getNotificationChannels().isEmpty());

        CapturingResultReturner.reset();
        manager.createNotificationChannel(new NotificationChannel("chat", "Chat", NotificationManager.IMPORTANCE_LOW));
        NotificationAPI.onReceiveShowNotification(receiver, app, custom);
        assertEquals("", CapturingResultReturner.singleOutput());
        assertEquals("chat", manager.getActiveNotifications()[0].getNotification().getChannelId());
        assertNull(manager.getNotificationChannel("termux-notification"));

        CapturingResultReturner.reset();
        NotificationAPI.onReceiveShowNotification(receiver, app, new Intent().putExtra("channel", ""));
        assertNotNull(manager.getNotificationChannel("termux-notification"));
        assertEquals(2, manager.getActiveNotifications().length);
    }

    @Test
    public void ongoingReplyRetainsOnlyThePlatformSizedBody() {
        NotificationManager manager = app.getSystemService(NotificationManager.class);
        CapturingResultReturner.stdin = "start\n" + "x".repeat(1017) + "🚀" + "tail".repeat(1000);
        NotificationAPI.onReceiveShowNotification(receiver, app, new Intent()
            .putExtra("ongoing", true).putExtra("button_text_1", "Reply").putExtra("button_action_1", "echo \"$REPLY\""));

        Notification initial = manager.getActiveNotifications()[0].getNotification();
        Intent reply = shadowOf(initial.actions[0].actionIntent).getSavedIntent();
        String expected = CapturingResultReturner.stdin.substring(0, 1023);
        assertEquals(expected, reply.getStringExtra("notification_body"));
        NotificationAPI.onReceiveReplyToNotification(receiver, app, new Intent(reply));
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
            NotificationAPI.onReceiveReplyToNotification(receiver, app,
                new Intent().putExtra("channel", "chat").putExtra("ongoing", ongoing));
            StatusBarNotification[] notifications = manager.getActiveNotifications();
            assertEquals(1, notifications.length);
            assertEquals("Unrelated", notifications[0].getNotification().extras.getString(Notification.EXTRA_TITLE));
        }
    }

    private String[] dispatchReplyArgs(String id, String template, String replyText) {
        Intent options = new Intent()
            .putExtra("id", id)
            .putExtra("button_text_1", "Reply")
            .putExtra("button_action_1", template);
        Notification notification = NotificationAPI.buildNotification(app, options).first.build();
        sendReply(notification.actions[0], replyText);

        Intent started = shadowOf(app).getNextStartedService();
        assertNotNull(started);
        String[] args = started.getStringArrayExtra(TERMUX_SERVICE.EXTRA_ARGUMENTS);
        assertArrayEquals(new String[]{"-c", "REPLY=$1; shift; " + template, "_", replyText}, args);
        return args;
    }

    private void sendReply(Notification.Action replyAction, String replyText) {
        Intent replyIntent = new Intent(shadowOf(replyAction.actionIntent).getSavedIntent());
        Bundle results = new Bundle();
        results.putCharSequence(replyAction.getRemoteInputs()[0].getResultKey(), replyText);
        RemoteInput.addResultsToIntent(replyAction.getRemoteInputs(), replyIntent, results);
        NotificationAPI.onReceiveReplyToNotification(receiver, app, replyIntent);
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

    private static void assertAction(String command, PendingIntent intent) {
        assertTrue(intent.isImmutable());
        assertArrayEquals(new String[]{"-c", command},
            shadowOf(intent).getSavedIntent().getStringArrayExtra(TERMUX_SERVICE.EXTRA_ARGUMENTS));
    }
}
