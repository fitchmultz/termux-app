package com.termux.api.apis;

import android.Manifest;
import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.CancellationSignal;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Log;

import com.termux.api.apis.LocationServiceTransportTest.BlockingLocalSocketShadow;
import com.termux.api.apis.TermuxApiLifecycleTest.SyncResultReturner;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowLocationManager;
import org.robolectric.shadows.ShadowLog;
import org.robolectric.util.ReflectionHelpers;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = {BlockingLocalSocketShadow.class, LocationApiTest.LocationHal.class})
public class LocationApiTest {

    @Before public void setUp() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.ACCESS_BACKGROUND_LOCATION,
            Manifest.permission.ACCESS_FINE_LOCATION);
    }

    @After
    public void resetSockets() {
        BlockingLocalSocketShadow.reset();
        SyncResultReturner.reset();
    }

    @Test public void locationUpdatesKeepBothFixesWhenHardwareReportsNonFiniteValues() throws Exception {
        var service = Robolectric.buildService(ShortLocationService.class).create();
        try {
            LocationHal hal = Shadow.extract(service.get().getSystemService(Context.LOCATION_SERVICE));
            Location bad = fix(Double.NaN);
            bad.setLongitude(Double.NEGATIVE_INFINITY);
            bad.setAltitude(Double.POSITIVE_INFINITY);
            bad.setAccuracy(Float.NaN);
            bad.setVerticalAccuracyMeters(Float.NEGATIVE_INFINITY);
            // The public setter rejects NaN even though a deserialized fix can contain it.
            ReflectionHelpers.setField(bad, "mBearingDegrees", Float.NaN);
            bad.setSpeed(Float.POSITIVE_INFINITY);
            hal.updates = List.of(bad, fix(37.5));

            JSONArray result = new JSONArray(locationResult(service.get(), "updates"));
            assertEquals(2, result.length());
            JSONObject first = result.getJSONObject(0);
            for (String key : List.of("latitude", "longitude", "altitude", "accuracy",
                    "vertical_accuracy", "bearing", "speed")) {
                assertEquals(key, JSONObject.NULL, first.get(key));
            }
            assertEquals(37.5, result.getJSONObject(1).getDouble("latitude"), 0);
        } finally {
            service.destroy();
        }
    }

    @Test public void locationOnceIgnoresDuplicateCallbacksAndUpdatesRejectCallbacksDuringRemoval() throws Exception {
        var service = Robolectric.buildService(ShortLocationService.class).create();
        try {
            LocationHal hal = Shadow.extract(service.get().getSystemService(Context.LOCATION_SERVICE));
            hal.current = List.of(fix(12), fix(48));
            hal.updates = List.of(fix(30));
            hal.lateUpdate = fix(99);

            assertEquals(12, new JSONObject(locationResult(service.get(), "once")).getDouble("latitude"), 0);
            assertEquals(0, hal.legacyOnceCount);
            assertEquals(1, hal.currentCount);
            JSONArray updates = new JSONArray(locationResult(service.get(), "updates"));
            assertEquals(1, updates.length());
            assertEquals(30, updates.getJSONObject(0).getDouble("latitude"), 0);
            assertEquals(1, hal.callbacksDuringRemoval);
            assertFalse("Rejected callbacks should never reach the closed JSON writer",
                ShadowLog.getLogsForTag("LocationService").stream().anyMatch(item -> item.type == Log.ERROR));
        } finally {
            service.destroy();
        }
    }

    @Test public void locationMissingServiceAndNoFixReturnCompleteJson() throws Exception {
        var service = Robolectric.buildService(ShortLocationService.class).create();
        try {
            service.get().missingManager = true;
            assertTrue(new JSONObject(locationResult(service.get(), "last")).getString("API_ERROR").contains("unavailable"));
            service.get().missingManager = false;
            assertTrue(new JSONObject(locationResult(service.get(), "once")).getString("API_ERROR").contains("Timed out"));
            assertEquals(0, new JSONArray(locationResult(service.get(), "updates")).length());
        } finally {
            service.destroy();
        }
    }

    @Test public void locationServiceDestructionCancelsBothActiveRequestsWithoutWaitingForTimeout() throws Exception {
        var service = Robolectric.buildService(ShortLocationService.class).create();
        ShortLocationService locationService = service.get();
        locationService.timeoutMillis = 30_000;
        LocationHal hal = Shadow.extract(locationService.getSystemService(Context.LOCATION_SERVICE));
        HardwareApiResult once = new HardwareApiResult(new Intent().putExtra("request", "once"));
        HardwareApiResult updates = new HardwareApiResult(new Intent().putExtra("request", "updates"));
        try {
            locationService.onStartCommand(once.intent, 0, 1);
            locationService.onStartCommand(updates.intent, 0, 2);
            assertTrue(hal.currentRegistered.await(3, TimeUnit.SECONDS));
            assertTrue(hal.updatesRegistered.await(3, TimeUnit.SECONDS));
        } finally {
            service.destroy();
        }

        assertTrue(hal.signal.isCanceled());
        assertTrue(new JSONObject(once.await()).has("API_ERROR"));
        assertEquals(0, new JSONArray(updates.await()).length());
        assertEquals(1, hal.removeCount);
        assertEquals(2, locationService.threads.size());
        for (HandlerThread thread : locationService.threads) {
            thread.join(3000);
            assertFalse("Destroy must quit each request's handler thread", thread.isAlive());
        }
    }

    public static class TestLocationService extends LocationAPI.LocationService {
        final AtomicReference<HandlerThread> lastThread = new AtomicReference<>();
        final AtomicBoolean quitSafelyCalled = new AtomicBoolean();
        volatile CountDownLatch threadCreateStarted;
        volatile CountDownLatch threadCreateRelease;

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
    @Config(shadows = SyncResultReturner.class)
    public void locationServiceQuitsHandlerThreadOnRequestFailureAndStopsSelf() throws Exception {
        TestLocationService service = Robolectric.buildService(TestLocationService.class).create().get();
        LocationHal hal = Shadow.extract(service.getSystemService(Context.LOCATION_SERVICE));
        hal.failRegistration = true;

        service.onStartCommand(new Intent().putExtra("request", "once"), 0, 1);

        HandlerThread thread = service.lastThread.get();
        assertNotNull("Location thread should have been started", thread);
        assertTrue("locationThread.quitSafely() must run in finally when location registration throws",
            service.quitSafelyCalled.get());
        thread.join(3000);
        assertFalse("Location HandlerThread must exit after quitSafely()", thread.isAlive());
        assertFalse(SyncResultReturner.outputs.isEmpty());
        assertTrue(SyncResultReturner.outputs.get(0).contains("Failed to request location"));
        assertTrue("LocationService must call stopSelfResult when done", shadowOf(service).isStoppedBySelf());
    }

    @Test
    @Config(shadows = SyncResultReturner.class)
    public void locationServiceOverlappingFastRequestDoesNotStopInFlightRequest() throws Exception {
        TestLocationService service = Robolectric.buildService(TestLocationService.class).create().get();
        LocationHal hal = Shadow.extract(service.getSystemService(Context.LOCATION_SERVICE));
        hal.failRegistration = true;

        CountDownLatch req1Entered = new CountDownLatch(1);
        CountDownLatch req1Release = new CountDownLatch(1);
        service.threadCreateStarted = req1Entered;
        service.threadCreateRelease = req1Release;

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

    private static String locationResult(ShortLocationService service, String request) throws InterruptedException {
        return HardwareApiResult.run(new Intent().putExtra("request", request), intent -> service.onStartCommand(intent, 0, 1));
    }

    private static Location fix(double latitude) {
        Location location = new Location(LocationManager.GPS_PROVIDER);
        location.setLatitude(latitude);
        return location;
    }

    public static class ShortLocationService extends LocationAPI.LocationService {
        final List<HandlerThread> threads = new CopyOnWriteArrayList<>();
        boolean missingManager;
        long timeoutMillis = 10;

        @Override protected HandlerThread createLocationThread() {
            HandlerThread thread = super.createLocationThread();
            threads.add(thread);
            return thread;
        }

        @Override protected long locationTimeoutMillis() {
            return timeoutMillis;
        }

        @Override public Object getSystemService(String name) {
            return missingManager && LOCATION_SERVICE.equals(name) ? null : super.getSystemService(name);
        }
    }

    @Implements(LocationManager.class)
    public static class LocationHal extends ShadowLocationManager {
        final CountDownLatch currentRegistered = new CountDownLatch(1);
        final CountDownLatch updatesRegistered = new CountDownLatch(1);
        List<Location> current = List.of();
        List<Location> updates = List.of();
        Location lateUpdate;
        CancellationSignal signal;
        boolean failRegistration;
        int currentCount;
        int legacyOnceCount;
        int removeCount;
        int callbacksDuringRemoval;

        @Override @Implementation
        protected void getCurrentLocation(String provider, CancellationSignal signal, Executor executor,
                                          Consumer<Location> consumer) {
            if (failRegistration) {
                throw new SecurityException("location permission revoked");
            }
            this.signal = signal;
            currentCount++;
            currentRegistered.countDown();
            current.forEach(consumer);
        }

        @Override @Implementation
        public void requestSingleUpdate(String provider, LocationListener listener, Looper looper) {
            if (failRegistration) {
                throw new SecurityException("location permission revoked");
            }
            legacyOnceCount++;
            current.forEach(listener::onLocationChanged);
        }

        @Override @Implementation
        protected void requestLocationUpdates(String provider, long minTime, float minDistance,
                                              LocationListener listener, Looper looper) {
            updatesRegistered.countDown();
            updates.forEach(listener::onLocationChanged);
        }

        @Override @Implementation
        protected void removeUpdates(LocationListener listener) {
            removeCount++;
            if (lateUpdate != null) {
                // Deliver an already-dispatched callback at the latest point before the writer exits.
                listener.onLocationChanged(lateUpdate);
                callbacksDuringRemoval++;
            }
        }
    }
}
