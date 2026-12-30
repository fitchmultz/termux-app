package com.termux.api.apis;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;

import androidx.annotation.Nullable;

import com.termux.api.util.ResultReturner;
import com.termux.shared.data.IntentUtils;
import com.termux.shared.logger.Logger;

import java.io.PrintWriter;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public class SpeechToTextAPI {

    private static final String LOG_TAG = "SpeechToTextAPI";

    public static class SpeechToTextService extends Service implements ResultReturner.SynchronousWorker {
        private static final String LOG_TAG = "SpeechToTextService";
        private static final long RECOGNITION_TIMEOUT_NANOS = TimeUnit.MINUTES.toNanos(2);
        private static final int WORKER_QUEUE_CAPACITY = 32;

        private final Handler mainHandler = new Handler(Looper.getMainLooper());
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
        // Main-thread state. Only the result queue is shared with the service worker.
        private Recognition activeRecognition;
        private volatile boolean destroyed;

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
        public int onStartCommand(Intent intent, int flags, int startId) {
            synchronized (stateLock) {
                latestStartId = startId;
                activeRequests++;
            }
            try {
                workerExecutor.execute(new RequestTask(intent));
            } catch (RejectedExecutionException e) {
                Logger.logStackTraceWithMessage(LOG_TAG, "Rejected speech recognition request", e);
                if (intent != null) {
                    ResultReturner.noteDone(null, getApplicationContext(), intent);
                }
                finishRequest();
            }
            return START_NOT_STICKY;
        }

        private void startRecognition(Recognition recognition) {
            if (destroyed) {
                recognition.finish();
                return;
            }
            activeRecognition = recognition;
            try {
                if (!SpeechRecognizer.isRecognitionAvailable(this)) {
                    recognition.fail("Speech recognition service not available");
                    return;
                }
                recognition.recognizer = SpeechRecognizer.createSpeechRecognizer(this);
                recognition.recognizer.setRecognitionListener(recognition);

                Intent recognizerIntent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
                recognizerIntent.putExtra(RecognizerIntent.EXTRA_PROMPT, "Enter shell command");
                recognizerIntent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
                recognizerIntent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 10);
                recognizerIntent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US");
                recognizerIntent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
                recognition.recognizer.startListening(recognizerIntent);
            } catch (RuntimeException e) {
                Logger.logStackTraceWithMessage(LOG_TAG, "Could not start speech recognition", e);
                recognition.fail("Could not start speech recognition: " + e.getMessage());
            }
        }

        private void stopRecognition(Recognition recognition) {
            recognition.finish();
            if (activeRecognition == recognition) activeRecognition = null;
            SpeechRecognizer recognizer = recognition.recognizer;
            recognition.recognizer = null;
            if (recognizer != null) {
                try {
                    recognizer.destroy();
                } catch (RuntimeException e) {
                    Logger.logStackTraceWithMessage(LOG_TAG, "Could not destroy speech recognizer", e);
                }
            }
        }

        @Override public void onDestroy() {
            synchronized (stateLock) {
                destroyed = true;
            }
            if (activeRecognition != null) stopRecognition(activeRecognition);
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

        protected void onHandleIntent(Intent intent) {
            Logger.logDebug(LOG_TAG, "onHandleIntent:\n" + IntentUtils.getIntentString(intent));

            ResultReturner.returnData(this, intent, new ResultReturner.WithInput() {
                @Override public void writeResult(PrintWriter out) {
                    Recognition recognition = new Recognition();
                    long deadline = System.nanoTime() + RECOGNITION_TIMEOUT_NANOS;
                    mainHandler.post(() -> startRecognition(recognition));
                    try {
                        while (true) {
                            long remaining = deadline - System.nanoTime();
                            Result result = remaining > 0
                                ? recognition.results.poll(remaining, TimeUnit.NANOSECONDS) : null;
                            if (result == null) {
                                out.println("ERROR: Speech recognition timed out");
                                return;
                            }
                            if (result == Result.STOP) return;
                            out.println(result.text());
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        out.println("ERROR: Speech recognition interrupted");
                    } finally {
                        mainHandler.post(() -> stopRecognition(recognition));
                    }
                }
            });
        }

        private record Result(String text) {
            private static final Result STOP = new Result(null);
        }

        private static final class Recognition implements RecognitionListener {
            private final LinkedBlockingQueue<Result> results = new LinkedBlockingQueue<>();
            private SpeechRecognizer recognizer;
            private boolean finished;

            private void finish() {
                if (!finished) {
                    finished = true;
                    results.add(Result.STOP);
                }
            }

            private void fail(String description) {
                if (finished) return;
                Logger.logError(LOG_TAG, description);
                results.add(new Result("ERROR: " + description));
                finish();
            }

            private void addResults(Bundle bundle) {
                if (finished || bundle == null) return;
                List<String> recognitions = bundle.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                if (recognitions == null) return;
                for (String text : recognitions) {
                    if (text != null) results.add(new Result(text));
                }
            }

            @Override public void onResults(Bundle bundle) {
                addResults(bundle);
                finish();
            }

            @Override public void onPartialResults(Bundle bundle) { addResults(bundle); }

            @Override public void onError(int error) {
                fail(switch (error) {
                    case SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "ERROR_NETWORK_TIMEOUT";
                    case SpeechRecognizer.ERROR_NETWORK -> "ERROR_NETWORK";
                    case SpeechRecognizer.ERROR_AUDIO -> "ERROR_AUDIO";
                    case SpeechRecognizer.ERROR_SERVER -> "ERROR_SERVER";
                    case SpeechRecognizer.ERROR_CLIENT -> "ERROR_CLIENT";
                    case SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "ERROR_SPEECH_TIMEOUT";
                    case SpeechRecognizer.ERROR_NO_MATCH -> "ERROR_NO_MATCH";
                    case SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "ERROR_RECOGNIZER_BUSY";
                    case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "ERROR_INSUFFICIENT_PERMISSIONS";
                    case SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> "ERROR_TOO_MANY_REQUESTS";
                    case SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> "ERROR_SERVER_DISCONNECTED";
                    case SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "ERROR_LANGUAGE_NOT_SUPPORTED";
                    case SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "ERROR_LANGUAGE_UNAVAILABLE";
                    default -> "Speech recognition failed (code " + error + ")";
                });
            }

            @Override public void onReadyForSpeech(Bundle params) {}
            @Override public void onBeginningOfSpeech() {}
            @Override public void onRmsChanged(float rmsdB) {}
            @Override public void onBufferReceived(byte[] buffer) {}
            @Override public void onEndOfSpeech() {} // Final results can arrive after the microphone stops.
            @Override public void onEvent(int eventType, Bundle params) {}
        }
    }

    public static void onReceive(final Context context, Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceive");

        context.startService(new Intent(context, SpeechToTextService.class).putExtras(intent.getExtras()));
    }

    public static void runFromActivity(final Activity context) {
        PackageManager pm = context.getPackageManager();
        List<ResolveInfo> installedList = pm.queryIntentActivities(new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH), 0);
        boolean speechRecognitionInstalled = !installedList.isEmpty();

        if (speechRecognitionInstalled) {
            Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            intent.putExtra(RecognizerIntent.EXTRA_PROMPT, "Select an application"); // user hint
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_WEB_SEARCH);
            intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1); // quantity of results we want to receive
            // context.startActivityForResult(intent, VOICE_RECOGNITION_REQUEST_CODE);
        } else {
            // confirm
// button
// Install Button click handler
            new AlertDialog.Builder(context).setMessage("For recognition it’s necessary to install \"Google Voice Search\"")
                    .setTitle("Install Voice Search from Google Play?").setPositiveButton("Install", (dialog, which) -> {
                        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=com.google.android.voicesearch"));
                        // setting flags to avoid going in application history (Activity call stack)
                        intent.setFlags(Intent.FLAG_ACTIVITY_NO_HISTORY | Intent.FLAG_ACTIVITY_NEW_DOCUMENT);
                        context.startActivity(intent);
                    }).setNegativeButton("Cancel", null) // cancel button
                    .create().show();
        }
    }

}
