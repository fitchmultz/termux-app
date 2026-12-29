package com.termux.api.apis;

import android.Manifest;
import android.app.Application;
import android.app.IntentService;
import android.content.Intent;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;

import com.termux.api.util.ResultReturner;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.util.ReflectionHelpers;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

/**
 * Exercises production {@link ResultReturner} (no ResultReturner shadow) across failed socket
 * connection and synchronous {@link IntentService} ownership boundaries.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class)
public class LocationServiceTransportTest {

    public static class InstrumentedLocationService extends LocationAPI.LocationService {
        final AtomicBoolean writerEntered = new AtomicBoolean(false);
        final AtomicInteger finishCalls = new AtomicInteger(0);
        final CountDownLatch finishedLatch = new CountDownLatch(1);

        @Override
        public Object getSystemService(String name) {
            if (LOCATION_SERVICE.equals(name)) {
                writerEntered.set(true);
            }
            return super.getSystemService(name);
        }

        @Override
        public int checkSelfPermission(String permission) {
            if (Manifest.permission.ACCESS_BACKGROUND_LOCATION.equals(permission)) {
                writerEntered.set(true);
            }
            return super.checkSelfPermission(permission);
        }

        @Override
        protected void finishRequest() {
            finishCalls.incrementAndGet();
            super.finishRequest();
            finishedLatch.countDown();
        }
    }

    public static class InstrumentedWallpaperService extends WallpaperAPI.WallpaperService {
        final AtomicInteger finishCalls = new AtomicInteger(0);
        final CountDownLatch finishedLatch = new CountDownLatch(1);

        @Override
        protected void finishRequest() {
            finishCalls.incrementAndGet();
            super.finishRequest();
            finishedLatch.countDown();
        }
    }

    @After
    public void tearDown() {
        BlockingLocalSocketShadow.reset();
        SensorAPI.SensorReaderService.cleanup();
        MediaPlayerAPI.MediaPlayerService.cleanUpMediaPlayer();
    }

    @Implements(LocalSocket.class)
    public static class BlockingLocalSocketShadow {
        static final Map<String, CountDownLatch> connectEnteredBySocket = new ConcurrentHashMap<>();
        static final Map<String, CountDownLatch> releaseConnectBySocket = new ConcurrentHashMap<>();
        static final Map<String, Thread> workerThreadBySocket = new ConcurrentHashMap<>();
        static volatile CountDownLatch connectEntered;
        static volatile CountDownLatch releaseConnect;
        static volatile boolean failOnConnect;
        static final AtomicReference<Thread> workerThread = new AtomicReference<>();
        static final AtomicReference<ByteArrayOutputStream> capturedOutput = new AtomicReference<>();

        static void reset() {
            connectEnteredBySocket.clear();
            releaseConnectBySocket.clear();
            workerThreadBySocket.clear();
            connectEntered = null;
            releaseConnect = null;
            failOnConnect = false;
            workerThread.set(null);
            capturedOutput.set(null);
        }

        @Implementation
        protected void connect(LocalSocketAddress endpoint) throws IOException {
            String name = endpoint != null ? endpoint.getName() : "";
            workerThread.set(Thread.currentThread());
            workerThreadBySocket.put(name, Thread.currentThread());
            CountDownLatch entered = connectEnteredBySocket.getOrDefault(name, connectEntered);
            if (entered != null) {
                entered.countDown();
            }
            CountDownLatch release = releaseConnectBySocket.getOrDefault(name, releaseConnect);
            if (release != null) {
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("releaseConnect latch never opened for " + name);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted", e);
                }
            }
            if (failOnConnect) {
                throw new IOException("Simulated connect failure");
            }
            capturedOutput.set(new ByteArrayOutputStream());
        }

        @Implementation
        protected OutputStream getOutputStream() {
            ByteArrayOutputStream out = capturedOutput.get();
            return out != null ? out : new ByteArrayOutputStream();
        }

        @Implementation
        protected void close() {}
    }

    public static class InstrumentedSensorService extends SensorAPI.SensorReaderService {
        final AtomicInteger transportFinishCalls = new AtomicInteger(0);
        final CountDownLatch transportFinishedLatch = new CountDownLatch(1);

        @Override
        protected void onCommandTransportFinished() {
            transportFinishCalls.incrementAndGet();
            super.onCommandTransportFinished();
            transportFinishedLatch.countDown();
        }
    }

    public static class InstrumentedMediaService extends MediaPlayerAPI.MediaPlayerService {
        final AtomicInteger transportFinishCalls = new AtomicInteger(0);
        final CountDownLatch transportFinishedLatch = new CountDownLatch(1);

        @Override
        protected void onCommandTransportFinished() {
            transportFinishCalls.incrementAndGet();
            super.onCommandTransportFinished();
            transportFinishedLatch.countDown();
        }
    }

    public static class DummyIntentService extends IntentService {
        public DummyIntentService() {
            super("DummyIntentService");
        }

        @Override
        protected void onHandleIntent(Intent intent) {}
    }

    @Test
    public void locationServiceStopsSelfOnceWhenProductionConnectFailsBeforeWriterEntry() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_BACKGROUND_LOCATION,
            Manifest.permission.ACCESS_FINE_LOCATION);
        ResultReturner.setContext(app);

        InstrumentedLocationService service = Robolectric.buildService(InstrumentedLocationService.class)
            .create().get();
        // Supply a nonexistent abstract socket so production ResultReturner attempts LocalSocket.connect()
        // and fails before invoking writeJson().
        Intent intent = new Intent()
            .putExtra("request", "once")
            .putExtra("socket_output", "termux-api-missing-test-" + UUID.randomUUID());

        service.onStartCommand(intent, 0, 1);

        assertTrue("Production ResultReturner must invoke onFinished after failed socket connect",
            service.finishedLatch.await(3, TimeUnit.SECONDS));
        assertFalse("writeJson() must never run when LocalSocket.connect() fails",
            service.writerEntered.get());
        assertEquals("finishRequest() must be invoked exactly once", 1, service.finishCalls.get());
        assertEquals("activeRequests must reach 0", 0, (int) ReflectionHelpers.getField(service, "activeRequests"));
        assertTrue("LocationService must stop itself after transport connect failure",
            shadowOf(service).isStoppedBySelf());
    }

    @Test
    public void wallpaperServiceStopsSelfOnceWhenProductionConnectFails() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        ResultReturner.setContext(app);

        InstrumentedWallpaperService service = Robolectric.buildService(InstrumentedWallpaperService.class)
            .create().get();
        // Exercise production ResultReturner connect failure on WallpaperService without any shadow.
        Intent intent = new Intent()
            .putExtra("file", "/tmp/wallpaper-connect-fail.png")
            .putExtra("socket_output", "termux-api-missing-wallpaper-" + UUID.randomUUID());

        service.onStartCommand(intent, 0, 1);

        assertTrue("Production ResultReturner must invoke WallpaperService.finishRequest after connect failure",
            service.finishedLatch.await(3, TimeUnit.SECONDS));
        assertEquals("finishRequest() must run exactly once", 1, service.finishCalls.get());
        assertEquals("pendingRequests must reach 0", 0, (int) ReflectionHelpers.getField(service, "pendingRequests"));
        assertTrue("WallpaperService must stop itself after transport finally",
            shadowOf(service).isStoppedBySelf());

        service.onDestroy();
    }

    @Test
    public void synchronousIntentServicePathInvokesOnFinishedExactlyOnceEvenWhenOnFinishedThrowsError() {
        Application app = RuntimeEnvironment.getApplication();
        ResultReturner.setContext(app);

        DummyIntentService intentService = Robolectric.buildService(DummyIntentService.class).create().get();
        AtomicBoolean writerEntered = new AtomicBoolean(false);
        AtomicInteger onFinishedCalls = new AtomicInteger(0);

        Intent intent = new Intent()
            .putExtra("socket_output", "termux-api-missing-sync-" + UUID.randomUUID());

        AssertionError thrown = assertThrows(AssertionError.class, () ->
            ResultReturner.returnData(intentService, intent, out -> writerEntered.set(true), () -> {
                onFinishedCalls.incrementAndGet();
                throw new AssertionError("escaping sync completion error");
            }));

        assertEquals("escaping sync completion error", thrown.getMessage());
        assertFalse("Writer must never run when connect() fails", writerEntered.get());
        assertEquals("Synchronous runnable.run() finally alone must invoke onFinished exactly once even on Error",
            1, onFinishedCalls.get());
    }

    @Test
    @Config(shadows = BlockingLocalSocketShadow.class)
    public void sensorOneShotWaitsForDelayedTransportThenStopsCleanly() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        ResultReturner.setContext(app);

        CountDownLatch connectEntered = new CountDownLatch(1);
        CountDownLatch releaseConnect = new CountDownLatch(1);
        BlockingLocalSocketShadow.connectEntered = connectEntered;
        BlockingLocalSocketShadow.releaseConnect = releaseConnect;
        BlockingLocalSocketShadow.failOnConnect = false;

        InstrumentedSensorService service = Robolectric.buildService(InstrumentedSensorService.class).create().get();
        service.onStartCommand(new Intent("list").putExtra("socket_output", "delayed-sensor-list"), 0, 1);

        try {
            assertTrue("ResultReturner worker must reach connect()", connectEntered.await(3, TimeUnit.SECONDS));
            assertFalse("One-shot sensor service must NOT stop before delayed transport completes",
                shadowOf(service).isStoppedBySelf());

            releaseConnect.countDown();
            assertTrue(service.transportFinishedLatch.await(3, TimeUnit.SECONDS));
            Thread worker = BlockingLocalSocketShadow.workerThread.get();
            assertNotNull(worker);
            worker.join(3000);
            assertFalse("Transport worker thread must exit cleanly", worker.isAlive());
            assertEquals(1, service.transportFinishCalls.get());
            assertEquals(0, (int) ReflectionHelpers.getField(service, "inFlightCommands"));
            assertTrue("One-shot sensor service must stop after transport finishes",
                shadowOf(service).isStoppedBySelf());
        } finally {
            releaseConnect.countDown();
            Thread worker = BlockingLocalSocketShadow.workerThread.get();
            if (worker != null) {
                worker.join(3000);
            }
        }
    }

    @Test
    @Config(shadows = BlockingLocalSocketShadow.class)
    public void sensorDestroyedInstanceLateTransportDoesNotStopReplacementInstance() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        ResultReturner.setContext(app);

        CountDownLatch entered1 = new CountDownLatch(1);
        CountDownLatch release1 = new CountDownLatch(1);
        CountDownLatch entered2 = new CountDownLatch(1);
        CountDownLatch release2 = new CountDownLatch(1);
        BlockingLocalSocketShadow.connectEnteredBySocket.put("sensor-inst-1", entered1);
        BlockingLocalSocketShadow.releaseConnectBySocket.put("sensor-inst-1", release1);
        BlockingLocalSocketShadow.connectEnteredBySocket.put("sensor-inst-2", entered2);
        BlockingLocalSocketShadow.releaseConnectBySocket.put("sensor-inst-2", release2);

        InstrumentedSensorService service1 = Robolectric.buildService(InstrumentedSensorService.class).create().get();
        service1.onStartCommand(new Intent("list").putExtra("socket_output", "sensor-inst-1"), 0, 1);

        InstrumentedSensorService service2 = null;
        try {
            assertTrue("Instance 1 transport must enter connect()", entered1.await(3, TimeUnit.SECONDS));

            // Destroy instance 1 while its transport is still in flight, then start replacement instance 2.
            service1.onDestroy();
            service2 = Robolectric.buildService(InstrumentedSensorService.class).create().get();
            service2.onStartCommand(new Intent("list").putExtra("socket_output", "sensor-inst-2"), 0, 1);
            assertTrue("Instance 2 transport must enter connect()", entered2.await(3, TimeUnit.SECONDS));

            // Finish destroyed instance 1's late transport -> must NOT decrement or stop replacement instance 2!
            release1.countDown();
            assertTrue(service1.transportFinishedLatch.await(3, TimeUnit.SECONDS));
            Thread worker1 = BlockingLocalSocketShadow.workerThreadBySocket.get("sensor-inst-1");
            assertNotNull(worker1);
            worker1.join(3000);
            assertFalse(worker1.isAlive());

            assertEquals("Instance 1 inFlightCommands must drop to 0",
                0, (int) ReflectionHelpers.getField(service1, "inFlightCommands"));
            assertEquals("Replacement instance 2 inFlightCommands must remain 1",
                1, (int) ReflectionHelpers.getField(service2, "inFlightCommands"));
            assertFalse("Destroyed instance 1 late callback must NOT stop replacement instance 2",
                shadowOf(service2).isStoppedBySelf());

            // Now finish instance 2's own transport -> instance 2 stops cleanly.
            release2.countDown();
            assertTrue(service2.transportFinishedLatch.await(3, TimeUnit.SECONDS));
            Thread worker2 = BlockingLocalSocketShadow.workerThreadBySocket.get("sensor-inst-2");
            assertNotNull(worker2);
            worker2.join(3000);
            assertFalse(worker2.isAlive());

            assertEquals(0, (int) ReflectionHelpers.getField(service2, "inFlightCommands"));
            assertTrue("Replacement instance 2 must stop once its own transport finishes",
                shadowOf(service2).isStoppedBySelf());
        } finally {
            release1.countDown();
            release2.countDown();
            Thread w1 = BlockingLocalSocketShadow.workerThreadBySocket.get("sensor-inst-1");
            if (w1 != null) w1.join(3000);
            Thread w2 = BlockingLocalSocketShadow.workerThreadBySocket.get("sensor-inst-2");
            if (w2 != null) w2.join(3000);
        }
    }

    @Test
    @Config(shadows = BlockingLocalSocketShadow.class)
    public void mediaIdleCommandWaitsForDelayedFailedTransportThenStopsCleanly() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        ResultReturner.setContext(app);

        CountDownLatch connectEntered = new CountDownLatch(1);
        CountDownLatch releaseConnect = new CountDownLatch(1);
        BlockingLocalSocketShadow.connectEntered = connectEntered;
        BlockingLocalSocketShadow.releaseConnect = releaseConnect;
        BlockingLocalSocketShadow.failOnConnect = true;

        InstrumentedMediaService service = Robolectric.buildService(InstrumentedMediaService.class).create().get();
        service.onStartCommand(new Intent("info").putExtra("socket_output", "delayed-media-info"), 0, 1);

        try {
            assertTrue("ResultReturner worker must reach connect()", connectEntered.await(3, TimeUnit.SECONDS));
            assertFalse("Idle MediaPlayerService must NOT stop before delayed transport settles",
                shadowOf(service).isStoppedBySelf());

            releaseConnect.countDown();
            assertTrue(service.transportFinishedLatch.await(3, TimeUnit.SECONDS));
            Thread worker = BlockingLocalSocketShadow.workerThread.get();
            assertNotNull(worker);
            worker.join(3000);
            assertFalse("Transport worker thread must exit cleanly after connect failure", worker.isAlive());
            assertEquals(1, service.transportFinishCalls.get());
            assertEquals(0, (int) ReflectionHelpers.getField(service, "inFlightCommands"));
            assertTrue("Idle MediaPlayerService must stop after failed transport settles",
                shadowOf(service).isStoppedBySelf());
        } finally {
            releaseConnect.countDown();
            Thread worker = BlockingLocalSocketShadow.workerThread.get();
            if (worker != null) {
                worker.join(3000);
            }
        }
    }
}
