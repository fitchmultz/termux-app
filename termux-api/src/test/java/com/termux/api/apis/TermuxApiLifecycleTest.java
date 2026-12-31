package com.termux.api.apis;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.hardware.Sensor;
import android.hardware.SensorManager;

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
import org.robolectric.shadows.SensorBuilder;
import org.robolectric.shadows.ShadowSensorManager;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = TermuxApiLifecycleTest.SyncResultReturner.class)
public class TermuxApiLifecycleTest {

    @Implements(value = ResultReturner.class, isInAndroidSdk = false)
    public static class SyncResultReturner {
        static final List<String> outputs = Collections.synchronizedList(new ArrayList<>());

        static void reset() {
            outputs.clear();
        }

        @Implementation
        protected static void returnData(BroadcastReceiver receiver, Context context, Intent intent,
                ResultReturner.ResultWriter writer, Runnable onFinished) throws Exception {
            try {
                StringWriter output = new StringWriter();
                if (writer != null) {
                    writer.writeResult(new PrintWriter(output));
                }
                outputs.add(output.toString());
            } finally {
                if (onFinished != null) {
                    onFinished.run();
                }
            }
        }
    }

    @After
    public void tearDown() {
        SyncResultReturner.reset();
        SensorAPI.SensorReaderService.writerFactory = SensorAPI.SensorReaderService.SensorOutputWriter::new;
        SensorAPI.SensorReaderService.cleanup();
    }

    @Test
    public void sensorApiRejectsNegativeDelayWithoutRegisteringSensorsAndStopsService() {
        Application app = RuntimeEnvironment.getApplication();
        SensorManager sensorManager = app.getSystemService(SensorManager.class);
        ShadowSensorManager shadowSensorManager = shadowOf(sensorManager);
        Sensor accel = SensorBuilder.newBuilder().setType(Sensor.TYPE_ACCELEROMETER).build();
        shadowSensorManager.addSensor(accel);

        SyncResultReturner.reset();
        SensorAPI.SensorReaderService service = Robolectric.buildService(SensorAPI.SensorReaderService.class)
            .create().get();
        Intent intent = new Intent("sensors")
            .putExtra("all", true)
            .putExtra("delay", -5);
        service.onStartCommand(intent, 0, 1);

        assertFalse("Negative delay should return an error", SyncResultReturner.outputs.isEmpty());
        assertTrue(SyncResultReturner.outputs.get(0).contains("Invalid delay"));
        assertFalse("Must not register sensor listener on negative delay",
            shadowSensorManager.hasListener(SensorAPI.SensorReaderService.sensorEventListener));
        assertTrue("Idle service must stop after rejecting negative delay",
            shadowOf(service).isStoppedBySelf());
    }

    @Test
    public void sensorApiSupportsZeroDelayWithFiniteLimitClampedToOneMs() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        SensorManager sensorManager = app.getSystemService(SensorManager.class);
        ShadowSensorManager shadowSensorManager = shadowOf(sensorManager);
        Sensor accel = SensorBuilder.newBuilder().setType(Sensor.TYPE_ACCELEROMETER).build();
        shadowSensorManager.addSensor(accel);

        CountDownLatch writerEntered = new CountDownLatch(1);
        CountDownLatch releaseSample = new CountDownLatch(1);
        StringWriter sampleOut = new StringWriter();
        SensorAPI.SensorReaderService.writerFactory = (ctx, addr) ->
            new SensorAPI.SensorReaderService.SensorOutputWriter(ctx, addr) {
                @Override
                protected void runSession() throws org.json.JSONException {
                    writerEntered.countDown();
                    try {
                        if (!releaseSample.await(3, TimeUnit.SECONDS)) {
                            throw new AssertionError("releaseSample latch never opened");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    writeLoop(new PrintWriter(sampleOut));
                }
            };

        SensorAPI.SensorReaderService service = Robolectric.buildService(SensorAPI.SensorReaderService.class)
            .create().get();
        Intent intent = new Intent("sensors")
            .putExtra("all", true)
            .putExtra("delay", 0)
            .putExtra("limit", 1)
            .putExtra("socket_output", "termux-sensor-zero-delay-test");

        service.onStartCommand(intent, 0, 1);

        assertTrue("Writer must start deterministically for delay=0 -n 1",
            writerEntered.await(3, TimeUnit.SECONDS));
        SensorAPI.SensorReaderService.SensorOutputWriter createdWriter = SensorAPI.SensorReaderService.outputWriter;
        assertNotNull(createdWriter);
        assertEquals("delay=0 must be normalized to 1ms", 1, createdWriter.delay);
        assertEquals(1, createdWriter.limit);
        assertTrue("Listener must be registered for delay=0 -n 1",
            shadowSensorManager.hasListener(SensorAPI.SensorReaderService.sensorEventListener));
        assertFalse("Service must remain active while writer is held", shadowOf(service).isStoppedBySelf());

        releaseSample.countDown();
        createdWriter.join(3000);
        assertFalse(createdWriter.isAlive());
        assertTrue("delay=0 -n 1 must emit one JSON readout", sampleOut.toString().contains("{"));
        assertNull("outputWriter must be cleared after limit reached", SensorAPI.SensorReaderService.outputWriter);
        assertFalse("Listener must be unregistered after limit reached",
            shadowSensorManager.hasListener(SensorAPI.SensorReaderService.sensorEventListener));
        assertTrue("Service must stop itself after finite -n 1 completes", shadowOf(service).isStoppedBySelf());
    }

    @Test
    public void sensorSecondSensorsCommandReplacesExistingWriterAndInterruptsOldWriter() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        SensorManager sensorManager = app.getSystemService(SensorManager.class);
        ShadowSensorManager shadowSensorManager = shadowOf(sensorManager);
        Sensor accel = SensorBuilder.newBuilder().setType(Sensor.TYPE_ACCELEROMETER).build();
        shadowSensorManager.addSensor(accel);

        SensorAPI.SensorReaderService service = Robolectric.buildService(SensorAPI.SensorReaderService.class)
            .create().get();
        SensorAPI.SensorReaderService.sensorManager = sensorManager;

        CountDownLatch oldEntered = new CountDownLatch(1);
        SensorAPI.SensorReaderService.SensorOutputWriter oldWriter =
            new SensorAPI.SensorReaderService.SensorOutputWriter(app, "old-socket", 60_000) {
                @Override
                protected void runSession() throws org.json.JSONException {
                    oldEntered.countDown();
                    writeLoop(new PrintWriter(new StringWriter()));
                }
            };
        oldWriter.setOnFinishListener(SensorAPI.SensorReaderService::onWriterFinished);
        SensorAPI.SensorReaderService.outputWriter = oldWriter;
        oldWriter.start();
        assertTrue("Old writer must enter session deterministically", oldEntered.await(3, TimeUnit.SECONDS));

        CountDownLatch newEntered = new CountDownLatch(1);
        CountDownLatch triggerNewDisconnect = new CountDownLatch(1);
        SensorAPI.SensorReaderService.writerFactory = (ctx, addr) ->
            new SensorAPI.SensorReaderService.SensorOutputWriter(ctx, addr) {
                @Override
                protected void runSession() throws IOException, org.json.JSONException {
                    newEntered.countDown();
                    try {
                        if (!triggerNewDisconnect.await(3, TimeUnit.SECONDS)) {
                            throw new AssertionError("triggerNewDisconnect never opened");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    // Simulate client disconnect after deterministic assertions complete.
                    writeLoop(new PrintWriter(new OutputStream() {
                        @Override
                        public void write(int b) throws IOException {
                            throw new IOException("Broken pipe");
                        }
                    }));
                }
            };

        // Second real 'sensors' command arrives while oldWriter is still non-null -> must interrupt oldWriter
        // and install a fresh writer targeting the new socket_output!
        Intent secondIntent = new Intent("sensors")
            .putExtra("all", true)
            .putExtra("delay", 1)
            .putExtra("socket_output", "new-socket");
        service.onStartCommand(secondIntent, 0, 2);

        oldWriter.join(3000);
        assertFalse("Old writer must be interrupted and exit promptly", oldWriter.isAlive());
        assertTrue("Replacement writer must enter session deterministically", newEntered.await(3, TimeUnit.SECONDS));

        SensorAPI.SensorReaderService.SensorOutputWriter newWriter = SensorAPI.SensorReaderService.outputWriter;
        assertNotNull(newWriter);
        assertNotSame("Second sensors command must install a replacement writer", oldWriter, newWriter);
        assertEquals("new-socket", newWriter.outputSocketAddress);
        assertTrue("New sensor listener must remain registered after stale writer exits",
            shadowSensorManager.hasListener(SensorAPI.SensorReaderService.sensorEventListener));
        assertFalse("Service must stay alive while replacement writer is active",
            shadowOf(service).isStoppedBySelf());

        // Release replacement writer into disconnect and verify full teardown.
        triggerNewDisconnect.countDown();
        newWriter.join(3000);
        assertFalse(newWriter.isAlive());
        assertNull(SensorAPI.SensorReaderService.outputWriter);
        assertFalse(shadowSensorManager.hasListener(SensorAPI.SensorReaderService.sensorEventListener));
        assertTrue(shadowOf(service).isStoppedBySelf());
    }

    @Test
    public void sensorCleanupShutsDownOutputBeforeClosingToUnblockStalledWrite() throws Exception {
        Robolectric.buildService(SensorAPI.SensorReaderService.class).create().get();
        CountDownLatch writeEntered = new CountDownLatch(1);
        CountDownLatch outputShutdown = new CountDownLatch(1);
        CountDownLatch outputClosed = new CountDownLatch(1);
        List<String> lifecycleEvents = Collections.synchronizedList(new ArrayList<>());

        SensorAPI.SensorReaderService.SensorOutputWriter.ActiveOutput fakeSocket =
            new SensorAPI.SensorReaderService.SensorOutputWriter.ActiveOutput() {
                @Override
                public void shutdownOutput() {
                    lifecycleEvents.add("shutdownOutput");
                    outputShutdown.countDown();
                }

                @Override
                public void shutdownInput() {
                    lifecycleEvents.add("shutdownInput");
                }

                @Override
                public void close() {
                    lifecycleEvents.add("close");
                    outputClosed.countDown();
                }
            };

        SensorAPI.SensorReaderService.SensorOutputWriter writer =
            new SensorAPI.SensorReaderService.SensorOutputWriter(RuntimeEnvironment.getApplication(), "test-sock", 1) {
                @Override
                protected void runSession() throws org.json.JSONException {
                    attachActiveOutput(fakeSocket);
                    PrintWriter stalledWriter = new PrintWriter(new OutputStream() {
                        @Override
                        public void write(int b) throws IOException {
                            writeEntered.countDown();
                            // Simulate a native send() blocked on a full Unix socket buffer that
                            // ignores Thread.interrupt() and wakes on shutdownOutput().
                            while (outputShutdown.getCount() > 0) {
                                try {
                                    if (outputShutdown.await(3, TimeUnit.SECONDS)) {
                                        break;
                                    }
                                    throw new IOException("timed out waiting for shutdownOutput");
                                } catch (InterruptedException ignored) {
                                }
                            }
                            throw new IOException("socket shut down");
                        }
                    });
                    writeLoop(stalledWriter);
                }
            };
        writer.setOnFinishListener(SensorAPI.SensorReaderService::onWriterFinished);
        SensorAPI.SensorReaderService.outputWriter = writer;

        writer.start();
        assertTrue("Writer should enter stalled write", writeEntered.await(3, TimeUnit.SECONDS));

        SensorAPI.SensorReaderService.cleanup();
        assertTrue("cleanup() must invoke shutdownOutput() to unblock native send()",
            outputShutdown.await(2, TimeUnit.SECONDS));
        assertTrue("cleanup() must close activeOutput after shutdown",
            outputClosed.await(2, TimeUnit.SECONDS));
        writer.join(3000);
        assertFalse("Writer must exit promptly once activeOutput is shut down", writer.isAlive());
        assertEquals("shutdownOutput() must run before shutdownInput() and close()",
            Arrays.asList("shutdownOutput", "shutdownInput", "close"), lifecycleEvents);
    }

    @Test
    public void sensorOutputWriterInterruptAndBlockingWriteDoNotHoldSemaphore() throws Exception {
        Robolectric.buildService(SensorAPI.SensorReaderService.class).create().get();
        CountDownLatch writeEntered = new CountDownLatch(1);
        CountDownLatch releaseWrite = new CountDownLatch(1);
        AtomicBoolean semaphoreFreeDuringWrite = new AtomicBoolean(false);

        SensorAPI.SensorReaderService.SensorOutputWriter writer =
            new SensorAPI.SensorReaderService.SensorOutputWriter(RuntimeEnvironment.getApplication(), "test-sock", 1) {
                @Override
                protected void runSession() throws org.json.JSONException {
                    PrintWriter blockingWriter = new PrintWriter(new StringWriter()) {
                        @Override
                        public void write(String s) {
                            writeEntered.countDown();
                            try {
                                releaseWrite.await(3, TimeUnit.SECONDS);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                            super.write(s);
                        }
                    };
                    setLimit(1);
                    writeLoop(blockingWriter);
                }
            };

        writer.start();
        assertTrue("Writer should reach blocking write", writeEntered.await(3, TimeUnit.SECONDS));
        Semaphore sem = SensorAPI.SensorReaderService.semaphore;
        if (sem.tryAcquire()) {
            semaphoreFreeDuringWrite.set(true);
            sem.release();
        }
        releaseWrite.countDown();
        writer.join(3000);

        assertTrue("Semaphore must NOT be held during blocking socket write/flush", semaphoreFreeDuringWrite.get());
        assertFalse(writer.isAlive());

        // Verify interrupt() sets isRunning=false before waking sleep and terminates promptly.
        CountDownLatch sleepingEntered = new CountDownLatch(1);
        SensorAPI.SensorReaderService.SensorOutputWriter sleepingWriter =
            new SensorAPI.SensorReaderService.SensorOutputWriter(RuntimeEnvironment.getApplication(), "test-sock", 60_000) {
                @Override
                protected void runSession() throws org.json.JSONException {
                    sleepingEntered.countDown();
                    writeLoop(new PrintWriter(new StringWriter()));
                }
            };
        sleepingWriter.start();
        assertTrue("Sleeping writer must enter session deterministically",
            sleepingEntered.await(3, TimeUnit.SECONDS));
        sleepingWriter.interrupt();
        assertFalse("isRunning must be false immediately after interrupt()", sleepingWriter.isRunning());
        sleepingWriter.join(3000);
        assertFalse("Sleeping writer must break out of InterruptedException promptly", sleepingWriter.isAlive());
    }
}
