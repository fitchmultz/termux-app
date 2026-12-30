package com.termux.api.apis;

import android.Manifest;
import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.CancellationSignal;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Log;

import com.termux.api.apis.LocationServiceTransportTest.BlockingLocalSocketShadow;
import com.termux.api.apis.SensorAPI.SensorReaderService;
import com.termux.api.util.ResultReturner;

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
import org.robolectric.shadows.ShadowSensor;
import org.robolectric.shadows.ShadowSensorManager;
import org.robolectric.util.ReflectionHelpers;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = {
    BlockingLocalSocketShadow.class, LocationAndSensorApiHardeningTest.LocationHal.class
})
public class LocationAndSensorApiHardeningTest {
    private final Application app = RuntimeEnvironment.getApplication();

    @Before public void setUp() {
        ResultReturner.setContext(app);
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_BACKGROUND_LOCATION,
            Manifest.permission.ACCESS_FINE_LOCATION);
    }

    @After public void resetSockets() {
        BlockingLocalSocketShadow.reset();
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

    @Test public void sensorCommandsReportMissingServiceAndStopAfterReturningTheirResult() throws Exception {
        for (String command : List.of("list", "sensors")) {
            var controller = Robolectric.buildService(NoSensorService.class).create();
            try {
                NoSensorService service = controller.get();
                String result = HardwareApiResult.run(new Intent(command), intent -> service.onStartCommand(intent, 0, 1));
                assertTrue(result.contains("Sensor service unavailable"));
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                while (!shadowOf(service).isStoppedBySelf() && System.nanoTime() < deadline) {
                    Thread.sleep(5);
                }
                assertTrue(shadowOf(service).isStoppedBySelf());
                assertNull(SensorReaderService.outputWriter);
            } finally {
                controller.destroy();
            }
        }
    }

    @Test public void sensorMatchingTrimsNamesAndNeverUsesBlankTokensAsWildcards() {
        SensorManager manager = app.getSystemService(SensorManager.class);
        ShadowSensorManager hal = shadowOf(manager);
        Sensor shortName = sensor("X", Sensor.TYPE_LIGHT);
        Sensor rotation = sensor("Rotation Vector", Sensor.TYPE_ROTATION_VECTOR);
        hal.addSensor(shortName);
        hal.addSensor(rotation);
        try {
            for (Intent intent : List.of(new Intent(), new Intent().putExtra("sensors", (String) null),
                    new Intent().putExtra("sensors", ""), new Intent().putExtra("sensors", "foo,"),
                    new Intent().putExtra("sensors", ", ,"))) {
                assertTrue(SensorReaderService.getSensorsToListenTo(manager,
                    SensorReaderService.getUserRequestedSensors(intent), intent).isEmpty());
            }
            Intent intent = new Intent().putExtra("sensors", " Rotation , ,");
            assertEquals(List.of(rotation), SensorReaderService.getSensorsToListenTo(manager,
                SensorReaderService.getUserRequestedSensors(intent), intent));
        } finally {
            manager.unregisterListener(SensorReaderService.sensorEventListener);
        }
    }

    @Test public void sensorRegistrationFailureDoesNotStartAnEmptyStream() throws Exception {
        SensorManager manager = app.getSystemService(SensorManager.class);
        ShadowSensorManager hal = shadowOf(manager);
        hal.addSensor(sensor("Light", Sensor.TYPE_LIGHT));
        hal.setForceListenersToFail(true);

        var controller = Robolectric.buildService(SensorReaderService.class).create();
        try {
            SensorReaderService service = controller.get();
            for (boolean all : List.of(true, false)) {
                Intent request = new Intent("sensors").putExtra("all", all).putExtra("sensors", "Light");
                String reply = HardwareApiResult.run(request, intent -> service.onStartCommand(intent, 0, all ? 1 : 2));
                assertTrue(reply.contains("No valid sensors were registered"));
                assertFalse(hal.hasListener(SensorReaderService.sensorEventListener));
                assertNull(SensorReaderService.outputWriter);
            }
        } finally {
            controller.destroy();
        }
    }

    @Test public void sensorEventPreservesFiniteValuesAndSkipsEventsWithoutSensorIdentityOrValues() throws Exception {
        var service = Robolectric.buildService(SensorReaderService.class).create();
        try {
            SensorReaderService.clearSensorValues();
            var listener = SensorReaderService.sensorEventListener;
            SensorEvent event = event(4);
            listener.onSensorChanged(null);
            listener.onSensorChanged(event);
            event.sensor = sensor(null, Sensor.TYPE_ACCELEROMETER);
            listener.onSensorChanged(event);
            SensorEvent noValues = event(1);
            noValues.sensor = sensor("No values", Sensor.TYPE_LIGHT);
            ReflectionHelpers.setField(noValues, "values", null);
            listener.onSensorChanged(noValues);
            assertEquals(0, SensorReaderService.sensorReadout.length());

            event.sensor = sensor("Accelerometer", Sensor.TYPE_ACCELEROMETER);
            event.values[0] = Float.NaN;
            event.values[1] = 1.5f;
            event.values[2] = Float.POSITIVE_INFINITY;
            event.values[3] = Float.NEGATIVE_INFINITY;
            listener.onSensorChanged(event);
            JSONArray values = SensorReaderService.sensorReadout.getJSONObject("Accelerometer").getJSONArray("values");
            assertEquals("[null,1.5,null,null]", values.toString());
            assertEquals(1, SensorReaderService.semaphore.availablePermits());
        } finally {
            service.destroy();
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

    private static Sensor sensor(String name, int type) {
        Sensor sensor = ShadowSensor.newInstance(type);
        ReflectionHelpers.setField(sensor, "mName", name);
        return sensor;
    }

    private static SensorEvent event(int size) {
        return ReflectionHelpers.callConstructor(SensorEvent.class, ReflectionHelpers.ClassParameter.from(int.class, size));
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

    public static class NoSensorService extends SensorReaderService {
        @Override public Context getApplicationContext() {
            return HardwareApiResult.withoutService(super.getApplicationContext(), SENSOR_SERVICE);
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
        int currentCount;
        int legacyOnceCount;
        int removeCount;
        int callbacksDuringRemoval;

        @Override @Implementation
        protected void getCurrentLocation(String provider, CancellationSignal signal, Executor executor,
                                          Consumer<Location> consumer) {
            this.signal = signal;
            currentCount++;
            currentRegistered.countDown();
            current.forEach(consumer);
        }

        @Override @Implementation
        public void requestSingleUpdate(String provider, LocationListener listener, Looper looper) {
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
