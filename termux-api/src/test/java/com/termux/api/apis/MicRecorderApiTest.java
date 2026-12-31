package com.termux.api.apis;

import android.app.Application;
import android.content.Intent;
import android.media.MediaRecorder;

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
import org.robolectric.shadows.ShadowMediaRecorder;

import java.io.File;

import static com.termux.api.apis.MicRecorderAPI.MicRecorderService.*;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = {
    CapturingResultReturner.class,
    MicRecorderApiTest.FailingRecorder.class
})
public class MicRecorderApiTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private final Application app = RuntimeEnvironment.getApplication();

    @After public void clearRecorderState() {
        cleanupMediaRecorder();
        CapturingResultReturner.reset();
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
                CapturingResultReturner.reset();
                service.onStartCommand(recordCommand(target), 0, 1);
                assertTrue(CapturingResultReturner.singleOutput().contains("Recording start error"));
                assertFalse(isRecording);
                assertNull(file);
                assertNull(mediaRecorder);
                assertTrue(shadow.resetAttempted);
                assertEquals(ShadowMediaRecorder.STATE_RELEASED, shadow.getState());
            }

            File retry = new File(temp.getRoot(), "retry.m4a");
            CapturingResultReturner.reset();
            service.onStartCommand(recordCommand(retry), 0, 2);
            assertTrue(CapturingResultReturner.singleOutput().contains("Recording started"));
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
}
