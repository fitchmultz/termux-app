package com.termux.api.apis;

import android.app.Application;
import android.app.Notification;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.provider.Settings;

import com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_SERVICE;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.io.File;
import java.io.FileOutputStream;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class)
public class NotificationAPITest {
    @Rule public final TemporaryFolder files = new TemporaryFolder();

    private final Context context = RuntimeEnvironment.getApplication();

    // Verifies legacy Notification.priority CLI mapping alongside channel importance.
    @SuppressWarnings("deprecation")
    @Test public void notificationMapsPriorityFlagsAndActions() {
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

        var result = NotificationAPI.buildNotification(context, options);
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

    @Test public void mediaStylePreservesCompactAndExpandedTransportActions() {
        Intent options = new Intent().putExtra("type", "media")
            .putExtra("media-previous", "previous")
            .putExtra("media-pause", "pause")
            .putExtra("media-play", "play")
            .putExtra("media-next", "next");
        Notification media = NotificationAPI.buildNotification(context, options).first.build();
        assertEquals("termux-notification", media.getChannelId());
        assertEquals(Notification.MediaStyle.class.getName(), media.extras.getString(Notification.EXTRA_TEMPLATE));
        assertArrayEquals(new int[]{0, 1, 3}, media.extras.getIntArray(Notification.EXTRA_COMPACT_ACTIONS));
        assertEquals(android.R.drawable.ic_media_play, media.getSmallIcon().getResId());
        List<String> actions = List.of("previous", "pause", "play", "next");
        assertEquals(actions, Arrays.stream(media.actions).map(action -> action.title.toString()).toList());
        for (int i = 0; i < actions.size(); i++) assertAction(actions.get(i), media.actions[i].actionIntent);
    }

    // Verifies legacy Notification alert fields and channel precedence clearing.
    @SuppressWarnings("deprecation")
    @Test public void soundVibrationAndLightsKeepChannelPrecedence() {
        Intent options = new Intent().putExtra("led-color", "a1b2c3")
            .putExtra("led-on", 123).putExtra("led-off", 456)
            .putExtra("vibrate", new long[]{40, 50}).putExtra("sound", true);
        Notification channelled = NotificationAPI.buildNotification(context, options).first.build();
        assertNull(channelled.sound);
        assertNull(channelled.vibrate);
        // The platform retains this flag, even though a channel overrides the LED timing and color.
        assertEquals(Notification.FLAG_SHOW_LIGHTS, channelled.flags & Notification.FLAG_SHOW_LIGHTS);
        assertEquals(0, channelled.ledARGB);
        assertEquals(0, channelled.ledOnMS);
        assertEquals(0, channelled.ledOffMS);

        // Compat only clears per-notification alert values for nonempty channel IDs.
        Notification withoutChannel = NotificationAPI.buildNotification(context,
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
    public void imageIsUsedAsLargeIconAndExpandedPicture() throws Exception {
        File image = files.newFile("notification.png");
        Bitmap bitmap = Bitmap.createBitmap(8, 5, Bitmap.Config.ARGB_8888);
        try (FileOutputStream out = new FileOutputStream(image)) {
            bitmap.eraseColor(0xff237ab3);
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out));
        }
        Notification notification = NotificationAPI.buildNotification(context,
            new Intent().putExtra("image-path", image.getAbsolutePath())).first.build();
        assertTrue(bitmap.sameAs(shadowOf(notification.getLargeIcon()).getBitmap()));
        assertEquals(Notification.BigPictureStyle.class.getName(),
            notification.extras.getString(Notification.EXTRA_TEMPLATE));
        // API 37 stores bitmap-backed picture icons as Bitmaps under EXTRA_PICTURE.
        Bitmap picture = notification.extras.getParcelable(Notification.EXTRA_PICTURE, Bitmap.class);
        assertTrue(bitmap.sameAs(picture));
    }

    private static void assertAction(String command, PendingIntent intent) {
        assertTrue(intent.isImmutable());
        assertArrayEquals(new String[]{"-c", command},
            shadowOf(intent).getSavedIntent().getStringArrayExtra(TERMUX_SERVICE.EXTRA_ARGUMENTS));
    }
}
