package com.termux.view;

import android.content.Context;
import android.view.View;
import android.view.accessibility.AccessibilityManager;
import android.view.autofill.AutofillManager;
import android.view.autofill.AutofillValue;

import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalRendererState;
import com.termux.terminal.TerminalRow;
import com.termux.terminal.TerminalSession;

/**
 * Accessibility viewport diffing and explicit AutoFill request state for {@link TerminalView}.
 */
final class TerminalViewAccessibility {

    /**
     * The one in-flight AutoFill request. While it is idle the view reports
     * {@link View#AUTOFILL_TYPE_NONE}, {@link View#IMPORTANT_FOR_AUTOFILL_NO} and no hints, so
     * AutoFill UI does not appear on its own. A request makes the view eligible only until the
     * framework uses it; every path ends in {@link #resetAutoFill()}.
     */
    private static final class AutoFillRequest {
        private int type = View.AUTOFILL_TYPE_NONE;
        private int importance = View.IMPORTANT_FOR_AUTOFILL_NO;
        private String[] hints = new String[0];
        private TerminalSession session;
    }

    // Compare each row, not just the largest version: a less frequently edited row can
    // change independently, and scrolling can move equal-version rows into the viewport.
    private static final class AccessibleViewport {
        final TerminalRow[] lines;
        final long[] versions;
        TerminalEmulator emulator;
        TerminalBuffer screen;
        int top, columns;

        AccessibleViewport(int rows) {
            lines = new TerminalRow[rows];
            versions = new long[rows];
        }

        boolean update(TerminalEmulator emulator, TerminalBuffer screen, int top, int columns) {
            boolean changed = this.emulator != emulator || this.screen != screen ||
                this.top != top || this.columns != columns;
            this.emulator = emulator;
            this.screen = screen;
            this.top = top;
            this.columns = columns;
            for (int i = 0; i < lines.length; i++) {
                TerminalRow row = screen.getRowIfAllocated(screen.externalToInternalRow(top + i));
                long version = row == null ? 0 : row.getVersion();
                if (lines[i] != row || versions[i] != version) {
                    lines[i] = row;
                    versions[i] = version;
                    changed = true;
                }
            }
            return changed;
        }
    }

    private final TerminalView mView;
    private final AutoFillRequest mAutoFill = new AutoFillRequest();
    private final AccessibilityManager mAccessibilityManager;
    private final AccessibilityManager.AccessibilityStateChangeListener mAccessibilityListener =
        this::onAccessibilityStateChanged;
    private boolean mAccessibilityEnabled;
    private boolean mAccessibilityTextDirty;
    private AccessibleViewport mAccessibleViewport;

    TerminalViewAccessibility(TerminalView view, Context context) {
        mView = view;
        mAccessibilityManager = context.getSystemService(AccessibilityManager.class);
    }

    void onAttachedToWindow() {
        mAccessibilityManager.addAccessibilityStateChangeListener(mAccessibilityListener);
        onAccessibilityStateChanged(mAccessibilityManager.isEnabled());
    }

    void onDetachedFromWindow() {
        mAccessibilityManager.removeAccessibilityStateChangeListener(mAccessibilityListener);
        mAccessibleViewport = null;
        cancelRequestAutoFill();
    }

    void onAccessibilityStateChanged(boolean enabled) {
        mAccessibilityEnabled = enabled;
        mAccessibilityTextDirty = enabled;
        if (enabled) mView.invalidate();
        else resetViewport();
    }

    void markTextDirty() {
        mAccessibilityTextDirty = true;
    }

    void resetViewport() {
        mAccessibleViewport = null;
        mView.setContentDescription(null);
    }

    void updateContentDescriptionIfNeeded(TerminalEmulator emulator, int topRow) {
        if (mAccessibilityEnabled && mAccessibilityTextDirty && mView.isAttachedToWindow() && mView.isShown()) {
            mAccessibilityTextDirty = false;
            TerminalRendererState state = emulator.getRendererState();
            // A completed synchronized frame has no transcript, just as in TerminalRenderer.
            int top = Math.max(topRow, -state.getScreen().getActiveTranscriptRows());
            if (mAccessibleViewport == null || mAccessibleViewport.lines.length != state.getRows())
                mAccessibleViewport = new AccessibleViewport(state.getRows());
            if (mAccessibleViewport.update(emulator, state.getScreen(), top, state.getColumns()))
                mView.setContentDescription(state.getScreen().getSelectedText(0, top, state.getColumns(),
                    top + state.getRows() - 1));
        }
    }

    void autofill(AutofillValue value) {
        try {
            if (mView.mTermSession != null && mView.mTermSession == mAutoFill.session && value.isText()) {
                mView.mTermSession.write(value.getTextValue().toString());
            }
        } finally {
            resetAutoFill();
        }
    }

    int getAutofillType() {
        return mAutoFill.type;
    }

    String[] getAutofillHints() {
        return mAutoFill.hints;
    }

    AutofillValue getAutofillValue() {
        return AutofillValue.forText("");
    }

    int getImportantForAutofill() {
        return mAutoFill.importance;
    }

    private synchronized void resetAutoFill() {
        // Restore none type so that AutoFill UI isn't shown anymore.
        mAutoFill.type = View.AUTOFILL_TYPE_NONE;
        mAutoFill.importance = View.IMPORTANT_FOR_AUTOFILL_NO;
        mAutoFill.hints = new String[0];
        mAutoFill.session = null;
    }

    AutofillManager getAutoFillManagerService() {
        try {
            Context context = mView.getContext();
            if (context == null) return null;
            return context.getSystemService(AutofillManager.class);
        } catch (Exception e) {
            mView.mClient.logStackTraceWithMessage(TerminalView.LOG_TAG, "Failed to get AutofillManager service", e);
            return null;
        }
    }

    boolean isAutoFillEnabled() {
        try {
            AutofillManager autofillManager = getAutoFillManagerService();
            return autofillManager != null && autofillManager.isEnabled();
        } catch (Exception e) {
            mView.mClient.logStackTraceWithMessage(TerminalView.LOG_TAG, "Failed to check if Autofill is enabled", e);
            return false;
        }
    }

    synchronized void requestAutoFill(String[] autoFillHints) {
        if (mView.mTermSession == null || autoFillHints == null || autoFillHints.length < 1) return;

        try {
            AutofillManager autofillManager = getAutoFillManagerService();
            if (autofillManager != null && autofillManager.isEnabled()) {
                // Update type that will be returned by `getAutofillType()` so that AutoFill UI is shown.
                mAutoFill.type = View.AUTOFILL_TYPE_TEXT;
                // Update importance that will be returned by `getImportantForAutofill()` so that
                // AutoFill considers the view as important.
                mAutoFill.importance = View.IMPORTANT_FOR_AUTOFILL_YES;
                // Update hints that will be returned by `getAutofillHints()` for which to show AutoFill UI.
                mAutoFill.hints = autoFillHints;
                mAutoFill.session = mView.mTermSession;
                autofillManager.requestAutofill(mView);
            }
        } catch (Exception e) {
            resetAutoFill();
            mView.mClient.logStackTraceWithMessage(TerminalView.LOG_TAG, "Failed to request Autofill", e);
        }
    }

    synchronized void cancelRequestAutoFill() {
        if (mAutoFill.type == View.AUTOFILL_TYPE_NONE) return;

        resetAutoFill();
        try {
            AutofillManager autofillManager = getAutoFillManagerService();
            if (autofillManager != null && autofillManager.isEnabled()) {
                autofillManager.cancel();
            }
        } catch (Exception e) {
            mView.mClient.logStackTraceWithMessage(TerminalView.LOG_TAG, "Failed to cancel Autofill request", e);
        }
    }
}
