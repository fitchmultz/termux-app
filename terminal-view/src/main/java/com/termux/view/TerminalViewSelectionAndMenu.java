package com.termux.view;

import android.view.ActionMode;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.view.ViewTreeObserver;

import androidx.annotation.Nullable;

import com.termux.view.textselection.TerminalSelectionSnapshot;
import com.termux.view.textselection.TextSelectionCursorController;

/**
 * Coordinates text selection handles, selection actions, and floating action-mode toolbar
 * visibility for {@link TerminalView}.
 */
final class TerminalViewSelectionAndMenu {

    private enum ToolbarGesture { NONE, SELECTION_START, DOWN, DRAGGING }

    private final TerminalView mView;

    private ToolbarGesture mToolbarGesture = ToolbarGesture.NONE;
    private boolean mToolbarFromHandle;
    private int mToolbarPointerId;
    private float mToolbarDownRawX, mToolbarDownRawY;

    private final Runnable mShowFloatingToolbar = new Runnable() {
        @Override
        public void run() {
            ActionMode actionMode = getTextSelectionActionMode();
            if (actionMode != null) {
                actionMode.hide(0); // hide off.
            }
        }
    };

    TerminalViewSelectionAndMenu(TerminalView view) {
        mView = view;
    }

    TextSelectionCursorController getTextSelectionCursorController() {
        if (mView.mTextSelectionCursorController == null) {
            mView.mTextSelectionCursorController = new TextSelectionCursorController(mView);

            final ViewTreeObserver observer = mView.getViewTreeObserver();
            if (observer != null) {
                observer.addOnTouchModeChangeListener(mView.mTextSelectionCursorController);
            }
        }

        return mView.mTextSelectionCursorController;
    }

    void renderTextSelection() {
        if (mView.mTextSelectionCursorController != null)
            mView.mTextSelectionCursorController.render();
    }

    boolean isSelectingText() {
        return mView.mTextSelectionCursorController != null && mView.mTextSelectionCursorController.isActive();
    }

    String getSelectedText() {
        if (isSelectingText() && mView.mTextSelectionCursorController != null)
            return mView.mTextSelectionCursorController.getSelectedText();
        else
            return null;
    }

    @Nullable
    String getStoredSelectedText() {
        return mView.mTextSelectionCursorController != null ? mView.mTextSelectionCursorController.getStoredSelectedText() : null;
    }

    void unsetStoredSelectedText() {
        if (mView.mTextSelectionCursorController != null) mView.mTextSelectionCursorController.unsetStoredSelectedText();
    }

    private ActionMode getTextSelectionActionMode() {
        return mView.mTextSelectionCursorController != null ? mView.mTextSelectionCursorController.getActionMode() : null;
    }

    void startTextSelectionMode(MotionEvent event) {
        if (!mView.isAttachedToWindow() || mView.getWindowToken() == null || !mView.requestFocus()) {
            return;
        }

        getTextSelectionCursorController().show(event);
        mView.mClient.copyModeChanged(isSelectingText());

        mView.invalidate();
    }

    void markSelectionStartGesture() {
        mToolbarGesture = ToolbarGesture.SELECTION_START;
        mToolbarFromHandle = false;
    }

    void resetToolbarGesture() {
        mToolbarGesture = ToolbarGesture.NONE;
        mToolbarFromHandle = false;
    }

    /** Complete a dismissed selection on the UI thread, using its original session for Copy. */
    void completeSelectionAction(TerminalSelectionSnapshot snapshot, String resolvedText) {
        if (snapshot.action == TerminalSelectionSnapshot.Action.COPY) {
            snapshot.session.onCopyTextToClipboard(resolvedText);
        } else {
            getTextSelectionCursorController().setStoredSelectedText(resolvedText);
            mView.showContextMenu();
        }
    }

    void stopTextSelectionMode() {
        resetToolbarGesture();
        mView.removeCallbacks(mShowFloatingToolbar);
        if (mView.mTextSelectionCursorController != null && mView.mTextSelectionCursorController.finish()) {
            mView.mClient.copyModeChanged(isSelectingText());
            mView.invalidate();
        }
    }

    void dismissTextSelectionMode() {
        if (getTextSelectionCursorController().hide()) {
            resetToolbarGesture();
            mView.removeCallbacks(mShowFloatingToolbar);
            mView.mClient.copyModeChanged(isSelectingText());
            mView.invalidate();
        }
    }

    void decrementYTextSelectionCursors(int decrement) {
        if (mView.mTextSelectionCursorController != null) {
            mView.mTextSelectionCursorController.decrementYTextSelectionCursors(decrement);
        }
    }

    void onAttachedToWindow() {
        if (mView.mTextSelectionCursorController != null) {
            mView.getViewTreeObserver().addOnTouchModeChangeListener(mView.mTextSelectionCursorController);
        }
    }

    void onDetachedFromWindow() {
        if (mView.mTextSelectionCursorController != null) {
            // Might solve the following exception
            // android.view.WindowLeaked: Activity com.termux.app.TermuxActivity has leaked window android.widget.PopupWindow
            stopTextSelectionMode();

            mView.getViewTreeObserver().removeOnTouchModeChangeListener(mView.mTextSelectionCursorController);
            mView.mTextSelectionCursorController.onDetached();
        }
    }

    private void showFloatingToolbar() {
        if (getTextSelectionActionMode() != null) {
            int delay = ViewConfiguration.getDoubleTapTimeout();
            mView.postDelayed(mShowFloatingToolbar, delay);
        }
    }

    void hideFloatingToolbar() {
        ActionMode actionMode = getTextSelectionActionMode();
        if (actionMode != null) {
            mView.removeCallbacks(mShowFloatingToolbar);
            actionMode.hide(-1);
        }
    }

    boolean hasToolbarPointer() {
        return mToolbarGesture == ToolbarGesture.DOWN || mToolbarGesture == ToolbarGesture.DRAGGING;
    }

    void updateFloatingToolbarVisibility(MotionEvent event, boolean fromSelectionHandle) {
        int action = event.getActionMasked();
        boolean trackingPointer = hasToolbarPointer();
        int pointerIndex = trackingPointer ? event.findPointerIndex(mToolbarPointerId) : -1;
        // Split touch can deliver separate down and up events to the terminal and handle windows.
        // Let a handle press preempt a terminal press, but ignore secondary terminal touches during a handle drag.
        boolean handlePreemptsTerminal = fromSelectionHandle && action == MotionEvent.ACTION_DOWN && !mToolbarFromHandle;
        if (trackingPointer && pointerIndex < 0 && !handlePreemptsTerminal) return;

        switch (action) {
            case MotionEvent.ACTION_DOWN:
                mToolbarFromHandle = fromSelectionHandle;
                mToolbarPointerId = event.getPointerId(0);
                mToolbarDownRawX = event.getRawX();
                mToolbarDownRawY = event.getRawY();
                mToolbarGesture = ToolbarGesture.DOWN;
                break;
            case MotionEvent.ACTION_MOVE:
                // Motion after the selection-start long press does not move the handles.
                // Hiding for that jitter can leave the Android 17 toolbar stuck hidden.
                if (mToolbarGesture == ToolbarGesture.DOWN) {
                    float dx = event.getRawX(pointerIndex) - mToolbarDownRawX;
                    float dy = event.getRawY(pointerIndex) - mToolbarDownRawY;
                    int slop = ViewConfiguration.get(mView.getContext()).getScaledTouchSlop();
                    if (dx * dx + dy * dy > slop * slop) mToolbarGesture = ToolbarGesture.DRAGGING;
                }
                if (mToolbarGesture == ToolbarGesture.DRAGGING) hideFloatingToolbar();
                break;
            case MotionEvent.ACTION_POINTER_UP: {
                int actionIndex = event.getActionIndex();
                if (actionIndex != pointerIndex) break;
                if (mToolbarFromHandle && event.getPointerCount() > 1) {
                    int remainingIndex = actionIndex == 0 ? 1 : 0;
                    mToolbarPointerId = event.getPointerId(remainingIndex);
                    mToolbarDownRawX = event.getRawX(remainingIndex);
                    mToolbarDownRawY = event.getRawY(remainingIndex);
                    break;
                }
                resetToolbarGesture();
                showFloatingToolbar();
                break;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                resetToolbarGesture();
                showFloatingToolbar();
                break;
        }
    }
}
