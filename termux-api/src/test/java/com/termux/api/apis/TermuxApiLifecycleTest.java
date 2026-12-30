package com.termux.api.apis;

import android.Manifest;
import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.CancellationSignal;
import android.media.MediaPlayer;
import android.os.HandlerThread;
import android.os.Looper;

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
import org.robolectric.shadows.ShadowLocationManager;
import org.robolectric.shadows.ShadowSensorManager;
import org.robolectric.util.ReflectionHelpers;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = TermuxApiLifecycleTest.SyncResultReturner.class)
public class TermuxApiLifecycleTest {

    @Implements(value = ResultReturner.class, isInAndroidSdk = false)
    public static class SyncResultReturner {
        static final List<String> outputs = new ArrayList<>();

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
                synchronized (outputs) {
                    outputs.add(output.toString());
                }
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
        MediaPlayerAPI.MediaPlayerService.cleanUpMediaPlayer();
        Thread.interrupted();
    }

    // -------------------------------------------------------------------------
    // SensorAPI validation, disconnect cleanup, semaphore safety, socket unblock & race ordering
    // -------------------------------------------------------------------------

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
    public void sensorOnSensorChangedNaNReleasesSemaphore() {
        Robolectric.buildService(SensorAPI.SensorReaderService.class).create();

        Sensor sensor = SensorBuilder.newBuilder().setType(Sensor.TYPE_ACCELEROMETER).build();
        SensorEvent nanEvent = ReflectionHelpers.callConstructor(SensorEvent.class,
            ReflectionHelpers.ClassParameter.from(int.class, 3));
        nanEvent.sensor = sensor;
        nanEvent.values[0] = Float.NaN;
        nanEvent.values[1] = Float.POSITIVE_INFINITY;
        nanEvent.values[2] = 1.0f;

        SensorAPI.SensorReaderService.sensorEventListener.onSensorChanged(nanEvent);
        Semaphore sem = SensorAPI.SensorReaderService.semaphore;
        assertEquals("Semaphore must never leak permit on NaN/Infinity JSONException", 1, sem.availablePermits());
    }

    @Test
    public void sensorOutputWriterDisconnectUnregistersListenerAndStopsService() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        SensorManager sensorManager = app.getSystemService(SensorManager.class);
        ShadowSensorManager shadowSensorManager = shadowOf(sensorManager);
        Sensor accel = SensorBuilder.newBuilder().setType(Sensor.TYPE_ACCELEROMETER).build();
        shadowSensorManager.addSensor(accel);

        SensorAPI.SensorReaderService service = Robolectric.buildService(SensorAPI.SensorReaderService.class)
            .create().get();
        SensorAPI.SensorReaderService.sensorManager = sensorManager;
        sensorManager.registerListener(SensorAPI.SensorReaderService.sensorEventListener, accel,
            SensorManager.SENSOR_DELAY_UI);
        assertTrue(shadowSensorManager.hasListener(SensorAPI.SensorReaderService.sensorEventListener));

        AtomicInteger writeAttempts = new AtomicInteger();
        SensorAPI.SensorReaderService.SensorOutputWriter writer =
            new SensorAPI.SensorReaderService.SensorOutputWriter(RuntimeEnvironment.getApplication(), "test-sock", 1) {
                @Override
                protected void runSession() throws IOException, org.json.JSONException {
                    PrintWriter brokenWriter = new PrintWriter(new OutputStream() {
                        @Override
                        public void write(int b) throws IOException {
                            writeAttempts.incrementAndGet();
                            throw new IOException("Broken pipe");
                        }
                    });
                    writeLoop(brokenWriter);
                }
            };
        writer.setOnFinishListener(SensorAPI.SensorReaderService::onWriterFinished);
        SensorAPI.SensorReaderService.outputWriter = writer;

        writer.start();
        writer.join(3000);
        assertFalse("Writer thread must terminate on client disconnect", writer.isAlive());
        assertTrue("Writer must have attempted at least one write", writeAttempts.get() >= 1);
        assertNull("outputWriter must be cleared on disconnect", SensorAPI.SensorReaderService.outputWriter);
        assertFalse("Sensor listener must be unregistered on client disconnect",
            shadowSensorManager.hasListener(SensorAPI.SensorReaderService.sensorEventListener));
        assertTrue("SensorReaderService must stop itself when stream disconnects",
            shadowOf(service).isStoppedBySelf());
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

    @Test
    public void sensorOldWriterExitDoesNotTearDownReplacementStream() {
        Application app = RuntimeEnvironment.getApplication();
        SensorManager sensorManager = app.getSystemService(SensorManager.class);
        ShadowSensorManager shadowSensorManager = shadowOf(sensorManager);
        Sensor accel = SensorBuilder.newBuilder().setType(Sensor.TYPE_ACCELEROMETER).build();
        shadowSensorManager.addSensor(accel);

        SensorAPI.SensorReaderService service = Robolectric.buildService(SensorAPI.SensorReaderService.class)
            .create().get();
        SensorAPI.SensorReaderService.sensorManager = sensorManager;
        sensorManager.registerListener(SensorAPI.SensorReaderService.sensorEventListener, accel,
            SensorManager.SENSOR_DELAY_UI);

        SensorAPI.SensorReaderService.SensorOutputWriter oldWriter =
            new SensorAPI.SensorReaderService.SensorOutputWriter(app, "old-sock", 100);
        SensorAPI.SensorReaderService.SensorOutputWriter replacementWriter =
            new SensorAPI.SensorReaderService.SensorOutputWriter(app, "new-sock", 100);
        SensorAPI.SensorReaderService.outputWriter = replacementWriter;

        // Stale writer exits after replacement was already installed.
        SensorAPI.SensorReaderService.onWriterFinished(oldWriter);

        assertSame("Replacement writer must remain installed",
            replacementWriter, SensorAPI.SensorReaderService.outputWriter);
        assertTrue("Replacement sensor listener must NOT be unregistered by stale writer exit",
            shadowSensorManager.hasListener(SensorAPI.SensorReaderService.sensorEventListener));
        assertFalse("Service must NOT stop while replacement stream is active",
            shadowOf(service).isStoppedBySelf());

        // Now replacement writer finishes -> cleanup must run.
        SensorAPI.SensorReaderService.onWriterFinished(replacementWriter);
        assertNull(SensorAPI.SensorReaderService.outputWriter);
        assertFalse(shadowSensorManager.hasListener(SensorAPI.SensorReaderService.sensorEventListener));
        assertTrue(shadowOf(service).isStoppedBySelf());
    }

    @Test
    public void sensorWriterExitRespectsInFlightCommandsAndStopsAfterInterleavedList() {
        Application app = RuntimeEnvironment.getApplication();
        SensorManager sensorManager = app.getSystemService(SensorManager.class);
        ShadowSensorManager shadowSensorManager = shadowOf(sensorManager);
        Sensor accel = SensorBuilder.newBuilder().setType(Sensor.TYPE_ACCELEROMETER).build();
        shadowSensorManager.addSensor(accel);

        SensorAPI.SensorReaderService service = Robolectric.buildService(SensorAPI.SensorReaderService.class)
            .create().get();
        SensorAPI.SensorReaderService.sensorManager = sensorManager;
        sensorManager.registerListener(SensorAPI.SensorReaderService.sensorEventListener, accel,
            SensorManager.SENSOR_DELAY_UI);

        // Case 1: While a replacement command is in flight (inFlightCommands > 0), writer exit must not stopSelfResult.
        SensorAPI.SensorReaderService.SensorOutputWriter writer1 =
            new SensorAPI.SensorReaderService.SensorOutputWriter(app, "sock-1", 100);
        SensorAPI.SensorReaderService.outputWriter = writer1;
        ReflectionHelpers.setField(service, "latestStartId", 2);
        ReflectionHelpers.setField(service, "inFlightCommands", 1);

        SensorAPI.SensorReaderService.onWriterFinished(writer1);

        assertNull("Finished writer must be cleared", SensorAPI.SensorReaderService.outputWriter);
        assertFalse("Finished writer must unregister listener",
            shadowSensorManager.hasListener(SensorAPI.SensorReaderService.sensorEventListener));
        assertFalse("Must NOT stopSelfResult while another command is in flight",
            shadowOf(service).isStoppedBySelf());

        // Case 2: Interleaved 'list' command (startId=3) finishes while stream is active, then stream exits -> MUST stop!
        ReflectionHelpers.setField(service, "inFlightCommands", 0);
        SensorAPI.SensorReaderService.sensorManager = sensorManager;
        sensorManager.registerListener(SensorAPI.SensorReaderService.sensorEventListener, accel,
            SensorManager.SENSOR_DELAY_UI);
        SensorAPI.SensorReaderService.SensorOutputWriter writer2 =
            new SensorAPI.SensorReaderService.SensorOutputWriter(app, "sock-2", 100);
        SensorAPI.SensorReaderService.outputWriter = writer2;

        service.onStartCommand(new Intent("list"), 0, 3);
        assertFalse("Interleaved list must not stop active stream", shadowOf(service).isStoppedBySelf());

        SensorAPI.SensorReaderService.onWriterFinished(writer2);
        assertNull(SensorAPI.SensorReaderService.outputWriter);
        assertFalse(shadowSensorManager.hasListener(SensorAPI.SensorReaderService.sensorEventListener));
        assertTrue("Stream exit after interleaved list must stop service with latestStartId",
            shadowOf(service).isStoppedBySelf());
    }

    // -------------------------------------------------------------------------
    // WallpaperAPI slow-trickle timeout disconnect, executor shutdown & stopSelf
    // -------------------------------------------------------------------------

    public static class TestWallpaperService extends WallpaperAPI.WallpaperService {
        static ExecutorService lastCoordinatorExecutor;
        static final List<ExecutorService> ioExecutors = Collections.synchronizedList(new ArrayList<>());
        static final Map<String, HttpURLConnection> connectionsByUrl = new ConcurrentHashMap<>();
        static volatile CountDownLatch fireNextTimeoutLatch;
        static volatile CountDownLatch resultLatch;
        static volatile CountDownLatch fileStartedLatch;
        static volatile CountDownLatch fileReleaseLatch;

        static void reset() {
            lastCoordinatorExecutor = null;
            ioExecutors.clear();
            connectionsByUrl.clear();
            fireNextTimeoutLatch = null;
            resultLatch = null;
            fileStartedLatch = null;
            fileReleaseLatch = null;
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
        TestWallpaperService.reset();
        FakeTrickleConnection connection = new FakeTrickleConnection();
        TestWallpaperService.connectionsByUrl.put("https://example.com/slow.png", connection);
        CountDownLatch timeoutGate = new CountDownLatch(1);
        TestWallpaperService.fireNextTimeoutLatch = timeoutGate;
        TestWallpaperService.resultLatch = new CountDownLatch(1);

        TestWallpaperService service = Robolectric.buildService(TestWallpaperService.class).create().get();
        // Must return immediately without blocking main thread in onStartCommand.
        service.onStartCommand(new Intent().putExtra("url", "https://example.com/slow.png"), 0, 1);

        assertTrue("Worker must enter blocking read() asynchronously",
            connection.readStarted.await(3, TimeUnit.SECONDS));
        assertEquals("Connection must remain open before timeout fires", 0, connection.disconnectCount.get());
        assertFalse("Service must not stop before download finishes or times out", shadowOf(service).isStoppedBySelf());

        // Trigger TimeoutException inside coordinator's awaitDownload().
        timeoutGate.countDown();

        assertTrue("Result must be posted on timeout", TestWallpaperService.resultLatch.await(2, TimeUnit.SECONDS));
        assertTrue("Active slow-trickle connection must be disconnected asynchronously on overall timeout",
            connection.disconnected.await(2, TimeUnit.SECONDS));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!shadowOf(service).isStoppedBySelf() && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertEquals((int) TimeUnit.SECONDS.toMillis(WallpaperAPI.WallpaperService.DOWNLOAD_TIMEOUT),
            connection.getConnectTimeout());
        assertEquals((int) TimeUnit.SECONDS.toMillis(WallpaperAPI.WallpaperService.DOWNLOAD_TIMEOUT),
            connection.getReadTimeout());
        assertTrue("disconnect() must have fired while read() was actively blocked",
            connection.readWasActiveOnDisconnect.get());
        assertTrue(connection.disconnectCount.get() >= 1);
        assertEquals(1, TestWallpaperService.ioExecutors.size());
        assertTrue("Per-download I/O executor must be shut down on timeout",
            TestWallpaperService.ioExecutors.get(0).isShutdown());
        assertTrue("Per-download I/O executor must terminate promptly after disconnect",
            TestWallpaperService.ioExecutors.get(0).awaitTermination(3, TimeUnit.SECONDS));
        assertFalse(SyncResultReturner.outputs.isEmpty());
        assertTrue(SyncResultReturner.outputs.get(0).contains("Connection timed out!"));
        assertTrue("WallpaperService must stopSelfResult after coordinator handles timeout",
            shadowOf(service).isStoppedBySelf());

        // Destroying the service shuts down its FIFO coordinator executor promptly.
        service.onDestroy();
        assertNotNull(TestWallpaperService.lastCoordinatorExecutor);
        assertTrue("Wallpaper coordinator executor must be shut down on destroy",
            TestWallpaperService.lastCoordinatorExecutor.isShutdown());
        assertTrue("Wallpaper coordinator executor must terminate promptly",
            TestWallpaperService.lastCoordinatorExecutor.awaitTermination(3, TimeUnit.SECONDS));
    }

    @Test
    public void wallpaperServicePrefersFileExtraBeforeUrlExtra() throws Exception {
        TestWallpaperService.reset();
        AtomicBoolean urlOpened = new AtomicBoolean(false);
        HttpURLConnection unexpectedUrlConn = new HttpURLConnection(new URL("https://example.com/unused.png")) {
            @Override
            public void connect() {
                urlOpened.set(true);
            }

            @Override
            public void disconnect() {}

            @Override
            public boolean usingProxy() {
                return false;
            }
        };
        TestWallpaperService.connectionsByUrl.put("https://example.com/unused.png", unexpectedUrlConn);
        TestWallpaperService.resultLatch = new CountDownLatch(1);

        TestWallpaperService service = Robolectric.buildService(TestWallpaperService.class).create().get();
        Intent bothExtras = new Intent()
            .putExtra("file", "/nonexistent/wallpaper-test.png")
            .putExtra("url", "https://example.com/unused.png");
        service.onStartCommand(bothExtras, 0, 1);

        assertTrue(TestWallpaperService.resultLatch.await(3, TimeUnit.SECONDS));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!shadowOf(service).isStoppedBySelf() && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertFalse("file extra must take precedence over url extra", urlOpened.get());
        assertEquals(1, SyncResultReturner.outputs.size());
        assertTrue("Local file handler should produce wallpaper result, got: " + SyncResultReturner.outputs.get(0),
            SyncResultReturner.outputs.get(0).contains("Wallpaper set successfully!"));
        assertTrue(shadowOf(service).isStoppedBySelf());

        service.onDestroy();
        assertTrue(TestWallpaperService.lastCoordinatorExecutor.awaitTermination(3, TimeUnit.SECONDS));
    }

    @Test
    public void wallpaperServicePreservesFifoOrderAndAdvancesPastUninterruptibleFetchToFileRequest() throws Exception {
        TestWallpaperService.reset();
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

        TestWallpaperService.connectionsByUrl.put("https://hung-dns.example/a.png", uninterruptibleA);
        CountDownLatch timeoutGateA = new CountDownLatch(1);
        CountDownLatch fileBStarted = new CountDownLatch(1);
        CountDownLatch fileBRelease = new CountDownLatch(1);
        TestWallpaperService.fireNextTimeoutLatch = timeoutGateA;
        TestWallpaperService.fileStartedLatch = fileBStarted;
        TestWallpaperService.fileReleaseLatch = fileBRelease;
        TestWallpaperService.resultLatch = new CountDownLatch(2);

        TestWallpaperService service = Robolectric.buildService(TestWallpaperService.class).create().get();
        service.onStartCommand(new Intent().putExtra("url", "https://hung-dns.example/a.png"), 0, 1);
        service.onStartCommand(new Intent().putExtra("file", "/nonexistent/queued-file-b.png"), 0, 2);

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
                TestWallpaperService.resultLatch.await(3, TimeUnit.SECONDS));

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (!shadowOf(service).isStoppedBySelf() && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            assertTrue("Service must stop once both queued requests settle", shadowOf(service).isStoppedBySelf());
            assertEquals(2, SyncResultReturner.outputs.size());
            assertTrue("Queued local-file Request B must be posted second (FIFO), got: " + SyncResultReturner.outputs.get(1),
                SyncResultReturner.outputs.get(1).contains("Wallpaper set successfully!"));
        } finally {
            fileBRelease.countDown();
            releaseStalledFetch.countDown();
            service.onDestroy();
            if (TestWallpaperService.lastCoordinatorExecutor != null) {
                assertTrue(TestWallpaperService.lastCoordinatorExecutor.awaitTermination(3, TimeUnit.SECONDS));
            }
            for (ExecutorService io : TestWallpaperService.ioExecutors) {
                assertTrue(io.isShutdown());
                assertTrue(io.awaitTermination(3, TimeUnit.SECONDS));
            }
        }
    }

    // -------------------------------------------------------------------------
    // LocationAPI HandlerThread quitSafely on request failure + stopSelf
    // -------------------------------------------------------------------------

    @Implements(LocationManager.class)
    public static class ThrowingLocationManagerShadow extends ShadowLocationManager {
        @Implementation
        @Override
        public void getCurrentLocation(String provider, CancellationSignal signal,
                                       java.util.concurrent.Executor executor,
                                       java.util.function.Consumer<Location> consumer) {
            throw new SecurityException("simulated location provider failure");
        }

        @Implementation
        @Override
        public void requestSingleUpdate(String provider, LocationListener listener, Looper looper) {
            throw new SecurityException("simulated location provider failure");
        }
    }

    public static class TestLocationService extends LocationAPI.LocationService {
        static final AtomicReference<HandlerThread> lastThread = new AtomicReference<>();
        static final AtomicBoolean quitSafelyCalled = new AtomicBoolean();
        static volatile CountDownLatch threadCreateStarted;
        static volatile CountDownLatch threadCreateRelease;

        static void reset() {
            lastThread.set(null);
            quitSafelyCalled.set(false);
            threadCreateStarted = null;
            threadCreateRelease = null;
        }

        @Override
        protected HandlerThread createLocationThread() {
            CountDownLatch started = threadCreateStarted;
            if (started != null) {
                started.countDown();
            }
            CountDownLatch release = threadCreateRelease;
            if (release != null) {
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("Test location thread gate was never released");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            HandlerThread thread = new HandlerThread("TestBackgroundLocationThread") {
                @Override
                public boolean quitSafely() {
                    quitSafelyCalled.set(true);
                    return super.quitSafely();
                }
            };
            lastThread.set(thread);
            return thread;
        }
    }

    @Test
    @Config(shadows = { SyncResultReturner.class, ThrowingLocationManagerShadow.class })
    public void locationServiceQuitsHandlerThreadOnRequestFailureAndStopsSelf() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_BACKGROUND_LOCATION,
            Manifest.permission.ACCESS_FINE_LOCATION);
        TestLocationService.reset();

        TestLocationService service = Robolectric.buildService(TestLocationService.class).create().get();
        service.onStartCommand(new Intent().putExtra("request", "once"), 0, 1);

        HandlerThread thread = TestLocationService.lastThread.get();
        assertNotNull("Location thread should have been started", thread);
        assertTrue("locationThread.quitSafely() must run in finally when location registration throws",
            TestLocationService.quitSafelyCalled.get());
        thread.join(3000);
        assertFalse("Location HandlerThread must exit after quitSafely()", thread.isAlive());
        assertFalse(SyncResultReturner.outputs.isEmpty());
        assertTrue(SyncResultReturner.outputs.get(0).contains("Failed to request location"));
        assertTrue("LocationService must call stopSelfResult when done", shadowOf(service).isStoppedBySelf());
    }

    @Test
    @Config(shadows = { SyncResultReturner.class, ThrowingLocationManagerShadow.class })
    public void locationServiceOverlappingFastRequestDoesNotStopInFlightRequest() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_BACKGROUND_LOCATION,
            Manifest.permission.ACCESS_FINE_LOCATION);
        TestLocationService.reset();

        CountDownLatch req1Entered = new CountDownLatch(1);
        CountDownLatch req1Release = new CountDownLatch(1);
        TestLocationService.threadCreateStarted = req1Entered;
        TestLocationService.threadCreateRelease = req1Release;

        TestLocationService service = Robolectric.buildService(TestLocationService.class).create().get();
        Thread req1Thread = new Thread(() ->
            service.onStartCommand(new Intent().putExtra("request", "once"), 0, 1));
        req1Thread.start();

        try {
            assertTrue("Request 1 must be in flight", req1Entered.await(3, TimeUnit.SECONDS));
            assertFalse(shadowOf(service).isStoppedBySelf());

            // Fast Request 2 ("last", startId=2) finishes immediately while Request 1 (startId=1) is still running.
            service.onStartCommand(new Intent().putExtra("request", "last"), 0, 2);
            assertEquals("Fast Request 2 should have posted its result", 1, SyncResultReturner.outputs.size());
            assertFalse("Fast Request 2 finishing must NOT stop service while Request 1 is still active",
                shadowOf(service).isStoppedBySelf());

            // Now release Request 1; once both requests finish, service must stop via stopSelfResult(latestStartId).
            req1Release.countDown();
            req1Thread.join(3000);
            assertFalse(req1Thread.isAlive());
            assertEquals(2, SyncResultReturner.outputs.size());
            assertTrue("Service must stop once all active location requests complete",
                shadowOf(service).isStoppedBySelf());
        } finally {
            req1Release.countDown();
            req1Thread.join(3000);
        }
    }

    // -------------------------------------------------------------------------
    // MediaPlayerAPI IllegalStateException guard on stop() & idle stopSelf()
    // -------------------------------------------------------------------------

    @Test
    public void mediaPlayerCleanUpReleasesEvenWhenStopThrowsAndStopsWhenIdle() {
        AtomicBoolean released = new AtomicBoolean(false);
        MediaPlayer throwingPlayer = new MediaPlayer() {
            @Override
            public void stop() {
                throw new IllegalStateException("stop called in Idle state");
            }

            @Override
            public void release() {
                released.set(true);
            }
        };
        MediaPlayerAPI.MediaPlayerService.mediaPlayer = throwingPlayer;
        MediaPlayerAPI.MediaPlayerService.hasTrack = true;

        MediaPlayerAPI.MediaPlayerService.cleanUpMediaPlayer();

        assertTrue("release() must still execute even when stop() throws IllegalStateException", released.get());
        assertNull(MediaPlayerAPI.MediaPlayerService.mediaPlayer);
        assertFalse(MediaPlayerAPI.MediaPlayerService.hasTrack);

        // Idle 'info' command stops service.
        MediaPlayerAPI.MediaPlayerService infoService = Robolectric
            .buildService(MediaPlayerAPI.MediaPlayerService.class).create().get();
        infoService.onStartCommand(new Intent("info"), 0, 1);
        assertTrue("Idle MediaPlayerService must stopSelf", shadowOf(infoService).isStoppedBySelf());

        // Track completion resets and stops service.
        MediaPlayerAPI.MediaPlayerService completionService = Robolectric
            .buildService(MediaPlayerAPI.MediaPlayerService.class).create().get();
        MediaPlayerAPI.MediaPlayerService.hasTrack = true;
        completionService.onCompletion(new MediaPlayer());
        assertFalse(MediaPlayerAPI.MediaPlayerService.hasTrack);
        assertTrue("MediaPlayerService must stopSelf on playback completion", shadowOf(completionService).isStoppedBySelf());
    }
}
