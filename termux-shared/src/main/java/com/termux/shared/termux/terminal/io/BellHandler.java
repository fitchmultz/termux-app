package com.termux.shared.termux.terminal.io;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;

import com.termux.shared.logger.Logger;

public class BellHandler {
    private static BellHandler instance = null;
    private static final Object lock = new Object();

    private static final String LOG_TAG = "BellHandler";

    public static BellHandler getInstance(Context context) {
        if (instance == null) {
            synchronized (lock) {
                if (instance == null) {
                    VibratorManager manager = context.getApplicationContext().getSystemService(VibratorManager.class);
                    instance = new BellHandler(manager == null ? null : manager.getDefaultVibrator());
                }
            }
        }

        return instance;
    }

    private static final long DURATION = 50;
    private static final long MIN_PAUSE = 3 * DURATION;

    private final Handler handler = new Handler(Looper.getMainLooper());
    /**
     * Earliest uptime at which the next bell may sound, and whether a coalesced follow-up is
     * already posted. Both are needed: after a bell sounds the earliest time is in the future, but
     * nothing is scheduled until a burst actually asks for one.
     */
    private long nextBellAt = 0;
    private boolean bellPosted;
    private final Runnable bellRunnable;

    private BellHandler(final Vibrator vibrator) {
        bellRunnable = new Runnable() {
            @Override
            public void run() {
                synchronized (BellHandler.this) { bellPosted = false; }
                if (vibrator != null) {
                    try {
                        vibrator.vibrate(VibrationEffect.createOneShot(DURATION, VibrationEffect.DEFAULT_AMPLITUDE));
                    } catch (Exception e) {
                        Logger.logStackTraceWithMessage(LOG_TAG, "Failed to run vibrator", e);
                    }
                }
            }
        };
    }

    public synchronized void doBell() {
        long now = now();

        if (bellPosted) {
            // a follow-up bell is already scheduled; don't schedule another one
        } else if (nextBellAt > now) {
            // there was a bell recently, schedule the next one at the earliest allowed time
            handler.postDelayed(bellRunnable, nextBellAt - now);
            bellPosted = true;
            nextBellAt += MIN_PAUSE;
        } else {
            // the last bell was long ago, do it now
            bellRunnable.run();
            nextBellAt = now + MIN_PAUSE;
        }
    }

    private long now() {
        return SystemClock.uptimeMillis();
    }
}
