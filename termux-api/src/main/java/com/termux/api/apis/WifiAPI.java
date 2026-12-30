package com.termux.api.apis;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.net.wifi.SupplicantState;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiSsid;
import android.text.TextUtils;
import android.util.JsonWriter;

import androidx.core.content.ContextCompat;

import com.termux.api.TermuxApiReceiver;
import com.termux.api.util.ResultReturner;
import com.termux.shared.logger.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;

public class WifiAPI {

    private static final String LOG_TAG = "WifiAPI";

    public static void onReceiveWifiConnectionInfo(TermuxApiReceiver apiReceiver, final Context context, final Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceiveWifiConnectionInfo");

        ResultReturner.returnData(apiReceiver, context, intent, new ResultReturner.ResultJsonWriter() {
            // termux-wifi-connectioninfo preserves legacy mac_address, IPv4, and synchronous connection-info CLI fields.
            @SuppressLint("HardwareIds")
            @SuppressWarnings("deprecation")
            @Override
            public void writeJson(JsonWriter out) throws Exception {
                WifiManager manager = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                out.beginObject();
                WifiInfo info = manager == null ? null : manager.getConnectionInfo();
                if (manager == null) {
                    out.name("API_ERROR").value("Wi-Fi service unavailable");
                } else if (info == null) {
                    out.name("API_ERROR").value("No current connection");
                } else {
                    out.name("bssid").value(info.getBSSID());
                    out.name("frequency_mhz").value(info.getFrequency());
                    int ip = info.getIpAddress();
                    out.name("ip").value(String.format(Locale.US, "%d.%d.%d.%d",
                        ip & 0xff, (ip >> 8) & 0xff, (ip >> 16) & 0xff, (ip >> 24) & 0xff));
                    out.name("link_speed_mbps").value(info.getLinkSpeed());
                    out.name("mac_address").value(info.getMacAddress());
                    out.name("network_id").value(info.getNetworkId());
                    out.name("rssi").value(info.getRssi());
                    String ssid = info.getSSID();
                    if (ssid != null && ssid.length() >= 2 && ssid.startsWith("\"") && ssid.endsWith("\"")) {
                        ssid = ssid.substring(1, ssid.length() - 1);
                    }
                    out.name("ssid").value(ssid);
                    out.name("ssid_hidden").value(info.getHiddenSSID());
                    SupplicantState supplicantState = info.getSupplicantState();
                    out.name("supplicant_state").value(supplicantState == null ? null : supplicantState.toString());
                }
                out.endObject();
            }
        });
    }

    static boolean isLocationEnabled(Context context) {
        LocationManager lm = (LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
        return lm != null && lm.isLocationEnabled();
    }

    public static void onReceiveWifiScanInfo(TermuxApiReceiver apiReceiver, final Context context, final Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceiveWifiScanInfo");

        ResultReturner.returnData(apiReceiver, context, intent, new ResultReturner.ResultJsonWriter() {
            @Override
            public void writeJson(JsonWriter out) throws Exception {
                WifiManager manager = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (manager == null) {
                    out.beginObject().name("API_ERROR").value("Wi-Fi service unavailable").endObject();
                    return;
                }
                if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION)
                        != PackageManager.PERMISSION_GRANTED) {
                    out.beginObject().name("API_ERROR").value("Location permission not granted").endObject();
                    return;
                }
                List<ScanResult> scans = manager.getScanResults();
                if (scans == null) {
                    out.beginObject().name("API_ERROR").value("Failed getting scan results").endObject();
                } else if (scans.isEmpty() && !isLocationEnabled(context)) {
                    String errorMessage = "Location needs to be enabled on the device";
                    out.beginObject().name("API_ERROR").value(errorMessage).endObject();
                } else {
                    out.beginArray();
                    for (ScanResult scan : scans) {
                        out.beginObject();
                        out.name("bssid").value(scan.BSSID);
                        out.name("frequency_mhz").value(scan.frequency);
                        out.name("rssi").value(scan.level);
                        WifiSsid wifiSsid = scan.getWifiSsid();
                        String ssid = wifiSsid != null
                            ? new String(wifiSsid.getBytes(), StandardCharsets.UTF_8) : "";
                        out.name("ssid").value(ssid);
                        out.name("timestamp").value(scan.timestamp);

                        int channelWidth = scan.channelWidth;
                        String channelWidthMhz = "???";
                        switch (channelWidth) {
                            case ScanResult.CHANNEL_WIDTH_20MHZ:
                                channelWidthMhz = "20";
                                break;
                            case ScanResult.CHANNEL_WIDTH_40MHZ:
                                channelWidthMhz = "40";
                                break;
                            case ScanResult.CHANNEL_WIDTH_80MHZ:
                                channelWidthMhz = "80";
                                break;
                            case ScanResult.CHANNEL_WIDTH_80MHZ_PLUS_MHZ:
                                channelWidthMhz = "80+80";
                                break;
                            case ScanResult.CHANNEL_WIDTH_160MHZ:
                                channelWidthMhz = "160";
                                break;
                            case ScanResult.CHANNEL_WIDTH_320MHZ:
                                channelWidthMhz = "320";
                                break;
                        }
                        out.name("channel_bandwidth_mhz").value(channelWidthMhz);
                        if (channelWidth != ScanResult.CHANNEL_WIDTH_20MHZ) {
                            // centerFreq0 says "Not used if the AP bandwidth is 20 MHz".
                            out.name("center_frequency_mhz").value(scan.centerFreq0);
                        }
                        if (!TextUtils.isEmpty(scan.capabilities)) {
                            out.name("capabilities").value(scan.capabilities);
                        }
                        writeLegacyPasspointNames(out, scan);
                        out.endObject();
                    }
                    out.endArray();
                }
            }
        });
    }

    // Passpoint operator/venue names on ScanResult have no direct non-deprecated replacement for CLI output.
    @SuppressWarnings("deprecation")
    private static void writeLegacyPasspointNames(JsonWriter out, ScanResult scan) throws IOException {
        if (!TextUtils.isEmpty(scan.operatorFriendlyName)) {
            out.name("operator_name").value(scan.operatorFriendlyName.toString());
        }
        if (!TextUtils.isEmpty(scan.venueName)) {
            out.name("venue_name").value(scan.venueName.toString());
        }
    }

    public static void onReceiveWifiEnable(TermuxApiReceiver apiReceiver, final Context context, final Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceiveWifiEnable");

        ResultReturner.returnData(apiReceiver, context, intent, new ResultReturner.ResultJsonWriter() {
            // termux-wifi-enable preserves the legacy setWifiEnabled() CLI contract; no public replacement exists.
            @SuppressWarnings("deprecation")
            @Override
            public void writeJson(JsonWriter out) throws Exception {
                WifiManager manager = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                boolean state = intent.getBooleanExtra("enabled", false);
                out.beginObject();
                if (manager == null) {
                    out.name("API_ERROR").value("Wi-Fi service unavailable");
                } else {
                    try {
                        if (manager.setWifiEnabled(state)) {
                            out.name("enabled").value(state);
                        } else {
                            out.name("API_ERROR").value("Wi-Fi state change was rejected");
                        }
                    } catch (SecurityException e) {
                        out.name("API_ERROR").value("Permission denied changing Wi-Fi state");
                    }
                }
                out.endObject();
            }
        });
    }

}
