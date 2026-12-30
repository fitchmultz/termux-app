package com.termux.api.apis;

import android.content.Context;
import android.content.Intent;
import android.hardware.ConsumerIrManager;
import android.util.JsonWriter;

import com.termux.api.TermuxApiReceiver;
import com.termux.api.util.ResultReturner;
import com.termux.shared.logger.Logger;

import java.io.IOException;

/**
 * Exposing {@link ConsumerIrManager}.
 */
public class InfraredAPI {

    private static final String LOG_TAG = "InfraredAPI";
    // Matches MAX_XMIT_TIME in Android's ConsumerIrService.
    private static final long MAX_PATTERN_MICROSECONDS = 2_000_000L;

    public static void onReceiveCarrierFrequency(TermuxApiReceiver apiReceiver, final Context context, final Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceiveCarrierFrequency");

        ResultReturner.returnData(apiReceiver, context, intent, new ResultReturner.ResultJsonWriter() {
            @Override
            public void writeJson(JsonWriter out) throws Exception {
                ConsumerIrManager irManager = (ConsumerIrManager) context.getSystemService(Context.CONSUMER_IR_SERVICE);
                if (irManager == null) {
                    writeError(out, "Infrared service unavailable");
                    return;
                }

                ConsumerIrManager.CarrierFrequencyRange[] ranges;
                try {
                    ranges = irManager.hasIrEmitter() ? irManager.getCarrierFrequencies()
                        : new ConsumerIrManager.CarrierFrequencyRange[0];
                } catch (UnsupportedOperationException | IllegalArgumentException | SecurityException e) {
                    writeError(out, "Failed to query infrared carrier frequencies: " + e.getMessage());
                    return;
                }
                if (ranges == null) {
                    writeError(out, "Error communicating with the Consumer IR Service");
                    return;
                }

                out.beginArray();
                for (ConsumerIrManager.CarrierFrequencyRange range : ranges) {
                    if (range != null) {
                        out.beginObject().name("min").value(range.getMinFrequency())
                            .name("max").value(range.getMaxFrequency()).endObject();
                    }
                }
                out.endArray();
            }
        });
    }


    public static void onReceiveTransmit(TermuxApiReceiver apiReceiver, final Context context, final Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceiveTransmit");

        ResultReturner.returnData(apiReceiver, context, intent, new ResultReturner.ResultJsonWriter() {
            @Override
            public void writeJson(JsonWriter out) throws Exception {
                ConsumerIrManager irManager = (ConsumerIrManager) context.getSystemService(Context.CONSUMER_IR_SERVICE);
                if (irManager == null) {
                    writeError(out, "Infrared service unavailable");
                    return;
                }

                int carrierFrequency = intent.getIntExtra("frequency", -1);
                int[] pattern = intent.getIntArrayExtra("pattern");

                if (carrierFrequency <= 0) {
                    writeError(out, "'frequency' must be positive");
                    return;
                }
                if (pattern == null || pattern.length == 0) {
                    writeError(out, "Missing 'pattern' extra");
                    return;
                }
                long duration = 0;
                for (int slice : pattern) {
                    if (slice <= 0) {
                        writeError(out, "Each infrared pattern slice must be positive");
                        return;
                    }
                    duration += slice;
                    if (duration > MAX_PATTERN_MICROSECONDS) {
                        writeError(out, "Infrared pattern must not exceed 2 seconds");
                        return;
                    }
                }

                try {
                    if (!irManager.hasIrEmitter()) {
                        writeError(out, "No infrared emitter available");
                        return;
                    }
                    irManager.transmit(carrierFrequency, pattern);
                } catch (UnsupportedOperationException | IllegalArgumentException | SecurityException e) {
                    writeError(out, "Failed to transmit infrared pattern: " + e.getMessage());
                    return;
                }
                out.beginObject().endObject();
            }
        });
    }

    private static void writeError(JsonWriter out, String message) throws IOException {
        out.beginObject().name("API_ERROR").value(message).endObject();
    }
}