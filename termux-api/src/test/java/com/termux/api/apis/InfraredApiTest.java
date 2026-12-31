package com.termux.api.apis;

import android.app.Application;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.hardware.ConsumerIrManager;
import android.hardware.ConsumerIrManager.CarrierFrequencyRange;

import com.termux.api.TermuxApiReceiver;
import com.termux.api.apis.LocationServiceTransportTest.BlockingLocalSocketShadow;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;

import java.util.List;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = {
    BlockingLocalSocketShadow.class,
    InfraredApiTest.IrHal.class
})
public class InfraredApiTest {
    private final Application app = RuntimeEnvironment.getApplication();
    private final TermuxApiReceiver receiver = new TermuxApiReceiver();

    @After public void resetSockets() {
        BlockingLocalSocketShadow.reset();
    }

    @Test public void infraredReportsMissingServiceAndSkipsNullCarrierRanges() throws Exception {
        Context missing = HardwareApiResult.withoutService(app, Context.CONSUMER_IR_SERVICE);
        assertTrue(new JSONObject(frequencies(missing)).has("API_ERROR"));
        assertTrue(transmit(missing, 38000, 100).has("API_ERROR"));

        ConsumerIrManager manager = Shadow.newInstanceOf(ConsumerIrManager.class);
        IrHal hal = Shadow.extract(manager);
        hal.ranges = new CarrierFrequencyRange[]{null, manager.new CarrierFrequencyRange(36000, 40000)};
        Context context = infraredContext(manager);
        JSONArray ranges = new JSONArray(frequencies(context));
        assertEquals(1, ranges.length());
        assertEquals(36000, ranges.getJSONObject(0).getInt("min"));
        assertEquals(40000, ranges.getJSONObject(0).getInt("max"));
        hal.ranges = null;
        assertTrue(new JSONObject(frequencies(context)).has("API_ERROR"));
        hal.failure = new UnsupportedOperationException("carrier frequencies unavailable");
        assertTrue(new JSONObject(frequencies(context)).getString("API_ERROR").contains("carrier frequencies unavailable"));
    }

    @Test public void infraredValidatesFrequencySlicesAndTotalBeforeCallingTheTransmitter() throws Exception {
        ConsumerIrManager manager = Shadow.newInstanceOf(ConsumerIrManager.class);
        IrHal hal = Shadow.extract(manager);
        Context context = infraredContext(manager);
        record Request(int frequency, int... pattern) {}
        for (Request request : List.of(new Request(0, 100), new Request(38000),
                new Request(38000, 10, 0), new Request(38000, 1_500_000, 500_001),
                new Request(38000, Integer.MAX_VALUE, Integer.MAX_VALUE))) {
            assertTrue(transmit(context, request.frequency(), request.pattern()).has("API_ERROR"));
        }
        assertEquals(0, hal.transmissions);

        assertEquals(0, transmit(context, 38000, 1_500_000, 500_000).length());
        assertEquals(1, hal.transmissions);
        assertEquals(38000, hal.lastCarrierFrequency);
        assertArrayEquals(new int[]{1_500_000, 500_000}, hal.lastPattern);
    }

    @Test public void infraredReportsHalExceptionsAsCliErrors() throws Exception {
        ConsumerIrManager manager = Shadow.newInstanceOf(ConsumerIrManager.class);
        IrHal hal = Shadow.extract(manager);
        Context context = infraredContext(manager);
        for (RuntimeException failure : List.of(new UnsupportedOperationException("no HAL"),
                new IllegalArgumentException("unsupported carrier"), new SecurityException("IR permission denied"))) {
            hal.failure = failure;
            assertTrue(transmit(context, 38000, 100).getString("API_ERROR").contains(failure.getMessage()));
        }
        assertEquals(3, hal.transmissions);
    }

    private String frequencies(Context context) throws Exception {
        return HardwareApiResult.run(new Intent(), intent -> InfraredAPI.onReceiveCarrierFrequency(receiver, context, intent));
    }

    private JSONObject transmit(Context context, int frequency, int... pattern) throws Exception {
        return new JSONObject(HardwareApiResult.run(new Intent().putExtra("frequency", frequency).putExtra("pattern", pattern),
            intent -> InfraredAPI.onReceiveTransmit(receiver, context, intent)));
    }

    private Context infraredContext(ConsumerIrManager manager) {
        return new ContextWrapper(app) {
            @Override public Object getSystemService(String name) {
                return CONSUMER_IR_SERVICE.equals(name) ? manager : super.getSystemService(name);
            }
        };
    }

    @Implements(ConsumerIrManager.class)
    public static class IrHal {
        CarrierFrequencyRange[] ranges;
        RuntimeException failure;
        int transmissions;
        int lastCarrierFrequency;
        int[] lastPattern;

        @Implementation protected boolean hasIrEmitter() {
            return true;
        }

        @Implementation protected CarrierFrequencyRange[] getCarrierFrequencies() {
            if (failure != null) {
                throw failure;
            }
            return ranges;
        }

        @Implementation protected void transmit(int frequency, int[] pattern) {
            transmissions++;
            if (failure != null) {
                throw failure;
            }
            lastCarrierFrequency = frequency;
            lastPattern = pattern.clone();
        }
    }
}
