package com.termux.api.apis;

import android.Manifest;
import android.app.AppOpsManager;
import android.app.Application;
import android.content.ContentResolver;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.location.LocationManager;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Process;
import android.provider.Settings;

import com.termux.api.TermuxApiReceiver;
import com.termux.api.apis.LocationServiceTransportTest.BlockingLocalSocketShadow;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowSettings;
import org.robolectric.shadows.ShadowWifiInfo;
import org.robolectric.shadows.ShadowWifiManager;
import org.robolectric.shadows.WifiScanResultBuilder;
import org.robolectric.util.reflector.Direct;
import org.robolectric.util.reflector.ForType;
import org.robolectric.util.reflector.Static;

import java.util.List;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;
import static org.robolectric.util.reflector.Reflector.reflector;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = BlockingLocalSocketShadow.class)
public class WifiBatteryAndBrightnessApiTest {
    private final Application app = RuntimeEnvironment.getApplication();
    private final TermuxApiReceiver receiver = new TermuxApiReceiver();

    @Before public void setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION);
    }

    @After public void resetSockets() {
        BlockingLocalSocketShadow.reset();
    }

    @Test public void wifiConnectionPreservesInternalAndUnpairedSsidQuotes() throws Exception {
        WifiInfo info = ShadowWifiInfo.newInstance();
        shadowOf(info).setSSID("Kitchen \"guest\"");
        wifiHal().setConnectionInfo(info);
        JSONObject connection = wifiConnection(app);
        assertEquals("Kitchen \"guest\"", connection.getString("ssid"));

        shadowOf(info).setSSID("\"Office");
        assertEquals("\"Office", wifiConnection(app).getString("ssid"));
    }

    @Test
    @Config(shadows = NullSsidWifiInfo.class)
    public void wifiConnectionReturnsNullFieldsAndReportsMissingManager() throws Exception {
        WifiInfo info = ShadowWifiInfo.newInstance();
        shadowOf(info).setSupplicantState(null);
        wifiHal().setConnectionInfo(info);

        JSONObject connection = wifiConnection(app);
        assertEquals(JSONObject.NULL, connection.get("ssid"));
        assertEquals(JSONObject.NULL, connection.get("supplicant_state"));
        assertTrue(wifiConnection(HardwareApiResult.withoutService(app, Context.WIFI_SERVICE)).has("API_ERROR"));
    }

    @Test public void wifiScanUsesGlobalLocationRatherThanGpsAndRecognizesWifi7Bandwidth() throws Exception {
        LocationManager location = app.getSystemService(LocationManager.class);
        var locationHal = shadowOf(location);
        locationHal.setLocationEnabled(true);
        locationHal.setProviderEnabled(LocationManager.GPS_PROVIDER, false);
        assertTrue(location.isLocationEnabled());
        assertFalse(location.isProviderEnabled(LocationManager.GPS_PROVIDER));

        wifiHal().setScanResults(List.of());
        assertEquals(0, new JSONArray(wifiScan(app)).length());
        assertTrue(new JSONObject(wifiScan(HardwareApiResult.withoutService(app, Context.LOCATION_SERVICE))).has("API_ERROR"));
        assertTrue(new JSONObject(wifiScan(HardwareApiResult.withoutService(app, Context.WIFI_SERVICE))).has("API_ERROR"));

        wifiHal().setScanResults(List.of(new WifiScanResultBuilder()
            .setSsid("\"Wi-Fi 7\"").setFrequency(6115).setCenterFreq0(6105)
            .setChannelWidth(ScanResult.CHANNEL_WIDTH_320MHZ).build()));
        JSONObject accessPoint = new JSONArray(wifiScan(app)).getJSONObject(0);
        assertEquals("320", accessPoint.getString("channel_bandwidth_mhz"));
        assertEquals(6115, accessPoint.getInt("frequency_mhz"));
        assertEquals(6105, accessPoint.getInt("center_frequency_mhz"));
    }

    @Test public void wifiToggleUsesApplicationManagerAndDistinguishesRejectedAndDeniedRequests() throws Exception {
        Context wrapped = new ContextWrapper(app) {
            @Override public Object getSystemService(String name) {
                if (Context.WIFI_SERVICE.equals(name)) {
                    throw new AssertionError("Wi-Fi must use the application context");
                }
                return super.getSystemService(name);
            }
        };
        WifiManager wifi = app.getSystemService(WifiManager.class);
        assertTrue(wifiToggle(wrapped, true).getBoolean("enabled"));
        assertTrue(wifi.isWifiEnabled());

        wifiHal().setWifiModifiable(false);
        assertTrue(wifiToggle(wrapped, false).has("API_ERROR"));
        assertTrue(wifi.isWifiEnabled());

        wifiHal().setWifiModifiable(true);
        wifiHal().setAccessWifiStatePermission(false);
        assertTrue(wifiToggle(wrapped, false).getString("API_ERROR").contains("Permission denied"));
        wifiHal().setAccessWifiStatePermission(true);
        assertTrue(wifi.isWifiEnabled());
        assertTrue(wifiToggle(HardwareApiResult.withoutService(app, Context.WIFI_SERVICE), false).has("API_ERROR"));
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

    @Test public void brightnessAutoOnlyPreservesTheSavedBrightness() throws Exception {
        setWriteSettingsMode(AppOpsManager.MODE_ALLOWED);
        ContentResolver resolver = app.getContentResolver();
        assertTrue(Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS, 172));

        assertEquals("", brightness(new Intent().putExtra("auto", true)));
        assertEquals(172, Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS));
        assertEquals(Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC,
            Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE));
        assertEquals("", brightness(new Intent().putExtra("brightness", 340)));
        assertEquals(255, Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS));
    }

    @Test public void brightnessReturnsErrorWithoutModifyingSettingsWhenPermissionIsDenied() throws Exception {
        ContentResolver resolver = app.getContentResolver();
        assertTrue(Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS, 140));
        setWriteSettingsMode(AppOpsManager.MODE_IGNORED);
        assertFalse(Settings.System.canWrite(app));

        assertTrue(brightness(new Intent().putExtra("brightness", 20)).contains("modify system settings"));
        assertEquals(140, Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS));
    }

    @Test
    @Config(shadows = RefusingSettings.class)
    public void brightnessAcceptsUnchangedSettingsAcrossConsecutiveManualCommands() throws Exception {
        setWriteSettingsMode(AppOpsManager.MODE_ALLOWED);
        ContentResolver resolver = app.getContentResolver();
        Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE,
            Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC);

        for (int level : List.of(100, 200, 200)) {
            assertEquals("", brightness(new Intent().putExtra("auto", false).putExtra("brightness", level)));
            assertEquals(Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL,
                Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE));
            assertEquals(level, Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS));
        }
    }

    @Test
    @Config(shadows = RefusingSettings.class)
    public void brightnessReportsBothRejectedSettingsAndProviderExceptions() throws Exception {
        setWriteSettingsMode(AppOpsManager.MODE_ALLOWED);
        assertTrue(Settings.System.canWrite(app));
        ContentResolver resolver = app.getContentResolver();
        Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS, 140);
        RefusingSettings.rejectedKey = Settings.System.SCREEN_BRIGHTNESS_MODE;
        RefusingSettings.failure = null;
        try {
            assertTrue(brightness(new Intent().putExtra("auto", true)).contains("brightness mode"));
            RefusingSettings.rejectedKey = Settings.System.SCREEN_BRIGHTNESS;
            assertTrue(brightness(new Intent().putExtra("brightness", 50)).contains("ERROR:"));
            assertEquals(140, Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS));
            for (RuntimeException e : List.of(new SecurityException("permission revoked"),
                    new IllegalArgumentException("provider rejected value"))) {
                RefusingSettings.failure = e;
                assertTrue(brightness(new Intent().putExtra("brightness", 50)).contains(e.getMessage()));
            }
        } finally {
            RefusingSettings.rejectedKey = null;
            RefusingSettings.failure = null;
        }
    }

    private ShadowWifiManager wifiHal() {
        return shadowOf(app.getSystemService(WifiManager.class));
    }

    private JSONObject wifiConnection(Context context) throws Exception {
        return new JSONObject(HardwareApiResult.run(new Intent(), intent -> WifiAPI.onReceiveWifiConnectionInfo(receiver, context, intent)));
    }

    private String wifiScan(Context context) throws Exception {
        return HardwareApiResult.run(new Intent(), intent -> WifiAPI.onReceiveWifiScanInfo(receiver, context, intent));
    }

    private JSONObject wifiToggle(Context context, boolean state) throws Exception {
        return new JSONObject(HardwareApiResult.run(new Intent().putExtra("enabled", state),
            intent -> WifiAPI.onReceiveWifiEnable(receiver, context, intent)));
    }

    private JSONObject battery() throws Exception {
        return new JSONObject(HardwareApiResult.run(new Intent(), intent -> BatteryStatusAPI.onReceive(receiver, app, intent)));
    }

    private String brightness(Intent request) throws Exception {
        return HardwareApiResult.run(request, intent -> BrightnessAPI.onReceive(receiver, app, intent));
    }

    private void setWriteSettingsMode(int mode) {
        shadowOf(app.getSystemService(AppOpsManager.class))
            .setMode(AppOpsManager.OPSTR_WRITE_SETTINGS, Process.myUid(), app.getPackageName(), mode);
    }

    @Implements(WifiInfo.class)
    public static class NullSsidWifiInfo extends ShadowWifiInfo {
        @Implementation protected String getSSID() {
            return null;
        }
    }

    @Implements(Settings.System.class)
    public static class RefusingSettings extends ShadowSettings.ShadowSystem {
        static String rejectedKey;
        static RuntimeException failure;

        @Implementation protected static boolean putInt(ContentResolver resolver, String key, int value) {
            if (key.equals(rejectedKey)) {
                if (failure != null) {
                    throw failure;
                }
                return false;
            }
            // Android's SettingsProvider can report no change as false.
            if (Settings.System.getInt(resolver, key, Integer.MIN_VALUE) == value) {
                return false;
            }
            return reflector(DirectSettings.class).putInt(resolver, key, value);
        }
    }

    @ForType(Settings.System.class)
    interface DirectSettings {
        @Direct @Static boolean putInt(ContentResolver resolver, String key, int value);
    }
}
