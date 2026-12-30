package com.termux.api.apis;

import android.content.Context;
import android.content.Intent;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.util.JsonWriter;

import com.termux.api.TermuxApiReceiver;
import com.termux.api.util.ResultReturner;
import com.termux.shared.logger.Logger;

import java.io.IOException;

public class AudioAPI {

    private static final String LOG_TAG = "AudioAPI";

    private static boolean isBluetoothOutputDevice(int type) {
        return type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
            || type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            || type == AudioDeviceInfo.TYPE_HEARING_AID
            || type == AudioDeviceInfo.TYPE_BLE_HEADSET
            || type == AudioDeviceInfo.TYPE_BLE_SPEAKER
            || type == AudioDeviceInfo.TYPE_BLE_HEARING_AID
            || type == AudioDeviceInfo.TYPE_BLE_BROADCAST;
    }

    private static boolean isWiredOutputDevice(int type) {
        return type == AudioDeviceInfo.TYPE_WIRED_HEADSET
            || type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
            || type == AudioDeviceInfo.TYPE_USB_HEADSET
            || type == AudioDeviceInfo.TYPE_USB_DEVICE
            || type == AudioDeviceInfo.TYPE_USB_ACCESSORY;
    }

    public static void onReceive(TermuxApiReceiver apiReceiver, final Context context, Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceive");

        ResultReturner.returnData(apiReceiver, context, intent, new ResultReturner.ResultJsonWriter() {
            @Override
            public void writeJson(JsonWriter out) throws Exception {
                AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
                if (am == null) {
                    out.beginObject().name("API_ERROR").value("Audio service unavailable").endObject();
                    return;
                }

                boolean bluetooth = false;
                boolean wired = false;
                for (AudioDeviceInfo device : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                    int type = device.getType();
                    if (isBluetoothOutputDevice(type)) {
                        bluetooth = true;
                    } else if (isWiredOutputDevice(type)) {
                        wired = true;
                    }
                }

                TrackInfo baseline = probeTrack(AudioTrack.PERFORMANCE_MODE_NONE);
                TrackInfo lowLatency = probeTrack(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY);
                TrackInfo powerSaving = probeTrack(AudioTrack.PERFORMANCE_MODE_POWER_SAVING);

                out.beginObject();
                out.name("PROPERTY_OUTPUT_SAMPLE_RATE").value(am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE));
                out.name("PROPERTY_OUTPUT_FRAMES_PER_BUFFER").value(am.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER));
                writeTrack(out, "", baseline);
                if (lowLatency != null && !lowLatency.equals(baseline)) {
                    writeTrack(out, "_LOW_LATENCY", lowLatency);
                }
                if (powerSaving != null && !powerSaving.equals(baseline)) {
                    writeTrack(out, "_POWER_SAVING", powerSaving);
                }
                out.name("BLUETOOTH_A2DP_IS_ON").value(bluetooth);
                out.name("WIREDHEADSET_IS_CONNECTED").value(wired);
                out.endObject();
            }
        });
    }

    private record TrackInfo(int sampleRate, int bufferSizeInFrames) {}

    private static TrackInfo probeTrack(int mode) {
        try {
            AudioTrack at = new AudioTrack.Builder()
                .setBufferSizeInBytes(4) // One 16-bit stereo frame.
                .setPerformanceMode(mode)
                .build();
            try {
                return new TrackInfo(at.getSampleRate(), at.getBufferSizeInFrames());
            } finally {
                at.release();
            }
        } catch (UnsupportedOperationException | IllegalArgumentException | IllegalStateException e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Cannot probe audio track mode " + mode, e);
            return null;
        }
    }

    private static void writeTrack(JsonWriter out, String suffix, TrackInfo track) throws IOException {
        if (track != null) {
            out.name("AUDIOTRACK_SAMPLE_RATE" + suffix).value(track.sampleRate());
            out.name("AUDIOTRACK_BUFFER_SIZE_IN_FRAMES" + suffix).value(track.bufferSizeInFrames());
        }
    }

}
