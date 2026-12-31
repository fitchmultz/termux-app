package com.termux.api.apis;

import android.app.Application;
import android.content.Context;
import android.content.Intent;

import com.termux.api.apis.TermuxApiLifecycleTest.SyncResultReturner;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = SyncResultReturner.class)
public class WallpaperServiceLifecycleTest {

    @After
    public void tearDown() {
        SyncResultReturner.reset();
    }

    public static class TestWallpaperService extends WallpaperAPI.WallpaperService {
        ExecutorService lastCoordinatorExecutor;
        final List<ExecutorService> ioExecutors = Collections.synchronizedList(new ArrayList<>());
        final Map<String, HttpURLConnection> connectionsByUrl = new ConcurrentHashMap<>();
        volatile CountDownLatch fireNextTimeoutLatch;
        volatile CountDownLatch resultLatch;
        volatile CountDownLatch fileStartedLatch;
        volatile CountDownLatch fileReleaseLatch;
        final CountDownLatch stopped = new CountDownLatch(1);

        @Override
        protected void finishRequest() {
            super.finishRequest();
            if (shadowOf(this).isStoppedBySelf()) {
                stopped.countDown();
            }
        }

        @Override
        protected void getWallpaperFromFile(Intent intent) {
            CountDownLatch started = fileStartedLatch;
            if (started != null) {
                started.countDown();
            }
            CountDownLatch release = fileReleaseLatch;
            if (release != null) {
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("Test file gate was never released");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            super.getWallpaperFromFile(intent);
        }

        @Override
        protected ExecutorService createCoordinatorExecutor() {
            lastCoordinatorExecutor = super.createCoordinatorExecutor();
            return lastCoordinatorExecutor;
        }

        @Override
        protected ExecutorService createDownloadExecutor() {
            ExecutorService io = super.createDownloadExecutor();
            ioExecutors.add(io);
            return io;
        }

        @Override
        protected WallpaperAPI.WallpaperResult awaitDownload(Future<WallpaperAPI.WallpaperResult> downloadFuture)
                throws InterruptedException, ExecutionException, TimeoutException {
            CountDownLatch gate = fireNextTimeoutLatch;
            if (gate != null) {
                fireNextTimeoutLatch = null;
                if (!gate.await(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("Test timeout gate never triggered");
                }
                throw new TimeoutException("deterministic test timeout");
            }
            return downloadFuture.get(5, TimeUnit.SECONDS);
        }

        @Override
        protected HttpURLConnection openConnection(String contentUrl) throws IOException {
            HttpURLConnection conn = connectionsByUrl.get(contentUrl);
            if (conn == null) {
                throw new IOException("Unexpected URL in test: " + contentUrl);
            }
            return conn;
        }

        @Override
        protected void postWallpaperResult(android.content.Context context, Intent intent, WallpaperAPI.WallpaperResult result) {
            super.postWallpaperResult(context, intent, result);
            CountDownLatch latch = resultLatch;
            if (latch != null) {
                latch.countDown();
            }
        }
    }

    static class FakeTrickleConnection extends HttpURLConnection {
        final CountDownLatch readStarted = new CountDownLatch(1);
        final CountDownLatch disconnected = new CountDownLatch(1);
        final AtomicBoolean readWasActiveOnDisconnect = new AtomicBoolean(false);
        final AtomicInteger disconnectCount = new AtomicInteger();

        FakeTrickleConnection() throws IOException {
            super(new URL("https://example.com/slow.png"));
        }

        @Override
        public void connect() {}

        @Override
        public int getResponseCode() {
            return HttpURLConnection.HTTP_OK;
        }

        @Override
        public String getHeaderField(String name) {
            return "Content-Type".equalsIgnoreCase(name) ? "image/png" : null;
        }

        @Override
        public InputStream getInputStream() {
            return new InputStream() {
                @Override
                public int read() throws IOException {
                    readStarted.countDown();
                    long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (disconnected.getCount() > 0) {
                        long remainingNanos = deadlineNanos - System.nanoTime();
                        if (remainingNanos <= 0) {
                            throw new IOException("test wait expired without disconnect()");
                        }
                        try {
                            // Real blocking socket reads ignore Thread.interrupt() from Future.cancel(true);
                            // keep blocking until HttpURLConnection.disconnect() opens the latch.
                            if (disconnected.await(remainingNanos, TimeUnit.NANOSECONDS)) {
                                break;
                            }
                        } catch (InterruptedException ignored) {
                        }
                    }
                    throw new IOException("socket closed by disconnect");
                }
            };
        }

        @Override
        public void disconnect() {
            if (disconnectCount.incrementAndGet() == 1) {
                readWasActiveOnDisconnect.set(readStarted.getCount() == 0);
            }
            disconnected.countDown();
        }

        @Override
        public boolean usingProxy() {
            return false;
        }
    }

    @Test
    public void wallpaperServiceSlowTrickleTimeoutDisconnectsShutsDownExecutorAndStopsSelf() throws Exception {
        TestWallpaperService service = Robolectric.buildService(TestWallpaperService.class).create().get();
        FakeTrickleConnection connection = new FakeTrickleConnection();
        service.connectionsByUrl.put("https://example.com/slow.png", connection);
        CountDownLatch timeoutGate = new CountDownLatch(1);
        service.fireNextTimeoutLatch = timeoutGate;
        service.resultLatch = new CountDownLatch(1);

        try {
            // Must return immediately without blocking main thread in onStartCommand.
            service.onStartCommand(new Intent().putExtra("url", "https://example.com/slow.png"), 0, 1);

            assertTrue("Worker must enter blocking read() asynchronously",
                connection.readStarted.await(3, TimeUnit.SECONDS));
            assertEquals("Connection must remain open before timeout fires", 0, connection.disconnectCount.get());
            assertFalse("Service must not stop before download finishes or times out", shadowOf(service).isStoppedBySelf());

            // Trigger TimeoutException inside coordinator's awaitDownload().
            timeoutGate.countDown();

            assertTrue("Result must be posted on timeout", service.resultLatch.await(2, TimeUnit.SECONDS));
            assertTrue("Active slow-trickle connection must be disconnected asynchronously on overall timeout",
                connection.disconnected.await(2, TimeUnit.SECONDS));
            assertTrue("Service must stop after handling the result", service.stopped.await(3, TimeUnit.SECONDS));
            assertEquals((int) TimeUnit.SECONDS.toMillis(WallpaperAPI.WallpaperService.DOWNLOAD_TIMEOUT),
                connection.getConnectTimeout());
            assertEquals((int) TimeUnit.SECONDS.toMillis(WallpaperAPI.WallpaperService.DOWNLOAD_TIMEOUT),
                connection.getReadTimeout());
            assertTrue("disconnect() must have fired while read() was actively blocked",
                connection.readWasActiveOnDisconnect.get());
            assertTrue(connection.disconnectCount.get() >= 1);
            assertEquals(1, service.ioExecutors.size());
            assertTrue("Per-download I/O executor must be shut down on timeout",
                service.ioExecutors.get(0).isShutdown());
            assertTrue("Per-download I/O executor must terminate promptly after disconnect",
                service.ioExecutors.get(0).awaitTermination(3, TimeUnit.SECONDS));
            assertFalse(SyncResultReturner.outputs.isEmpty());
            assertTrue(SyncResultReturner.outputs.get(0).contains("Connection timed out!"));
            assertTrue("WallpaperService must stopSelfResult after coordinator handles timeout",
                shadowOf(service).isStoppedBySelf());
        } finally {
            timeoutGate.countDown();
            service.onDestroy();
        }
        assertNotNull(service.lastCoordinatorExecutor);
        assertTrue("Coordinator must terminate after destroy",
            service.lastCoordinatorExecutor.awaitTermination(3, TimeUnit.SECONDS));
    }

    @Test
    public void wallpaperServicePrefersFileExtraBeforeUrlExtra() throws Exception {
        TestWallpaperService service = Robolectric.buildService(TestWallpaperService.class).create().get();
        service.resultLatch = new CountDownLatch(1);

        try {
            Intent bothExtras = new Intent()
                .putExtra("file", "")
                .putExtra("url", "https://example.com/unused.png");
            service.onStartCommand(bothExtras, 0, 1);

            assertTrue(service.resultLatch.await(3, TimeUnit.SECONDS));
            assertTrue("Service must stop after handling the result", service.stopped.await(3, TimeUnit.SECONDS));
            assertEquals(1, SyncResultReturner.outputs.size());
            assertTrue("Local file handler should produce wallpaper result, got: " + SyncResultReturner.outputs.get(0),
                SyncResultReturner.outputs.get(0).contains("Invalid image file"));
            assertTrue(shadowOf(service).isStoppedBySelf());
        } finally {
            service.onDestroy();
        }
    }

    @Test
    public void wallpaperServicePreservesFifoOrderAndAdvancesPastUninterruptibleFetchToFileRequest() throws Exception {
        TestWallpaperService service = Robolectric.buildService(TestWallpaperService.class).create().get();
        CountDownLatch fetchEntered = new CountDownLatch(1);
        CountDownLatch releaseStalledFetch = new CountDownLatch(1);
        CountDownLatch disconnectEntered = new CountDownLatch(1);
        HttpURLConnection uninterruptibleA = new HttpURLConnection(new URL("https://hung-dns.example/a.png")) {
            @Override
            public void connect() throws IOException {
                fetchEntered.countDown();
                // Simulate an uninterruptible DNS/connect fetch that ignores Thread.interrupt().
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (releaseStalledFetch.getCount() > 0 && System.nanoTime() < deadline) {
                    try {
                        releaseStalledFetch.await(50, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException ignored) {
                    }
                }
                throw new IOException("late fetch failure");
            }

            @Override
            public void disconnect() {
                disconnectEntered.countDown();
                // Simulate a stalled disconnect() to prove coordinator offloads disconnect asynchronously.
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (releaseStalledFetch.getCount() > 0 && System.nanoTime() < deadline) {
                    try {
                        releaseStalledFetch.await(50, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException ignored) {
                    }
                }
            }

            @Override
            public boolean usingProxy() {
                return false;
            }
        };

        service.connectionsByUrl.put("https://hung-dns.example/a.png", uninterruptibleA);
        CountDownLatch timeoutGateA = new CountDownLatch(1);
        CountDownLatch fileBStarted = new CountDownLatch(1);
        CountDownLatch fileBRelease = new CountDownLatch(1);
        service.fireNextTimeoutLatch = timeoutGateA;
        service.fileStartedLatch = fileBStarted;
        service.fileReleaseLatch = fileBRelease;
        service.resultLatch = new CountDownLatch(2);

        service.onStartCommand(new Intent().putExtra("url", "https://hung-dns.example/a.png"), 0, 1);
        service.onStartCommand(new Intent().putExtra("file", ""), 0, 2);

        try {
            // Request A is wedged in uninterruptible fetch; Request B (local file) must wait in FIFO queue behind A.
            assertTrue(fetchEntered.await(3, TimeUnit.SECONDS));
            assertEquals("Request B must not overtake active Request A", 0, SyncResultReturner.outputs.size());
            assertEquals("Request B must not have started while A is active", 1, fileBStarted.getCount());
            assertFalse(shadowOf(service).isStoppedBySelf());

            // Timeout Request A: coordinator offloads disconnect() off-thread, delivers A's timeout result,
            // runs A's finishRequest(), and advances directly to Request B without stopping the service.
            timeoutGateA.countDown();

            assertTrue("Request B must start promptly once A times out despite wedged fetch & disconnect",
                fileBStarted.await(3, TimeUnit.SECONDS));
            assertTrue("Async disconnect thread must have been invoked", disconnectEntered.await(2, TimeUnit.SECONDS));
            assertEquals("Request A must have settled and posted its timeout result before B completes",
                1, SyncResultReturner.outputs.size());
            assertTrue("Request A timeout result must be posted first (FIFO)",
                SyncResultReturner.outputs.get(0).contains("Connection timed out!"));
            assertFalse("Service must NOT stop after A settles while Request B is still running",
                shadowOf(service).isStoppedBySelf());

            // Now release Request B and confirm service stops once B finishes.
            fileBRelease.countDown();
            assertTrue("Both A (timeout) and B (file) must complete promptly",
                service.resultLatch.await(3, TimeUnit.SECONDS));

            assertTrue("Service must stop after both results", service.stopped.await(3, TimeUnit.SECONDS));
            assertTrue("Service must stop once both queued requests settle", shadowOf(service).isStoppedBySelf());
            assertEquals(2, SyncResultReturner.outputs.size());
            assertTrue("Queued local-file Request B must be posted second (FIFO), got: " + SyncResultReturner.outputs.get(1),
                SyncResultReturner.outputs.get(1).contains("Invalid image file"));
        } finally {
            fileBRelease.countDown();
            releaseStalledFetch.countDown();
            service.onDestroy();
            if (service.lastCoordinatorExecutor != null) {
                assertTrue(service.lastCoordinatorExecutor.awaitTermination(3, TimeUnit.SECONDS));
            }
            for (ExecutorService io : service.ioExecutors) {
                assertTrue(io.isShutdown());
                assertTrue(io.awaitTermination(3, TimeUnit.SECONDS));
            }
        }
    }
}
