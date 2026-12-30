package com.termux.api.apis;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.provider.Settings;

import com.termux.api.TermuxApiReceiver;
import com.termux.api.util.ResultReturner;
import com.termux.shared.logger.Logger;

public class BrightnessAPI {

    private static final String LOG_TAG = "BrightnessAPI";

    public static void onReceive(final TermuxApiReceiver receiver, final Context context, final Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceive");

        String error = writeSettings(context, intent);
        if (error == null) {
            ResultReturner.noteDone(receiver, intent);
        } else {
            ResultReturner.returnData(receiver, intent, out -> out.println("ERROR: " + error));
        }
    }

    private static String writeSettings(Context context, Intent intent) {
        if (!intent.hasExtra("auto") && !intent.hasExtra("brightness")) {
            return null;
        }

        try {
            if (!Settings.System.canWrite(context)) {
                return "Allow Termux:API to modify system settings before changing brightness.";
            }
            ContentResolver resolver = context.getContentResolver();
            if (intent.hasExtra("auto")) {
                int mode = intent.getBooleanExtra("auto", false)
                    ? Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
                    : Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL;
                if (!Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE, mode)) {
                    return "Failed to change the screen brightness mode.";
                }
            }
            if (intent.hasExtra("brightness")) {
                int brightness = Math.clamp(intent.getIntExtra("brightness", 0), 0, 255);
                if (!Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS, brightness)) {
                    return "Failed to change the screen brightness.";
                }
            }
        } catch (SecurityException | IllegalArgumentException e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Changing screen brightness", e);
            return "Failed to change the screen brightness: " + e.getMessage();
        }
        return null;
    }
}
