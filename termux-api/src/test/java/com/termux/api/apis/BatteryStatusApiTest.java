package com.termux.api.apis;

import android.app.Application;
import android.content.Intent;
import android.os.BatteryManager;

import com.termux.api.TermuxApiReceiver;
import com.termux.api.apis.LocationServiceTransportTest.BlockingLocalSocketShadow;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.List;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = BlockingLocalSocketShadow.class)
public class BatteryStatusApiTest {
    private final Application app = RuntimeEnvironment.getApplication();
    private final TermuxApiReceiver receiver = new TermuxApiReceiver();

    @After public void resetSockets() {
        BlockingLocalSocketShadow.reset();
    }

    // Robolectric requires sendStickyBroadcast() to populate sticky ACTION_BATTERY_CHANGED broadcasts.
    @SuppressWarnings("deprecation")
    private void sendStickyBatteryBroadcast(Intent intent) {
        app.sendStickyBroadcast(intent);
    }

    @Test public void batteryOmitsAbsentAndInvalidExtrasButKeepsMeaningfulZeroAndNegativeValues() throws Exception {
        sendStickyBatteryBroadcast(new Intent(Intent.ACTION_BATTERY_CHANGED));
        JSONObject noExtras = battery();
        for (String key : List.of("temperature", "voltage", "present", "level", "scale")) {
            assertFalse(key, noExtras.has(key));
        }
        assertEquals("UNKNOWN", noExtras.getString("health"));
        assertEquals("UNKNOWN", noExtras.getString("plugged"));

        sendStickyBatteryBroadcast(new Intent(Intent.ACTION_BATTERY_CHANGED)
            .putExtra(BatteryManager.EXTRA_LEVEL, -10).putExtra(BatteryManager.EXTRA_SCALE, -2)
            .putExtra(BatteryManager.EXTRA_VOLTAGE, 0));
        JSONObject invalidExtras = battery();
        assertFalse(invalidExtras.has("voltage"));
        assertFalse(invalidExtras.has("level"));
        assertFalse(invalidExtras.has("scale"));

        sendStickyBatteryBroadcast(new Intent(Intent.ACTION_BATTERY_CHANGED)
            .putExtra(BatteryManager.EXTRA_TEMPERATURE, -15).putExtra(BatteryManager.EXTRA_VOLTAGE, 4)
            .putExtra(BatteryManager.EXTRA_PRESENT, false).putExtra(BatteryManager.EXTRA_PLUGGED, 0)
            .putExtra(BatteryManager.EXTRA_LEVEL, 0).putExtra(BatteryManager.EXTRA_SCALE, 100));
        JSONObject valid = battery();
        assertEquals(-1.5, valid.getDouble("temperature"), 0);
        assertEquals(4000, valid.getInt("voltage"));
        assertFalse(valid.getBoolean("present"));
        assertEquals("UNPLUGGED", valid.getString("plugged"));
        assertEquals(0, valid.getInt("level"));
        assertEquals(100, valid.getInt("scale"));
    }

    @Test public void batteryCurrentUsesMicroamperesForBothPropertiesEvenBelowOneMilliamp() throws Exception {
        var hal = shadowOf(app.getSystemService(BatteryManager.class));
        for (int current : List.of(-999, 0, 350)) {
            hal.setIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW, current);
            hal.setIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE, -401);
            JSONObject battery = battery();
            assertEquals(current, battery.getInt("current"));
            assertEquals(-401, battery.getInt("current_average"));
        }
    }

    private JSONObject battery() throws Exception {
        return new JSONObject(HardwareApiResult.run(new Intent(), intent -> BatteryStatusAPI.onReceive(receiver, app, intent)));
    }
}
