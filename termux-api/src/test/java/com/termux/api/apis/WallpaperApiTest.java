package com.termux.api.apis;

import android.app.Application;
import android.app.WallpaperManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Rect;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(
    sdk = 37,
    application = Application.class,
    shadows = {
        CapturingResultReturner.class,
        WallpaperApiTest.TrackingWallpaperManagerShadow.class
    }
)
public class WallpaperApiTest {

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    private final List<ConfigurableWallpaperService> services = new ArrayList<>();

    @Implements(WallpaperManager.class)
    public static class TrackingWallpaperManagerShadow {
        static final AtomicReference<Bitmap> lastSetBitmap = new AtomicReference<>();
        static final AtomicBoolean throwOnSetBitmap = new AtomicBoolean(false);
        static int lastWidth = -1;
        static int lastHeight = -1;

        static void resetTracking() {
            lastSetBitmap.set(null);
            throwOnSetBitmap.set(false);
            lastWidth = -1;
            lastHeight = -1;
        }

        @Implementation
        public int setBitmap(Bitmap fullImage, Rect visibleCropHint, boolean allowBackup, int which) throws IOException {
            lastSetBitmap.set(fullImage);
            lastWidth = fullImage != null ? fullImage.getWidth() : -1;
            lastHeight = fullImage != null ? fullImage.getHeight() : -1;
            if (throwOnSetBitmap.get()) {
                throw new IOException("simulated wallpaper write failure");
            }
            return 1;
        }
    }

    public static class ConfigurableWallpaperService extends WallpaperAPI.WallpaperService {
        static final Map<String, HttpURLConnection> connections = new ConcurrentHashMap<>();
        static final List<ExecutorService> ioExecutors = Collections.synchronizedList(new ArrayList<>());
        static ExecutorService coordinatorExecutor;
        static volatile int maxWallpaperDimension = 4096;
        static volatile int maxDownloadBytes = 20 * 1024 * 1024;
        static volatile long customTimeoutMillis = 30_000L;
        static volatile IOException openConnectionException;
        static volatile CountDownLatch resultLatch;
        static volatile CountDownLatch beforeCreateDownloadExecutorGate;
        static volatile CountDownLatch downloadExecutorEnteredLatch;
        static volatile WallpaperAPI.WallpaperResult lastHandledResult;
        static volatile boolean throwOomOnDecode = false;
        static final AtomicInteger openConnectionCalls = new AtomicInteger();

        static void reset() {
            connections.clear();
            ioExecutors.clear();
            coordinatorExecutor = null;
            maxWallpaperDimension = 4096;
            maxDownloadBytes = 20 * 1024 * 1024;
            customTimeoutMillis = 30_000L;
            openConnectionException = null;
            resultLatch = null;
            beforeCreateDownloadExecutorGate = null;
            downloadExecutorEnteredLatch = null;
            lastHandledResult = null;
            throwOomOnDecode = false;
            openConnectionCalls.set(0);
        }

        @Override
        protected int getMaxWallpaperDimension() {
            return maxWallpaperDimension;
        }

        @Override
        protected int getMaxDownloadBytes() {
            return maxDownloadBytes;
        }

        @Override
        protected long getDownloadTimeoutMillis() {
            return customTimeoutMillis;
        }

        @Override
        protected ExecutorService createCoordinatorExecutor() {
            coordinatorExecutor = super.createCoordinatorExecutor();
            return coordinatorExecutor;
        }

        @Override
        protected ExecutorService createDownloadExecutor() {
            CountDownLatch entered = downloadExecutorEnteredLatch;
            if (entered != null) {
                entered.countDown();
            }
            CountDownLatch gate = beforeCreateDownloadExecutorGate;
            if (gate != null) {
                try {
                    gate.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            ExecutorService executor = super.createDownloadExecutor();
            ioExecutors.add(executor);
            return executor;
        }

        @Override
        protected Bitmap decodeFileWithOptions(String file, BitmapFactory.Options options) {
            if (throwOomOnDecode && !options.inJustDecodeBounds) {
                throw new OutOfMemoryError("simulated OOM during file decode");
            }
            return super.decodeFileWithOptions(file, options);
        }

        @Override
        protected HttpURLConnection openConnection(String contentUrl) throws IOException {
            openConnectionCalls.incrementAndGet();
            IOException exc = openConnectionException;
            if (exc != null) {
                throw exc;
            }
            HttpURLConnection conn = connections.get(contentUrl);
            if (conn == null) {
                throw new IOException("No stub connection for " + contentUrl);
            }
            return conn;
        }

        @Override
        protected void onWallpaperResult(Intent intent, WallpaperAPI.WallpaperResult result) {
            lastHandledResult = result;
            super.onWallpaperResult(intent, result);
        }

        @Override
        protected void postWallpaperResult(Context context, Intent intent, WallpaperAPI.WallpaperResult result) {
            super.postWallpaperResult(context, intent, result);
            CountDownLatch latch = resultLatch;
            if (latch != null) {
                latch.countDown();
            }
        }
    }

    static class StubHttpConnection extends HttpURLConnection {
        private final int statusCode;
        private final String statusMessage;
        private final String contentType;
        private final long contentLength;
        private final byte[] body;
        final AtomicBoolean disconnected = new AtomicBoolean(false);

        StubHttpConnection(String url, int statusCode, String statusMessage, String contentType,
                           long contentLength, byte[] body) throws IOException {
            super(URI.create(url).toURL());
            this.statusCode = statusCode;
            this.statusMessage = statusMessage;
            this.contentType = contentType;
            this.contentLength = contentLength;
            this.body = body;
        }

        @Override
        public void connect() {}

        @Override
        public int getResponseCode() {
            return statusCode;
        }

        @Override
        public String getResponseMessage() {
            return statusMessage;
        }

        @Override
        public long getContentLengthLong() {
            return contentLength;
        }

        @Override
        public String getHeaderField(String name) {
            return "Content-Type".equalsIgnoreCase(name) ? contentType : null;
        }

        @Override
        public InputStream getInputStream() {
            return new ByteArrayInputStream(body);
        }

        @Override
        public void disconnect() {
            disconnected.set(true);
        }

        @Override
        public boolean usingProxy() {
            return false;
        }
    }

    private ConfigurableWallpaperService createService() {
        ConfigurableWallpaperService service = Robolectric.buildService(ConfigurableWallpaperService.class)
            .create().get();
        services.add(service);
        return service;
    }

    @Before
    public void setUp() {
        CapturingResultReturner.reset();
        TrackingWallpaperManagerShadow.resetTracking();
        ConfigurableWallpaperService.reset();
        services.clear();
    }

    @After
    public void tearDown() throws Exception {
        for (ConfigurableWallpaperService service : services) {
            service.onDestroy();
        }
        services.clear();
        if (ConfigurableWallpaperService.coordinatorExecutor != null) {
            ConfigurableWallpaperService.coordinatorExecutor.shutdownNow();
            ConfigurableWallpaperService.coordinatorExecutor.awaitTermination(2, TimeUnit.SECONDS);
        }
        for (ExecutorService io : ConfigurableWallpaperService.ioExecutors) {
            io.shutdownNow();
            io.awaitTermination(2, TimeUnit.SECONDS);
        }
        ConfigurableWallpaperService.reset();
        CapturingResultReturner.reset();
        TrackingWallpaperManagerShadow.resetTracking();
        Thread.interrupted();
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void downsamplesOversizedFileAndRecyclesBitmapEvenOnSetError() throws Exception {
        File pngFile = tempFolder.newFile("large.png");
        ApiTestBitmaps.writePngFile(pngFile, 64, 64, 0xFF336699);

        ConfigurableWallpaperService.maxWallpaperDimension = 16;
        ConfigurableWallpaperService.resultLatch = new CountDownLatch(1);
        ConfigurableWallpaperService service = createService();
        service.onStartCommand(new Intent().putExtra("file", pngFile.getAbsolutePath()), 0, 1);

        assertTrue(ConfigurableWallpaperService.resultLatch.await(3, TimeUnit.SECONDS));
        assertTrue("Downsampled width must fit maxWallpaperDimension",
            TrackingWallpaperManagerShadow.lastWidth > 0 && TrackingWallpaperManagerShadow.lastWidth <= 16);
        assertTrue("Downsampled height must fit maxWallpaperDimension",
            TrackingWallpaperManagerShadow.lastHeight > 0 && TrackingWallpaperManagerShadow.lastHeight <= 16);
        Bitmap decoded = TrackingWallpaperManagerShadow.lastSetBitmap.get();
        assertNotNull(decoded);
        assertTrue("Bitmap must be recycled in onWallpaperResult finally", decoded.isRecycled());
        assertNull("result.wallpaper must be nulled out after recycle",
            ConfigurableWallpaperService.lastHandledResult.wallpaper);

        // Bitmap must still be recycled when WallpaperManager.setBitmap throws IOException.
        TrackingWallpaperManagerShadow.resetTracking();
        TrackingWallpaperManagerShadow.throwOnSetBitmap.set(true);
        ConfigurableWallpaperService.resultLatch = new CountDownLatch(1);
        service.onStartCommand(new Intent().putExtra("file", pngFile.getAbsolutePath()), 0, 2);

        assertTrue(ConfigurableWallpaperService.resultLatch.await(3, TimeUnit.SECONDS));
        Bitmap failedBitmap = TrackingWallpaperManagerShadow.lastSetBitmap.get();
        assertNotNull(failedBitmap);
        assertTrue("Bitmap must still be recycled when setBitmap throws IOException", failedBitmap.isRecycled());
        assertNull(ConfigurableWallpaperService.lastHandledResult.wallpaper);
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void boundsUrlDownloadBytesAndDownsamplesDownloadedBitmap() throws Exception {
        byte[] pngBytes = ApiTestBitmaps.solidPngBytes(64, 64, 0xFF336699);
        ConfigurableWallpaperService.maxWallpaperDimension = 16;
        ConfigurableWallpaperService.maxDownloadBytes = 1024 * 1024;
        ConfigurableWallpaperService.connections.put(
            "https://example.com/valid.png",
            new StubHttpConnection("https://example.com/valid.png", 200, "OK", "IMAGE/PNG", pngBytes.length, pngBytes)
        );
        ConfigurableWallpaperService.resultLatch = new CountDownLatch(1);

        ConfigurableWallpaperService service = createService();
        service.onStartCommand(new Intent().putExtra("url", "https://example.com/valid.png"), 0, 1);

        assertTrue(ConfigurableWallpaperService.resultLatch.await(3, TimeUnit.SECONDS));
        assertTrue(CapturingResultReturner.singleOutput().contains("Wallpaper set successfully!"));
        assertTrue(TrackingWallpaperManagerShadow.lastWidth <= 16);
        assertTrue(TrackingWallpaperManagerShadow.lastHeight <= 16);
        assertTrue(TrackingWallpaperManagerShadow.lastSetBitmap.get().isRecycled());

        // Oversized chunked download (Content-Length = -1) must be rejected when exceeding maxDownloadBytes.
        CapturingResultReturner.reset();
        ConfigurableWallpaperService.maxDownloadBytes = 32;
        ConfigurableWallpaperService.connections.put(
            "https://example.com/huge.png",
            new StubHttpConnection("https://example.com/huge.png", 200, "OK", "image/png", -1L, pngBytes)
        );
        ConfigurableWallpaperService.resultLatch = new CountDownLatch(1);
        service.onStartCommand(new Intent().putExtra("url", "https://example.com/huge.png"), 0, 2);

        assertTrue(ConfigurableWallpaperService.resultLatch.await(3, TimeUnit.SECONDS));
        String output = CapturingResultReturner.singleOutput();
        assertTrue("Oversized download must report size-limit error, got: " + output,
            output.toLowerCase(Locale.ROOT).contains("size"));
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void catchesOutOfMemoryErrorDuringDecode() throws Exception {
        File pngFile = tempFolder.newFile("oom.png");
        ApiTestBitmaps.writePngFile(pngFile, 16, 16, 0xFF336699);

        ConfigurableWallpaperService.throwOomOnDecode = true;
        ConfigurableWallpaperService.resultLatch = new CountDownLatch(1);
        ConfigurableWallpaperService service = createService();
        service.onStartCommand(new Intent().putExtra("file", pngFile.getAbsolutePath()), 0, 1);

        assertTrue("OOM must be caught and reported instead of killing coordinator thread",
            ConfigurableWallpaperService.resultLatch.await(3, TimeUnit.SECONDS));
        assertTrue(CapturingResultReturner.singleOutput().contains("too large"));
    }

    @Test
    public void checksHttpStatusUsesTimeoutOverrideAndReportsRealErrorCause() throws Exception {
        ConfigurableWallpaperService.customTimeoutMillis = 1234L;
        StubHttpConnection notFound = new StubHttpConnection(
            "https://example.com/missing.png", 404, "Not Found", "image/png", 0, new byte[0]);
        ConfigurableWallpaperService.connections.put("https://example.com/missing.png", notFound);
        ConfigurableWallpaperService.resultLatch = new CountDownLatch(1);

        ConfigurableWallpaperService service = createService();
        service.onStartCommand(new Intent().putExtra("url", "https://example.com/missing.png"), 0, 1);

        assertTrue(ConfigurableWallpaperService.resultLatch.await(3, TimeUnit.SECONDS));
        assertEquals("setConnectTimeout must use getDownloadTimeoutMillis()", 1234, notFound.getConnectTimeout());
        assertEquals("setReadTimeout must use getDownloadTimeoutMillis()", 1234, notFound.getReadTimeout());
        assertTrue("HTTP 404 must be reported instead of decoding error page, got: "
                + CapturingResultReturner.singleOutput(),
            CapturingResultReturner.singleOutput().contains("404"));

        // Invalid HTTP response (-1) must also be rejected rather than falling through to body decoding.
        CapturingResultReturner.reset();
        StubHttpConnection invalidStatus = new StubHttpConnection(
            "https://example.com/malformed.png", -1, null, "image/png", 4, new byte[]{1, 2, 3, 4});
        ConfigurableWallpaperService.connections.put("https://example.com/malformed.png", invalidStatus);
        ConfigurableWallpaperService.resultLatch = new CountDownLatch(1);
        service.onStartCommand(new Intent().putExtra("url", "https://example.com/malformed.png"), 0, 2);

        assertTrue(ConfigurableWallpaperService.resultLatch.await(3, TimeUnit.SECONDS));
        assertTrue("HTTP -1 must be rejected as an error, got: " + CapturingResultReturner.singleOutput(),
            CapturingResultReturner.singleOutput().contains("HTTP error -1"));

        // IOException cause must be surfaced instead of hardcoded "Unknown host!".
        CapturingResultReturner.reset();
        ConfigurableWallpaperService.openConnectionException = new IOException("TLS handshake failed");
        ConfigurableWallpaperService.resultLatch = new CountDownLatch(1);
        service.onStartCommand(new Intent().putExtra("url", "https://example.com/tls.png"), 0, 3);

        assertTrue(ConfigurableWallpaperService.resultLatch.await(3, TimeUnit.SECONDS));
        String errorOutput = CapturingResultReturner.singleOutput();
        assertTrue("Real IOException message must be reported, got: " + errorOutput,
            errorOutput.contains("TLS handshake failed"));
        assertFalse("Must not hardcode 'Unknown host!' for non-DNS IOExceptions",
            errorOutput.contains("Unknown host!"));
    }

    @Test
    public void onDestroyRaceBeforeActiveCancellerSetCancelsDownload() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ConfigurableWallpaperService.downloadExecutorEnteredLatch = entered;
        ConfigurableWallpaperService.beforeCreateDownloadExecutorGate = release;
        ConfigurableWallpaperService.resultLatch = new CountDownLatch(1);

        ConfigurableWallpaperService service = createService();
        service.onStartCommand(new Intent().putExtra("url", "https://example.com/race.png"), 0, 1);

        // Wait until coordinator is inside runSequentialUrlDownload() BEFORE activeRequestCanceller.set(...).
        assertTrue(entered.await(3, TimeUnit.SECONDS));
        service.onDestroy();
        release.countDown();

        assertTrue(ConfigurableWallpaperService.resultLatch.await(3, TimeUnit.SECONDS));
        assertEquals("Destroyed service must not open a new network connection after onDestroy()",
            0, ConfigurableWallpaperService.openConnectionCalls.get());
        assertEquals(1, ConfigurableWallpaperService.ioExecutors.size());
        assertTrue("ioExecutor must be shut down when destroyed flag is observed",
            ConfigurableWallpaperService.ioExecutors.get(0).isShutdown());
        assertTrue(ConfigurableWallpaperService.ioExecutors.get(0).awaitTermination(3, TimeUnit.SECONDS));
    }
}
