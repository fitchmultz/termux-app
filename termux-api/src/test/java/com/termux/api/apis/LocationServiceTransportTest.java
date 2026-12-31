package com.termux.api.apis;

import android.Manifest;
import android.app.Application;
import android.app.Service;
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
import org.robolectric.shadows.ShadowService;
import org.robolectric.util.ReflectionHelpers;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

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


    @After
    public void resetSockets() {
        BlockingLocalSocketShadow.reset();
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
        static final Map<String, CountDownLatch> closeLatchBySocket = new ConcurrentHashMap<>();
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
            closeLatchBySocket.clear();
            outputBySocket.clear();
            connectEntered = null;
            releaseConnect = null;
            failOnConnect = false;
            workerThread.set(null);
            capturedOutput.set(null);
        }

        static boolean awaitClose(String socketName, long timeout, TimeUnit unit) throws InterruptedException {
            return closeLatchBySocket.computeIfAbsent(socketName, k -> new CountDownLatch(1))
                .await(timeout, unit);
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
        protected void setSoTimeout(int n) {
        }

        @Implementation
        protected void shutdownInput() {
        }

        @Implementation
        protected void shutdownOutput() {
        }

        @Implementation
        protected void close() {
            if (connectedName != null) {
                closeCountBySocket.computeIfAbsent(connectedName, k -> new AtomicInteger()).incrementAndGet();
                closeLatchBySocket.computeIfAbsent(connectedName, k -> new CountDownLatch(1)).countDown();
            }
        }
    }

    @Test
    @Config(shadows = BlockingLocalSocketShadow.class)
    public void locationServiceStopsSelfOnceWhenProductionConnectFailsBeforeWriterEntry() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_BACKGROUND_LOCATION,
            Manifest.permission.ACCESS_FINE_LOCATION);

        InstrumentedLocationService service = Robolectric.buildService(InstrumentedLocationService.class)
            .create().get();
        BlockingLocalSocketShadow.failOnConnect = true;
        Intent intent = new Intent()
            .putExtra("request", "once")
            .putExtra("socket_output", "location-connect-failure");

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
}
