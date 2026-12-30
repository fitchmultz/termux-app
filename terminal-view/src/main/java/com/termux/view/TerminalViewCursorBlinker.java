package com.termux.view;

import android.os.Handler;
import android.os.Looper;

import com.termux.terminal.TerminalEmulator;

/**
 * The cursor blinker for {@link TerminalView}: OFF posts no toggles, RUNNING posts its own
 * toggle at the configured rate. A rate outside the supported range means OFF, never a
 * half-started blinker.
 */
final class TerminalViewCursorBlinker {

    private final TerminalView mView;
    private Handler handler;
    private TerminalCursorBlinkerRunnable runnable;
    private int rate;

    TerminalViewCursorBlinker(TerminalView view) {
        mView = view;
    }

    private boolean hasValidRate() {
        return rate >= TerminalView.TERMINAL_CURSOR_BLINK_RATE_MIN && rate <= TerminalView.TERMINAL_CURSOR_BLINK_RATE_MAX;
    }

    boolean isRunning() {
        return runnable != null;
    }

    /** Remove pending toggles and clear the active runnable. */
    private void stop() {
        if (handler != null && runnable != null) handler.removeCallbacks(runnable);
        runnable = null;
    }

    private void start(TerminalEmulator emulator) {
        if (handler == null) handler = new Handler(Looper.getMainLooper());
        runnable = new TerminalCursorBlinkerRunnable(emulator, rate);
        runnable.run();
    }

    void updateEmulator(TerminalEmulator emulator) {
        if (runnable != null) runnable.setEmulator(emulator);
    }

    boolean setRate(int blinkRate) {
        boolean result;

        // If cursor blinking rate is not valid
        if (blinkRate != 0 && (blinkRate < TerminalView.TERMINAL_CURSOR_BLINK_RATE_MIN || blinkRate > TerminalView.TERMINAL_CURSOR_BLINK_RATE_MAX)) {
            mView.mClient.logError(TerminalView.LOG_TAG, "The cursor blink rate must be in between " +
                TerminalView.TERMINAL_CURSOR_BLINK_RATE_MIN + "-" + TerminalView.TERMINAL_CURSOR_BLINK_RATE_MAX + ": " + blinkRate);
            rate = 0;
            result = false;
        } else {
            mView.mClient.logVerbose(TerminalView.LOG_TAG, "Setting cursor blinker rate to " + blinkRate);
            rate = blinkRate;
            result = true;
        }

        if (rate == 0) {
            mView.mClient.logVerbose(TerminalView.LOG_TAG, "Cursor blinker disabled");
            setState(false, false);
            mView.invalidate();
        }

        return result;
    }

    void setState(boolean start, boolean startOnlyIfCursorEnabled) {
        // Stop any existing cursor blinker callbacks
        stopTerminalCursorBlinker();

        if (mView.mEmulator == null) return;

        mView.mEmulator.setCursorBlinkingEnabled(false);

        if (start) {
            if (!mView.isShown()) return;
            // If cursor blinker is not enabled or is not valid
            if (!hasValidRate()) return;
            // If cursor blinker is to be started only if cursor is enabled
            else if (startOnlyIfCursorEnabled && !mView.mEmulator.isCursorEnabled()) {
                if (TerminalView.TERMINAL_VIEW_KEY_LOGGING_ENABLED && mView.mClient != null)
                    mView.mClient.logVerbose(TerminalView.LOG_TAG, "Ignoring call to start cursor blinker since cursor is not enabled");
                return;
            }

            // Start cursor blinker runnable
            if (TerminalView.TERMINAL_VIEW_KEY_LOGGING_ENABLED && mView.mClient != null)
                mView.mClient.logVerbose(TerminalView.LOG_TAG, "Starting cursor blinker with the blink rate " + rate);
            mView.mEmulator.setCursorBlinkingEnabled(true);
            start(mView.mEmulator);
        }
    }

    /** Cancel the terminal cursor blinker callbacks. */
    private void stopTerminalCursorBlinker() {
        if (TerminalView.TERMINAL_VIEW_KEY_LOGGING_ENABLED && mView.mClient != null)
            mView.mClient.logVerbose(TerminalView.LOG_TAG, "Stopping cursor blinker");
        stop();
    }

    private final class TerminalCursorBlinkerRunnable implements Runnable {

        private TerminalEmulator mEmulator;
        private final int mBlinkRate;

        // Initialize with false so that initial blink state is visible after toggling
        boolean mCursorVisible = false;

        TerminalCursorBlinkerRunnable(TerminalEmulator emulator, int blinkRate) {
            mEmulator = emulator;
            mBlinkRate = blinkRate;
        }

        void setEmulator(TerminalEmulator emulator) {
            mEmulator = emulator;
        }

        @Override
        public void run() {
            boolean reschedule = false;
            try {
                if (runnable != this || !mView.isShown()) {
                    if (runnable == this) runnable = null;
                    if (mEmulator != null) mEmulator.setCursorBlinkingEnabled(false);
                    return;
                }
                if (mEmulator != null) {
                    // Toggle the blink state and then invalidate() the view so
                    // that onDraw() is called, which then calls TerminalRenderer.render()
                    // which checks with TerminalEmulator.shouldCursorBeVisible() to decide whether
                    // to draw the cursor or not
                    mCursorVisible = !mCursorVisible;
                    mEmulator.setCursorBlinkState(mCursorVisible);
                    // Keep Android's last recorded display list visible throughout a synchronized frame.
                    // The completed-frame notification (or watchdog) will invalidate the view afterwards.
                    if (!mEmulator.isSynchronizedOutputActive()) mView.invalidate();
                }
                reschedule = true;
            } finally {
                // Recall the Runnable after mBlinkRate milliseconds only while still active and visible
                if (reschedule && runnable == this && mView.isShown()) {
                    handler.postDelayed(this, mBlinkRate);
                } else {
                    if (runnable == this) runnable = null;
                    if (mEmulator != null) mEmulator.setCursorBlinkingEnabled(false);
                }
            }
        }
    }
}
