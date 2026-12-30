package com.termux.api.apis;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.telephony.CellInfo;
import android.telephony.CellInfoCdma;
import android.telephony.CellInfoGsm;
import android.telephony.CellInfoLte;
import android.telephony.CellInfoWcdma;
import android.telephony.CellInfoNr;
import android.telephony.CellIdentityNr;
import android.telephony.CellSignalStrength;
import android.telephony.CellSignalStrengthNr;
import android.telephony.TelephonyManager;
import android.util.JsonWriter;

import androidx.annotation.RequiresPermission;

import com.termux.api.TermuxApiReceiver;
import com.termux.api.util.ResultReturner;
import com.termux.shared.logger.Logger;

import java.io.IOException;

import java.util.List;

/**
 * Exposing {@link android.telephony.TelephonyManager}.
 */
public class TelephonyAPI {

    private static final String LOG_TAG = "TelephonyAPI";

    private static void writeIfKnown(JsonWriter out, String name, int value) throws IOException {
        if (value != CellInfo.UNAVAILABLE) out.name(name).value(value);
    }
    private static void writeAsuIfKnown(JsonWriter out, CellSignalStrength strength) throws IOException {
        int asu = strength.getAsuLevel();
        // Android reports undetectable ASU as 99, or 255 when based on WCDMA RSCP.
        if (asu != 99 && asu != 255) writeIfKnown(out, "asu", asu);
    }
    private static void writeIfKnown(JsonWriter out, String name, long value) throws IOException {
        if (value != Long.MAX_VALUE) out.name(name).value(value);
    }
    private static void writeIfKnown(JsonWriter out, String name, int[] value) throws IOException {
        if (value != null) {
                out.name(name);
                out.beginArray();
                for (int i = 0; i < value.length; i++) out.value(value[i]);
                out.endArray();

        }
    }

    public static void onReceiveTelephonyCellInfo(TermuxApiReceiver apiReceiver, final Context context, final Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceiveTelephonyCellInfo");

        ResultReturner.returnData(apiReceiver, intent, new ResultReturner.ResultJsonWriter() {
            @Override
            public void writeJson(JsonWriter out) throws Exception {
                TelephonyManager manager = (TelephonyManager) context.getSystemService(Context.TELEPHONY_SERVICE);
                if (manager == null) {
                    out.beginObject()
                            .name("API_ERROR").value("TelephonyManager not available")
                            .endObject();
                    return;
                }

                List<CellInfo> cellInfoData;
                try {
                    cellInfoData = manager.getAllCellInfo();
                } catch (SecurityException e) {
                    Logger.logStackTraceWithMessage(LOG_TAG, "Failed to get cell info", e);
                    String detail = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                    out.beginObject()
                            .name("API_ERROR").value("Failed to get cell info: " + detail)
                            .endObject();
                    return;
                }

                out.beginArray();

                if (cellInfoData != null) {
                    for (CellInfo cellInfo : cellInfoData) {
                        out.beginObject();
                        if (cellInfo instanceof CellInfoGsm) {
                            CellInfoGsm gsmInfo = (CellInfoGsm) cellInfo;
                            out.name("type").value("gsm");
                            out.name("registered").value(cellInfo.isRegistered());

                            writeAsuIfKnown(out, gsmInfo.getCellSignalStrength());
                            writeIfKnown(out, "dbm", gsmInfo.getCellSignalStrength().getDbm());
                            writeIfKnown(out, "level", gsmInfo.getCellSignalStrength().getLevel());

                            writeIfKnown(out, "cid", gsmInfo.getCellIdentity().getCid());
                            writeIfKnown(out, "lac", gsmInfo.getCellIdentity().getLac());
                            writeIfKnown(out, "mcc", gsmInfo.getCellIdentity().getMcc());
                            writeIfKnown(out, "mnc", gsmInfo.getCellIdentity().getMnc());
                        } else if (cellInfo instanceof CellInfoLte) {
                            CellInfoLte lteInfo = (CellInfoLte) cellInfo;
                            out.name("type").value("lte");
                            out.name("registered").value(cellInfo.isRegistered());

                            writeAsuIfKnown(out, lteInfo.getCellSignalStrength());
                            writeIfKnown(out, "dbm", lteInfo.getCellSignalStrength().getDbm());
                            writeIfKnown(out, "level", lteInfo.getCellSignalStrength().getLevel());
                            writeIfKnown(out, "timing_advance", lteInfo.getCellSignalStrength().getTimingAdvance());

                            writeIfKnown(out, "ci", lteInfo.getCellIdentity().getCi());
                            writeIfKnown(out, "pci", lteInfo.getCellIdentity().getPci());
                            writeIfKnown(out, "tac", lteInfo.getCellIdentity().getTac());
                            writeIfKnown(out, "mcc", lteInfo.getCellIdentity().getMcc());
                            writeIfKnown(out, "mnc", lteInfo.getCellIdentity().getMnc());

                            writeIfKnown(out, "rsrp", lteInfo.getCellSignalStrength().getRsrp());
                            writeIfKnown(out, "rsrq", lteInfo.getCellSignalStrength().getRsrq());

                            writeIfKnown(out, "rssi", lteInfo.getCellSignalStrength().getRssi());

                            writeIfKnown(out, "bands", lteInfo.getCellIdentity().getBands());
                        } else if (cellInfo instanceof CellInfoNr nrInfo) {
                            CellIdentityNr nrcellIdent = (CellIdentityNr) nrInfo.getCellIdentity();
                            CellSignalStrength ssInfo = nrInfo.getCellSignalStrength();
                            out.name("type").value("nr");
                            out.name("registered").value(cellInfo.isRegistered());

                            writeAsuIfKnown(out, ssInfo);
                            writeIfKnown(out, "dbm", ssInfo.getDbm());
                            writeIfKnown(out, "level", ssInfo.getLevel());
                            writeIfKnown(out, "nci", nrcellIdent.getNci());
                            writeIfKnown(out, "pci", nrcellIdent.getPci());
                            writeIfKnown(out, "tac", nrcellIdent.getTac());
                            out.name("mcc").value(nrcellIdent.getMccString());
                            out.name("mnc").value(nrcellIdent.getMncString());
                            if (ssInfo instanceof  CellSignalStrengthNr) {
                                CellSignalStrengthNr nrssInfo = (CellSignalStrengthNr) ssInfo;
                                writeIfKnown(out, "csi_rsrp", nrssInfo.getCsiRsrp());
                                writeIfKnown(out, "csi_rsrq", nrssInfo.getCsiRsrq());
                                writeIfKnown(out, "csi_sinr", nrssInfo.getCsiSinr());
                                writeIfKnown(out, "ss_rsrp", nrssInfo.getSsRsrp());
                                writeIfKnown(out, "ss_rsrq", nrssInfo.getSsRsrq());
                                writeIfKnown(out, "ss_sinr", nrssInfo.getSsSinr());
                            }
                            writeIfKnown(out, "bands", nrcellIdent.getBands());
                        } else if (cellInfo instanceof CellInfoCdma) {
                            CellInfoCdma cdmaInfo = (CellInfoCdma) cellInfo;
                            out.name("type").value("cdma");
                            out.name("registered").value(cellInfo.isRegistered());

                            writeAsuIfKnown(out, cdmaInfo.getCellSignalStrength());
                            writeIfKnown(out, "dbm", cdmaInfo.getCellSignalStrength().getDbm());
                            writeIfKnown(out, "level", cdmaInfo.getCellSignalStrength().getLevel());
                            writeIfKnown(out, "cdma_dbm", cdmaInfo.getCellSignalStrength().getCdmaDbm());
                            writeIfKnown(out, "cdma_ecio", cdmaInfo.getCellSignalStrength().getCdmaEcio());
                            writeIfKnown(out, "cdma_level", cdmaInfo.getCellSignalStrength().getCdmaLevel());
                            writeIfKnown(out, "evdo_dbm", cdmaInfo.getCellSignalStrength().getEvdoDbm());
                            writeIfKnown(out, "evdo_ecio", cdmaInfo.getCellSignalStrength().getEvdoEcio());
                            writeIfKnown(out, "evdo_level", cdmaInfo.getCellSignalStrength().getEvdoLevel());
                            writeIfKnown(out, "evdo_snr", cdmaInfo.getCellSignalStrength().getEvdoSnr());

                            writeIfKnown(out, "basestation", cdmaInfo.getCellIdentity().getBasestationId());
                            writeIfKnown(out, "latitude", cdmaInfo.getCellIdentity().getLatitude());
                            writeIfKnown(out, "longitude", cdmaInfo.getCellIdentity().getLongitude());
                            writeIfKnown(out, "network", cdmaInfo.getCellIdentity().getNetworkId());
                            writeIfKnown(out, "system", cdmaInfo.getCellIdentity().getSystemId());
                        } else if (cellInfo instanceof CellInfoWcdma) {
                            CellInfoWcdma wcdmaInfo = (CellInfoWcdma) cellInfo;
                            out.name("type").value("wcdma");
                            out.name("registered").value(cellInfo.isRegistered());

                            writeAsuIfKnown(out, wcdmaInfo.getCellSignalStrength());
                            writeIfKnown(out, "dbm", wcdmaInfo.getCellSignalStrength().getDbm());
                            writeIfKnown(out, "level", wcdmaInfo.getCellSignalStrength().getLevel());

                            writeIfKnown(out, "cid", wcdmaInfo.getCellIdentity().getCid());
                            writeIfKnown(out, "lac", wcdmaInfo.getCellIdentity().getLac());
                            writeIfKnown(out, "mcc", wcdmaInfo.getCellIdentity().getMcc());
                            writeIfKnown(out, "mnc", wcdmaInfo.getCellIdentity().getMnc());
                            writeIfKnown(out, "psc", wcdmaInfo.getCellIdentity().getPsc());
                        }
                        out.endObject();
                    }
                }

                out.endArray();
            }
        });
    }

    public static void onReceiveTelephonyDeviceInfo(TermuxApiReceiver apiReceiver, final Context context, final Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceiveTelephonyDeviceInfo");

        ResultReturner.returnData(apiReceiver, intent, new ResultReturner.ResultJsonWriter() {
            @RequiresPermission(Manifest.permission.READ_PHONE_STATE)
            @SuppressLint("HardwareIds")
            @Override
            public void writeJson(JsonWriter out) throws Exception {
                TelephonyManager manager = (TelephonyManager) context.getSystemService(Context.TELEPHONY_SERVICE);
                if (manager == null) {
                    out.beginObject().name("API_ERROR").value("TelephonyManager not available").endObject();
                    return;
                }

                // Gather service data before emitting JSON so permission failures cannot leave a partial object.
                boolean dataEnabled;
                int dataActivity, dataState, phoneType, phoneCount, networkType, simState;
                String softwareVersion, networkOperator, networkOperatorName, networkCountry;
                String simCountry, simOperator, simOperatorName;
                boolean roaming;
                try {
                    dataEnabled = manager.isDataEnabled();
                    dataActivity = manager.getDataActivity();
                    dataState = manager.getDataState();
                    phoneType = manager.getPhoneType();
                    softwareVersion = manager.getDeviceSoftwareVersion();
                    phoneCount = manager.getPhoneCount();
                    networkType = manager.getNetworkType();
                    networkOperator = manager.getNetworkOperator();
                    networkOperatorName = manager.getNetworkOperatorName();
                    networkCountry = manager.getNetworkCountryIso();
                    roaming = manager.isNetworkRoaming();
                    simCountry = manager.getSimCountryIso();
                    simOperator = manager.getSimOperator();
                    simOperatorName = manager.getSimOperatorName();
                    simState = manager.getSimState();
                } catch (SecurityException e) {
                    Logger.logStackTraceWithMessage(LOG_TAG, "Failed to get device info", e);
                    String detail = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                    out.beginObject().name("API_ERROR").value("Failed to get device info: " + detail).endObject();
                    return;
                }

                String deviceId = null;
                String simSerial = null;
                String subscriberId = null;
                // Android 10+ restricts these identifiers separately from READ_PHONE_STATE.
                try {
                    deviceId = phoneType == TelephonyManager.PHONE_TYPE_GSM ? manager.getImei() : manager.getMeid();
                } catch (SecurityException ignored) {
                }
                try {
                    simSerial = manager.getSimSerialNumber();
                    subscriberId = manager.getSubscriberId();
                } catch (SecurityException ignored) {
                }

                out.beginObject();

                {
                    out.name("data_enabled").value(Boolean.toString(dataEnabled));

                    String dataActivityString;
                    switch (dataActivity) {
                        case TelephonyManager.DATA_ACTIVITY_NONE:
                            dataActivityString = "none";
                            break;
                        case TelephonyManager.DATA_ACTIVITY_IN:
                            dataActivityString = "in";
                            break;
                        case TelephonyManager.DATA_ACTIVITY_OUT:
                            dataActivityString = "out";
                            break;
                        case TelephonyManager.DATA_ACTIVITY_INOUT:
                            dataActivityString = "inout";
                            break;
                        case TelephonyManager.DATA_ACTIVITY_DORMANT:
                            dataActivityString = "dormant";
                            break;
                        default:
                            dataActivityString = Integer.toString(dataActivity);
                            break;
                    }
                    out.name("data_activity").value(dataActivityString);

                    String dataStateString;
                    switch (dataState) {
                        case TelephonyManager.DATA_DISCONNECTED:
                            dataStateString = "disconnected";
                            break;
                        case TelephonyManager.DATA_CONNECTING:
                            dataStateString = "connecting";
                            break;
                        case TelephonyManager.DATA_CONNECTED:
                            dataStateString = "connected";
                            break;
                        case TelephonyManager.DATA_SUSPENDED:
                            dataStateString = "suspended";
                            break;
                        default:
                            dataStateString = Integer.toString(dataState);
                            break;
                    }
                    out.name("data_state").value(dataStateString);

                    out.name("device_id").value(deviceId);
                    out.name("device_software_version").value(softwareVersion);
                    out.name("phone_count").value(phoneCount);
                    String phoneTypeString;
                    switch (phoneType) {
                        case TelephonyManager.PHONE_TYPE_CDMA:
                            phoneTypeString = "cdma";
                            break;
                        case TelephonyManager.PHONE_TYPE_GSM:
                            phoneTypeString = "gsm";
                            break;
                        case TelephonyManager.PHONE_TYPE_NONE:
                            phoneTypeString = "none";
                            break;
                        case TelephonyManager.PHONE_TYPE_SIP:
                            phoneTypeString = "sip";
                            break;
                        default:
                            phoneTypeString = Integer.toString(phoneType);
                            break;
                    }
                    out.name("phone_type").value(phoneTypeString);

                    out.name("network_operator").value(networkOperator);
                    out.name("network_operator_name").value(networkOperatorName);
                    out.name("network_country_iso").value(networkCountry);
                    String networkTypeName;
                    switch (networkType) {
                        case TelephonyManager.NETWORK_TYPE_1xRTT:
                            networkTypeName = "1xrtt";
                            break;
                        case TelephonyManager.NETWORK_TYPE_CDMA:
                            networkTypeName = "cdma";
                            break;
                        case TelephonyManager.NETWORK_TYPE_EDGE:
                            networkTypeName = "edge";
                            break;
                        case TelephonyManager.NETWORK_TYPE_EHRPD:
                            networkTypeName = "ehrpd";
                            break;
                        case TelephonyManager.NETWORK_TYPE_EVDO_0:
                            networkTypeName = "evdo_0";
                            break;
                        case TelephonyManager.NETWORK_TYPE_EVDO_A:
                            networkTypeName = "evdo_a";
                            break;
                        case TelephonyManager.NETWORK_TYPE_EVDO_B:
                            networkTypeName = "evdo_b";
                            break;
                        case TelephonyManager.NETWORK_TYPE_GPRS:
                            networkTypeName = "gprs";
                            break;
                        case TelephonyManager.NETWORK_TYPE_HSDPA:
                            networkTypeName = "hdspa";
                            break;
                        case TelephonyManager.NETWORK_TYPE_HSPA:
                            networkTypeName = "hspa";
                            break;
                        case TelephonyManager.NETWORK_TYPE_HSPAP:
                            networkTypeName = "hspap";
                            break;
                        case TelephonyManager.NETWORK_TYPE_HSUPA:
                            networkTypeName = "hsupa";
                            break;
                        case TelephonyManager.NETWORK_TYPE_IDEN:
                            networkTypeName = "iden";
                            break;
                        case TelephonyManager.NETWORK_TYPE_LTE:
                            networkTypeName = "lte";
                            break;
                        case TelephonyManager.NETWORK_TYPE_UMTS:
                            networkTypeName = "umts";
                            break;
                        case TelephonyManager.NETWORK_TYPE_UNKNOWN:
                            networkTypeName = "unknown";
                            break;
                        case TelephonyManager.NETWORK_TYPE_NR:
                            networkTypeName = "nr";
                            break;
                        default:
                            networkTypeName = Integer.toString(networkType);
                            break;
                    }
                    out.name("network_type").value(networkTypeName);
                    out.name("network_roaming").value(roaming);
                    out.name("sim_country_iso").value(simCountry);
                    out.name("sim_operator").value(simOperator);
                    out.name("sim_operator_name").value(simOperatorName);

                    out.name("sim_serial_number").value(simSerial);
                    out.name("sim_subscriber_id").value(subscriberId);

                    String simStateString;
                    switch (simState) {
                        case TelephonyManager.SIM_STATE_ABSENT:
                            simStateString = "absent";
                            break;
                        case TelephonyManager.SIM_STATE_NETWORK_LOCKED:
                            simStateString = "network_locked";
                            break;
                        case TelephonyManager.SIM_STATE_PIN_REQUIRED:
                            simStateString = "pin_required";
                            break;
                        case TelephonyManager.SIM_STATE_PUK_REQUIRED:
                            simStateString = "puk_required";
                            break;
                        case TelephonyManager.SIM_STATE_READY:
                            simStateString = "ready";
                            break;
                        case TelephonyManager.SIM_STATE_UNKNOWN:
                            simStateString = "unknown";
                            break;
                        default:
                            simStateString = Integer.toString(simState);
                            break;
                    }
                    out.name("sim_state").value(simStateString);
                }

                out.endObject();
            }
        });
    }

    public static void onReceiveTelephonyCall(TermuxApiReceiver apiReceiver, final Context context, final Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceiveTelephonyCall");

        String numberExtra = intent.getStringExtra("number");
        if (numberExtra == null) {
            Logger.logError(LOG_TAG, "No 'number' extra");
            ResultReturner.noteDone(apiReceiver, intent);
            return;
        }

        Uri data = Uri.fromParts("tel", numberExtra, null);

        Intent callIntent = new Intent(Intent.ACTION_CALL);
        callIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        callIntent.setData(data);

        try {
            context.startActivity(callIntent);
        } catch (ActivityNotFoundException | SecurityException e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Exception in phone call", e);
        }

        ResultReturner.noteDone(apiReceiver, intent);
    }

}
