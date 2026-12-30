package com.termux.api.apis;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

import androidx.annotation.Nullable;

import com.termux.api.util.ResultReturner;
import com.termux.shared.logger.Logger;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Serial bounded-queue {@link Service} for Termux:API endpoints that process one request at a time
 * on a dedicated worker thread while preserving start-ID accounting and client EOF cleanup on queue
 * overflow or service destruction.
 */
abstract class SerialApiService extends Service implements ResultReturner.SynchronousWorker {
    private static final int WORKER_QUEUE_CAPACITY = 32;

    private final String logTag;
    private final ExecutorService workerExecutor;
    private final Object stateLock = new Object();
    private int activeRequests = 0;
    private int latestStartId = -1;
    private volatile boolean destroyed;

    protected SerialApiService(String logTag) {
        this.logTag = logTag;
        this.workerExecutor = new ThreadPoolExecutor(
            0,
            1,
            30L,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(WORKER_QUEUE_CAPACITY),
            runnable -> {
                Thread thread = new Thread(runnable, logTag + "Worker");
                thread.setDaemon(true);
                return thread;
            },
            new ThreadPoolExecutor.AbortPolicy()
        );
    }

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

    protected final boolean isDestroyed() {
        return destroyed;
    }

    protected void onBeforeShutdown() {}

    protected abstract void onHandleIntent(Intent intent);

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
            Logger.logStackTraceWithMessage(logTag, "Rejected API request", e);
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
        onBeforeShutdown();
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
}
