package com.termux.api.apis;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.IBinder;
import android.os.SystemClock;
import android.speech.tts.TextToSpeech;
import android.speech.tts.TextToSpeech.Engine;
import android.speech.tts.TextToSpeech.EngineInfo;
import android.speech.tts.UtteranceProgressListener;
import android.util.JsonWriter;

import androidx.annotation.Nullable;

import com.termux.api.util.ResultReturner;
import com.termux.shared.data.IntentUtils;
import com.termux.shared.logger.Logger;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public class TextToSpeechAPI {

    private static final String LOG_TAG = "TextToSpeechAPI";

    public static void onReceive(final Context context, Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceive");

        context.startService(new Intent(context, TextToSpeechService.class).putExtras(intent.getExtras()));
    }

    public static class TextToSpeechService extends Service implements ResultReturner.SynchronousWorker {
        private static final String LOG_TAG = "TextToSpeechService";
        private static final long MIN_PROGRESS_TIMEOUT_MS = TimeUnit.MINUTES.toMillis(2);
        // Allow for slow voices even when an engine does not supply range timing.
        private static final double ESTIMATED_CHARS_PER_SECOND = 8;
        private static final int WORKER_QUEUE_CAPACITY = 32;

        private final ExecutorService workerExecutor = new ThreadPoolExecutor(
            0,
            1,
            30L,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(WORKER_QUEUE_CAPACITY),
            runnable -> {
                Thread thread = new Thread(runnable, LOG_TAG + "Worker");
                thread.setDaemon(true);
                return thread;
            },
            new ThreadPoolExecutor.AbortPolicy()
        );

        private final Object stateLock = new Object();
        private int activeRequests = 0;
        private int latestStartId = -1;
        private boolean destroyed;

        private final class RequestTask implements Runnable {
            final Intent intent;

            RequestTask(Intent intent) {
                this.intent = intent;
            }

            @Override
            public void run() {
                try {
                    if (intent != null) {
                        onHandleIntent(intent);
                    }
                } finally {
                    finishRequest();
                }
            }
        }

        private void finishRequest() {
            synchronized (stateLock) {
                if (activeRequests > 0) {
                    activeRequests--;
                }
                if (activeRequests == 0 && !destroyed && latestStartId >= 0) {
                    stopSelfResult(latestStartId);
                }
            }
        }

        @Nullable
        @Override
        public IBinder onBind(Intent intent) {
            return null;
        }

        @Override
        public int onStartCommand(final Intent intent, int flags, int startId) {
            synchronized (stateLock) {
                latestStartId = startId;
                activeRequests++;
            }
            try {
                workerExecutor.execute(new RequestTask(intent));
            } catch (RejectedExecutionException e) {
                Logger.logStackTraceWithMessage(LOG_TAG, "Rejected TTS request", e);
                if (intent != null) {
                    ResultReturner.noteDone(null, getApplicationContext(), intent);
                }
                finishRequest();
            }
            return START_NOT_STICKY;
        }

        @Override
        public void onDestroy() {
            synchronized (stateLock) {
                destroyed = true;
            }
            for (Runnable dropped : workerExecutor.shutdownNow()) {
                if (dropped instanceof RequestTask) {
                    Intent droppedIntent = ((RequestTask) dropped).intent;
                    if (droppedIntent != null) {
                        ResultReturner.noteDone(null, getApplicationContext(), droppedIntent);
                    }
                }
            }
            super.onDestroy();
        }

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
                            JsonWriter writer = new JsonWriter(out);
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
                            writer.flush();
                            out.println();
                            return;
                        }

                        if (speechLanguage != null) {
                            int setLanguageResult = tts.setLanguage(getLocale(speechLanguage, speechRegion, speechVariant));
                            if (setLanguageResult < TextToSpeech.LANG_AVAILABLE) {
                                Logger.logError(LOG_TAG, "tts.setLanguage('" + speechLanguage + "') returned " + setLanguageResult);
                            }
                        }
                        tts.setPitch(speechPitch);
                        float speechRate = intent.getFloatExtra("rate", 1.0f);
                        if (tts.setSpeechRate(speechRate) != TextToSpeech.SUCCESS) speechRate = 1.0f;
                        Utterances utterances = new Utterances(speechRate);
                        if (tts.setOnUtteranceProgressListener(utterances) != TextToSpeech.SUCCESS) {
                            out.println("ERROR: Could not register TTS progress listener");
                            return;
                        }
                        Bundle params = new Bundle();
                        params.putInt(Engine.KEY_PARAM_STREAM, streamToUse);

                        int nextId = 0;
                        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in))) {
                            String line;
                            while ((line = reader.readLine()) != null) {
                                if (line.isEmpty()) continue;
                                String id = Integer.toString(nextId++);
                                // The engine can call back before speak() returns.
                                utterances.add(id, line.length());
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

        static final class Utterances extends UtteranceProgressListener {
            private final LinkedHashMap<String, Utterance> pending = new LinkedHashMap<>();
            private final double charsPerSecond;
            private boolean failed;

            Utterances(float speechRate) {
                // Android passes the rate to the engine as a whole percentage.
                charsPerSecond = ESTIMATED_CHARS_PER_SECOND * (int) (speechRate * 100) / 100;
            }

            synchronized void add(String id, int length) { pending.put(id, new Utterance(length)); }

            synchronized void reject(String id) {
                pending.remove(id);
                failed = true;
            }

            @Override public synchronized void onStart(String id) {
                Utterance utterance = pending.get(id);
                if (utterance != null && !utterance.started) recordProgress(utterance);
            }

            @Override public synchronized void onRangeStart(String id, int start, int end, int frame) {
                Utterance utterance = pending.get(id);
                if (utterance != null && start > utterance.rangeStart && start < utterance.length) {
                    utterance.rangeStart = start;
                    recordProgress(utterance);
                }
            }

            private void recordProgress(Utterance utterance) {
                utterance.started = true;
                utterance.progressAt = SystemClock.uptimeMillis();
                notifyAll();
            }

            @Override public void onDone(String id) { complete(id, false); }

            @Override public void onError(String id, int errorCode) { complete(id, true); }

            // Required abstract method on UtteranceProgressListener; onError(String, int) handles API 21+ callbacks.
            @SuppressWarnings("deprecation")
            @Override public void onError(String id) { complete(id, true); }

            @Override public void onStop(String id, boolean interrupted) { complete(id, true); }

            private synchronized void complete(String id, boolean error) {
                if (pending.remove(id) != null) {
                    failed |= error;
                    notifyAll();
                }
            }

            synchronized boolean awaitCompletion() throws InterruptedException {
                while (!pending.isEmpty()) {
                    long remaining = remainingWaitMillis();
                    if (remaining <= 0) return false;
                    wait(remaining);
                }
                return true;
            }

            synchronized long remainingWaitMillis() {
                var first = pending.firstEntry();
                if (first == null) return 0;
                Utterance utterance = first.getValue();
                long now = SystemClock.uptimeMillis();
                // Queued lines get their own deadline when they reach the front of the playback queue.
                if (utterance.activeSince < 0) utterance.activeSince = now;
                int remainingChars = utterance.length - Math.max(0, utterance.rangeStart);
                long allowance = Math.max(MIN_PROGRESS_TIMEOUT_MS, (long) Math.ceil(remainingChars * 1_000.0 / charsPerSecond));
                return Math.max(utterance.activeSince, utterance.progressAt) + allowance - now;
            }

            synchronized boolean hasFailure() { return failed; }

            private static final class Utterance {
                final int length;
                long activeSince = -1;
                long progressAt;
                int rangeStart = -1;
                boolean started;

                Utterance(int length) { this.length = length; }
            }
        }
    }

    private static Locale getLocale(String language, String region, String variant) {
        if (region != null) {
            if (variant != null) {
                return Locale.of(language, region, variant);
            }
            return Locale.of(language, region);
        }
        return Locale.of(language);
    }
}
