package com.termux.api.apis;

import android.app.Service;
import android.app.WallpaperManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.IBinder;

import com.termux.api.util.ResultReturner;
import com.termux.shared.logger.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

public class WallpaperAPI {

    private static final String LOG_TAG = "WallpaperAPI";

    public static void onReceive(final Context context, final Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceive");

        Intent wallpaperService = new Intent(context, WallpaperService.class);
        if (intent.getExtras() != null) {
            wallpaperService.putExtras(intent.getExtras());
        }
        context.startService(wallpaperService);
    }


    /**
     * Wallpaper setting functionality via file or downloading exists in
     * this background service
     */
    public static class WallpaperService extends Service {
        protected static final int DOWNLOAD_TIMEOUT = 30;

        private static final String LOG_TAG = "WallpaperService";

        private final Object stateLock = new Object();
        private ExecutorService coordinatorExecutor;
        private int pendingRequests = 0;
        private int latestStartId = -1;
        private final AtomicReference<Runnable> activeRequestCanceller = new AtomicReference<>();

        public int onStartCommand(Intent intent, int flags, int startId) {
            Logger.logDebug(LOG_TAG, "onStartCommand");

            synchronized (stateLock) {
                latestStartId = startId;
                pendingRequests++;
            }

            if (intent == null) {
                finishRequest();
                return Service.START_NOT_STICKY;
            }

            if (intent.hasExtra("file")) {
                enqueueWallpaperRequest(() -> getWallpaperFromFile(intent), intent, "Error: Invalid image file!");
                return Service.START_NOT_STICKY;
            }

            if (intent.hasExtra("url")) {
                final String url = intent.getStringExtra("url");
                enqueueWallpaperRequest(() -> runSequentialUrlDownload(intent, url), intent, "Unknown host!");
                return Service.START_NOT_STICKY;
            }

            enqueueWallpaperRequest(() -> {
                WallpaperResult result = new WallpaperResult();
                result.error = "No args supplied for WallpaperAPI!";
                postWallpaperResult(getApplicationContext(), intent, result);
            }, intent, "No args supplied for WallpaperAPI!");

            return Service.START_NOT_STICKY;
        }

        @Override
        public void onDestroy() {
            Logger.logDebug(LOG_TAG, "onDestroy");
            Runnable canceller = activeRequestCanceller.getAndSet(null);
            if (canceller != null) {
                canceller.run();
            }
            ExecutorService executorToShutdown;
            synchronized (stateLock) {
                executorToShutdown = coordinatorExecutor;
                coordinatorExecutor = null;
            }
            if (executorToShutdown != null) {
                executorToShutdown.shutdownNow();
            }
            super.onDestroy();
        }

        private ExecutorService getCoordinatorExecutor() {
            synchronized (stateLock) {
                if (coordinatorExecutor == null || coordinatorExecutor.isShutdown()) {
                    coordinatorExecutor = createCoordinatorExecutor();
                }
                return coordinatorExecutor;
            }
        }

        protected void finishRequest() {
            synchronized (stateLock) {
                if (pendingRequests > 0) {
                    pendingRequests--;
                }
                if (pendingRequests == 0) {
                    if (latestStartId >= 0) {
                        stopSelfResult(latestStartId);
                    } else {
                        stopSelf();
                    }
                }
            }
        }

        private void enqueueWallpaperRequest(final Runnable task, final Intent intent, final String fallbackError) {
            try {
                getCoordinatorExecutor().execute(() -> {
                    try {
                        task.run();
                    } finally {
                        finishRequest();
                    }
                });
            } catch (RuntimeException e) {
                WallpaperResult result = new WallpaperResult();
                result.error = fallbackError;
                try {
                    postWallpaperResult(getApplicationContext(), intent, result);
                } finally {
                    finishRequest();
                }
            }
        }

        protected void getWallpaperFromFile(final Intent intent) {
            WallpaperResult wallpaperResult = new WallpaperResult();
            String file = intent.getStringExtra("file");
            wallpaperResult.wallpaper = BitmapFactory.decodeFile(file);
            if (wallpaperResult.wallpaper == null) {
                wallpaperResult.error = "Error: Invalid image file!";
            }
            onWallpaperResult(intent, wallpaperResult);
        }

        protected long getDownloadTimeoutMillis() {
            return TimeUnit.SECONDS.toMillis(DOWNLOAD_TIMEOUT);
        }

        protected ExecutorService createCoordinatorExecutor() {
            return Executors.newSingleThreadExecutor(r -> {
                Thread thread = new Thread(r, "WallpaperCoordinator");
                thread.setDaemon(true);
                return thread;
            });
        }

        protected ExecutorService createDownloadExecutor() {
            return Executors.newSingleThreadExecutor(r -> {
                Thread thread = new Thread(r, "WallpaperDownloader");
                thread.setDaemon(true);
                return thread;
            });
        }

        protected WallpaperResult awaitDownload(final Future<WallpaperResult> downloadFuture)
                throws InterruptedException, ExecutionException, TimeoutException {
            return downloadFuture.get(getDownloadTimeoutMillis(), TimeUnit.MILLISECONDS);
        }

        protected HttpURLConnection openConnection(final String contentUrl) throws IOException {
            return (HttpURLConnection) new URL(contentUrl).openConnection();
        }

        private static final class UrlRequestState {
            final Object lock = new Object();
            boolean cancelled;
            HttpURLConnection activeConnection;

            void cancelAndDisconnectAsync() {
                HttpURLConnection toDisconnect;
                synchronized (lock) {
                    cancelled = true;
                    toDisconnect = activeConnection;
                    activeConnection = null;
                }
                if (toDisconnect != null) {
                    Thread cleanup = new Thread(toDisconnect::disconnect, "WallpaperDisconnect");
                    cleanup.setDaemon(true);
                    cleanup.start();
                }
            }

            boolean attachConnection(HttpURLConnection connection) {
                synchronized (lock) {
                    if (cancelled) {
                        return false;
                    }
                    activeConnection = connection;
                    return true;
                }
            }

            void clearConnection(HttpURLConnection connection) {
                synchronized (lock) {
                    if (activeConnection == connection) {
                        activeConnection = null;
                    }
                }
            }

            boolean isCancelled() {
                synchronized (lock) {
                    return cancelled;
                }
            }
        }

        private void runSequentialUrlDownload(final Intent intent, final String url) {
            final UrlRequestState state = new UrlRequestState();
            final ExecutorService ioExecutor = createDownloadExecutor();
            final AtomicReference<Future<WallpaperResult>> futureRef = new AtomicReference<>();
            final Runnable destroyCanceller = () -> {
                state.cancelAndDisconnectAsync();
                Future<WallpaperResult> f = futureRef.get();
                if (f != null) {
                    f.cancel(true);
                }
                ioExecutor.shutdownNow();
            };

            activeRequestCanceller.set(destroyCanceller);
            WallpaperResult result = new WallpaperResult();
            boolean forceShutdown = false;
            try {
                Future<WallpaperResult> downloadFuture = ioExecutor.submit(() -> downloadWallpaper(url, state));
                futureRef.set(downloadFuture);
                result = awaitDownload(downloadFuture);
            } catch (TimeoutException e) {
                forceShutdown = true;
                state.cancelAndDisconnectAsync();
                Future<WallpaperResult> f = futureRef.get();
                if (f != null) {
                    f.cancel(true);
                }
                result.error = "Connection timed out!";
            } catch (InterruptedException e) {
                forceShutdown = true;
                state.cancelAndDisconnectAsync();
                Future<WallpaperResult> f = futureRef.get();
                if (f != null) {
                    f.cancel(true);
                }
                Thread.currentThread().interrupt();
                Logger.logInfo(LOG_TAG, "Wallpaper download interrupted");
            } catch (ExecutionException | RuntimeException e) {
                result.error = "Unknown host!";
            } finally {
                activeRequestCanceller.compareAndSet(destroyCanceller, null);
                if (forceShutdown) {
                    ioExecutor.shutdownNow();
                } else {
                    ioExecutor.shutdown();
                }
                onWallpaperResult(intent, result);
            }
        }

        protected WallpaperResult downloadWallpaper(final String url,
                                                    final UrlRequestState state) throws IOException {
            WallpaperResult wallpaperResult = new WallpaperResult();
            if (url == null || url.isEmpty()) {
                wallpaperResult.error = "Unknown host!";
                return wallpaperResult;
            }
            String contentUrl = url;

            if (!contentUrl.startsWith("http://") && !contentUrl.startsWith("https://")) {
                contentUrl = "http://" + url;
            }
            if (state.isCancelled() || Thread.currentThread().isInterrupted()) {
                return wallpaperResult;
            }
            HttpURLConnection connection = openConnection(contentUrl);
            try {
                if (!state.attachConnection(connection)) {
                    return wallpaperResult;
                }
                int timeoutMs = (int) TimeUnit.SECONDS.toMillis(DOWNLOAD_TIMEOUT);
                connection.setConnectTimeout(timeoutMs);
                connection.setReadTimeout(timeoutMs);
                connection.connect();

                if (state.isCancelled() || Thread.currentThread().isInterrupted()) {
                    return wallpaperResult;
                }

                String contentType = "" + connection.getHeaderField("Content-Type");

                // prevent downloading invalid resource
                if (!contentType.startsWith("image/")) {
                    wallpaperResult.error = "Invalid mime type! Must be an image resource!";
                } else {
                    try (InputStream inputStream = connection.getInputStream()) {
                        if (inputStream != null && !state.isCancelled()) {
                            wallpaperResult.wallpaper = BitmapFactory.decodeStream(inputStream);
                        }
                    }
                }
            } finally {
                state.clearConnection(connection);
                connection.disconnect();
            }
            return wallpaperResult;
        }

        protected void onWallpaperResult(final Intent intent, WallpaperResult result) {
            Context context = getApplicationContext();
            if (result.wallpaper != null) {
                try {
                    WallpaperManager wallpaperManager = WallpaperManager.getInstance(context);
                    int flag = intent.hasExtra("lockscreen") ? WallpaperManager.FLAG_LOCK : WallpaperManager.FLAG_SYSTEM;
                    wallpaperManager.setBitmap(result.wallpaper, null, true, flag);
                    result.message = "Wallpaper set successfully!";
                } catch (IOException e) {
                    result.error = "Error setting wallpaper: " + e.getMessage();
                }
            }
            postWallpaperResult(context, intent, result);
        }

        protected void postWallpaperResult(final Context context, final Intent intent, final WallpaperResult result) {
            synchronized (stateLock) {
                pendingRequests++;
            }
            boolean handedOff = false;
            try {
                ResultReturner.returnData(context, intent, out -> {
                    out.append(result.message).append("\n");
                    if (result.error != null) {
                        out.append(result.error).append("\n");
                    }
                    out.flush();
                    out.close();
                }, this::finishRequest);
                handedOff = true;
            } finally {
                if (!handedOff) {
                    finishRequest();
                }
            }
        }

        @Override
        public IBinder onBind(Intent intent) {
            return null;
        }
    }

    /**
     * POJO to store wallpaper result info
     */
    static class WallpaperResult {
        public String message = "";
        public String error;
        public Bitmap wallpaper;
    }
}
