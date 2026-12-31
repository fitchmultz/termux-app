package com.termux.api.apis;

import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorManager;

import com.termux.api.apis.LocationServiceTransportTest.BlockingLocalSocketShadow;
import com.termux.api.apis.SensorAPI.SensorReaderService;

import org.json.JSONArray;
import org.json.JSONObject;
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

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = BlockingLocalSocketShadow.class)
public class SensorApiInputTest {

    private final Application app = RuntimeEnvironment.getApplication();

    @After
    public void resetSockets() {
        BlockingLocalSocketShadow.reset();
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
            assertEquals(4, values.length());
            assertEquals(JSONObject.NULL, values.get(0));
            assertEquals(1.5, values.getDouble(1), 0);
            assertEquals(JSONObject.NULL, values.get(2));
            assertEquals(JSONObject.NULL, values.get(3));
            assertEquals(1, SensorReaderService.semaphore.availablePermits());
        } finally {
            service.destroy();
        }
    }

    private static Sensor sensor(String name, int type) {
        return SensorBuilder.newBuilder().setType(type).setName(name).build();
    }

    private static SensorEvent event(int size) {
        return ReflectionHelpers.callConstructor(SensorEvent.class, ReflectionHelpers.ClassParameter.from(int.class, size));
    }

    public static class NoSensorService extends SensorReaderService {
        @Override public Context getApplicationContext() {
            return HardwareApiResult.withoutService(super.getApplicationContext(), SENSOR_SERVICE);
        }
    }
}
