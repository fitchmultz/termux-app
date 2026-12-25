package com.termux.view;

import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;

import com.termux.terminal.TerminalSession;
import com.termux.view.textselection.TerminalSelectionSnapshot;

/**
 * The interface for communication between {@link TerminalView} and its client. It allows for getting
 * various  configuration options from the client and for sending back data to the client like logs,
 * key events, both hardware and IME (which makes it different from that available with
 * {@link View#setOnKeyListener(View.OnKeyListener)}, etc. It must be set for the
 * {@link TerminalView} through {@link TerminalView#setTerminalViewClient(TerminalViewClient)}.
 */
public interface TerminalViewClient {

    /**
     * Callback function on scale events according to {@link ScaleGestureDetector#getScaleFactor()}.
     */
    float onScale(float scale);



    /** A touch tap when terminal mouse tracking is off. */
    void onSingleTapUp(MotionEvent e);

    /** A touch tap already reported to the terminal. Clients may adjust keyboard focus. */
    default void onTrackedSingleTapUp(MotionEvent e) {}

    boolean shouldBackButtonBeMappedToEscape();

    boolean shouldEnforceCharBasedInput();

    /** Optional direct-terminal preedit; preserve existing client implementations by default. */
    default boolean shouldEnableImeComposing() { return false; }

    boolean shouldUseCtrlSpaceWorkaround();

    boolean isTerminalViewSelected();



    void copyModeChanged(boolean copyMode);

    /** Paste is available even if an asynchronous Copy has not reached the clipboard yet. */
    default boolean hasPendingCopy() { return false; }

    /** Return true to take ownership of completing this action, otherwise use the captured text. */
    default boolean onSelectionAction(TerminalView view, TerminalSelectionSnapshot snapshot) {
        return false;
    }


    boolean onKeyDown(int keyCode, KeyEvent e, TerminalSession session);

    boolean onKeyUp(int keyCode, KeyEvent e);

    boolean onLongPress(MotionEvent event);



    boolean readControlKey();

    boolean readAltKey();

    boolean readShiftKey();

    boolean readFnKey();



    boolean onCodePoint(int codePoint, boolean ctrlDown, TerminalSession session);


    void onEmulatorSet();


    void logError(String tag, String message);

    void logWarn(String tag, String message);

    void logInfo(String tag, String message);

    void logDebug(String tag, String message);

    void logVerbose(String tag, String message);

    void logStackTraceWithMessage(String tag, String message, Exception e);

    void logStackTrace(String tag, Exception e);

}
