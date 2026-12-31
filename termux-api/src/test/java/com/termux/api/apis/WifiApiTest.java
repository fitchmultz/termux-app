package com.termux.api.apis;

import android.Manifest;
import android.app.Application;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.location.LocationManager;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;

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
import org.robolectric.shadows.ShadowWifiInfo;
import org.robolectric.shadows.ShadowWifiManager;
import org.robolectric.shadows.WifiScanResultBuilder;

import java.util.List;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = BlockingLocalSocketShadow.class)
public class WifiApiTest {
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

    @Implements(WifiInfo.class)
    public static class NullSsidWifiInfo extends ShadowWifiInfo {
        @Implementation protected String getSSID() {
            return null;
        }
    }
}
