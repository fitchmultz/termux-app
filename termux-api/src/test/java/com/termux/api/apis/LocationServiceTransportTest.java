package com.termux.api.apis;

import android.Manifest;
import android.app.Application;
import android.app.IntentService;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.hardware.Sensor;
import android.hardware.SensorManager;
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
import org.robolectric.shadows.ShadowSensor;
import org.robolectric.shadows.ShadowSensorManager;
import org.robolectric.shadows.ShadowService;
import org.robolectric.util.ReflectionHelpers;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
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
        final CountDownLatch stoppedLatch = new CountDownLatch(1);

        @Override
        protected void finishRequest() {
            finishCalls.incrementAndGet();
            super.finishRequest();
            if ((int) ReflectionHelpers.getField(this, "pendingRequests") == 0) {
                stoppedLatch.countDown();
            }
        }
    }

    @After
    public void tearDown() {
        BlockingLocalSocketShadow.reset();
        CountingServiceShadow.stopSelfResultCalls.set(0);
        SensorAPI.SensorReaderService.writerFactory = SensorAPI.SensorReaderService.SensorOutputWriter::new;
        ReflectionHelpers.setStaticField(SensorAPI.SensorReaderService.class, "activeService", null);
        SensorAPI.SensorReaderService.cleanup();
        MediaPlayerAPI.MediaPlayerService.cleanUpMediaPlayer();
    }

    @Implements(Service.class)
    public static class CountingServiceShadow extends ShadowService {
        static final AtomicInteger stopSelfResultCalls = new AtomicInteger(0);

        @Implementation
        @Override
        protected boolean stopSelfResult(int startId) {
            stopSelfResultCalls.incrementAndGet();
            return super.stopSelfResult(startId);
        }
    }

    @Implements(LocalSocket.class)
    public static class BlockingLocalSocketShadow {
        static final Map<String, CountDownLatch> connectEnteredBySocket = new ConcurrentHashMap<>();
        static final Map<String, CountDownLatch> releaseConnectBySocket = new ConcurrentHashMap<>();
        static final Map<String, Thread> workerThreadBySocket = new ConcurrentHashMap<>();
        static final Map<String, AtomicInteger> connectCountBySocket = new ConcurrentHashMap<>();
        static final Map<String, AtomicInteger> closeCountBySocket = new ConcurrentHashMap<>();
        static final Map<String, ByteArrayOutputStream> outputBySocket = new ConcurrentHashMap<>();
        static volatile CountDownLatch connectEntered;
        static volatile CountDownLatch releaseConnect;
        static volatile boolean failOnConnect;
        static final AtomicReference<Thread> workerThread = new AtomicReference<>();
        static final AtomicReference<ByteArrayOutputStream> capturedOutput = new AtomicReference<>();

        private String connectedName;

        static void reset() {
            connectEnteredBySocket.clear();
            releaseConnectBySocket.clear();
            workerThreadBySocket.clear();
            connectCountBySocket.clear();
            closeCountBySocket.clear();
            outputBySocket.clear();
            connectEntered = null;
            releaseConnect = null;
            failOnConnect = false;
            workerThread.set(null);
            capturedOutput.set(null);
        }

        @Implementation
        protected void connect(LocalSocketAddress endpoint) throws IOException {
            String name = endpoint != null ? endpoint.getName() : "";
            connectedName = name;
            connectCountBySocket.computeIfAbsent(name, k -> new AtomicInteger()).incrementAndGet();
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
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            outputBySocket.put(name, out);
            capturedOutput.set(out);
        }

        @Implementation
        protected OutputStream getOutputStream() {
            if (connectedName != null) {
                return outputBySocket.computeIfAbsent(connectedName, k -> new ByteArrayOutputStream());
            }
            ByteArrayOutputStream out = capturedOutput.get();
            return out != null ? out : new ByteArrayOutputStream();
        }

        @Implementation
        protected void close() {
            if (connectedName != null) {
                closeCountBySocket.computeIfAbsent(connectedName, k -> new AtomicInteger()).incrementAndGet();
            }
        }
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
    @Config(shadows = CountingServiceShadow.class)
    public void wallpaperServiceStopsSelfOnceWhenProductionConnectFails() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        ResultReturner.setContext(app);

        InstrumentedWallpaperService service = Robolectric.buildService(InstrumentedWallpaperService.class)
            .create().get();
        // Exercise production ResultReturner connect failure on WallpaperService without any ResultReturner shadow.
        Intent intent = new Intent()
            .putExtra("file", "/tmp/wallpaper-connect-fail.png")
            .putExtra("socket_output", "termux-api-missing-wallpaper-" + UUID.randomUUID());

        service.onStartCommand(intent, 0, 1);

        assertTrue("Production ResultReturner must stop WallpaperService after connect failure",
            service.stoppedLatch.await(3, TimeUnit.SECONDS));
        assertEquals("pendingRequests must reach 0", 0, (int) ReflectionHelpers.getField(service, "pendingRequests"));
        assertTrue("WallpaperService must stop itself after transport finally",
            shadowOf(service).isStoppedBySelf());
        assertEquals("WallpaperService must call stopSelfResult exactly once",
            1, CountingServiceShadow.stopSelfResultCalls.get());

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

    @Test
    @Config(shadows = BlockingLocalSocketShadow.class)
    public void sensorWriterCancelledBeforeRunStillConnectsAndClosesCleanly() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        ResultReturner.setContext(app);

        SensorManager sensorManager = (SensorManager) app.getSystemService(Context.SENSOR_SERVICE);
        ShadowSensorManager shadowSensorManager = shadowOf(sensorManager);
        Sensor accelerometer = ShadowSensor.newInstance(Sensor.TYPE_ACCELEROMETER);
        ReflectionHelpers.setField(accelerometer, "mName", "Goldfish Accelerometer");
        shadowSensorManager.addSensor(accelerometer);

        CountDownLatch writer1EnteredRun = new CountDownLatch(1);
        CountDownLatch allowWriter1Run = new CountDownLatch(1);
        AtomicReference<SensorAPI.SensorReaderService.SensorOutputWriter> writer1Ref = new AtomicReference<>();

        SensorAPI.SensorReaderService.writerFactory = addr -> {
            SensorAPI.SensorReaderService.SensorOutputWriter w =
                new SensorAPI.SensorReaderService.SensorOutputWriter(addr) {
                    @Override
                    public void run() {
                        writer1EnteredRun.countDown();
                        boolean interrupted = false;
                        while (true) {
                            try {
                                if (allowWriter1Run.await(5, TimeUnit.SECONDS)) {
                                    break;
                                }
                                throw new AssertionError("allowWriter1Run latch never opened");
                            } catch (InterruptedException e) {
                                interrupted = true;
                            }
                        }
                        if (interrupted) {
                            Thread.currentThread().interrupt();
                        }
                        super.run();
                    }
                };
            writer1Ref.set(w);
            return w;
        };

        InstrumentedSensorService service = Robolectric.buildService(InstrumentedSensorService.class).create().get();
        CountDownLatch req2Connected = new CountDownLatch(1);
        BlockingLocalSocketShadow.connectEnteredBySocket.put("sensor-preconn-2", req2Connected);
        try {
            // Request 1: finite sensor command gated before writer.run() connects.
            Intent firstReq = new Intent("sensors")
                .putExtra("sensors", "Goldfish")
                .putExtra("limit", 1)
                .putExtra("delay", 100)
                .putExtra("socket_output", "sensor-preconn-1");
            service.onStartCommand(firstReq, 0, 1);

            assertTrue("First writer must enter run() gate", writer1EnteredRun.await(3, TimeUnit.SECONDS));
            SensorAPI.SensorReaderService.SensorOutputWriter writer1 = writer1Ref.get();
            assertNotNull(writer1);

            // Request 2: non-matching sensor request interrupts writer1 before it ever connects.
            Intent secondReq = new Intent("sensors")
                .putExtra("sensors", "nonexistent-sensor")
                .putExtra("socket_output", "sensor-preconn-2");
            service.onStartCommand(secondReq, 0, 2);

            assertTrue("Second request must connect to its output socket",
                req2Connected.await(3, TimeUnit.SECONDS));
            Thread req2Worker = BlockingLocalSocketShadow.workerThreadBySocket.get("sensor-preconn-2");
            assertNotNull(req2Worker);
            req2Worker.join(3000);
            assertFalse("Second request transport thread must exit cleanly", req2Worker.isAlive());

            assertFalse("Service must stay alive until cancelled writer1 finishes connecting and closing",
                shadowOf(service).isStoppedBySelf());

            // Release gated writer1 so it completes pre-connect cancellation teardown.
            allowWriter1Run.countDown();
            writer1.join(3000);
            assertFalse("Cancelled writer1 thread must exit cleanly", writer1.isAlive());

            AtomicInteger connects1 = BlockingLocalSocketShadow.connectCountBySocket.get("sensor-preconn-1");
            AtomicInteger closes1 = BlockingLocalSocketShadow.closeCountBySocket.get("sensor-preconn-1");
            ByteArrayOutputStream out1 = BlockingLocalSocketShadow.outputBySocket.get("sensor-preconn-1");
            assertEquals("Cancelled pre-connect writer must still connect once so CLI accept() does not hang",
                1, connects1 != null ? connects1.get() : 0);
            assertTrue("Cancelled pre-connect writer must close its output socket for clean EOF",
                closes1 != null && closes1.get() >= 1);
            assertEquals("Cancelled pre-connect writer must write zero bytes",
                0, out1 != null ? out1.size() : 0);

            ByteArrayOutputStream out2 = BlockingLocalSocketShadow.outputBySocket.get("sensor-preconn-2");
            assertNotNull(out2);
            assertTrue("Second request must receive no-valid-sensors message",
                out2.toString(StandardCharsets.UTF_8.name()).contains("No valid sensors were registered!"));

            assertNull("outputWriter must remain cleared", SensorAPI.SensorReaderService.outputWriter);
            assertFalse("Sensor listener must not remain registered",
                shadowSensorManager.hasListener(SensorAPI.SensorReaderService.sensorEventListener));
            assertTrue("Service must stop cleanly without leaking",
                shadowOf(service).isStoppedBySelf());
        } finally {
            allowWriter1Run.countDown();
            SensorAPI.SensorReaderService.SensorOutputWriter w1 = writer1Ref.get();
            if (w1 != null) {
                w1.join(3000);
            }
            Thread w2 = BlockingLocalSocketShadow.workerThreadBySocket.get("sensor-preconn-2");
            if (w2 != null) {
                w2.join(3000);
            }
        }
    }

    @Test
    @Config(shadows = BlockingLocalSocketShadow.class)
    public void sensorDestroyedInstanceWriterFinishDoesNotAffectReplacementInstance() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        ResultReturner.setContext(app);

        SensorManager sensorManager = (SensorManager) app.getSystemService(Context.SENSOR_SERVICE);
        ShadowSensorManager shadowSensorManager = shadowOf(sensorManager);
        Sensor accelerometer = ShadowSensor.newInstance(Sensor.TYPE_ACCELEROMETER);
        ReflectionHelpers.setField(accelerometer, "mName", "Goldfish Accelerometer");
        shadowSensorManager.addSensor(accelerometer);

        CountDownLatch writer1EnteredRun = new CountDownLatch(1);
        CountDownLatch allowWriter1Run = new CountDownLatch(1);
        AtomicReference<SensorAPI.SensorReaderService.SensorOutputWriter> writer1Ref = new AtomicReference<>();

        SensorAPI.SensorReaderService.writerFactory = addr -> {
            if ("sensor-old-inst".equals(addr)) {
                SensorAPI.SensorReaderService.SensorOutputWriter w =
                    new SensorAPI.SensorReaderService.SensorOutputWriter(addr) {
                        @Override
                        public void run() {
                            writer1EnteredRun.countDown();
                            boolean interrupted = false;
                            while (true) {
                                try {
                                    if (allowWriter1Run.await(5, TimeUnit.SECONDS)) {
                                        break;
                                    }
                                    throw new AssertionError("allowWriter1Run latch never opened");
                                } catch (InterruptedException e) {
                                    interrupted = true;
                                }
                            }
                            if (interrupted) {
                                Thread.currentThread().interrupt();
                            }
                            super.run();
                        }
                    };
                writer1Ref.set(w);
                return w;
            }
            return new SensorAPI.SensorReaderService.SensorOutputWriter(addr);
        };

        InstrumentedSensorService service1 = Robolectric.buildService(InstrumentedSensorService.class).create().get();
        InstrumentedSensorService service2 = null;
        try {
            Intent req1 = new Intent("sensors")
                .putExtra("sensors", "Goldfish")
                .putExtra("limit", 1)
                .putExtra("delay", 100)
                .putExtra("socket_output", "sensor-old-inst");
            service1.onStartCommand(req1, 0, 1);
            assertTrue("Old instance writer must enter run() gate", writer1EnteredRun.await(3, TimeUnit.SECONDS));

            // Destroy instance 1 while writer1 is still blocked pre-connect, then create idle replacement instance 2.
            service1.onDestroy();
            service2 = Robolectric.buildService(InstrumentedSensorService.class).create().get();

            // Release old writer1; its late onWriterFinished must account only to destroyed service1 and NEVER stop service2.
            allowWriter1Run.countDown();
            SensorAPI.SensorReaderService.SensorOutputWriter writer1 = writer1Ref.get();
            assertNotNull(writer1);
            writer1.join(3000);
            assertFalse(writer1.isAlive());

            assertEquals("Destroyed instance 1 activeWriters must drop to 0",
                0, (int) ReflectionHelpers.getField(service1, "activeWriters"));
            assertFalse("Late writer finish from destroyed instance 1 must NOT stop replacement instance 2",
                shadowOf(service2).isStoppedBySelf());
        } finally {
            allowWriter1Run.countDown();
            SensorAPI.SensorReaderService.SensorOutputWriter w1 = writer1Ref.get();
            if (w1 != null) {
                w1.join(3000);
            }
        }
    }

    @Test
    @Config(shadows = {BlockingLocalSocketShadow.class, CountingServiceShadow.class})
    public void sensorWriterConnectErrorCompletesAndStopsServiceExactlyOnce() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        ResultReturner.setContext(app);

        SensorManager sensorManager = (SensorManager) app.getSystemService(Context.SENSOR_SERVICE);
        ShadowSensorManager shadowSensorManager = shadowOf(sensorManager);
        Sensor accelerometer = ShadowSensor.newInstance(Sensor.TYPE_ACCELEROMETER);
        ReflectionHelpers.setField(accelerometer, "mName", "Goldfish Accelerometer");
        shadowSensorManager.addSensor(accelerometer);

        BlockingLocalSocketShadow.failOnConnect = true;
        AtomicReference<SensorAPI.SensorReaderService.SensorOutputWriter> writerRef = new AtomicReference<>();
        SensorAPI.SensorReaderService.writerFactory = addr -> {
            SensorAPI.SensorReaderService.SensorOutputWriter w =
                new SensorAPI.SensorReaderService.SensorOutputWriter(addr);
            writerRef.set(w);
            return w;
        };

        InstrumentedSensorService service = Robolectric.buildService(InstrumentedSensorService.class).create().get();
        Intent req = new Intent("sensors")
            .putExtra("sensors", "Goldfish")
            .putExtra("limit", 1)
            .putExtra("delay", 100)
            .putExtra("socket_output", "sensor-connect-err");
        service.onStartCommand(req, 0, 1);

        SensorAPI.SensorReaderService.SensorOutputWriter writer = writerRef.get();
        assertNotNull(writer);
        writer.join(3000);
        assertFalse("Failed writer thread must exit cleanly", writer.isAlive());

        assertEquals("Writer error must invoke stopSelfResult exactly once (via finally only)",
            1, CountingServiceShadow.stopSelfResultCalls.get());
        assertNull("Internal duplicate errorListener must not be registered", writer.errorListener);
        assertNull("outputWriter must be cleared after connect error", SensorAPI.SensorReaderService.outputWriter);
        assertFalse("Sensor listener must be unregistered after connect error",
            shadowSensorManager.hasListener(SensorAPI.SensorReaderService.sensorEventListener));
        assertEquals("activeWriters must drop to 0",
            0, (int) ReflectionHelpers.getField(service, "activeWriters"));
        assertTrue("Service must stop after writer error", shadowOf(service).isStoppedBySelf());
    }

    @Test
    @Config(shadows = {BlockingLocalSocketShadow.class, CountingServiceShadow.class})
    public void wallpaperBlockedResultTransportDoesNotBlockSubsequentRequestAndDelaysStop() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        ResultReturner.setContext(app);

        CountDownLatch entered1 = new CountDownLatch(1);
        CountDownLatch release1 = new CountDownLatch(1);
        CountDownLatch entered2 = new CountDownLatch(1);
        BlockingLocalSocketShadow.connectEnteredBySocket.put("wp-blocked-1", entered1);
        BlockingLocalSocketShadow.releaseConnectBySocket.put("wp-blocked-1", release1);
        BlockingLocalSocketShadow.connectEnteredBySocket.put("wp-fast-2", entered2);

        InstrumentedWallpaperService service = Robolectric.buildService(InstrumentedWallpaperService.class)
            .create().get();
        try {
            service.onStartCommand(new Intent()
                .putExtra("file", "/tmp/nonexistent-wp-1.png")
                .putExtra("socket_output", "wp-blocked-1"), 0, 1);

            assertTrue("Request 1 must reach result transport connect()",
                entered1.await(3, TimeUnit.SECONDS));

            // Enqueue Request 2 while Request 1's result transport socket is blocked.
            service.onStartCommand(new Intent()
                .putExtra("file", "/tmp/nonexistent-wp-2.png")
                .putExtra("socket_output", "wp-fast-2"), 0, 2);

            assertTrue("Request 2 must NOT be head-of-line blocked by Request 1's stalled result socket",
                entered2.await(1, TimeUnit.SECONDS));
            Thread worker2 = BlockingLocalSocketShadow.workerThreadBySocket.get("wp-fast-2");
            assertNotNull(worker2);
            worker2.join(3000);
            assertFalse("Request 2 transport worker must finish cleanly", worker2.isAlive());

            assertFalse("Service must stay alive while Request 1's result transport is still in flight",
                shadowOf(service).isStoppedBySelf());

            // Now unblock Request 1's transport -> service must stop exactly once after all transports finish.
            release1.countDown();
            Thread worker1 = BlockingLocalSocketShadow.workerThreadBySocket.get("wp-blocked-1");
            assertNotNull(worker1);
            worker1.join(3000);
            assertFalse("Request 1 transport worker must exit cleanly", worker1.isAlive());

            // Wait for FIFO coordinator to finish Request 2's finally block before checking final count.
            CountDownLatch coordinatorDrained = new CountDownLatch(1);
            java.util.concurrent.ExecutorService coord = ReflectionHelpers.getField(service, "coordinatorExecutor");
            coord.execute(coordinatorDrained::countDown);
            assertTrue("FIFO coordinator must drain before final count check",
                coordinatorDrained.await(3, TimeUnit.SECONDS));

            assertEquals("pendingRequests must reach 0 after all transports finish",
                0, (int) ReflectionHelpers.getField(service, "pendingRequests"));
            assertTrue("WallpaperService must stop after all transports finish",
                shadowOf(service).isStoppedBySelf());
            assertEquals("WallpaperService must call stopSelfResult exactly once",
                1, CountingServiceShadow.stopSelfResultCalls.get());
        } finally {
            release1.countDown();
            Thread w1 = BlockingLocalSocketShadow.workerThreadBySocket.get("wp-blocked-1");
            if (w1 != null) w1.join(3000);
            Thread w2 = BlockingLocalSocketShadow.workerThreadBySocket.get("wp-fast-2");
            if (w2 != null) w2.join(3000);
            service.onDestroy();
        }
    }

    @Test
    public void resultReturnerInvokesOnFinishedOnceOnPreTransportThrow() {
        Application app = RuntimeEnvironment.getApplication();
        ResultReturner.setContext(app);

        AtomicInteger onFinishedCalls = new AtomicInteger(0);
        Intent failingIntent = new Intent() {
            @Override
            public boolean getBooleanExtra(String name, boolean defaultValue) {
                throw new RuntimeException("pre-transport setup failure");
            }
        };

        RuntimeException thrown = assertThrows(RuntimeException.class, () ->
            ResultReturner.returnData(app, failingIntent, out -> {}, onFinishedCalls::incrementAndGet));

        assertEquals("pre-transport setup failure", thrown.getMessage());
        assertEquals("Pre-transport throw must still invoke onFinished exactly once",
            1, onFinishedCalls.get());
    }

    @Implements(ResultReturner.class)
    public static class StartFailureResultReturnerShadow {
        static volatile CountDownLatch hold1Started;
        static final AtomicReference<Runnable> hold1OnFinished = new AtomicReference<>();
        static volatile CountDownLatch oom2Entered;

        static void reset() {
            hold1Started = null;
            hold1OnFinished.set(null);
            oom2Entered = null;
        }

        @Implementation
        protected static void returnData(Object context, Intent intent,
                                         ResultReturner.ResultWriter writer, Runnable onFinished) {
            String sock = intent.getStringExtra("socket_output");
            if ("wp-hold-1".equals(sock)) {
                hold1OnFinished.set(onFinished);
                CountDownLatch l = hold1Started;
                if (l != null) l.countDown();
                return;
            }
            if ("wp-oom-2".equals(sock)) {
                CountDownLatch l = oom2Entered;
                if (l != null) l.countDown();
                // Mirror production ResultReturner.returnData(): start() failure invokes onFinished once, then rethrows.
                if (onFinished != null) {
                    onFinished.run();
                }
                throw new OutOfMemoryError("simulated thread start failure");
            }
            if (onFinished != null) {
                onFinished.run();
            }
        }
    }

    @Test
    @Config(shadows = {StartFailureResultReturnerShadow.class, CountingServiceShadow.class})
    public void wallpaperStartFailureDoesNotConsumeAnotherOutstandingRequestCount() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        ResultReturner.setContext(app);
        StartFailureResultReturnerShadow.reset();

        CountDownLatch hold1Started = new CountDownLatch(1);
        CountDownLatch oom2Entered = new CountDownLatch(1);
        CountDownLatch oom2CoordinatorFinished = new CountDownLatch(1);
        StartFailureResultReturnerShadow.hold1Started = hold1Started;
        StartFailureResultReturnerShadow.oom2Entered = oom2Entered;

        WallpaperAPI.WallpaperService service = Robolectric.buildService(WallpaperAPI.WallpaperService.class)
            .create().get();
        try {
            // Request 1 completes coordinator work and leaves its async result transport outstanding.
            service.onStartCommand(new Intent()
                .putExtra("file", "/tmp/nonexistent-hold-1.png")
                .putExtra("socket_output", "wp-hold-1"), 0, 1);
            assertTrue("Request 1 must hand off to ResultReturner",
                hold1Started.await(3, TimeUnit.SECONDS));

            // Request 2 hits a simulated Thread.start() failure (which invokes onFinished once then rethrows).
            service.onStartCommand(new Intent()
                .putExtra("file", "/tmp/nonexistent-oom-2.png")
                .putExtra("socket_output", "wp-oom-2"), 0, 2);
            assertTrue("Request 2 must enter ResultReturner",
                oom2Entered.await(3, TimeUnit.SECONDS));

            // Submit a no-op barrier onto the same FIFO coordinator executor so we know Request 2's finally has run.
            java.util.concurrent.ExecutorService coord = ReflectionHelpers.getField(service, "coordinatorExecutor");
            coord.execute(oom2CoordinatorFinished::countDown);
            assertTrue("Coordinator must finish Request 2 finally block",
                oom2CoordinatorFinished.await(3, TimeUnit.SECONDS));

            assertEquals("Request 2 start failure must NOT consume Request 1's outstanding count",
                1, (int) ReflectionHelpers.getField(service, "pendingRequests"));
            assertFalse("Service must remain alive while Request 1 is still outstanding",
                shadowOf(service).isStoppedBySelf());

            // Now complete Request 1's transport -> service stops cleanly once.
            Runnable finish1 = StartFailureResultReturnerShadow.hold1OnFinished.get();
            assertNotNull(finish1);
            finish1.run();

            assertEquals(0, (int) ReflectionHelpers.getField(service, "pendingRequests"));
            assertTrue("Service must stop after Request 1 finishes", shadowOf(service).isStoppedBySelf());
            assertEquals(1, CountingServiceShadow.stopSelfResultCalls.get());
        } finally {
            StartFailureResultReturnerShadow.reset();
            service.onDestroy();
        }
    }
}
