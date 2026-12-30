package com.termux.api.apis;

import android.app.Application;
import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.MediaRecorder;
import android.os.VibratorManager;

import com.termux.api.TermuxApiReceiver;
import com.termux.api.util.ResultReturner;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowAudioManager;
import org.robolectric.shadows.ShadowMediaPlayer;
import org.robolectric.shadows.ShadowMediaRecorder;
import org.robolectric.shadows.ShadowMediaScannerConnection;
import org.robolectric.shadows.util.DataSource;

import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;

import static com.termux.api.apis.MediaPlayerAPI.MediaPlayerService.*;
import static com.termux.api.apis.MicRecorderAPI.MicRecorderService.*;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = {
    MediaMicVolumeVibrateHardeningTest.Output.class,
    MediaMicVolumeVibrateHardeningTest.FailingRecorder.class,
    MediaMicVolumeVibrateHardeningTest.FailingPlayer.class
})
public class MediaMicVolumeVibrateHardeningTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private final Application app = RuntimeEnvironment.getApplication();

    @After public void clearRecorderState() {
        mediaRecorder = null;
        isRecording = false;
        file = null;
        hasTrack = false;
        trackName = null;
    }

    @Test public void failedStopAndResetStillReleaseRecorderAndClearRecording() {
        MediaRecorder recorder = new MediaRecorder(app);
        mediaRecorder = recorder;
        isRecording = true;
        file = new File("recording.m4a");
        FailingRecorder shadow = org.robolectric.shadow.api.Shadow.extract(recorder);
        shadow.failCleanup = true;

        cleanupMediaRecorder();

        assertTrue(shadow.resetAttempted);
        assertEquals(ShadowMediaRecorder.STATE_RELEASED, shadow.getState());
        assertFalse(isRecording);
        assertNull(mediaRecorder);
        assertNull(file);
    }

    @Test public void secondRecordDoesNotReplaceActiveFile() throws Exception {
        File active = new File(temp.getRoot(), "active.m4a");
        File existing = temp.newFile("existing.m4a");
        mediaRecorder = new MediaRecorder(app);

        assertNull(recordHandler.handle(app, new Intent().putExtra("file", active.getPath())).error);
        assertEquals("Recording already in progress!",
            recordHandler.handle(app, new Intent().putExtra("file", existing.getPath())).error);
        assertEquals(active, file);
        assertEquals(active.getPath(), new JSONObject(
            MicRecorderAPI.MicRecorderService.infoHandler.handle(app, new Intent()).message).getString("outputFile"));
        cleanupMediaRecorder();
    }

    @Test public void prepareAndStartFailuresReleaseRecorderAndAllowNextRecording() {
        var controller = Robolectric.buildService(MicRecorderAPI.MicRecorderService.class).create();
        try {
            var service = controller.get();
            for (String stage : new String[]{ "prepare", "start" }) {
                getMediaRecorder(service);
                FailingRecorder shadow = org.robolectric.shadow.api.Shadow.extract(mediaRecorder);
                shadow.failStage = stage;
                File target = new File(temp.getRoot(), stage + ".m4a");
                service.onStartCommand(recordCommand(target), 0, 1);
                assertTrue(Output.stdout.contains("Recording start error"));
                assertFalse(isRecording);
                assertNull(file);
                assertNull(mediaRecorder);
                assertTrue(shadow.resetAttempted);
                assertEquals(ShadowMediaRecorder.STATE_RELEASED, shadow.getState());
            }

            File retry = new File(temp.getRoot(), "retry.m4a");
            service.onStartCommand(recordCommand(retry), 0, 2);
            assertTrue(Output.stdout.contains("Recording started"));
            assertTrue(isRecording);
            assertEquals(retry, file);
        } finally {
            controller.destroy();
        }
    }

    @Test public void recorderInitializationReleasesThePreviousRecorder() {
        var controller = Robolectric.buildService(MicRecorderAPI.MicRecorderService.class).create();
        try {
            var previous = mediaRecorder;
            getMediaRecorder(controller.get());
            assertNotSame(previous, mediaRecorder);
            assertEquals(ShadowMediaRecorder.STATE_RELEASED, shadowOf(previous).getState());
        } finally {
            controller.destroy();
        }
    }

    private Intent recordCommand(File target) {
        return new Intent(app, MicRecorderAPI.MicRecorderService.class).setAction("record")
            .putExtra("file", target.getPath());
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
        assertSame(receiver, Output.owner);
        assertTrue(Output.stdout.contains("ERROR: Unknown stream: invalid"));
        VolumeAPI.onReceive(receiver, app, new Intent());
        assertSame(receiver, Output.owner);
        assertTrue(Output.stdout.contains("\"music\""));
    }

    @Test
    @Config(shadows = FailingVolume.class)
    public void disallowedVolumeChangeReturnsErrorToReceiver() {
        var receiver = new TermuxApiReceiver();
        for (String stream : new String[]{ "ring", "notification" }) {
            VolumeAPI.onReceive(receiver, app, new Intent("set-volume").putExtra("stream", stream).putExtra("volume", 0));
            assertSame(receiver, Output.owner);
            assertTrue(Output.stdout, Output.stdout.startsWith("ERROR: ") && Output.stdout.contains(stream));
        }
    }

    @Test public void scanReportsMissingPathsAndSkipsNullElements() {
        var receiver = new TermuxApiReceiver();
        for (String[] paths : new String[][] { null, {}, { null, null } }) {
            MediaScannerAPI.onReceive(receiver, app, new Intent().putExtra("paths", paths).putExtra("recursive", true));
            assertSame(receiver, Output.owner);
            assertTrue(Output.stdout.startsWith("ERROR: "));
            assertEquals(1, Output.stdout.lines().count());
            assertTrue(ShadowMediaScannerConnection.getSavedPaths().isEmpty());
        }

        MediaScannerAPI.onReceive(receiver, app,
            new Intent().putExtra("paths", new String[]{ null, "/photo\\,1.jpg", null }).putExtra("recursive", true));
        assertEquals(1, Output.stdout.lines().filter(line -> line.startsWith("ERROR: ")).count());
        assertTrue(Output.stdout.contains("Finished scanning 1 file(s)"));
        assertTrue(ShadowMediaScannerConnection.getSavedPaths().contains("/photo,1.jpg"));
    }

    @Test public void scanDoesNotRevisitDirectoryThroughSymlink() throws IOException {
        var root = temp.newFolder().toPath();
        var image = Files.createFile(root.resolve("photo.jpg"));
        Files.createSymbolicLink(root.resolve("loop"), root);
        Integer[] scanned = {0};
        MediaScannerAPI.scanFilesRecursively(new PrintWriter(new StringWriter()), app, root.toFile(), scanned, false);
        assertEquals(Integer.valueOf(2), scanned[0]);
        assertTrue(ShadowMediaScannerConnection.getSavedPaths().contains(image.toString()));
    }

    @Test public void scanRecursesIntoRemainingSiblingAfterUnreadableDirectory() throws Exception {
        File root = temp.newFolder();
        File readable = new File(root, "readable");
        File unreadable = new File(root, "unreadable") {
            @Override public boolean canRead() { return false; }
        };
        assertTrue(readable.mkdir());
        assertTrue(unreadable.mkdir());
        File visible = new File(readable, "visible.jpg");
        File hidden = new File(unreadable, "hidden.jpg");
        assertTrue(visible.createNewFile());
        assertTrue(hidden.createNewFile());
        File directory = new File(root.getPath()) {
            // The traversal visits the unreadable sibling first, regardless of filesystem enumeration order.
            @Override public File[] listFiles() { return new File[]{readable, unreadable}; }
        };

        Integer[] scanned = {0};
        MediaScannerAPI.scanFilesRecursively(new PrintWriter(new StringWriter()), app, directory, scanned, false);

        assertTrue(ShadowMediaScannerConnection.getSavedPaths().contains(visible.getPath()));
        assertFalse(ShadowMediaScannerConnection.getSavedPaths().contains(hidden.getPath()));
        assertEquals(Integer.valueOf(3), scanned[0]);
    }

    @Test public void vibrateSuppressesDndUnlessForced() throws InterruptedException {
        NotificationManager notification = app.getSystemService(NotificationManager.class);
        shadowOf(notification).setNotificationPolicyAccessGranted(true);
        notification.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY);
        app.getSystemService(AudioManager.class).setRingerMode(AudioManager.RINGER_MODE_NORMAL);
        var vibrator = shadowOf(app.getSystemService(VibratorManager.class).getDefaultVibrator());

        VibrateAPI.onReceive(new TermuxApiReceiver(), app, new Intent().putExtra("duration_ms", 246));
        // Regression baseline dispatches vibration on a raw thread.
        assertFalse(awaitVibration(vibrator));
        VibrateAPI.onReceive(new TermuxApiReceiver(), app, new Intent().putExtra("force", true)
            .putExtra("duration_ms", 321));
        assertTrue(awaitVibration(vibrator));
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
        assertFalse(shadowOf(vibrator).isVibrating());

        audio.setRingerMode(AudioManager.RINGER_MODE_NORMAL);
        VibrateAPI.onReceive(new TermuxApiReceiver(), app, new Intent().putExtra("duration_ms", 456));
        assertEquals(456, shadowOf(vibrator).getMilliseconds());
    }

    private static boolean awaitVibration(org.robolectric.shadows.ShadowVibrator vibrator)
            throws InterruptedException {
        for (int i = 0; i < 50 && !vibrator.isVibrating(); i++) Thread.sleep(10);
        return vibrator.isVibrating();
    }

    @Implements(value = ResultReturner.class, isInAndroidSdk = false)
    public static class Output {
        static Object owner;
        static String stdout;

        @Implementation protected static void returnData(BroadcastReceiver receiver, Context context, Intent intent,
                ResultReturner.ResultWriter writer, Runnable onFinished) throws Exception {
            owner = receiver != null ? receiver : context;
            StringWriter output = new StringWriter();
            if (writer != null) writer.writeResult(new PrintWriter(output));
            stdout = output.toString();
            if (onFinished != null) onFinished.run();
        }
    }

    @Implements(MediaRecorder.class)
    public static class FailingRecorder extends ShadowMediaRecorder {
        String failStage;
        boolean failCleanup;
        boolean resetAttempted;

        @Implementation @Override protected void prepare() {
            if ("prepare".equals(failStage)) throw new IllegalStateException("microphone unavailable");
            super.prepare();
        }

        @Implementation @Override protected void start() {
            if ("start".equals(failStage)) throw new IllegalStateException("microphone unavailable");
            super.start();
        }

        @Implementation @Override protected void stop() {
            if (failCleanup) throw new IllegalStateException("no samples yet");
            super.stop();
        }

        @Implementation @Override protected void reset() {
            resetAttempted = true;
            if (failCleanup) throw new IllegalStateException("recorder lost");
            super.reset();
        }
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
