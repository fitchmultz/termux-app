package com.termux.api.apis;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.ServiceInfo;
import android.os.Bundle;
import android.os.Looper;
import android.speech.RecognitionService;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;

import com.termux.api.apis.TextToSpeechAPI.TextToSpeechService.Utterances;
import com.termux.api.util.ResultReturner;

import org.json.JSONArray;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowSpeechRecognizer;
import org.robolectric.shadows.ShadowSystemClock;

import java.io.ByteArrayInputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = {
    SpeechAndTtsApiHardeningTest.Output.class, SpeechAndTtsApiHardeningTest.TtsEngine.class
})
public class SpeechAndTtsApiHardeningTest {
    private final java.util.concurrent.ExecutorService worker = Executors.newSingleThreadExecutor();

    @Before public void resetTransportAndEngine() {
        Output.stdout = null;
        Output.writerClosed = false;
        TtsEngine.shutdowns = 0;
    }

    @After public void stopWorker() throws Exception {
        worker.shutdownNow();
        assertTrue(worker.awaitTermination(3, TimeUnit.SECONDS));
        shadowOf(Looper.getMainLooper()).idle();
    }

    @Test public void finalSpeechArrivesAfterEndOfSpeechAndEmptyPartialBundle() throws Exception {
        var controller = speechService(true);
        try {
            Future<String> result = recognize(controller.get());
            ShadowSpeechRecognizer recognizer = listeningRecognizer();
            recognizer.triggerOnPartialResults(new Bundle());
            recognizer.triggerOnEndOfSpeech();
            Bundle finalResult = new Bundle();
            finalResult.putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION,
                new ArrayList<>(List.of("final transcript")));
            recognizer.triggerOnResults(finalResult);
            assertEquals("final transcript\n", result.get(2, TimeUnit.SECONDS));
        } finally {
            controller.destroy();
        }
    }

    @Test public void speechRecognitionFailureIsReportedToClient() throws Exception {
        var controller = speechService(true);
        try {
            Future<String> result = recognize(controller.get());
            listeningRecognizer().triggerOnError(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS);
            assertEquals("ERROR: ERROR_INSUFFICIENT_PERMISSIONS\n", result.get(2, TimeUnit.SECONDS));
        } finally {
            controller.destroy();
        }
    }

    @Test public void destroyingSpeechServiceUnblocksSilentRecognizer() throws Exception {
        var controller = speechService(true);
        Future<String> result = recognize(controller.get());
        ShadowSpeechRecognizer recognizer;
        try {
            recognizer = listeningRecognizer();
        } finally {
            controller.destroy();
        }
        assertTrue(recognizer.isDestroyed());
        assertEquals("", result.get(2, TimeUnit.SECONDS));
    }

    @Test public void recognizerUnavailableIsReturnedWithoutOpeningAnActivity() throws Exception {
        var controller = speechService(false);
        try {
            Future<String> result = recognize(controller.get());
            driveMainLooperUntil(result::isDone);
            assertEquals("ERROR: Speech recognition service not available\n", result.get(2, TimeUnit.SECONDS));
            assertNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer());
        } finally {
            controller.destroy();
        }
    }

    @Test public void ttsInitFailureIsPromptAndNextCommandOwnsANewEngine() throws Exception {
        var controller = Robolectric.buildService(TextToSpeechAPI.TextToSpeechService.class).create();
        try {
            var service = controller.get();
            assertEquals("ERROR: TTS initialization failed (status -1)\n", speak(service,
                new Intent().putExtra("engine", "offline").putExtra("text", "Never spoken")));
            assertEquals("", speak(service, new Intent().putExtra("text", "Read this")));
            assertEquals(2, TtsEngine.shutdowns);
        } finally {
            controller.destroy();
        }
    }

    @Test public void ttsImmediateRejectionDoesNotWaitForACallback() throws Exception {
        var controller = Robolectric.buildService(TextToSpeechAPI.TextToSpeechService.class).create();
        try {
            String out = speak(controller.get(), new Intent().putExtra("text", "reject\nnormal"));
            assertTrue(out, out.startsWith("ERROR: "));
            assertEquals(1, TtsEngine.shutdowns);
        } finally {
            controller.destroy();
        }
    }

    @Test public void ttsUtteranceCallbackErrorIsNotReportedAsSuccess() throws Exception {
        var controller = Robolectric.buildService(TextToSpeechAPI.TextToSpeechService.class).create();
        try {
            assertTrue(speak(controller.get(), new Intent().putExtra("text", "engine error"))
                .startsWith("ERROR: "));
        } finally {
            controller.destroy();
        }
    }

    @Test public void ttsListAvailableFlushesJsonWithoutClosingPrintWriter() throws Exception {
        var controller = Robolectric.buildService(TextToSpeechAPI.TextToSpeechService.class).create();
        try {
            String out = speak(controller.get(), new Intent().putExtra("engine", "LIST_AVAILABLE"));
            assertFalse("The result writer belongs to the transport", Output.writerClosed);
            JSONArray engines = new JSONArray(out);
            assertEquals(1, engines.length());
            assertEquals("com.test.tts", engines.getJSONObject(0).getString("name"));
            assertTrue(engines.getJSONObject(0).getBoolean("default"));
        } finally {
            controller.destroy();
        }
    }

    @Test public void ttsLongSlowLineCanFinishWithoutRangeCallbacks() throws Exception {
        Utterances normal = new Utterances(1.0f);
        Utterances slow = new Utterances(0.5f);
        for (Utterances playback : List.of(normal, slow)) {
            playback.add("line", 3_600);
            playback.onStart("line");
        }
        long normalBudget = normal.remainingWaitMillis();
        assertTrue("A long line needs more than two minutes even at normal speed", normalBudget > 120_000);
        assertEquals(2 * normalBudget, slow.remainingWaitMillis());

        ShadowSystemClock.advanceBy(Duration.ofMillis(normalBudget + 1));
        assertTrue("A long line must still be playing at half speed", slow.remainingWaitMillis() > 0);
        slow.onDone("line");
        assertTrue(slow.awaitCompletion());
    }

    @Test public void ttsPlaybackProgressRenewsDeadlineButRepeatedRangesDoNotHideAStall() throws Exception {
        Utterances playback = new Utterances(1.0f);
        playback.add("line", 100);
        assertEquals(120_000, playback.remainingWaitMillis());
        ShadowSystemClock.advanceBy(Duration.ofSeconds(90));
        playback.onStart("line");
        assertEquals(120_000, playback.remainingWaitMillis());

        ShadowSystemClock.advanceBy(Duration.ofSeconds(90));
        playback.onRangeStart("line", 25, 29, 1_000);
        assertEquals(120_000, playback.remainingWaitMillis());

        ShadowSystemClock.advanceBy(Duration.ofMinutes(2));
        playback.onRangeStart("line", 25, 29, 1_000);
        assertTrue(playback.remainingWaitMillis() <= 0);
        assertFalse(playback.awaitCompletion());
    }

    @Test public void ttsSilentHeadUtteranceTimesOutWithoutWaitingForTheEntireQueue() throws Exception {
        Utterances playback = new Utterances(1.0f);
        playback.add("first", 20);
        playback.add("second", 3_900);
        assertEquals(120_000, playback.remainingWaitMillis());

        ShadowSystemClock.advanceBy(Duration.ofMinutes(2));
        assertTrue(playback.remainingWaitMillis() <= 0);
        assertFalse(playback.awaitCompletion());
    }

    private ServiceController<SpeechToTextAPI.SpeechToTextService> speechService(boolean available) {
        if (available) {
            var pm = shadowOf(RuntimeEnvironment.getApplication().getPackageManager());
            ServiceInfo recognition = new ServiceInfo();
            recognition.packageName = RuntimeEnvironment.getApplication().getPackageName();
            recognition.name = "TestRecognitionService";
            pm.addOrUpdateService(recognition);
            var serviceFilter = new IntentFilter(RecognitionService.SERVICE_INTERFACE);
            pm.addIntentFilterForService(new android.content.ComponentName(recognition.packageName, recognition.name),
                serviceFilter);
            // The baseline checks for an activity rather than a RecognitionService.
            var activity = new ActivityInfo();
            activity.packageName = recognition.packageName;
            activity.name = "TestRecognitionActivity";
            pm.addOrUpdateActivity(activity);
            pm.addIntentFilterForActivity(new ComponentName(activity.packageName, activity.name),
                new IntentFilter(RecognizerIntent.ACTION_RECOGNIZE_SPEECH));
        }
        return Robolectric.buildService(SpeechToTextAPI.SpeechToTextService.class).create();
    }

    private Future<String> recognize(SpeechToTextAPI.SpeechToTextService service) {
        return worker.submit(() -> {
            service.onHandleIntent(new Intent());
            return Output.stdout;
        });
    }

    private String speak(TextToSpeechAPI.TextToSpeechService service, Intent intent) throws Exception {
        return worker.submit(() -> {
            service.onHandleIntent(intent);
            return Output.stdout;
        }).get(2, TimeUnit.SECONDS);
    }

    private static ShadowSpeechRecognizer listeningRecognizer() throws InterruptedException {
        driveMainLooperUntil(() -> ShadowSpeechRecognizer.getLatestSpeechRecognizer() != null);
        return org.robolectric.shadow.api.Shadow.extract(ShadowSpeechRecognizer.getLatestSpeechRecognizer());
    }

    private static void driveMainLooperUntil(java.util.function.BooleanSupplier complete) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        do {
            shadowOf(Looper.getMainLooper()).idle();
            if (complete.getAsBoolean()) return;
            Thread.sleep(1);
        } while (System.nanoTime() < end);
        fail("Timed out driving the recognizer on the main looper");
    }

    @Implements(value = ResultReturner.class, isInAndroidSdk = false)
    public static class Output {
        static String stdout;
        static boolean writerClosed;

        @Implementation protected static void returnData(BroadcastReceiver receiver, Context context, Intent intent,
                ResultReturner.ResultWriter writer, Runnable onFinished) throws Exception {
            if (writer instanceof ResultReturner.WithInput input) {
                String text = intent.getStringExtra("text");
                input.setInput(new ByteArrayInputStream((text == null ? "" : text).getBytes(StandardCharsets.UTF_8)));
            }
            StringWriter output = new StringWriter() {
                @Override public void close() {
                    writerClosed = true;
                }
            };
            PrintWriter pw = new PrintWriter(output);
            writer.writeResult(pw);
            pw.flush();
            stdout = output.toString();
            if (onFinished != null) onFinished.run();
        }
    }

    @Implements(TextToSpeech.class)
    public static class TtsEngine {
        static int shutdowns;
        private UtteranceProgressListener listener;

        @Implementation protected void __constructor__(Context context, TextToSpeech.OnInitListener init,
                String engine) {
            init.onInit("offline".equals(engine) ? TextToSpeech.ERROR : TextToSpeech.SUCCESS);
        }

        @Implementation protected String getDefaultEngine() { return "com.test.tts"; }

        @Implementation protected List<TextToSpeech.EngineInfo> getEngines() {
            TextToSpeech.EngineInfo info = new TextToSpeech.EngineInfo();
            info.name = "com.test.tts";
            info.label = "Test TTS";
            return List.of(info);
        }

        @Implementation protected int setOnUtteranceProgressListener(UtteranceProgressListener listener) {
            this.listener = listener;
            return TextToSpeech.SUCCESS;
        }

        @Implementation protected int setPitch(float pitch) { return TextToSpeech.SUCCESS; }
        @Implementation protected int setSpeechRate(float rate) { return TextToSpeech.SUCCESS; }

        @Implementation protected int speak(CharSequence text, int queueMode, Bundle params, String id) {
            if ("reject".contentEquals(text)) return TextToSpeech.ERROR;
            if ("engine error".contentEquals(text)) listener.onError(id, TextToSpeech.ERROR_SYNTHESIS);
            else listener.onDone(id);
            return TextToSpeech.SUCCESS;
        }

        @Implementation protected void shutdown() { shutdowns++; }
    }
}
