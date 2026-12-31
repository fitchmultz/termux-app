package com.termux.api.apis;

import android.app.Application;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.hardware.Sensor;
import android.hardware.SensorManager;

import com.termux.api.apis.LocationServiceTransportTest.BlockingLocalSocketShadow;
import com.termux.api.apis.LocationServiceTransportTest.CountingServiceShadow;
import com.termux.api.util.ResultReturner;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.SensorBuilder;
import org.robolectric.shadows.ShadowSensorManager;
import org.robolectric.util.ReflectionHelpers;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class)
public class SensorServiceTransportTest {

    @After
    public void resetSockets() {
        BlockingLocalSocketShadow.reset();
        CountingServiceShadow.stopSelfResultCalls.set(0);
        SensorAPI.SensorReaderService.writerFactory = SensorAPI.SensorReaderService.SensorOutputWriter::new;
        SensorAPI.SensorReaderService.cleanup();
    }

    public static class InstrumentedSensorService extends SensorAPI.SensorReaderService {
        CountDownLatch transportFinishedLatch = new CountDownLatch(1);

        @Override
        protected void onCommandTransportFinished() {
            super.onCommandTransportFinished();
            transportFinishedLatch.countDown();
        }
    }

    @Test
    @Config(shadows = BlockingLocalSocketShadow.class)
    public void sensorDestroyedInstanceLateTransportDoesNotStopReplacementInstance() throws Exception {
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
            assertTrue(BlockingLocalSocketShadow.awaitClose("sensor-inst-1", 3, TimeUnit.SECONDS));

            assertEquals("Instance 1 inFlightCommands must drop to 0",
                0, (int) ReflectionHelpers.getField(service1, "inFlightCommands"));
            assertEquals("Replacement instance 2 inFlightCommands must remain 1",
                1, (int) ReflectionHelpers.getField(service2, "inFlightCommands"));
            assertFalse("Destroyed instance 1 late callback must NOT stop replacement instance 2",
                shadowOf(service2).isStoppedBySelf());

            // Now finish instance 2's own transport -> instance 2 stops cleanly.
            release2.countDown();
            assertTrue(service2.transportFinishedLatch.await(3, TimeUnit.SECONDS));
            assertTrue(BlockingLocalSocketShadow.awaitClose("sensor-inst-2", 3, TimeUnit.SECONDS));

            assertEquals(0, (int) ReflectionHelpers.getField(service2, "inFlightCommands"));
            assertTrue("Replacement instance 2 must stop once its own transport finishes",
                shadowOf(service2).isStoppedBySelf());
        } finally {
            release1.countDown();
            release2.countDown();
        }
    }


    private static ShadowSensorManager addAccelerometer() {
        SensorManager manager = RuntimeEnvironment.getApplication().getSystemService(SensorManager.class);
        ShadowSensorManager shadow = shadowOf(manager);
        shadow.addSensor(SensorBuilder.newBuilder().setType(Sensor.TYPE_ACCELEROMETER)
            .setName("Goldfish Accelerometer").build());
        return shadow;
    }

    private static final class GatedWriter extends SensorAPI.SensorReaderService.SensorOutputWriter {
        private final CountDownLatch entered;
        private final CountDownLatch release;

        GatedWriter(Context context, String socket, CountDownLatch entered, CountDownLatch release) {
            super(context, socket);
            this.entered = entered;
            this.release = release;
        }

        @Override
        public void run() {
            entered.countDown();
            boolean interrupted = false;
            try {
                for (;;) {
                    try {
                        if (!release.await(5, TimeUnit.SECONDS)) {
                            throw new AssertionError("writer was never released");
                        }
                        break;
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                }
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            super.run();
        }
    }

    @Test
    @Config(shadows = BlockingLocalSocketShadow.class)
    public void sensorWriterCancelledBeforeRunStillConnectsAndClosesCleanly() throws Exception {
        ShadowSensorManager shadowSensorManager = addAccelerometer();

        CountDownLatch writer1EnteredRun = new CountDownLatch(1);
        CountDownLatch allowWriter1Run = new CountDownLatch(1);
        AtomicReference<SensorAPI.SensorReaderService.SensorOutputWriter> writer1Ref = new AtomicReference<>();

        SensorAPI.SensorReaderService.writerFactory = (ctx, addr) -> {
            SensorAPI.SensorReaderService.SensorOutputWriter w =
                new GatedWriter(ctx, addr, writer1EnteredRun, allowWriter1Run);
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
            assertTrue("Second request transport socket must close cleanly",
                BlockingLocalSocketShadow.awaitClose("sensor-preconn-2", 3, TimeUnit.SECONDS));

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
            long stopDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (!shadowOf(service).isStoppedBySelf() && System.nanoTime() < stopDeadline) {
                Thread.sleep(5);
            }
            assertTrue("Service must stop cleanly without leaking",
                shadowOf(service).isStoppedBySelf());
        } finally {
            allowWriter1Run.countDown();
            SensorAPI.SensorReaderService.SensorOutputWriter w1 = writer1Ref.get();
            if (w1 != null) {
                w1.join(3000);
            }
        }
    }

    @Test
    @Config(shadows = BlockingLocalSocketShadow.class)
    public void sensorDestroyedInstanceWriterFinishDoesNotAffectReplacementInstance() throws Exception {
        addAccelerometer();

        CountDownLatch writer1EnteredRun = new CountDownLatch(1);
        CountDownLatch allowWriter1Run = new CountDownLatch(1);
        AtomicReference<SensorAPI.SensorReaderService.SensorOutputWriter> writer1Ref = new AtomicReference<>();

        SensorAPI.SensorReaderService.writerFactory = (ctx, addr) -> {
            if ("sensor-old-inst".equals(addr)) {
                SensorAPI.SensorReaderService.SensorOutputWriter w =
                    new GatedWriter(ctx, addr, writer1EnteredRun, allowWriter1Run);
                writer1Ref.set(w);
                return w;
            }
            return new SensorAPI.SensorReaderService.SensorOutputWriter(ctx, addr);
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
        ShadowSensorManager shadowSensorManager = addAccelerometer();

        BlockingLocalSocketShadow.failOnConnect = true;
        AtomicReference<SensorAPI.SensorReaderService.SensorOutputWriter> writerRef = new AtomicReference<>();
        SensorAPI.SensorReaderService.writerFactory = (ctx, addr) -> {
            SensorAPI.SensorReaderService.SensorOutputWriter w =
                new SensorAPI.SensorReaderService.SensorOutputWriter(ctx, addr);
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
        assertNull("outputWriter must be cleared after connect error", SensorAPI.SensorReaderService.outputWriter);
        assertFalse("Sensor listener must be unregistered after connect error",
            shadowSensorManager.hasListener(SensorAPI.SensorReaderService.sensorEventListener));
        assertEquals("activeWriters must drop to 0",
            0, (int) ReflectionHelpers.getField(service, "activeWriters"));
        assertTrue("Service must stop after writer error", shadowOf(service).isStoppedBySelf());
    }

    @Test
    @Config(shadows = BlockingLocalSocketShadow.class)
    public void listAndStreamCompletionBothFinishBeforeServiceStops() throws Exception {
        for (boolean listFirst : new boolean[]{true, false}) {
            addAccelerometer();
            String listSocket = "list-" + listFirst;
            CountDownLatch listEntered = new CountDownLatch(1);
            CountDownLatch releaseList = new CountDownLatch(1);
            CountDownLatch streamEntered = new CountDownLatch(1);
            CountDownLatch releaseStream = new CountDownLatch(1);
            BlockingLocalSocketShadow.connectEnteredBySocket.put(listSocket, listEntered);
            BlockingLocalSocketShadow.releaseConnectBySocket.put(listSocket, releaseList);
            AtomicReference<Thread> stream = new AtomicReference<>();
            SensorAPI.SensorReaderService.writerFactory = (context, address) -> {
                var writer = new GatedWriter(context, address, streamEntered, releaseStream);
                stream.set(writer);
                return writer;
            };

            var controller = Robolectric.buildService(InstrumentedSensorService.class).create();
            try {
                InstrumentedSensorService service = controller.get();
                // The stream command finishes at startup, independently of its live writer.
                // The list command finishes only after its socket transport completes.
                service.transportFinishedLatch = new CountDownLatch(2);
                service.onStartCommand(new Intent("sensors").putExtra("sensors", "Goldfish")
                    .putExtra("limit", 1).putExtra("delay", 1).putExtra("socket_output", "stream-" + listFirst), 0, 1);
                assertTrue(streamEntered.await(3, TimeUnit.SECONDS));

                service.onStartCommand(new Intent("list").putExtra("socket_output", listSocket), 0, 2);
                assertTrue(listEntered.await(3, TimeUnit.SECONDS));
                if (listFirst) {
                    releaseList.countDown();
                    assertTrue(service.transportFinishedLatch.await(3, TimeUnit.SECONDS));
                } else {
                    releaseStream.countDown();
                    stream.get().join(3000);
                    assertFalse(stream.get().isAlive());
                }
                assertFalse("Service must wait for both list transport and live stream",
                    shadowOf(service).isStoppedBySelf());

                releaseList.countDown();
                releaseStream.countDown();
                assertTrue(service.transportFinishedLatch.await(3, TimeUnit.SECONDS));
                stream.get().join(3000);
                assertFalse(stream.get().isAlive());
                assertTrue("Both results have completed", shadowOf(service).isStoppedBySelf());
            } finally {
                releaseList.countDown();
                releaseStream.countDown();
                Thread writer = stream.get();
                if (writer != null) {
                    writer.join(3000);
                }
                controller.destroy();
            }
        }
    }
}
