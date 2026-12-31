package com.termux.api.apis;

import android.app.Application;
import android.app.NotificationManager;
import android.content.Intent;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.VibratorManager;

import com.termux.api.TermuxApiReceiver;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowAudioManager;
import org.robolectric.shadows.ShadowMediaPlayer;
import org.robolectric.shadows.util.DataSource;

import java.io.File;

import static com.termux.api.apis.MediaPlayerAPI.MediaPlayerService.*;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = {
    CapturingResultReturner.class,
    AudioOutputApiTest.FailingPlayer.class
})
public class AudioOutputApiTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private final Application app = RuntimeEnvironment.getApplication();

    @After public void clearPlaybackState() {
        hasTrack = false;
        trackName = null;
        CapturingResultReturner.reset();
    }

    @Test public void playbackStartFailureLeavesPlayerReadyForNextPlay() throws Exception {
        MediaPlayer player = new MediaPlayer();
        try {
            FailingPlayer shadow = org.robolectric.shadow.api.Shadow.extract(player);
            shadow.setInvalidStateBehavior(ShadowMediaPlayer.InvalidStateBehavior.ASSERT);
            File first = temp.newFile("first.wav");
            File second = temp.newFile("second.wav");
            for (File input : new File[]{first, second}) {
                ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(input.getCanonicalPath()),
                    new ShadowMediaPlayer.MediaInfo(10000, 0));
            }
            shadow.failStart = true;
            String error = playHandler.handle(player, app, new Intent().putExtra("file", first.getPath())).error;
            assertTrue(error.contains("audio output unavailable"));
            assertFalse(hasTrack);
            assertNull(trackName);
            assertEquals(ShadowMediaPlayer.State.IDLE, shadow.getState());
            assertEquals("Now Playing: second.wav",
                playHandler.handle(player, app, new Intent().putExtra("file", second.getPath())).message);
            assertTrue(player.isPlaying());
        } finally {
            player.release();
        }
    }

    @Test public void volumeKeepsReceiverForBothAsynchronousResultPaths() {
        TermuxApiReceiver receiver = new TermuxApiReceiver();
        VolumeAPI.onReceive(receiver, app, new Intent("set-volume").putExtra("stream", "invalid"));
        assertSame(receiver, CapturingResultReturner.lastOwner);
        assertTrue(CapturingResultReturner.singleOutput().contains("ERROR: Unknown stream: invalid"));
        CapturingResultReturner.reset();
        VolumeAPI.onReceive(receiver, app, new Intent());
        assertSame(receiver, CapturingResultReturner.lastOwner);
        assertTrue(CapturingResultReturner.singleOutput().contains("\"music\""));
    }

    @Test
    @Config(shadows = FailingVolume.class)
    public void disallowedVolumeChangeReturnsErrorToReceiver() {
        var receiver = new TermuxApiReceiver();
        for (String stream : new String[]{ "ring", "notification" }) {
            CapturingResultReturner.reset();
            VolumeAPI.onReceive(receiver, app, new Intent("set-volume").putExtra("stream", stream).putExtra("volume", 0));
            assertSame(receiver, CapturingResultReturner.lastOwner);
            assertTrue(CapturingResultReturner.singleOutput(), CapturingResultReturner.singleOutput().startsWith("ERROR: ") && CapturingResultReturner.singleOutput().contains(stream));
        }
    }

    @Test public void vibrateSuppressesDndUnlessForced() {
        NotificationManager notification = app.getSystemService(NotificationManager.class);
        shadowOf(notification).setNotificationPolicyAccessGranted(true);
        notification.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY);
        app.getSystemService(AudioManager.class).setRingerMode(AudioManager.RINGER_MODE_NORMAL);
        var vibrator = shadowOf(app.getSystemService(VibratorManager.class).getDefaultVibrator());

        VibrateAPI.onReceive(new TermuxApiReceiver(), app, new Intent().putExtra("duration_ms", 246));
        assertEquals("", CapturingResultReturner.singleOutput());
        assertFalse(vibrator.isVibrating());
        CapturingResultReturner.reset();
        VibrateAPI.onReceive(new TermuxApiReceiver(), app, new Intent().putExtra("force", true)
            .putExtra("duration_ms", 321));
        assertEquals("", CapturingResultReturner.singleOutput());
        assertTrue(vibrator.isVibrating());
        assertEquals(321, vibrator.getMilliseconds());
    }

    @Test public void vibrateSuppressesSilentModeEvenWhenDndIsOff() {
        NotificationManager notification = app.getSystemService(NotificationManager.class);
        shadowOf(notification).setNotificationPolicyAccessGranted(true);
        notification.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL);
        var vibrator = app.getSystemService(VibratorManager.class).getDefaultVibrator();
        AudioManager audio = app.getSystemService(AudioManager.class);

        audio.setRingerMode(AudioManager.RINGER_MODE_SILENT);
        VibrateAPI.onReceive(new TermuxApiReceiver(), app, new Intent().putExtra("duration_ms", 123));
        assertEquals("", CapturingResultReturner.singleOutput());
        assertFalse(shadowOf(vibrator).isVibrating());
        CapturingResultReturner.reset();

        audio.setRingerMode(AudioManager.RINGER_MODE_NORMAL);
        VibrateAPI.onReceive(new TermuxApiReceiver(), app, new Intent().putExtra("duration_ms", 456));
        assertEquals("", CapturingResultReturner.singleOutput());
        assertEquals(456, shadowOf(vibrator).getMilliseconds());
    }

    @Implements(AudioManager.class)
    public static class FailingVolume extends ShadowAudioManager {
        @Implementation @Override protected void setStreamVolume(int stream, int index, int flags) {
            assertEquals(0, index);
            if (stream == AudioManager.STREAM_RING) throw new SecurityException("Notification policy access denied");
            throw new IllegalStateException("Audio service rejected volume");
        }
    }

    @Implements(MediaPlayer.class)
    public static class FailingPlayer extends ShadowMediaPlayer {
        boolean failStart;

        @Implementation @Override protected void start() {
            if (failStart) {
                failStart = false;
                throw new IllegalStateException("audio output unavailable");
            }
            super.start();
        }
    }
}
