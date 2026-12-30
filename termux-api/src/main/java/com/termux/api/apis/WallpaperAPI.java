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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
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
        protected static final int MAX_WALLPAPER_DIMENSION = 4096;
        protected static final int MAX_DOWNLOAD_BYTES = 20 * 1024 * 1024;

        private static final String LOG_TAG = "WallpaperService";

        private final Object stateLock = new Object();
        private ExecutorService coordinatorExecutor;
        private int pendingRequests = 0;
        private int latestStartId = -1;
        private final AtomicBoolean destroyed = new AtomicBoolean(false);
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
                enqueueWallpaperRequest(() -> runSequentialUrlDownload(intent, url), intent, "Error downloading wallpaper");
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
            destroyed.set(true);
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

        protected int getMaxWallpaperDimension() {
            return MAX_WALLPAPER_DIMENSION;
        }

        protected int getMaxDownloadBytes() {
            return MAX_DOWNLOAD_BYTES;
        }

        protected Bitmap decodeFileWithOptions(final String file, final BitmapFactory.Options options) {
            return BitmapFactory.decodeFile(file, options);
        }

        protected Bitmap decodeByteArrayWithOptions(final byte[] data, final BitmapFactory.Options options) {
            return BitmapFactory.decodeByteArray(data, 0, data.length, options);
        }

        static int calculateInSampleSize(int rawWidth, int rawHeight, int maxWidth, int maxHeight) {
            int inSampleSize = 1;
            if (rawWidth <= 0 || rawHeight <= 0 || maxWidth <= 0 || maxHeight <= 0) {
                return inSampleSize;
            }
            while ((rawWidth / inSampleSize) > maxWidth || (rawHeight / inSampleSize) > maxHeight) {
                if (inSampleSize > Integer.MAX_VALUE / 2) {
                    break;
                }
                inSampleSize *= 2;
            }
            return inSampleSize;
        }

        protected void getWallpaperFromFile(final Intent intent) {
            WallpaperResult wallpaperResult = new WallpaperResult();
            String file = intent.getStringExtra("file");
            if (file == null || file.isEmpty()) {
                wallpaperResult.error = "Error: Invalid image file!";
                onWallpaperResult(intent, wallpaperResult);
                return;
            }
            try {
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                decodeFileWithOptions(file, bounds);

                BitmapFactory.Options decodeOptions = new BitmapFactory.Options();
                if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                    int maxDim = getMaxWallpaperDimension();
                    decodeOptions.inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, maxDim, maxDim);
                }
                wallpaperResult.wallpaper = decodeFileWithOptions(file, decodeOptions);
                if (wallpaperResult.wallpaper == null) {
                    wallpaperResult.error = "Error: Invalid image file!";
                }
            } catch (OutOfMemoryError e) {
                Logger.logError(LOG_TAG, "OutOfMemoryError decoding wallpaper file: " + file);
                wallpaperResult.error = "Error: Image is too large to decode!";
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

        private static String formatDownloadError(Throwable error) {
            if (error instanceof UnknownHostException) {
                String message = error.getMessage();
                return message != null && !message.isEmpty() ? "Unknown host: " + message : "Unknown host!";
            }
            String message = error.getMessage();
            if (message != null && !message.isEmpty()) {
                return "Error downloading wallpaper: " + message;
            }
            return "Error downloading wallpaper: " + error.getClass().getSimpleName();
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
                if (destroyed.get()) {
                    forceShutdown = true;
                    destroyCanceller.run();
                    result.error = "Wallpaper service destroyed";
                } else {
                    Future<WallpaperResult> downloadFuture = ioExecutor.submit(() -> downloadWallpaper(url, state));
                    futureRef.set(downloadFuture);
                    if (destroyed.get()) {
                        forceShutdown = true;
                        destroyCanceller.run();
                        result.error = "Wallpaper service destroyed";
                    } else {
                        result = awaitDownload(downloadFuture);
                    }
                }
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
            } catch (ExecutionException e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                result.error = formatDownloadError(cause);
            } catch (RuntimeException e) {
                result.error = formatDownloadError(e);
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
                wallpaperResult.error = "Error: Empty URL!";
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
                long timeoutMillis = getDownloadTimeoutMillis();
                int timeoutMs = timeoutMillis > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) Math.max(0L, timeoutMillis);
                connection.setConnectTimeout(timeoutMs);
                connection.setReadTimeout(timeoutMs);
                connection.connect();

                if (state.isCancelled() || Thread.currentThread().isInterrupted()) {
                    return wallpaperResult;
                }

                int responseCode = connection.getResponseCode();
                if (responseCode != -1 && (responseCode < 200 || responseCode >= 300)) {
                    String responseMessage = connection.getResponseMessage();
                    wallpaperResult.error = responseMessage != null && !responseMessage.isEmpty()
                        ? "HTTP error " + responseCode + ": " + responseMessage
                        : "HTTP error " + responseCode;
                    return wallpaperResult;
                }

                String contentType = connection.getHeaderField("Content-Type");

                // prevent downloading invalid resource
                if (contentType == null || !contentType.trim().toLowerCase(Locale.ROOT).startsWith("image/")) {
                    wallpaperResult.error = "Invalid mime type! Must be an image resource!";
                    return wallpaperResult;
                }

                int maxDownloadBytes = getMaxDownloadBytes();
                long contentLength = connection.getContentLengthLong();
                if (contentLength > maxDownloadBytes) {
                    wallpaperResult.error = "Error: Image exceeds maximum download size (" + maxDownloadBytes + " bytes)!";
                    return wallpaperResult;
                }

                try (InputStream inputStream = connection.getInputStream()) {
                    if (inputStream != null && !state.isCancelled()) {
                        ByteArrayOutputStream bufferOut = new ByteArrayOutputStream();
                        byte[] chunk = new byte[8192];
                        int totalBytes = 0;
                        int read;
                        while ((read = inputStream.read(chunk)) != -1) {
                            if (state.isCancelled() || Thread.currentThread().isInterrupted()) {
                                return wallpaperResult;
                            }
                            if (read > 0) {
                                totalBytes += read;
                                if (totalBytes > maxDownloadBytes) {
                                    wallpaperResult.error = "Error: Image exceeds maximum download size (" + maxDownloadBytes + " bytes)!";
                                    return wallpaperResult;
                                }
                                bufferOut.write(chunk, 0, read);
                            }
                        }
                        if (state.isCancelled() || Thread.currentThread().isInterrupted()) {
                            return wallpaperResult;
                        }
                        byte[] imageBytes = bufferOut.toByteArray();
                        BitmapFactory.Options bounds = new BitmapFactory.Options();
                        bounds.inJustDecodeBounds = true;
                        decodeByteArrayWithOptions(imageBytes, bounds);

                        BitmapFactory.Options decodeOptions = new BitmapFactory.Options();
                        if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                            int maxDim = getMaxWallpaperDimension();
                            decodeOptions.inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, maxDim, maxDim);
                        }
                        wallpaperResult.wallpaper = decodeByteArrayWithOptions(imageBytes, decodeOptions);
                        if (wallpaperResult.wallpaper == null) {
                            wallpaperResult.error = "Error: Invalid image file!";
                        }
                    }
                } catch (OutOfMemoryError e) {
                    Logger.logError(LOG_TAG, "OutOfMemoryError decoding wallpaper URL: " + contentUrl);
                    wallpaperResult.error = "Error: Image is too large to decode!";
                }
            } finally {
                state.clearConnection(connection);
                connection.disconnect();
            }
            return wallpaperResult;
        }

        protected void onWallpaperResult(final Intent intent, WallpaperResult result) {
            Context context = getApplicationContext();
            Bitmap wallpaper = result.wallpaper;
            if (wallpaper != null) {
                try {
                    WallpaperManager wallpaperManager = WallpaperManager.getInstance(context);
                    int flag = intent.hasExtra("lockscreen") ? WallpaperManager.FLAG_LOCK : WallpaperManager.FLAG_SYSTEM;
                    wallpaperManager.setBitmap(wallpaper, null, true, flag);
                    result.message = "Wallpaper set successfully!";
                } catch (IOException | RuntimeException e) {
                    result.error = "Error setting wallpaper: " + e.getMessage();
                } finally {
                    if (!wallpaper.isRecycled()) {
                        wallpaper.recycle();
                    }
                    result.wallpaper = null;
                }
            }
            postWallpaperResult(context, intent, result);
        }

        protected void postWallpaperResult(final Context context, final Intent intent, final WallpaperResult result) {
            synchronized (stateLock) {
                pendingRequests++;
            }
            ResultReturner.returnData(context, intent, out -> {
                out.append(result.message).append("\n");
                if (result.error != null) {
                    out.append(result.error).append("\n");
                }
                out.flush();
                out.close();
            }, this::finishRequest);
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
