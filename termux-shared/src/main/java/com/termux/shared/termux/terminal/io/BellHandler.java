package com.termux.shared.termux.terminal.io;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.VibrationAttributes;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.logger.Logger;

import java.util.function.BooleanSupplier;

public class BellHandler {
    private static volatile BellHandler instance = null;
    private static final Object lock = new Object();

    private static final String LOG_TAG = "BellHandler";
    private static final VibrationAttributes VIBRATION_ATTRIBUTES =
        VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH);

    public static BellHandler getInstance(Context context) {
        BellHandler current = instance;
        if (current == null) {
            synchronized (lock) {
                current = instance;
                if (current == null) {
                    VibratorManager manager = context.getApplicationContext().getSystemService(VibratorManager.class);
                    current = new BellHandler(manager == null ? null : manager.getDefaultVibrator());
                    instance = current;
                }
            }
        }

        return current;
    }

    private static final long DURATION = 50;
    private static final long MIN_PAUSE = 3 * DURATION;

    private final Handler handler;
    @Nullable
    private BooleanSupplier vibrationEnabledCheck;
    /**
     * Earliest uptime at which the next bell may sound, and whether a coalesced follow-up is
     * already posted. Both are needed: after a bell sounds the earliest time is in the future, but
     * nothing is scheduled until a burst actually asks for one.
     */
    private long nextBellAt = 0;
    private boolean bellPosted;
    private final Runnable bellRunnable;

    private BellHandler(@Nullable final Vibrator vibrator) {
        this(vibrator, new Handler(Looper.getMainLooper()), null);
    }

    BellHandler(@Nullable final Vibrator vibrator, @NonNull final Handler handler,
                @Nullable final BooleanSupplier vibrationEnabledCheck) {
        this.handler = handler;
        this.vibrationEnabledCheck = vibrationEnabledCheck;
        bellRunnable = () -> {
            boolean enabled;
            synchronized (BellHandler.this) {
                bellPosted = false;
                enabled = isVibrationEnabledLocked();
            }
            if (enabled && vibrator != null) {
                try {
                    vibrator.vibrate(
                        VibrationEffect.createOneShot(DURATION, VibrationEffect.DEFAULT_AMPLITUDE),
                        VIBRATION_ATTRIBUTES);
                } catch (Exception e) {
                    Logger.logStackTraceWithMessage(LOG_TAG, "Failed to run vibrator", e);
                }
            }
        };
    }

    /**
     * Set an optional predicate checked before vibrating (for example, foreground state or
     * active vibrate bell mode). Passing {@code null} restores always-enabled behavior.
     */
    public synchronized void setVibrationEnabledCheck(@Nullable BooleanSupplier enabledCheck) {
        this.vibrationEnabledCheck = enabledCheck;
    }

    /** Cancel any pending coalesced bell vibration and reset the rate-limit window. */
    public synchronized void cancelPending() {
        handler.removeCallbacks(bellRunnable);
        bellPosted = false;
        nextBellAt = 0;
    }

    public synchronized void doBell() {
        if (!isVibrationEnabledLocked()) {
            cancelPending();
            return;
        }

        long now = now();

        if (bellPosted) {
            // a follow-up bell is already scheduled; don't schedule another one
        } else if (nextBellAt > now) {
            // there was a bell recently, schedule the next one at the earliest allowed time
            if (handler.postDelayed(bellRunnable, nextBellAt - now)) {
                bellPosted = true;
                nextBellAt += MIN_PAUSE;
            }
        } else {
            // the last bell was long ago, do it now
            bellRunnable.run();
            nextBellAt = now + MIN_PAUSE;
        }
    }

    private boolean isVibrationEnabledLocked() {
        return vibrationEnabledCheck == null || vibrationEnabledCheck.getAsBoolean();
    }

    private long now() {
        return SystemClock.uptimeMillis();
    }
}
