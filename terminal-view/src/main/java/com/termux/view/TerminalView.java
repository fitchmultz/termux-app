package com.termux.view;

import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.HapticFeedbackConstants;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MotionEvent;
import android.view.View;
import android.view.autofill.AutofillManager;
import android.view.autofill.AutofillValue;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.widget.Scroller;

import java.util.Objects;

import androidx.annotation.Nullable;

import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;
import com.termux.view.textselection.TerminalSelectionSnapshot;
import com.termux.view.textselection.TextSelectionCursorController;

/** View displaying and interacting with a {@link TerminalSession}. */
public final class TerminalView extends View {

    /** Log terminal view key and IME events. */
    static boolean TERMINAL_VIEW_KEY_LOGGING_ENABLED = false;

    /** The currently displayed terminal session, whose emulator is {@link #mEmulator}. */
    public TerminalSession mTermSession;
    /** Our terminal emulator whose session is {@link #mTermSession}. */
    public TerminalEmulator mEmulator;

    public TerminalRenderer mRenderer;

    public TerminalViewClient mClient;

    TextSelectionCursorController mTextSelectionCursorController;

    public static final int TERMINAL_CURSOR_BLINK_RATE_MIN = 100;
    public static final int TERMINAL_CURSOR_BLINK_RATE_MAX = 2000;

    /** The top row of text to display. Ranges from -activeTranscriptRows to 0. */
    private int mTopRow;
    int[] mDefaultSelectors = new int[]{-1,-1,-1,-1};

    float mScaleFactor = 1.f;
    final GestureAndScaleRecognizer mGestureRecognizer;

    /**
     * Coordinates of the finger gesture currently reported as mouse wheel events. The gesture is
     * identified by its DOWN time; a new DOWN replaces the anchor.
     */
    private static final class MouseScrollAnchor {
        final int x, y;
        final long downTime;

        MouseScrollAnchor(int x, int y, long downTime) {
            this.x = x;
            this.y = y;
            this.downTime = downTime;
        }
    }

    private MouseScrollAnchor mMouseScrollAnchor;
    private float mVerticalWheelRemainder, mHorizontalWheelRemainder;
    private boolean mMousePrimaryPressed;
    private boolean mSingleTapDetected;
    private Runnable mOnTouchDownListener;

    final Scroller mScroller;
    private final Runnable mFlingFrame = this::advanceFling;
    private static final int DEFAULT_TEXT_SIZE_SP = 14;
    private final int[] mMouseColumnAndRow = new int[2];
    private int mFlingLastTopRow;

    /** What was left in from scrolling movement. */
    float mScrollRemainder;

    /** No dead key is waiting for its letter. */
    static final int NO_COMBINING_ACCENT = 0;
    /**
     * The dead-key accent waiting for its letter, or {@link #NO_COMBINING_ACCENT}. It is cleared by
     * the next letter, a Ctrl/left-Alt shortcut, or reattachment.
     */
    int mCombiningAccent = NO_COMBINING_ACCENT;

    boolean hasPendingCombiningAccent() {
        return mCombiningAccent != NO_COMBINING_ACCENT;
    }

    final TerminalViewImeConnection mIme = new TerminalViewImeConnection(this);
    final TerminalViewKittyKeys mKittyKeys = new TerminalViewKittyKeys(this);
    final TerminalViewSelectionAndMenu mSelection = new TerminalViewSelectionAndMenu(this);
    final TerminalViewAccessibility mAccessibility;
    private final TerminalViewCursorBlinker mCursorBlinker = new TerminalViewCursorBlinker(this);

    /** The {@link KeyEvent} is generated from a virtual keyboard, like manually with the {@link KeyEvent#KeyEvent(int, int)} constructor. */
    public final static int KEY_EVENT_SOURCE_VIRTUAL_KEYBOARD = KeyCharacterMap.VIRTUAL_KEYBOARD; // -1

    /** The {@link KeyEvent} is generated from a non-physical device, like if 0 value is returned by {@link KeyEvent#getDeviceId()}. */
    public final static int KEY_EVENT_SOURCE_SOFT_KEYBOARD = 0;

    static final String LOG_TAG = "TerminalView";

    public TerminalView(Context context, AttributeSet attributes) { // NO_UCD (unused code)
        super(context, attributes);
        mGestureRecognizer = new GestureAndScaleRecognizer(context, new GestureAndScaleRecognizer.Listener() {

            boolean scrolledWithFinger;
            boolean scrolledHorizontally;

            @Override
            public boolean onUp(MotionEvent event) {
                mScrollRemainder = 0.0f;
                if (mEmulator != null && mEmulator.isMouseTrackingActive() && !isSelectingText() && !scrolledWithFinger) {
                    // Physical mouse events have already been forwarded in onTouchEvent.
                    if (event.isFromSource(InputDevice.SOURCE_MOUSE)) return true;
                    sendMouseEventCode(event, TerminalEmulator.MOUSE_LEFT_BUTTON, true);
                    sendMouseEventCode(event, TerminalEmulator.MOUSE_LEFT_BUTTON, false);
                    // A recognized touch tap may still adjust keyboard focus.
                }
                scrolledWithFinger = false;
                scrolledHorizontally = false;
                return false;
            }

            @Override
            public boolean onSingleTapUp(MotionEvent event) {
                if (mEmulator == null) return true;

                if (isSelectingText()) {
                    if (!mSelection.hasToolbarPointer()) dismissTextSelectionMode();
                    return true;
                }
                requestFocus();
                mSingleTapDetected = true;
                refreshImeComposingPreference();
                mIme.scheduleRestart(false);
                if (mEmulator.isMouseTrackingActive()) {
                    if (!event.isFromSource(InputDevice.SOURCE_MOUSE)) mClient.onTrackedSingleTapUp(event);
                } else {
                    mClient.onSingleTapUp(event);
                }
                return true;
            }

            @Override
            public boolean onScroll(MotionEvent e, float distanceX, float distanceY) {
                if (mEmulator == null || mGestureRecognizer.isInProgress()) return true;
                if (mEmulator.isMouseTrackingActive() && e.isFromSource(InputDevice.SOURCE_MOUSE)) {
                    // onTouchEvent already reports raw moves for a tracked primary press,
                    // including moves below the gesture detector's scroll threshold.
                    if (!mMousePrimaryPressed)
                        sendMouseEventCode(e, TerminalEmulator.MOUSE_LEFT_BUTTON_MOVED, true);
                    return true;
                }
                if (!scrolledWithFinger) {
                    // Lock the axis at the first scroll, after GestureDetector's touch slop.
                    scrolledHorizontally = mEmulator.isMouseTrackingActive() && !isSelectingText()
                        && Math.abs(distanceX) > Math.abs(distanceY);
                }
                scrolledWithFinger = true;
                if (scrolledHorizontally && !mEmulator.isMouseTrackingActive()) {
                    scrolledHorizontally = false;
                    mScrollRemainder = 0.0f;
                }
                float cellSize = scrolledHorizontally ? mRenderer.mFontWidth : mRenderer.mFontLineSpacing;
                float distance = (scrolledHorizontally ? distanceX : distanceY) + mScrollRemainder;
                int delta = (int) (distance / cellSize);
                mScrollRemainder = distance - delta * cellSize;
                if (scrolledHorizontally) {
                    doMouseScroll(e, delta, TerminalEmulator.MOUSE_WHEELLEFT_BUTTON, TerminalEmulator.MOUSE_WHEELRIGHT_BUTTON);
                } else {
                    doScroll(e, delta);
                }
                return true;
            }

            @Override
            public boolean onScale(float focusX, float focusY, float scale) {
                if (mEmulator == null || isSelectingText()) return true;
                mScaleFactor *= scale;
                mScaleFactor = mClient.onScale(mScaleFactor);
                return true;
            }

            @Override
            public void onScaleEnd() {
                mScaleFactor = 1.f;
            }

            @Override
            public boolean onFling(final MotionEvent e2, float velocityX, float velocityY) {
                // Tracked applications already received every gesture row; do not invent wheel
                // reports after release. Preserve kinetic scrolling when tracking is off.
                if (scrolledHorizontally || !canFlingTranscript()) return true;
                // Do not start scrolling until last fling has been taken care of:
                if (!mScroller.isFinished()) return true;

                float SCALE = 0.25f;
                mScroller.fling(0, mTopRow, 0, -(int) (velocityY * SCALE), 0, 0, -mEmulator.getScreen().getActiveTranscriptRows(), 0);
                mFlingLastTopRow = mTopRow;

                postOnAnimation(mFlingFrame);

                return true;
            }

            @Override
            public boolean onDown(float x, float y) {
                // Also reset after a cancelled gesture or a long press, which skips onUp().
                mScrollRemainder = 0.0f;
                scrolledWithFinger = false;
                scrolledHorizontally = false;
                return false;
            }

            @Override
            public void onLongPress(MotionEvent event) {
                if (mGestureRecognizer.isInProgress()) return;
                if (mClient.onLongPress(event)) return;
                if (!isSelectingText()) {
                    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                    startTextSelectionMode(event);
                    if (isSelectingText()) {
                        mSelection.markSelectionStartGesture();
                    }
                }
            }
        });
        mScroller = new Scroller(context);
        mAccessibility = new TerminalViewAccessibility(this, context);
    }

    /**
     * @param client The {@link TerminalViewClient} interface implementation to allow
     *               for communication between {@link TerminalView} and its client.
     */
    public void setTerminalViewClient(TerminalViewClient client) {
        this.mClient = client;
    }

    /**
     * Sets whether terminal view key logging is enabled or not.
     *
     * @param value The boolean value that defines the state.
     */
    public void setIsTerminalViewKeyLoggingEnabled(boolean value) {
        TERMINAL_VIEW_KEY_LOGGING_ENABLED = value;
    }

    /** Apply a changed opt-in setting on return without stealing focus from a native editor. */
    public void refreshImeComposingPreference() {
        mIme.refreshComposingPreference();
    }

    /**
     * Attach a {@link TerminalSession} to this view.
     *
     * <p>Attachment has two phases: this method only records the session, and {@link #updateSize()}
     * creates the emulator once the view has a non-zero size. Until then {@link #mEmulator} is
     * {@code null}, and key, touch and render paths deliberately drop input rather than guess a
     * geometry.
     *
     * @param session The {@link TerminalSession} this view will be displaying.
     */
    public boolean attachSession(TerminalSession session) {
        if (session == mTermSession) return false;
        TerminalSession previousSession = mTermSession;
        cancelRequestAutoFill();
        mKittyKeys.clearAll();
        mIme.onSessionAttaching(previousSession, session);
        stopTextSelectionMode();
        cancelPendingInputGesture();
        resetMouseInput();
        setTerminalCursorBlinkerState(false, true);
        mTermSession = session;
        if (session != null) mIme.markBoundSession();
        mEmulator = null;
        if (mRenderer != null) mRenderer.clearRowCache();
        mAccessibility.resetViewport();
        mCombiningAccent = NO_COMBINING_ACCENT;
        // Do not overwrite either session's cached offset before updateSize() restores it.
        setTopRow(0);

        updateSize();

        // Wait with enabling the scrollbar until we have a terminal to get scroll position from.
        setVerticalScrollBarEnabled(session != null);
        invalidate();
        // Rebind the served editor after null/rapid session changes without showing the keyboard.
        mIme.restartInvalidated();

        return true;
    }

    /** A delayed tap in an old pane must not steal focus after the destination changes. */
    public void cancelPendingInputGesture() {
        long now = SystemClock.uptimeMillis();
        MotionEvent cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0, 0, 0);
        mGestureRecognizer.onTouchEvent(cancel);
        cancel.recycle();
        mSelection.resetToolbarGesture();
        stopFling();
    }

    void stopFling() {
        if (mScroller.isFinished()) return;
        removeCallbacks(mFlingFrame);
        mScroller.abortAnimation();
        setFrameContentVelocity(0);
    }

    private boolean canFlingTranscript() {
        return isAttachedToWindow() && mEmulator != null && !mEmulator.isMouseTrackingActive() &&
            !mEmulator.isAlternateBufferActive() && !isSelectingText();
    }

    private void advanceFling() {
        if (mScroller.isFinished()) {
            setFrameContentVelocity(0f);
            return;
        }
        if (!canFlingTranscript() || mTopRow != mFlingLastTopRow) {
            stopFling();
            return;
        }
        boolean more = mScroller.computeScrollOffset();
        doScroll(null, mScroller.getCurrY() - mTopRow);
        mFlingLastTopRow = mTopRow;
        if (more && !mScroller.isFinished()) {
            // The scroller runs in transcript rows; Android expects pixels per second.
            setFrameContentVelocity(Math.abs(mScroller.getCurrVelocity()) * mRenderer.getFontLineSpacing());
            postOnAnimation(mFlingFrame);
        } else {
            setFrameContentVelocity(0f);
        }
    }

    @Override
    public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
        return mIme.onCreateInputConnection(outAttrs);
    }

    @Override
    protected int computeVerticalScrollRange() {
        return mEmulator == null ? 1 : mEmulator.getScreen().getActiveRows();
    }

    @Override
    protected int computeVerticalScrollExtent() {
        return mEmulator == null ? 1 : mEmulator.mRows;
    }

    @Override
    protected int computeVerticalScrollOffset() {
        return mEmulator == null ? 1 : mEmulator.getScreen().getActiveRows() + mTopRow - mEmulator.mRows;
    }

    public void onScreenUpdated() {
        onScreenUpdated(false);
    }

    public void onScreenUpdated(boolean skipScrolling) {
        mKittyKeys.pruneStale();
        if (mEmulator == null) return;
        mAccessibility.markTextDirty();
        if (mEmulator.isSynchronizedOutputActive()) {
            // Lifecycle refreshes may redraw the completed snapshot, but must not consume live state.
            invalidate();
            return;
        }

        int rowsInHistory = mEmulator.getScreen().getActiveTranscriptRows();
        if (mTopRow < -rowsInHistory) {
            stopFling();
            setTopRow(-rowsInHistory);
        } else if (rowsInHistory == 0) {
            stopFling();
        }

        boolean selecting = isSelectingText();
        boolean scrollLocked = mEmulator.isAutoScrollDisabled();
        if (selecting || scrollLocked) {

            // Do not scroll when selecting text.
            int rowShift = mEmulator.getScrollCounter();
            // A wheel scroll can leave the selection above the viewport.
            if (selecting) mTextSelectionCursorController.getSelectors(mDefaultSelectors);
            boolean selectionEvicted = selecting && mDefaultSelectors[0] - rowShift < -rowsInHistory;
            if (-mTopRow + rowShift > rowsInHistory || selectionEvicted) {
                // .. unless we're hitting the end of history transcript, in which
                // case we abort text selection and scroll to end.
                if (selecting) {
                    stopTextSelectionMode();
                    skipScrolling = false;
                }

                if (scrollLocked) {
                    setTopRow(Math.max(-rowsInHistory, mTopRow - rowShift));
                    skipScrolling = true;
                }
            } else {
                skipScrolling = true;
                setTopRow(mTopRow - rowShift);
                mSelection.decrementYTextSelectionCursors(rowShift);
            }
        }

        if (!skipScrolling && mTopRow != 0) {
            // Scroll down if not already there.
            if (mTopRow < -3) {
                // Awaken scroll bars only if scrolling a noticeable amount
                // - we do not want visible scroll bars during normal typing
                // of one row at a time.
                awakenScrollBars();
            }
            stopFling();
            setTopRow(0);
        }

        mEmulator.clearScrollCounter();

        invalidate();
    }

    /**
     * This must be called by the hosting activity in {@link Activity#onContextMenuClosed(Menu)}
     * when context menu for the {@link TerminalView} is started by
     * {@link TextSelectionCursorController#ACTION_MORE} is closed.
     */
    public void onContextMenuClosed(Menu menu) {
        // Unset the stored text since it shouldn't be used anymore and should be cleared from memory
        unsetStoredSelectedText();
    }

    private int defaultTextSizePx() {
        return Math.max(1, Math.round(TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP, DEFAULT_TEXT_SIZE_SP, getResources().getDisplayMetrics())));
    }

    private TerminalRenderer ensureRenderer() {
        if (mRenderer == null) {
            mRenderer = new TerminalRenderer(defaultTextSizePx(), Typeface.MONOSPACE);
        }
        return mRenderer;
    }

    /**
     * Sets the text size, which in turn sets the number of rows and columns.
     *
     * @param textSize the new font size, in pixels.
     */
    public void setTextSize(int textSize) {
        if (mRenderer != null && mRenderer.mTextSize == textSize) return;
        mRenderer = new TerminalRenderer(textSize, mRenderer == null ? Typeface.MONOSPACE : mRenderer.mTypeface);
        updateSize();
        invalidate();
    }

    public void setTypeface(Typeface newTypeface) {
        if (mRenderer == null) {
            mRenderer = new TerminalRenderer(defaultTextSizePx(), newTypeface);
            updateSize();
            invalidate();
            return;
        }
        if (Objects.equals(mRenderer.mTypeface, newTypeface)) return;
        mRenderer = new TerminalRenderer(mRenderer.mTextSize, newTypeface);
        updateSize();
        invalidate();
    }

    @Override
    public boolean onCheckIsTextEditor() {
        return true;
    }

    @Override
    public boolean isOpaque() {
        return true;
    }

    /**
     * Get the zero indexed column and row of the terminal view for the
     * position of the event.
     *
     * @param event The event with the position to get the column and row for.
     * @param relativeToScroll If true the column number will take the scroll
     * position into account. E.g. if scrolled 3 lines up and the event
     * position is in the top left, column will be -3 if relativeToScroll is
     * true and 0 if relativeToScroll is false.
     * @return Array with the column and row.
     */
    public int[] getColumnAndRow(MotionEvent event, boolean relativeToScroll) {
        int[] result = new int[2];
        fillColumnAndRow(event, relativeToScroll, result);
        return result;
    }

    private void fillColumnAndRow(MotionEvent event, boolean relativeToScroll, int[] out) {
        int column = (int) (event.getX() / mRenderer.mFontWidth);
        int row = (int) ((event.getY() - mRenderer.mFontLineSpacingAndAscent) / mRenderer.mFontLineSpacing);
        if (relativeToScroll) {
            row += getPresentedTopRow();
        }
        out[0] = column;
        out[1] = row;
    }

    private static boolean isPointerScrollSource(MotionEvent event) {
        return event.isFromSource(InputDevice.SOURCE_MOUSE) || event.isFromSource(InputDevice.SOURCE_TOUCHPAD);
    }

    /** Send a single mouse event code to the terminal. */
    void sendMouseEventCode(MotionEvent e, int button, boolean pressed) {
        fillColumnAndRow(e, false, mMouseColumnAndRow);
        int x = mMouseColumnAndRow[0] + 1;
        int y = mMouseColumnAndRow[1] + 1;
        if (pressed && button >= TerminalEmulator.MOUSE_WHEELUP_BUTTON && button <= TerminalEmulator.MOUSE_WHEELRIGHT_BUTTON &&
            !isPointerScrollSource(e) && e.getDownTime() != 0) {
            if (mMouseScrollAnchor != null && mMouseScrollAnchor.downTime == e.getDownTime()) {
                x = mMouseScrollAnchor.x;
                y = mMouseScrollAnchor.y;
            } else {
                mMouseScrollAnchor = new MouseScrollAnchor(x, y, e.getDownTime());
            }
        }
        mEmulator.sendMouseEvent(button, x, y, pressed);
    }

    /** Perform a scroll, either from dragging the screen or by scrolling a mouse wheel. */
    void doScroll(MotionEvent event, int rowsDown) {
        if (rowsDown == 0) return;
        if (mEmulator.isMouseTrackingActive()) {
            doMouseScroll(event, rowsDown, TerminalEmulator.MOUSE_WHEELUP_BUTTON, TerminalEmulator.MOUSE_WHEELDOWN_BUTTON);
        } else if (mEmulator.isAlternateBufferActive()) {
            // Pagers such as less need an individual arrow key for each row.
            int key = rowsDown < 0 ? KeyEvent.KEYCODE_DPAD_UP : KeyEvent.KEYCODE_DPAD_DOWN;
            for (int i = 0; i < Math.abs(rowsDown); i++) handleKeyCode(key, 0);
        } else {
            int oldest = -mEmulator.getScreen().getActiveTranscriptRows();
            int top = (int) Math.max(oldest, Math.min(0, (long) mTopRow + rowsDown));
            if (top != mTopRow) {
                setTopRow(top);
                if (!awakenScrollBars()) invalidate();
            }
        }
    }

    /** Both wheel axes use the same encoder and gesture-origin cell. */
    void doMouseScroll(MotionEvent event, int steps, int negativeButton, int positiveButton) {
        int button = steps < 0 ? negativeButton : positiveButton;
        for (int i = 0; i < Math.abs(steps); i++) {
            sendMouseEventCode(event, button, true);
        }
    }

    /** Overriding {@link View#onGenericMotionEvent(MotionEvent)}. */
    @Override
    public boolean onGenericMotionEvent(MotionEvent event) {
        if (mEmulator != null && isPointerScrollSource(event) && event.getAction() == MotionEvent.ACTION_SCROLL) {
            mVerticalWheelRemainder += event.getAxisValue(MotionEvent.AXIS_VSCROLL);
            int vertical = (int) mVerticalWheelRemainder;
            mVerticalWheelRemainder -= vertical;
            if (vertical != 0) {
                stopFling();
                doScroll(event, -3 * vertical);
            }

            if (mEmulator.isMouseTrackingActive()) {
                mHorizontalWheelRemainder += event.getAxisValue(MotionEvent.AXIS_HSCROLL);
                int horizontal = (int) mHorizontalWheelRemainder;
                mHorizontalWheelRemainder -= horizontal;
                if (horizontal != 0) {
                    stopFling();
                    doMouseScroll(event, horizontal, TerminalEmulator.MOUSE_WHEELLEFT_BUTTON, TerminalEmulator.MOUSE_WHEELRIGHT_BUTTON);
                }
            } else {
                mHorizontalWheelRemainder = 0;
            }
            return true;
        }
        return false;
    }

    private void resetMouseInput() {
        mMouseScrollAnchor = null;
        mVerticalWheelRemainder = mHorizontalWheelRemainder = 0;
        mMousePrimaryPressed = false;
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }

    public void setOnTouchDownListener(@Nullable Runnable listener) {
        mOnTouchDownListener = listener;
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        final int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN && mOnTouchDownListener != null) {
            mOnTouchDownListener.run();
        }
        if (mEmulator == null) return true;
        if (action == MotionEvent.ACTION_DOWN) stopFling();

        boolean mouse = event.isFromSource(InputDevice.SOURCE_MOUSE);
        if (mMousePrimaryPressed && (action == MotionEvent.ACTION_CANCEL || (mouse && action == MotionEvent.ACTION_UP))) {
            mMousePrimaryPressed = false;
            if (mEmulator.isMouseTrackingActive()) sendMouseEventCode(event, TerminalEmulator.MOUSE_LEFT_BUTTON, false);
        }
        if (isSelectingText()) {
            updateFloatingToolbarVisibility(event);
            mGestureRecognizer.onTouchEvent(event);
            return true;
        } else if (mouse) {
            if (event.isButtonPressed(MotionEvent.BUTTON_SECONDARY)) {
                if (action == MotionEvent.ACTION_DOWN) showContextMenu();
                return true;
            } else if (event.isButtonPressed(MotionEvent.BUTTON_TERTIARY)) {
                if (action == MotionEvent.ACTION_DOWN) mTermSession.onPasteTextFromClipboard();
                return true;
            } else if (mEmulator.isMouseTrackingActive()) { // BUTTON_PRIMARY.
                if (action == MotionEvent.ACTION_DOWN) {
                    mMousePrimaryPressed = true;
                    sendMouseEventCode(event, TerminalEmulator.MOUSE_LEFT_BUTTON, true);
                } else if (action == MotionEvent.ACTION_MOVE && mMousePrimaryPressed) {
                    sendMouseEventCode(event, TerminalEmulator.MOUSE_LEFT_BUTTON_MOVED, true);
                }
            }
        }

        mSingleTapDetected = false;
        mGestureRecognizer.onTouchEvent(event);
        if (mSingleTapDetected) {
            mSingleTapDetected = false;
            performClick();
        }
        return true;
    }

    boolean superOnKeyPreIme(int keyCode, KeyEvent event) {
        return super.onKeyPreIme(keyCode, event);
    }

    boolean superOnKeyDown(int keyCode, KeyEvent event) {
        return super.onKeyDown(keyCode, event);
    }

    boolean superOnKeyUp(int keyCode, KeyEvent event) {
        return super.onKeyUp(keyCode, event);
    }

    @Override
    public boolean onKeyPreIme(int keyCode, KeyEvent event) {
        return mKittyKeys.onKeyPreIme(keyCode, event);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        return mKittyKeys.onKeyDown(keyCode, event);
    }

    public void inputCodePoint(int eventSource, int codePoint, boolean controlDownFromEvent, boolean leftAltDownFromEvent) {
        mKittyKeys.inputCodePoint(eventSource, codePoint, controlDownFromEvent, leftAltDownFromEvent);
    }

    /** Input the specified keyCode if applicable and return if the input was consumed. */
    public boolean handleKeyCode(int keyCode, int keyMod) {
        return mKittyKeys.handleKeyCode(keyCode, keyMod);
    }

    public boolean handleKeyCodeAction(int keyCode, int keyMod) {
        return mKittyKeys.handleKeyCodeAction(keyCode, keyMod);
    }

    /**
     * Called when a key is released in the view.
     *
     * @param keyCode The keycode of the key which was released.
     * @param event   A {@link KeyEvent} describing the event.
     * @return Whether the event was handled.
     */
    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        return mKittyKeys.onKeyUp(keyCode, event);
    }

    @Override
    protected void onFocusChanged(boolean gainFocus, int direction, android.graphics.Rect previouslyFocusedRect) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect);
        if (!gainFocus) {
            mKittyKeys.clearAll();
            mIme.invalidate();
        } else {
            refreshImeComposingPreference();
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        if (!hasWindowFocus) mKittyKeys.clearAll();
        mIme.onWindowFocusChanged(hasWindowFocus);
    }

    /**
     * This is called during layout when the size of this view has changed. If you were just added to the view
     * hierarchy, you're called with the old values of 0.
     */
    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        updateSize();
    }

    /**
     * Check if the terminal size in rows and columns should be updated.
     *
     * <p>This is where a session attached by {@link #attachSession} becomes live: the emulator is
     * created on first sizing, or resized afterwards, and the view records the new instance.
     */
    public void updateSize() {
        int viewWidth = getWidth();
        int viewHeight = getHeight();
        if (viewWidth == 0 || viewHeight == 0 || mTermSession == null) return;

        TerminalRenderer renderer = ensureRenderer();
        // Set to 80 and 24 if you want to enable vttest.
        int newColumns = Math.max(4, (int) (viewWidth / renderer.mFontWidth));
        int newRows = Math.max(4, (viewHeight - renderer.mFontLineSpacingAndAscent) / renderer.mFontLineSpacing);

        int cellWidth = Math.max(1, (int) renderer.getFontWidth());
        int cellHeight = renderer.getFontLineSpacing();
        boolean gridChanged = mEmulator == null || newColumns != mEmulator.mColumns || newRows != mEmulator.mRows;
        if (gridChanged || cellWidth != mEmulator.getCellWidthPixels() || cellHeight != mEmulator.getCellHeightPixels()) {
            if (gridChanged && isSelectingText()) stopTextSelectionMode();
            mTermSession.updateSize(newColumns, newRows, cellWidth, cellHeight);
            mEmulator = mTermSession.getEmulator();
            mClient.onEmulatorSet();

            // Keep a running blinker bound to this view's current emulator.
            mCursorBlinker.updateEmulator(mEmulator);

            // Reflow or history clearing may have removed rows since this view last displayed them.
            int rowsInHistory = mEmulator.getScreen().getActiveTranscriptRows();
            setTopRow(Math.min(0, Math.max(-rowsInHistory, mEmulator.getTopRow())));
            scrollTo(0, 0);
            // Consume output accumulated while detached once, without following it to the bottom.
            onScreenUpdated(true);
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (mEmulator == null) {
            canvas.drawColor(0XFF000000);
        } else {
            // render the terminal view and highlight any selected text
            int[] sel = mDefaultSelectors;
            if (mTextSelectionCursorController != null) {
                mTextSelectionCursorController.getSelectors(sel);
            }

            char[] preview = mIme.getActivePreviewChars();
            mRenderer.render(mEmulator, canvas, mTopRow, sel[0], sel[1], sel[2], sel[3], preview != null);
            mAccessibility.updateContentDescriptionIfNeeded(mEmulator, mTopRow);

            // render the text selection handles
            mSelection.renderTextSelection();
            if (preview != null) {
                mRenderer.renderComposingText(mEmulator.getRendererState(), canvas, mTopRow,
                    preview, 0, preview.length, mIme.getPreviewCursor());
            }
        }
    }

    public TerminalSession getCurrentSession() {
        return mTermSession;
    }

    public int getCursorX(float x) {
        return (int) (x / mRenderer.mFontWidth);
    }

    public int getCursorY(float y) {
        return (int) ((y - mRenderer.mFontLineSpacingAndAscent) / mRenderer.mFontLineSpacing) + getPresentedTopRow();
    }

    public int getPointX(int cx) {
        cx = Math.min(cx, mEmulator.getRendererState().getColumns());
        return Math.round(cx * mRenderer.mFontWidth);
    }

    public int getPointY(int cy) {
        return Math.round((cy - getPresentedTopRow()) * mRenderer.mFontLineSpacing);
    }

    /** Completed synchronized frames have no transcript; leave the live scroll offset intact. */
    public int getPresentedTopRow() {
        return Math.max(mTopRow, -mEmulator.getRendererState().getScreen().getActiveTranscriptRows());
    }

    public int getTopRow() {
        return mTopRow;
    }

    public void setTopRow(int topRow) {
        if (mTopRow != topRow) mAccessibility.markTextDirty();
        mTopRow = topRow;
        if (mEmulator != null) mEmulator.setTopRow(topRow);
    }

    @Override
    public void autofill(AutofillValue value) {
        mAccessibility.autofill(value);
    }

    @Override
    public int getAutofillType() {
        return mAccessibility.getAutofillType();
    }

    @Override
    public String[] getAutofillHints() {
        return mAccessibility.getAutofillHints();
    }

    @Override
    public AutofillValue getAutofillValue() {
        return mAccessibility.getAutofillValue();
    }

    @Override
    public int getImportantForAutofill() {
        return mAccessibility.getImportantForAutofill();
    }

    public AutofillManager getAutoFillManagerService() {
        return mAccessibility.getAutoFillManagerService();
    }

    public boolean isAutoFillEnabled() {
        return mAccessibility.isAutoFillEnabled();
    }

    public synchronized void requestAutoFillUsername() {
        requestAutoFill(new String[]{View.AUTOFILL_HINT_USERNAME});
    }

    public synchronized void requestAutoFillPassword() {
        requestAutoFill(new String[]{View.AUTOFILL_HINT_PASSWORD});
    }

    public synchronized void requestAutoFill(String[] autoFillHints) {
        mAccessibility.requestAutoFill(autoFillHints);
    }

    public synchronized void cancelRequestAutoFill() {
        mAccessibility.cancelRequestAutoFill();
    }

    /**
     * Set terminal cursor blinker rate. It must be between {@link #TERMINAL_CURSOR_BLINK_RATE_MIN}
     * and {@link #TERMINAL_CURSOR_BLINK_RATE_MAX}, otherwise it will be disabled.
     *
     * The {@link #setTerminalCursorBlinkerState(boolean, boolean)} must be called after this
     * for changes to take effect if not disabling.
     *
     * @param blinkRate The value to set.
     * @return Returns {@code true} if setting blinker rate was successfully set, otherwise {@code false}.
     */
    public synchronized boolean setTerminalCursorBlinkerRate(int blinkRate) {
        return mCursorBlinker.setRate(blinkRate);
    }

    public synchronized boolean isTerminalCursorBlinkerRunning() {
        return mCursorBlinker.isRunning();
    }

    /**
     * Sets whether cursor blinker should be started or stopped. Cursor blinker will only be
     * started if the configured rate is between {@link #TERMINAL_CURSOR_BLINK_RATE_MIN} and
     * {@link #TERMINAL_CURSOR_BLINK_RATE_MAX}.
     *
     * @param start If cursor blinker should be started or stopped.
     * @param startOnlyIfCursorEnabled If set to {@code true}, then it will also be checked if the
     *                                 cursor is even enabled by {@link TerminalEmulator} before
     *                                 starting the cursor blinker.
     */
    public synchronized void setTerminalCursorBlinkerState(boolean start, boolean startOnlyIfCursorEnabled) {
        mCursorBlinker.setState(start, startOnlyIfCursorEnabled);
    }

    TextSelectionCursorController getTextSelectionCursorController() {
        return mSelection.getTextSelectionCursorController();
    }

    public boolean isSelectingText() {
        return mSelection.isSelectingText();
    }

    /** Get the currently selected text if selecting. */
    public String getSelectedText() {
        return mSelection.getSelectedText();
    }

    /** Get the selected text stored before "MORE" button was pressed on the context menu. */
    @Nullable
    public String getStoredSelectedText() {
        return mSelection.getStoredSelectedText();
    }

    /** Unset the selected text stored before "MORE" button was pressed on the context menu. */
    public void unsetStoredSelectedText() {
        mSelection.unsetStoredSelectedText();
    }

    public void startTextSelectionMode(MotionEvent event) {
        mSelection.startTextSelectionMode(event);
    }

    /** Complete a dismissed selection on the UI thread, using its original session for Copy. */
    public void completeSelectionAction(TerminalSelectionSnapshot snapshot, String resolvedText) {
        mSelection.completeSelectionAction(snapshot, resolvedText);
    }

    public void stopTextSelectionMode() {
        mSelection.stopTextSelectionMode();
    }

    void dismissTextSelectionMode() {
        mSelection.dismissTextSelectionMode();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        mAccessibility.onAttachedToWindow();
        mSelection.onAttachedToWindow();
        refreshImeComposingPreference();
    }

    @Override
    protected void onDetachedFromWindow() {
        if (mRenderer != null) mRenderer.clearRowCache();
        mAccessibility.onDetachedFromWindow();
        cancelPendingInputGesture();
        resetMouseInput();
        setTerminalCursorBlinkerState(false, false);
        super.onDetachedFromWindow();
        mKittyKeys.clearAll();
        mIme.invalidate();
        mSelection.onDetachedFromWindow();
    }

    void hideFloatingToolbar() {
        mSelection.hideFloatingToolbar();
    }

    public void updateFloatingToolbarVisibility(MotionEvent event) {
        mSelection.updateFloatingToolbarVisibility(event, false);
    }

    public void updateFloatingToolbarVisibility(MotionEvent event, boolean fromSelectionHandle) {
        mSelection.updateFloatingToolbarVisibility(event, fromSelectionHandle);
    }

}
