package com.termux.api.apis;

import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.os.VibrationAttributes;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;

import com.termux.api.TermuxApiReceiver;
import com.termux.api.util.ResultReturner;
import com.termux.shared.logger.Logger;

public class VibrateAPI {

    private static final String LOG_TAG = "VibrateAPI";

    public static void onReceive(TermuxApiReceiver apiReceiver, Context context, Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceive");

        ResultReturner.returnData(apiReceiver, context, intent, out -> {
            if (!intent.getBooleanExtra("force", false)) {
                AudioManager audio = context.getSystemService(AudioManager.class);
                NotificationManager notifications = context.getSystemService(NotificationManager.class);
                if ((audio != null && audio.getRingerMode() == AudioManager.RINGER_MODE_SILENT)
                    || (notifications != null &&
                        notifications.getCurrentInterruptionFilter() != NotificationManager.INTERRUPTION_FILTER_ALL)) {
                    return;
                }
            }

            VibratorManager manager = context.getSystemService(VibratorManager.class);
            Vibrator vibrator = manager == null ? null : manager.getDefaultVibrator();
            if (vibrator == null) return;

            int milliseconds = intent.getIntExtra("duration_ms", 1000);
            try {
                vibrator.vibrate(VibrationEffect.createOneShot(milliseconds, VibrationEffect.DEFAULT_AMPLITUDE),
                    VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM));
            } catch (RuntimeException e) {
                Logger.logStackTraceWithMessage(LOG_TAG, "Failed to run vibrator", e);
            }
        });
    }

}
