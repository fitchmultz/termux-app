package com.termux.api.apis;

import android.app.IntentService;
import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.os.Bundle;
import android.speech.tts.TextToSpeech;
import android.speech.tts.TextToSpeech.Engine;
import android.speech.tts.TextToSpeech.EngineInfo;
import android.speech.tts.UtteranceProgressListener;
import android.util.JsonWriter;

import com.termux.api.util.ResultReturner;
import com.termux.shared.data.IntentUtils;
import com.termux.shared.logger.Logger;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public class TextToSpeechAPI {

    private static final String LOG_TAG = "TextToSpeechAPI";

    public static void onReceive(final Context context, Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceive");

        context.startService(new Intent(context, TextToSpeechService.class).putExtras(intent.getExtras()));
    }

    public static class TextToSpeechService extends IntentService {
        private static final String LOG_TAG = "TextToSpeechService";
        private static final long PROGRESS_TIMEOUT_NANOS = TimeUnit.MINUTES.toNanos(2);

        public TextToSpeechService() {
            super(TextToSpeechService.class.getName());
        }

        @Override
        protected void onHandleIntent(final Intent intent) {
            Logger.logDebug(LOG_TAG, "onHandleIntent:\n" + IntentUtils.getIntentString(intent));

            final String speechLanguage = intent.getStringExtra("language");
            final String speechRegion = intent.getStringExtra("region");
            final String speechVariant = intent.getStringExtra("variant");
            final String speechEngine = intent.getStringExtra("engine");
            final float speechPitch = intent.getFloatExtra("pitch", 1.0f);

            // STREAM_MUSIC is the default audio stream for TTS, see:
            // http://stackoverflow.com/questions/6877272/what-is-the-default-audio-stream-of-tts/6979025#6979025
            int streamToUseInt = AudioManager.STREAM_MUSIC;
            String streamToUseString = intent.getStringExtra("stream");
            if (streamToUseString != null) {
                switch (streamToUseString) {
                    case "NOTIFICATION":
                        streamToUseInt = AudioManager.STREAM_NOTIFICATION;
                        break;
                    case "ALARM":
                        streamToUseInt = AudioManager.STREAM_ALARM;
                        break;
                    case "MUSIC":
                        streamToUseInt = AudioManager.STREAM_MUSIC;
                        break;
                    case "RING":
                        streamToUseInt = AudioManager.STREAM_RING;
                        break;
                    case "SYSTEM":
                        streamToUseInt = AudioManager.STREAM_SYSTEM;
                        break;
                    case "VOICE_CALL":
                        streamToUseInt = AudioManager.STREAM_VOICE_CALL;
                        break;
                }
            }
            final int streamToUse = streamToUseInt;

            ResultReturner.returnData(this, intent, new ResultReturner.WithInput() {
                @Override public void writeResult(PrintWriter out) {
                    CountDownLatch initialized = new CountDownLatch(1);
                    AtomicInteger initStatus = new AtomicInteger(TextToSpeech.ERROR);
                    TextToSpeech tts = null;
                    try {
                        tts = new TextToSpeech(TextToSpeechService.this, status -> {
                            initStatus.set(status);
                            initialized.countDown();
                        }, speechEngine);
                        if (!initialized.await(10, TimeUnit.SECONDS)) {
                            out.println("ERROR: Timed out initializing TTS");
                            return;
                        }
                        int status = initStatus.get();
                        if (status != TextToSpeech.SUCCESS) {
                            out.println("ERROR: TTS initialization failed (status " + status + ")");
                            return;
                        }

                        if ("LIST_AVAILABLE".equals(speechEngine)) {
                            try (JsonWriter writer = new JsonWriter(out)) {
                                writer.setIndent("  ");
                                String defaultEngineName = tts.getDefaultEngine();
                                writer.beginArray();
                                for (EngineInfo info : tts.getEngines()) {
                                    writer.beginObject();
                                    writer.name("name").value(info.name);
                                    writer.name("label").value(info.label);
                                    writer.name("default").value(defaultEngineName.equals(info.name));
                                    writer.endObject();
                                }
                                writer.endArray();
                            }
                            out.println();
                            return;
                        }

                        Utterances utterances = new Utterances();
                        if (tts.setOnUtteranceProgressListener(utterances) != TextToSpeech.SUCCESS) {
                            out.println("ERROR: Could not register TTS progress listener");
                            return;
                        }
                        if (speechLanguage != null) {
                            int setLanguageResult = tts.setLanguage(getLocale(speechLanguage, speechRegion, speechVariant));
                            if (setLanguageResult < TextToSpeech.LANG_AVAILABLE) {
                                Logger.logError(LOG_TAG, "tts.setLanguage('" + speechLanguage + "') returned " + setLanguageResult);
                            }
                        }
                        tts.setPitch(speechPitch);
                        tts.setSpeechRate(intent.getFloatExtra("rate", 1.0f));
                        Bundle params = new Bundle();
                        params.putInt(Engine.KEY_PARAM_STREAM, streamToUse);

                        int nextId = 0;
                        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in))) {
                            String line;
                            while ((line = reader.readLine()) != null) {
                                if (line.isEmpty()) continue;
                                String id = Integer.toString(nextId++);
                                // The engine can call back before speak() returns.
                                utterances.add(id);
                                if (tts.speak(line, TextToSpeech.QUEUE_ADD, params, id) != TextToSpeech.SUCCESS) {
                                    utterances.reject(id);
                                }
                            }
                        }

                        if (!utterances.awaitCompletion()) out.println("ERROR: Timed out waiting for TTS playback");
                        if (utterances.hasFailure()) out.println("ERROR: TTS failed to speak one or more lines");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        out.println("ERROR: TTS interrupted");
                    } catch (Exception e) {
                        Logger.logStackTraceWithMessage(LOG_TAG, "TTS error", e);
                        out.println("ERROR: TTS failed: " + e.getMessage());
                    } finally {
                        if (tts != null) {
                            try {
                                tts.shutdown();
                            } catch (RuntimeException e) {
                                Logger.logStackTraceWithMessage(LOG_TAG, "Could not shut down TTS", e);
                            }
                        }
                    }
                }
            });
        }

        private static final class Utterances extends UtteranceProgressListener {
            private final Set<String> pending = new HashSet<>();
            private boolean failed;

            synchronized void add(String id) { pending.add(id); }

            synchronized void reject(String id) {
                pending.remove(id);
                failed = true;
            }

            @Override public void onStart(String id) {}

            @Override public void onDone(String id) { complete(id, false); }

            @Override public void onError(String id) { complete(id, true); }

            @Override public void onStop(String id, boolean interrupted) { complete(id, true); }

            private synchronized void complete(String id, boolean error) {
                if (pending.remove(id)) {
                    failed |= error;
                    notifyAll();
                }
            }

            synchronized boolean awaitCompletion() throws InterruptedException {
                while (!pending.isEmpty()) {
                    // Long input may keep playing as long as the engine completes utterances.
                    int remainingUtterances = pending.size();
                    long deadline = System.nanoTime() + PROGRESS_TIMEOUT_NANOS;
                    do {
                        long remaining = deadline - System.nanoTime();
                        if (remaining <= 0) return false;
                        TimeUnit.NANOSECONDS.timedWait(this, remaining);
                    } while (pending.size() == remainingUtterances);
                }
                return true;
            }

            synchronized boolean hasFailure() { return failed; }
        }
    }

    private static Locale getLocale(String language, String region, String variant) {
        Locale result;
        if (region != null) {
            if (variant != null) {
                result = new Locale(language, region, variant);
            } else {
                result = new Locale(language, region);
            }
        } else {
            result = new Locale(language);
        }
        return result;
    }
}
