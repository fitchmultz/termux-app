package com.termux.view;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.Selection;
import android.text.TextUtils;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.ActionMode;
import android.view.HapticFeedbackConstants;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewTreeObserver;
import android.view.accessibility.AccessibilityManager;
import android.view.autofill.AutofillManager;
import android.view.autofill.AutofillValue;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.ExtractedTextRequest;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.Scroller;

import java.util.HashMap;
import java.util.Map;
import java.util.Iterator;
import java.util.Objects;
import java.nio.charset.StandardCharsets;

import androidx.annotation.Nullable;

import com.termux.terminal.KeyHandler;
import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalRow;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalRendererState;
import com.termux.terminal.TerminalSession;
import com.termux.view.textselection.TerminalSelectionSnapshot;
import com.termux.view.textselection.TextSelectionCursorController;

/** View displaying and interacting with a {@link TerminalSession}. */
public final class TerminalView extends View {

    /** Log terminal view key and IME events. */
    private static boolean TERMINAL_VIEW_KEY_LOGGING_ENABLED = false;

    /** The currently displayed terminal session, whose emulator is {@link #mEmulator}. */
    public TerminalSession mTermSession;
    /** Our terminal emulator whose session is {@link #mTermSession}. */
    public TerminalEmulator mEmulator;

    public TerminalRenderer mRenderer;

    public TerminalViewClient mClient;

    private TextSelectionCursorController mTextSelectionCursorController;

    private enum ToolbarGesture { NONE, SELECTION_START, DOWN, DRAGGING }
    private ToolbarGesture mToolbarGesture = ToolbarGesture.NONE;
    private boolean mToolbarFromHandle;
    private int mToolbarPointerId;
    private float mToolbarDownRawX, mToolbarDownRawY;

    /**
     * The cursor blinker: OFF posts no toggles, RUNNING posts its own toggle at the configured
     * rate. A rate outside the supported range means OFF, never a half-started blinker.
     */
    private final CursorBlinker mCursorBlinker = new CursorBlinker();

    private final class CursorBlinker {
        private Handler handler;
        private TerminalCursorBlinkerRunnable runnable;
        private int rate;

        boolean hasValidRate() {
            return rate >= TERMINAL_CURSOR_BLINK_RATE_MIN && rate <= TERMINAL_CURSOR_BLINK_RATE_MAX;
        }

        boolean isRunning() {
            return runnable != null;
        }

        /** Remove pending toggles and clear the active runnable. */
        void stop() {
            if (handler != null && runnable != null) handler.removeCallbacks(runnable);
            runnable = null;
        }

        void start(TerminalEmulator emulator) {
            if (handler == null) handler = new Handler(Looper.getMainLooper());
            runnable = new TerminalCursorBlinkerRunnable(emulator, rate);
            runnable.run();
        }

        void updateEmulator(TerminalEmulator emulator) {
            if (runnable != null) runnable.setEmulator(emulator);
        }
    }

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

    final Scroller mScroller;
    private final Runnable mFlingFrame = this::advanceFling;
    private static final int DEFAULT_TEXT_SIZE_SP = 14;
    private final int[] mMouseColumnAndRow = new int[2];
    private int mFlingLastTopRow;

    /** What was left in from scrolling movement. */
    float mScrollRemainder;

    /** No dead key is waiting for its letter. */
    private static final int NO_COMBINING_ACCENT = 0;
    /**
     * The dead-key accent waiting for its letter, or {@link #NO_COMBINING_ACCENT}. It is cleared by
     * the next letter, a Ctrl/left-Alt shortcut, or reattachment.
     */
    int mCombiningAccent = NO_COMBINING_ACCENT;

    private boolean hasPendingCombiningAccent() { return mCombiningAccent != NO_COMBINING_ACCENT; }

    /**
     * The IME connection this view serves.
     *
     * <p>{@code ABSENT}: no connection; {@code BOUND}: one {@link BaseInputConnection} is served,
     * either the opt-in composing editor or the legacy OFF/Honeyboard editor.
     *
     * <p>Invalidating returns to {@code ABSENT} and bumps {@link #generation}. Every deferred
     * runnable, queued restart and per-connection callback compares that generation (and its own
     * close flag), so work belonging to a replaced connection is dropped instead of replayed.
     * Rebound editors are requested without asking the keyboard to appear; a window-focus loss
     * defers the request until the matching gain.
     */
    private final ImeConnection mIme = new ImeConnection();

    private final class ImeConnection {
        private BaseInputConnection connection;
        private TerminalSession adoptedInitialSession;
        private BaseInputConnection acceptedWriteConnection;
        private boolean missedRebind;
        private long generation;
        private long queuedRestartGeneration = -1;
        private boolean composingEnabled;
        private boolean hadBoundSession;
        private boolean initialUnboundEligible;
        private boolean charBased;
        private boolean honeyboard;
        /** Every served connection is session-bound, including ordinary OFF editors. */
        private boolean restartAfterSessionChange;
        /** Only composing editors need invalidation on window-focus loss alone. */
        private boolean invalidateOnWindowFocusLoss;
        /** Defer rebinding after a known window-focus loss until the matching gain callback. */
        private boolean windowFocusLost;
        private String previewText;
        private char[] previewChars;
        private int previewCursor = -1;

        /** Return to ABSENT and make every deferred runnable of the old connection stale. */
        void invalidate() {
            // An uncommitted preview belongs to its original editor/session, never a new pane.
            if (composingEnabled && connection != null) connection.getEditable().clear();
            connection = null;
            adoptedInitialSession = null;
            acceptedWriteConnection = null;
            generation++;
            composingEnabled = false;
            charBased = false;
            honeyboard = false;
            setComposingTextPreview(null, -1);
        }

        /** Make the connection just created by {@link #onCreateInputConnection(EditorInfo)} current. */
        void adopt(BaseInputConnection served, boolean composing, boolean unboundEligible,
                   boolean charBased, boolean honeyboard) {
            connection = served;
            adoptedInitialSession = null;
            acceptedWriteConnection = null;
            composingEnabled = composing;
            initialUnboundEligible = unboundEligible;
            this.charBased = charBased;
            this.honeyboard = honeyboard;
            restartAfterSessionChange = served != null;
            invalidateOnWindowFocusLoss = composing;
        }

        /** Adopt the very first session onto a cold-start connection created while unbound. */
        boolean adoptInitialSession(TerminalSession session) {
            if (connection == null || composingEnabled || hadBoundSession || !initialUnboundEligible ||
                mClient == null || mClient.shouldEnableImeComposing() || !hasFocus() ||
                !mClient.isTerminalViewSelected() ||
                charBased != mClient.shouldEnforceCharBasedInput() ||
                honeyboard != isSamsungHoneyboardInputMethod()) return false;
            connection.getEditable().clear();
            adoptedInitialSession = session;
            return true;
        }

        boolean hasConfirmedReplacement() {
            return connection != null && acceptedWriteConnection == connection;
        }

        boolean needsRestart(boolean enableComposing, boolean charBased, boolean honeyboard) {
            if (connection == null) return restartAfterSessionChange;
            if (composingEnabled != enableComposing) return true;
            return !enableComposing && (this.charBased != charBased || this.honeyboard != honeyboard);
        }

        /** Queue at most one restart per generation. @return whether a restart was queued. */
        boolean queueRestart(long currentGeneration) {
            if (queuedRestartGeneration == currentGeneration) return false;
            queuedRestartGeneration = currentGeneration;
            return true;
        }
    }

    private void invalidateInputConnection() {
        mIme.invalidate();
    }

    private boolean canRequestImeRestart() {
        return mTermSession != null && mClient != null && hasFocus() && isAttachedToWindow() &&
            mClient.isTerminalViewSelected() && (!mIme.windowFocusLost || hasWindowFocus());
    }

    private boolean needsImeRestart(boolean invalidateCurrent) {
        if (invalidateCurrent) {
            return mIme.needsRestart(mClient.shouldEnableImeComposing(),
                mClient.shouldEnforceCharBasedInput(), isSamsungHoneyboardInputMethod());
        }
        return mIme.missedRebind && !mIme.hasConfirmedReplacement() && mIme.previewText == null;
    }

    private void scheduleImeRestart(boolean invalidateCurrent) {
        if (!canRequestImeRestart() || !needsImeRestart(invalidateCurrent)) return;
        final long generation = mIme.generation;
        final TerminalSession session = mTermSession;
        final BaseInputConnection expectedConnection = mIme.connection;
        if (!mIme.queueRestart(generation)) return;
        post(() -> {
            // An obsolete runnable must not release a newer generation's queued restart.
            if (mIme.queuedRestartGeneration == generation) mIme.queuedRestartGeneration = -1;
            if (generation != mIme.generation || mTermSession != session ||
                mIme.connection != expectedConnection || !canRequestImeRestart() ||
                !needsImeRestart(invalidateCurrent)) return;
            InputMethodManager imm = (InputMethodManager) getContext().getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) {
                // Base closure can run synchronously inside restartInput, before the replacement callback.
                // Skip pre-invalidation for stale-write retries so a healthy newer editor stays intact.
                if (invalidateCurrent && mIme.connection != null) invalidateInputConnection();
                imm.restartInput(TerminalView.this);
            }
        });
    }

    private void restartInvalidatedInputConnection() {
        scheduleImeRestart(true);
    }

    private void setComposingTextPreview(String text, int cursor) {
        if (text != mIme.previewText) {
            mIme.previewText = text;
            mIme.previewChars = text == null ? null : text.toCharArray();
        } else if (cursor == mIme.previewCursor) {
            return;
        }
        mIme.previewCursor = cursor;
        invalidate();
    }

    private void updateComposingTextPreview(BaseInputConnection connection) {
        if (!mIme.composingEnabled || connection != mIme.connection) return;
        Editable editable = connection.getEditable();
        int start = BaseInputConnection.getComposingSpanStart(editable);
        int end = BaseInputConnection.getComposingSpanEnd(editable);
        if (start < 0 || end <= start || end > editable.length()) {
            setComposingTextPreview(null, -1);
        } else {
            int selection = Selection.getSelectionStart(editable);
            String preview = mIme.previewText;
            int length = end - start;
            if (preview == null || preview.length() != length ||
                !TextUtils.regionMatches(editable, start, preview, 0, length))
                preview = TextUtils.substring(editable, start, end);
            setComposingTextPreview(preview,
                selection >= start && selection <= end ? selection - start : -1);
        }
    }

    private void finalizeComposingIfActive() {
        BaseInputConnection connection = mIme.connection;
        if (!mIme.composingEnabled || mIme.previewText == null || connection == null || !hasFocus()) return;
        long generation = mIme.generation;
        connection.finishComposingText();
        post(() -> {
            if (mIme.connection != connection || generation != mIme.generation ||
                !mIme.composingEnabled || mIme.previewText != null || !hasFocus() || !isAttachedToWindow() || !mClient.isTerminalViewSelected()) return;
            InputMethodManager imm = (InputMethodManager) getContext().getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.restartInput(TerminalView.this);
        });
    }

    /** Apply a changed opt-in setting on return without stealing focus from a native editor. */
    public void refreshImeComposingPreference() {
        if (!canRequestImeRestart()) return;
        // Keep an ordinary OFF editor current until a requested ON restart is actually admitted.
        if (mIme.composingEnabled && !mClient.shouldEnableImeComposing()) invalidateInputConnection();
        scheduleImeRestart(true);
    }

    /** Only terminal-delivered physical keys may produce a matching release. */
    private final KittyKeyPresses mKittyKeyPresses = new KittyKeyPresses();

    /**
     * Presses whose terminal-visible DOWN was admitted and whose UP still owns the release
     * capacity. An entry is stale once its session, emulator, screen or keyboard generation moves.
     */
    private final class KittyKeyPresses {
        private final Map<Long, KittyKeyPress> mPresses = new HashMap<>();

        void put(KeyEvent event, KittyKeyPress press) { mPresses.put(kittyKeyId(event), press); }

        KittyKeyPress remove(KeyEvent event) {
            return mPresses.isEmpty() ? null : mPresses.remove(kittyKeyId(event));
        }

        void cancel(KeyEvent event) {
            KittyKeyPress press = remove(event);
            if (press != null) press.reservation.cancel();
        }

        void cancelAll() {
            for (KittyKeyPress press : mPresses.values()) press.reservation.cancel();
            mPresses.clear();
        }

        /** Drop and release presses that can no longer produce a valid release. */
        void pruneStale() {
            if (mPresses.isEmpty()) return;
            Iterator<KittyKeyPress> iterator = mPresses.values().iterator();
            while (iterator.hasNext()) {
                KittyKeyPress press = iterator.next();
                if (!isCurrent(press)) {
                    press.reservation.cancel();
                    iterator.remove();
                }
            }
        }

        private boolean isCurrent(KittyKeyPress press) {
            return mTermSession == press.session && mEmulator == press.emulator &&
                mEmulator.getScreen() == press.screen && mEmulator.getKittyKeyboardGeneration() == press.generation;
        }
    }

    private static final class KittyKeyPress {
        final KeyHandler.KittyKey textKey;
        final int virtualModifiers;
        final String releaseCode;
        final TerminalSession session;
        final TerminalEmulator emulator;
        final Object screen;
        final long generation;
        final long downTime;
        final int releaseBytes;
        TerminalSession.InputReservation reservation;

        KittyKeyPress(KeyHandler.KittyKey textKey, int virtualModifiers, String releaseCode,
                      TerminalSession session, TerminalEmulator emulator, KeyEvent event, int releaseBytes) {
            this.textKey = textKey;
            this.virtualModifiers = virtualModifiers;
            this.releaseCode = releaseCode;
            this.session = session;
            this.releaseBytes = releaseBytes;
            this.emulator = emulator;
            screen = emulator.getScreen();
            generation = emulator.getKittyKeyboardGeneration();
            downTime = event.getDownTime();
        }
    }

    private static long kittyKeyId(KeyEvent event) {
        return ((long) event.getDeviceId() << 32) | (event.getKeyCode() & 0xffffffffL);
    }

    private static int kittyEventModifiers(KeyEvent event) {
        int modifiers = 0;
        if (event.isCtrlPressed()) modifiers |= KeyHandler.KEYMOD_CTRL;
        if (event.isAltPressed()) modifiers |= KeyHandler.KEYMOD_ALT;
        if (event.isShiftPressed()) modifiers |= KeyHandler.KEYMOD_SHIFT;
        if (event.isMetaPressed()) modifiers |= KeyHandler.KEYMOD_SUPER;
        if (event.isCapsLockOn()) modifiers |= KeyHandler.KEYMOD_CAPS_LOCK;
        if (event.isNumLockOn()) modifiers |= KeyHandler.KEYMOD_NUM_LOCK;
        return modifiers;
    }

    private KittyKeyPress prepareKittyKey(KeyEvent event, KeyHandler.KittyKey textKey, int modifiers, String releaseCode) {
        // Repeats reuse the initial promise and identity, even when their own admission fails.
        if (event == null || event.getAction() != KeyEvent.ACTION_DOWN || event.getRepeatCount() != 0 ||
            (mEmulator.getKittyKeyboardFlags() & KeyHandler.KITTY_REPORT_EVENTS) == 0 ||
            KeyHandler.isKittyRecoveryKey(event.getKeyCode())) return null;
        // UP uses live modifiers. Encode the largest supported variant, including Shift's captured
        // alternate field; no arbitrary byte margin or changed DOWN-modifier semantics is used.
        int allModifiers = KeyHandler.KEYMOD_SHIFT | KeyHandler.KEYMOD_ALT | KeyHandler.KEYMOD_CTRL |
            KeyHandler.KEYMOD_SUPER | KeyHandler.KEYMOD_CAPS_LOCK | KeyHandler.KEYMOD_NUM_LOCK;
        String largestRelease = textKey == null ? KeyHandler.getKittyReleaseCode(releaseCode, allModifiers) :
            KeyHandler.getKittyCodePoint(textKey, allModifiers, mEmulator.getKittyKeyboardFlags(), KeyHandler.KEY_EVENT_RELEASE);
        if (largestRelease == null) return null;
        return new KittyKeyPress(textKey, modifiers & ~kittyEventModifiers(event), releaseCode,
            mTermSession, mEmulator, event, largestRelease.getBytes(StandardCharsets.UTF_8).length);
    }

    private void writeKittyKey(String code, KeyEvent event, KeyHandler.KittyKey textKey, int modifiers, String releaseCode) {
        KittyKeyPress press = prepareKittyKey(event, textKey, modifiers, releaseCode);
        if (press == null) {
            mTermSession.tryWrite(code);
        } else {
            press.reservation = press.session.tryWriteAndReserveRelease(code, press.releaseBytes);
            if (press.reservation != null) mKittyKeyPresses.put(event, press);
        }
    }

    private void writeKittyCodePoint(boolean altDown, int codePoint, KeyEvent event, KeyHandler.KittyKey textKey, int modifiers) {
        KittyKeyPress press = prepareKittyKey(event, textKey, modifiers, null);
        if (press == null) {
            mTermSession.tryWriteCodePoint(altDown, codePoint);
        } else {
            press.reservation = press.session.tryWriteCodePointAndReserveRelease(altDown, codePoint, press.releaseBytes);
            if (press.reservation != null) mKittyKeyPresses.put(event, press);
        }
    }

    private void cancelKittyKey(KeyEvent event) { mKittyKeyPresses.cancel(event); }

    private void clearKittyKeyPresses() { mKittyKeyPresses.cancelAll(); }

    private void pruneKittyKeyPresses() { mKittyKeyPresses.pruneStale(); }

    /**
     * The one in-flight AutoFill request. While it is idle the view reports
     * {@link #AUTOFILL_TYPE_NONE}, {@link #IMPORTANT_FOR_AUTOFILL_NO} and no hints, so AutoFill UI
     * does not appear on its own. A request makes the view eligible only until the framework uses
     * it; every path ends in {@link #resetAutoFill()}.
     */
    private static final class AutoFillRequest {
        private int type = AUTOFILL_TYPE_NONE;
        private int importance = IMPORTANT_FOR_AUTOFILL_NO;
        private String[] hints = new String[0];
        private TerminalSession session;
    }

    private final AutoFillRequest mAutoFill = new AutoFillRequest();

    private final AccessibilityManager mAccessibilityManager;
    private final AccessibilityManager.AccessibilityStateChangeListener mAccessibilityListener =
        this::onAccessibilityStateChanged;
    private boolean mAccessibilityEnabled;
    private boolean mAccessibilityTextDirty;
    private AccessibleViewport mAccessibleViewport;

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

    /** The {@link KeyEvent} is generated from a virtual keyboard, like manually with the {@link KeyEvent#KeyEvent(int, int)} constructor. */
    public final static int KEY_EVENT_SOURCE_VIRTUAL_KEYBOARD = KeyCharacterMap.VIRTUAL_KEYBOARD; // -1

    /** The {@link KeyEvent} is generated from a non-physical device, like if 0 value is returned by {@link KeyEvent#getDeviceId()}. */
    public final static int KEY_EVENT_SOURCE_SOFT_KEYBOARD = 0;

    private static final String LOG_TAG = "TerminalView";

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
                    if (!hasToolbarPointer()) dismissTextSelectionMode();
                    return true;
                }
                requestFocus();
                refreshImeComposingPreference();
                scheduleImeRestart(false);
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
                // Why is true not returned here?
                // https://developer.android.com/training/gestures/detector.html#detect-a-subset-of-supported-gestures
                // Although setting this to true still does not solve the following errors when long pressing in terminal view text area
                // ViewDragHelper: Ignoring pointerId=0 because ACTION_DOWN was not received for this pointer before ACTION_MOVE
                // Commenting out the call to mGestureDetector.onTouchEvent(event) in GestureAndScaleRecognizer#onTouchEvent() removes
                // the error logging, so issue is related to GestureDetector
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
                        mToolbarGesture = ToolbarGesture.SELECTION_START;
                        mToolbarFromHandle = false;
                    }
                }
            }
        });
        mScroller = new Scroller(context);
        mAccessibilityManager = context.getSystemService(AccessibilityManager.class);
    }



    /**
     * @param client The {@link TerminalViewClient} interface implementation to allow
     *                           for communication between {@link TerminalView} and its client.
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
        clearKittyKeyPresses();
        mIme.missedRebind = false;
        boolean adoptedInitialSession = previousSession == null && session != null &&
            !mIme.hadBoundSession && mIme.adoptInitialSession(session);
        if (!adoptedInitialSession) invalidateInputConnection();
        stopTextSelectionMode();
        cancelPendingInputGesture();
        resetMouseInput();
        setTerminalCursorBlinkerState(false, true);
        mTermSession = session;
        if (session != null) mIme.hadBoundSession = true;
        mEmulator = null;
        if (mRenderer != null) mRenderer.clearRowCache();
        mAccessibleViewport = null;
        setContentDescription(null);
        mCombiningAccent = NO_COMBINING_ACCENT;
        // Do not overwrite either session's cached offset before updateSize() restores it.
        setTopRow(0);

        updateSize();

        // Wait with enabling the scrollbar until we have a terminal to get scroll position from.
        setVerticalScrollBarEnabled(session != null);
        invalidate();
        // Rebind the served editor after null/rapid session changes without showing the keyboard.
        restartInvalidatedInputConnection();

        return true;
    }

    /** A delayed tap in an old pane must not steal focus after the destination changes. */
    public void cancelPendingInputGesture() {
        long now = android.os.SystemClock.uptimeMillis();
        MotionEvent cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0, 0, 0);
        mGestureRecognizer.onTouchEvent(cancel);
        cancel.recycle();
        mToolbarGesture = ToolbarGesture.NONE;
        mToolbarFromHandle = false;
        stopFling();
    }

    private void stopFling() {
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

    /** Match the selected IME, not a device model: other keyboards retain their normal context. */
    private boolean isSamsungHoneyboardInputMethod() {
        try {
            String imeId = Settings.Secure.getString(getContext().getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD);
            return imeId != null && (imeId.equals("com.samsung.android.honeyboard") ||
                imeId.startsWith("com.samsung.android.honeyboard/"));
        } catch (Exception ignored) {
            return false;
        }
    }

    @Override
    public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
        invalidateInputConnection();
        final boolean selected = mClient.isTerminalViewSelected();
        final boolean focused = hasFocus();
        final boolean charBased = mClient.shouldEnforceCharBasedInput();
        final boolean composing = selected && focused && mClient.shouldEnableImeComposing();
        // Ensure that inputType is only set if TerminalView is selected view with the keyboard and
        // an alternate view is not selected, like an EditText. This is necessary if an activity is
        // initially started with the alternate view or if activity is returned to from another app
        // and the alternate view was the one selected the last time.
        if (selected) {
            if (composing) {
                outAttrs.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_NORMAL |
                    InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
                outAttrs.initialSelStart = outAttrs.initialSelEnd = 0;
                outAttrs.setInitialSurroundingText("");
            } else if (charBased) {
                // Some keyboards seems do not reset the internal state on TYPE_NULL.
                // Affects mostly Samsung stock keyboards.
                // https://github.com/termux/termux-app/issues/686
                // However, this is not a valid value as per AOSP since `InputType.TYPE_CLASS_*` is
                // not set and it logs a warning:
                // W/InputAttributes: Unexpected input class: inputType=0x00080090 imeOptions=0x02000000
                // https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:packages/inputmethods/LatinIME/java/src/com/android/inputmethod/latin/InputAttributes.java;l=79
                outAttrs.inputType = InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
            } else {
                // Using InputType.NULL is the most correct input type and avoids issues with other hacks.
                //
                // Previous keyboard issues:
                // https://github.com/termux/termux-packages/issues/25
                // https://github.com/termux/termux-app/issues/87.
                // https://github.com/termux/termux-app/issues/126.
                // https://github.com/termux/termux-app/issues/137 (japanese chars and TYPE_NULL).
                outAttrs.inputType = InputType.TYPE_NULL;
            }
        } else {
            // Corresponds to android:inputType="text"
            outAttrs.inputType =  InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_NORMAL;
        }

        // Note that IME_ACTION_NONE cannot be used as that makes it impossible to input newlines using the on-screen
        // keyboard on Android TV (see https://github.com/termux/termux-app/issues/221).
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN;

        // Honeyboard may suppress RIGHT before emitting a DPAD event if an empty terminal
        // Editable looks like its right boundary. This virtual context is metadata only.
        // The opt-in composing editor exposes its actual Editable, never Honeyboard's sentinels.
        final boolean honeyboard = !composing && selected && focused && isSamsungHoneyboardInputMethod();
        if (honeyboard) {
            outAttrs.initialSelStart = outAttrs.initialSelEnd = 1;
            outAttrs.setInitialSurroundingText("xx");
        }
        final long generation = ++mIme.generation;
        final TerminalSession boundSession = mTermSession;
        BaseInputConnection connection = new BaseInputConnection(this, true) {
            private boolean mClosed;
            private boolean mClosing;
            private boolean mRequestedStaleRestart;
            private int mExtractedTextToken = -1;
            private boolean mExtractedTextMonitor;
            private boolean mEditorUpdatePending;

            private boolean isCurrentConnection() {
                return !mClosed && mIme.connection == this && generation == mIme.generation &&
                    (boundSession == mTermSession ||
                        (boundSession == null && mTermSession != null && mIme.adoptedInitialSession == mTermSession));
            }

            private boolean isActiveComposingConnection() {
                return isCurrentConnection() && hasFocus() && isAttachedToWindow() && mClient.isTerminalViewSelected();
            }

            private boolean canWrite() {
                return composing ? isActiveComposingConnection() :
                    (isCurrentConnection() && (!honeyboard || !mIme.windowFocusLost || hasWindowFocus()));
            }

            private boolean canWriteOrRecover(boolean confirmsWrite) {
                if (canWrite()) {
                    if (confirmsWrite && !mClosing) {
                        mIme.acceptedWriteConnection = this;
                        mIme.missedRebind = false;
                    }
                    return true;
                }
                if (confirmsWrite) recoverStaleConnection();
                return false;
            }

            private void recoverStaleConnection() {
                if (mClosed || mClosing || !canRequestImeRestart() || !hasWindowFocus() ||
                    mIme.hasConfirmedReplacement()) return;
                // Record missed-rebind evidence on the active session so a dropped or coalesced
                // restart still allows an explicit tap retry until session change or real input.
                mIme.missedRebind = true;
                if (mRequestedStaleRestart) return;
                mRequestedStaleRestart = true;
                scheduleImeRestart(false);
            }

            @Override
            public boolean sendKeyEvent(KeyEvent event) {
                return canWriteOrRecover(event != null) && super.sendKeyEvent(event);
            }

            private boolean hasNonEmptyComposingSpan() {
                Editable editable = getEditable();
                int start = BaseInputConnection.getComposingSpanStart(editable);
                int end = BaseInputConnection.getComposingSpanEnd(editable);
                // An empty framework COMPOSING marker is not an active preedit.
                return start >= 0 && end > start && end <= editable.length();
            }

            private boolean finishComposingTextIfNoPreedit() {
                if (!composing || !isActiveComposingConnection() || hasNonEmptyComposingSpan() ||
                    getEditable().length() == 0) return false;
                finishComposingText();
                return true;
            }

            private boolean useHoneyboardVirtualEditor() {
                return honeyboard && isCurrentConnection() && hasFocus() && isAttachedToWindow() &&
                    (!mIme.windowFocusLost || hasWindowFocus()) &&
                    mClient.isTerminalViewSelected() && isSamsungHoneyboardInputMethod();
            }

            private ExtractedText honeyboardExtractedText() {
                ExtractedText result = new ExtractedText();
                result.text = "xx";
                result.startOffset = 0;
                result.partialStartOffset = result.partialEndOffset = -1;
                result.selectionStart = result.selectionEnd = 1;
                return result;
            }

            private ExtractedText composingExtractedText() {
                Editable editable = getEditable();
                ExtractedText result = new ExtractedText();
                result.text = editable.toString();
                result.startOffset = 0;
                result.partialStartOffset = result.partialEndOffset = -1;
                result.selectionStart = Selection.getSelectionStart(editable);
                result.selectionEnd = Selection.getSelectionEnd(editable);
                return result;
            }

            private void synchronizeComposingEditor() {
                if (!composing || !isActiveComposingConnection()) return;
                updateComposingTextPreview(this);
                queueEditorUpdate();
            }

            private void synchronizeHoneyboardVirtualEditor() {
                if (!mEditorUpdatePending && useHoneyboardVirtualEditor()) queueEditorUpdate();
            }

            // This connection owns its own pending update. Preview changes are synchronous,
            // but only the latest selection and monitored text need to cross into the IME.
            private void queueEditorUpdate() {
                if (mEditorUpdatePending) return;
                mEditorUpdatePending = true;
                post(() -> {
                    mEditorUpdatePending = false;
                    if (composing ? !isActiveComposingConnection() : !useHoneyboardVirtualEditor()) return;
                    InputMethodManager imm = getContext().getSystemService(InputMethodManager.class);
                    if (imm == null) return;
                    if (composing) {
                        Editable editable = getEditable();
                        imm.updateSelection(TerminalView.this, Selection.getSelectionStart(editable),
                            Selection.getSelectionEnd(editable), BaseInputConnection.getComposingSpanStart(editable),
                            BaseInputConnection.getComposingSpanEnd(editable));
                    } else {
                        imm.updateSelection(TerminalView.this, 1, 1, -1, -1);
                    }
                    if (mExtractedTextMonitor && mExtractedTextToken >= 0)
                        imm.updateExtractedText(TerminalView.this, mExtractedTextToken,
                            composing ? composingExtractedText() : honeyboardExtractedText());
                });
            }

            @Override
            public CharSequence getTextBeforeCursor(int length, int flags) {
                if (useHoneyboardVirtualEditor()) return length > 0 ? "x" : "";
                return honeyboard ? "" : super.getTextBeforeCursor(length, flags);
            }

            @Override
            public CharSequence getTextAfterCursor(int length, int flags) {
                if (useHoneyboardVirtualEditor()) return length > 0 ? "x" : "";
                return honeyboard ? "" : super.getTextAfterCursor(length, flags);
            }

            @Override
            public CharSequence getSelectedText(int flags) {
                return honeyboard ? null : super.getSelectedText(flags);
            }

            @Override
            public ExtractedText getExtractedText(ExtractedTextRequest request, int flags) {
                if (composing && !isActiveComposingConnection()) return null;
                if (!composing && !useHoneyboardVirtualEditor())
                    return honeyboard ? null : super.getExtractedText(request, flags);
                if (request != null) {
                    mExtractedTextToken = request.token;
                    mExtractedTextMonitor = (flags & InputConnection.GET_EXTRACTED_TEXT_MONITOR) != 0;
                }
                return composing ? composingExtractedText() : honeyboardExtractedText();
            }

            @Override
            public boolean setSelection(int start, int end) {
                if (!canWrite()) return false;
                if (!composing) return useHoneyboardVirtualEditor() || super.setSelection(start, end);
                boolean result = super.setSelection(start, end);
                synchronizeComposingEditor();
                Editable editable = getEditable();
                int composingStart = BaseInputConnection.getComposingSpanStart(editable);
                int composingEnd = BaseInputConnection.getComposingSpanEnd(editable);
                if (result && composingStart >= 0 && composingEnd >= composingStart &&
                    (start < composingStart || start > composingEnd || end < composingStart || end > composingEnd))
                    finalizeComposingIfActive();
                return result;
            }

            @Override
            public boolean setComposingText(CharSequence text, int newCursorPosition) {
                if (!canWriteOrRecover(text != null && text.length() > 0)) return false;
                boolean result = super.setComposingText(text, newCursorPosition);
                if (!finishComposingTextIfNoPreedit()) synchronizeComposingEditor();
                synchronizeHoneyboardVirtualEditor();
                return result;
            }

            @Override
            public boolean setComposingRegion(int start, int end) {
                if (!canWrite()) return false;
                boolean result = super.setComposingRegion(start, end);
                if (!finishComposingTextIfNoPreedit()) synchronizeComposingEditor();
                synchronizeHoneyboardVirtualEditor();
                return result;
            }

            @Override
            public void closeConnection() {
                if (mClosed) return;
                mExtractedTextMonitor = false;
                // Base closure calls finishComposingText. Only a current OFF editor may flush.
                if (composing || !isCurrentConnection() || (honeyboard && mIme.windowFocusLost && !hasWindowFocus()))
                    getEditable().clear();
                mClosing = true;
                try {
                    super.closeConnection();
                } finally {
                    mClosed = true;
                }
                if (mIme.connection == this) invalidateInputConnection();
            }

            @Override
            public boolean finishComposingText() {
                if (TERMINAL_VIEW_KEY_LOGGING_ENABLED) mClient.logInfo(LOG_TAG, "IME: finishComposingText()");
                if (!canWriteOrRecover(!mClosing && getEditable().length() > 0)) return false;
                super.finishComposingText();
                if (composing) setComposingTextPreview(null, -1);

                sendTextToTerminal(getEditable());
                getEditable().clear();
                synchronizeComposingEditor();
                synchronizeHoneyboardVirtualEditor();
                return true;
            }

            @Override
            public boolean commitText(CharSequence text, int newCursorPosition) {
                if (TERMINAL_VIEW_KEY_LOGGING_ENABLED) {
                    mClient.logInfo(LOG_TAG, "IME: commitText(\"" + text + "\", " + newCursorPosition + ")");
                }
                if (text == null || !canWriteOrRecover(text.length() > 0)) return false;

                Editable content = getEditable();
                if (mEmulator == null) {
                    removeComposingSpans(content);
                    content.clear();
                    synchronizeComposingEditor();
                    synchronizeHoneyboardVirtualEditor();
                    return true;
                }

                super.commitText(text, newCursorPosition);
                if (composing) setComposingTextPreview(null, -1);
                // IMEs can commit a multiline paste at once; a lone newline is still Enter.
                if (mEmulator.isBracketedPasteModeEnabled() && text.length() > 1 &&
                    (TextUtils.indexOf(text, '\n') >= 0 || TextUtils.indexOf(text, '\r') >= 0)) {
                    stopTextSelectionMode();
                    mEmulator.paste(content.toString());
                } else {
                    sendTextToTerminal(content);
                }
                content.clear();
                synchronizeComposingEditor();
                synchronizeHoneyboardVirtualEditor();
                return true;
            }

            @Override
            public boolean deleteSurroundingText(int leftLength, int rightLength) {
                if (TERMINAL_VIEW_KEY_LOGGING_ENABLED) {
                    mClient.logInfo(LOG_TAG, "IME: deleteSurroundingText(" + leftLength + ", " + rightLength + ")");
                }
                if (!canWriteOrRecover(leftLength > 0 || rightLength > 0)) return false;
                if (composing && hasNonEmptyComposingSpan()) {
                    boolean result = super.deleteSurroundingText(leftLength, rightLength);
                    synchronizeComposingEditor();
                    return result;
                }
                // The stock Samsung keyboard with 'Auto check spelling' enabled sends leftLength > 1.
                KeyEvent deleteKey = new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL);
                for (int i = 0; i < leftLength; i++) sendKeyEvent(deleteKey);
                boolean result = super.deleteSurroundingText(leftLength, rightLength);
                synchronizeHoneyboardVirtualEditor();
                return result;
            }

            @Override
            public boolean deleteSurroundingTextInCodePoints(int beforeLength, int afterLength) {
                boolean validRange = beforeLength >= 0 && afterLength >= 0;
                if (!canWriteOrRecover(validRange && (beforeLength > 0 || afterLength > 0)) || !validRange) return false;
                if (composing && !hasNonEmptyComposingSpan())
                    return deleteSurroundingText(beforeLength, afterLength);
                boolean result = super.deleteSurroundingTextInCodePoints(beforeLength, afterLength);
                synchronizeComposingEditor();
                synchronizeHoneyboardVirtualEditor();
                return result;
            }

            void sendTextToTerminal(CharSequence text) {
                if (mEmulator == null) return;
                stopTextSelectionMode();
                final int textLengthInChars = text.length();
                for (int i = 0; i < textLengthInChars; i++) {
                    int codePoint = Character.codePointAt(text, i);
                    if (Character.isSupplementaryCodePoint(codePoint)) i++;
                    else if (Character.isSurrogate((char) codePoint))
                        codePoint = TerminalEmulator.UNICODE_REPLACEMENT_CHAR;

                    // Check onKeyDown() for details.
                    boolean shiftDown = mClient.readShiftKey();
                    if (shiftDown) codePoint = Character.toUpperCase(codePoint);

                    boolean ctrlHeld = false;
                    if (codePoint <= 31 && codePoint != 27) {
                        if (codePoint == '\n') {
                            // The AOSP keyboard and descendants seems to send \n as text when the enter key is pressed,
                            // instead of a key event like most other keyboard apps. A terminal expects \r for the enter
                            // key (although when icrnl is enabled this doesn't make a difference - run 'stty -icrnl' to
                            // check the behaviour).
                            codePoint = '\r';
                        }

                        // E.g. penti keyboard for ctrl input.
                        ctrlHeld = true;
                        switch (codePoint) {
                            case 31:
                                codePoint = '_';
                                break;
                            case 30:
                                codePoint = '^';
                                break;
                            case 29:
                                codePoint = ']';
                                break;
                            case 28:
                                codePoint = '\\';
                                break;
                            case 0:
                                codePoint = ' ';
                                break;
                            default:
                                codePoint += 96;
                                break;
                        }
                    }

                    // ctrlHeld above reverses a literal C0 byte through the legacy Ctrl mapping;
                    // it is not evidence that the IME supplied a physical Ctrl+letter identity.
                    inputCodePoint(KEY_EVENT_SOURCE_SOFT_KEYBOARD, codePoint, ctrlHeld || mClient.readControlKey(),
                        mClient.readAltKey(), null, shiftDown ? KeyHandler.KEYMOD_SHIFT : 0, null, ctrlHeld);
                }
            }

        };
        mIme.adopt(connection, composing, boundSession == null && !composing && selected && focused,
            charBased, honeyboard);
        return connection;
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
        pruneKittyKeyPresses();
        if (mEmulator == null) return;
        mAccessibilityTextDirty = true;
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
                decrementYTextSelectionCursors(rowShift);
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

    /** This must be called by the hosting activity in {@link Activity#onContextMenuClosed(Menu)}
     * when context menu for the {@link TerminalView} is started by
     * {@link TextSelectionCursorController#ACTION_MORE} is closed. */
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

    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (mEmulator == null) return true;
        final int action = event.getActionMasked();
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

        mGestureRecognizer.onTouchEvent(event);
        return true;
    }

    @Override
    public boolean onKeyPreIme(int keyCode, KeyEvent event) {
        if (TERMINAL_VIEW_KEY_LOGGING_ENABLED)
            mClient.logInfo(LOG_TAG, "onKeyPreIme(keyCode=" + keyCode + ", event=" + event + ")");
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            cancelRequestAutoFill();
            if (isSelectingText()) {
                stopTextSelectionMode();
                return true;
            } else if (mClient.shouldBackButtonBeMappedToEscape()) {
                // Intercept back button to treat it as escape:
                switch (event.getAction()) {
                    case KeyEvent.ACTION_DOWN:
                        return onKeyDown(keyCode, event);
                    case KeyEvent.ACTION_UP:
                        return onKeyUp(keyCode, event);
                }
            }
        } else if (mClient.shouldUseCtrlSpaceWorkaround() &&
                   keyCode == KeyEvent.KEYCODE_SPACE && event.isCtrlPressed()) {
            /* ctrl+space does not work on some ROMs without this workaround.
               However, this breaks it on devices where it works out of the box. */
            return onKeyDown(keyCode, event);
        }
        return super.onKeyPreIme(keyCode, event);
    }

    /**
     * Key presses in software keyboards will generally NOT trigger this listener, although some
     * may elect to do so in some situations. Do not rely on this to catch software key presses.
     * Gboard calls this when shouldEnforceCharBasedInput() is disabled (InputType.TYPE_NULL) instead
     * of calling commitText(), with deviceId=-1. However, Hacker's Keyboard, OpenBoard, LG Keyboard
     * call commitText().
     *
     * This function may also be called directly without android calling it, like by
     * `TerminalExtraKeys` which generates a KeyEvent manually which uses {@link KeyCharacterMap#VIRTUAL_KEYBOARD}
     * as the device (deviceId=-1), as does Gboard. That would normally use mappings defined in
     * `/system/usr/keychars/Virtual.kcm`. You can run `dumpsys input` to find the `KeyCharacterMapFile`
     * used by virtual keyboard or hardware keyboard. Note that virtual keyboard device is not the
     * same as software keyboard, like Gboard, etc. Its a fake device used for generating events and
     * for testing.
     *
     * We handle shift key in `commitText()` to convert codepoint to uppercase case there with a
     * call to {@link Character#toUpperCase(int)}, but here we instead rely on getUnicodeChar() for
     * conversion of keyCode, for both hardware keyboard shift key (via effectiveMetaState) and
     * `mClient.readShiftKey()`, based on value in kcm files.
     * This may result in different behaviour depending on keyboard and android kcm files set for the
     * InputDevice for the event passed to this function. This will likely be an issue for non-english
     * languages since `Virtual.kcm` in english only by default or at least in AOSP. For both hardware
     * shift key (via effectiveMetaState) and `mClient.readShiftKey()`, `getUnicodeChar()` is used
     * for shift specific behaviour which usually is to uppercase.
     *
     * For fn key on hardware keyboard, android checks kcm files for hardware keyboards, which is
     * `Generic.kcm` by default, unless a vendor specific one is defined. The event passed will have
     * {@link KeyEvent#META_FUNCTION_ON} set. If the kcm file only defines a single character or unicode
     * code point `\\uxxxx`, then only one event is passed with that value. However, if kcm defines
     * a `fallback` key for fn or others, like `key DPAD_UP { ... fn: fallback PAGE_UP }`, then
     * android will first pass an event with original key `DPAD_UP` and {@link KeyEvent#META_FUNCTION_ON}
     * set. But this function will not consume it and android will pass another event with `PAGE_UP`
     * and {@link KeyEvent#META_FUNCTION_ON} not set, which will be consumed.
     *
     * Now there are some other issues as well, firstly ctrl and alt flags are not passed to
     * `getUnicodeChar()`, so modified key values in kcm are not used. Secondly, if the kcm file
     * for other modifiers like shift or fn define a non-alphabet, like { fn: '\u0015' } to act as
     * DPAD_LEFT, the `getUnicodeChar()` will correctly return `21` as the code point but action will
     * not happen because the `handleKeyCode()` function that transforms DPAD_LEFT to `\033[D`
     * escape sequence for the terminal to perform the left action would not be called since its
     * called before `getUnicodeChar()` and terminal will instead get `21 0x15 Negative Acknowledgement`.
     * The solution to such issues is calling `getUnicodeChar()` before the call to `handleKeyCode()`
     * if user has defined a custom kcm file, like done in POC mentioned in #2237. Note that
     * Hacker's Keyboard calls `commitText()` so don't test fn/shift with it for this function.
     * https://github.com/termux/termux-app/pull/2237
     * https://github.com/agnostic-apollo/termux-app/blob/terminal-code-point-custom-mapping/terminal-view/src/main/java/com/termux/view/TerminalView.java
     *
     * Key Character Map (kcm) and Key Layout (kl) files info:
     * https://source.android.com/devices/input/key-character-map-files
     * https://source.android.com/devices/input/key-layout-files
     * https://source.android.com/devices/input/keyboard-devices
     * AOSP kcm and kl files:
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/base/data/keyboards
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/base/packages/InputDevices/res/raw
     *
     * KeyCodes:
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/base/core/java/android/view/KeyEvent.java
     * https://cs.android.com/android/platform/superproject/+/master:frameworks/native/include/android/keycodes.h
     *
     * `dumpsys input`:
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/native/services/inputflinger/reader/EventHub.cpp;l=1917
     *
     * Loading of keymap:
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/native/services/inputflinger/reader/EventHub.cpp;l=1644
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/native/libs/input/Keyboard.cpp;l=41
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/native/libs/input/InputDevice.cpp
     * OVERLAY keymaps for hardware keyboards may be combined as well:
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/native/libs/input/KeyCharacterMap.cpp;l=165
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/native/libs/input/KeyCharacterMap.cpp;l=831
     *
     * Parse kcm file:
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/native/libs/input/KeyCharacterMap.cpp;l=727
     * Parse key value:
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/native/libs/input/KeyCharacterMap.cpp;l=981
     *
     * `KeyEvent.getUnicodeChar()`
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/base/core/java/android/view/KeyEvent.java;l=2716
     * https://cs.android.com/android/platform/superproject/+/master:frameworks/base/core/java/android/view/KeyCharacterMap.java;l=368
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/base/core/jni/android_view_KeyCharacterMap.cpp;l=117
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/native/libs/input/KeyCharacterMap.cpp;l=231
     *
     * Keyboard layouts advertised by applications, like for hardware keyboards via #ACTION_QUERY_KEYBOARD_LAYOUTS
     * Config is stored in `/data/system/input-manager-state.xml`
     * https://github.com/ris58h/custom-keyboard-layout
     * Loading from apps:
     * https://cs.android.com/android/platform/superproject/+/master:frameworks/base/services/core/java/com/android/server/input/InputManagerService.java;l=1221
     * Set:
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/base/core/java/android/hardware/input/InputManager.java;l=89
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/base/core/java/android/hardware/input/InputManager.java;l=543
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:packages/apps/Settings/src/com/android/settings/inputmethod/KeyboardLayoutDialogFragment.java;l=167
     * https://cs.android.com/android/platform/superproject/+/master:frameworks/base/services/core/java/com/android/server/input/InputManagerService.java;l=1385
     * https://cs.android.com/android/platform/superproject/+/master:frameworks/base/services/core/java/com/android/server/input/PersistentDataStore.java
     * Get overlay keyboard layout
     * https://cs.android.com/android/platform/superproject/+/master:frameworks/base/services/core/java/com/android/server/input/InputManagerService.java;l=2158
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/base/services/core/jni/com_android_server_input_InputManagerService.cpp;l=616
     */
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (TERMINAL_VIEW_KEY_LOGGING_ENABLED)
            mClient.logInfo(LOG_TAG, "onKeyDown(keyCode=" + keyCode + ", isSystem()=" + event.isSystem() + ", event=" + event + ")");
        if (mEmulator == null) return true;
        if (isSelectingText()) {
            dismissTextSelectionMode();
        }

        // Forget stale or intercepted presses before dispatching this event to application shortcuts.
        pruneKittyKeyPresses();
        if (event.getRepeatCount() == 0) cancelKittyKey(event);
        if (mClient.onKeyDown(keyCode, event, mTermSession)) {
            if (!KeyEvent.isModifierKey(keyCode) &&
                (event.isCtrlPressed() || (event.getMetaState() & KeyEvent.META_ALT_LEFT_ON) != 0)) {
                mCombiningAccent = NO_COMBINING_ACCENT;
            }
            cancelKittyKey(event);
            invalidate();
            return true;
        } else if (event.isSystem() && (!mClient.shouldBackButtonBeMappedToEscape() || keyCode != KeyEvent.KEYCODE_BACK)) {
            return super.onKeyDown(keyCode, event);
        } else if (event.getAction() == KeyEvent.ACTION_MULTIPLE && keyCode == KeyEvent.KEYCODE_UNKNOWN) {
            mTermSession.write(event.getCharacters());
            return true;
        } else if (keyCode == KeyEvent.KEYCODE_LANGUAGE_SWITCH) {
            return super.onKeyDown(keyCode, event);
        }

        final int metaState = event.getMetaState();
        // ExtraKeys reads consume latched state. Resolve each modifier once, for a non-modifier key.
        final boolean applyExtraKeys = !KeyEvent.isModifierKey(keyCode);
        final boolean controlDown = event.isCtrlPressed() || (applyExtraKeys && mClient.readControlKey());
        final boolean leftAltDown = (metaState & KeyEvent.META_ALT_LEFT_ON) != 0 || (applyExtraKeys && mClient.readAltKey());
        final boolean shiftDown = event.isShiftPressed() || (applyExtraKeys && mClient.readShiftKey());
        final boolean rightAltDownFromEvent = (metaState & KeyEvent.META_ALT_RIGHT_ON) != 0;
        final boolean shortcut = applyExtraKeys && (controlDown || leftAltDown);

        int keyMod = 0;
        if (controlDown) keyMod |= KeyHandler.KEYMOD_CTRL;
        if (event.isAltPressed() || leftAltDown) keyMod |= KeyHandler.KEYMOD_ALT;
        if (shiftDown) keyMod |= KeyHandler.KEYMOD_SHIFT;
        if (event.isNumLockOn()) keyMod |= KeyHandler.KEYMOD_NUM_LOCK;
        if (mEmulator.isKittyKeyboardEnabled()) {
            if (event.isMetaPressed()) keyMod |= KeyHandler.KEYMOD_SUPER;
            if (event.isCapsLockOn()) keyMod |= KeyHandler.KEYMOD_CAPS_LOCK;
        }
        // https://github.com/termux/termux-app/issues/731
        if (!event.isFunctionPressed() && handleKeyCode(keyCode, keyMod, event)) {
            if (shortcut && hasPendingCombiningAccent()) {
                mCombiningAccent = NO_COMBINING_ACCENT;
                invalidate();
            }
            if (TERMINAL_VIEW_KEY_LOGGING_ENABLED) mClient.logInfo(LOG_TAG, "handleKeyCode() took key event");
            return true;
        }

        // Clear Ctrl since we handle that ourselves:
        int bitsToClear = KeyEvent.META_CTRL_MASK;
        if (mEmulator.isKittyKeyboardEnabled()) bitsToClear |= KeyEvent.META_META_MASK;
        if (rightAltDownFromEvent) {
            // Let right Alt/Alt Gr be used to compose characters.
        } else {
            // Use left alt to send to terminal (e.g. Left Alt+B to jump back a word), so remove:
            bitsToClear |= KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON;
        }
        int effectiveMetaState = event.getMetaState() & ~bitsToClear;

        if (shiftDown) {
            effectiveMetaState |= KeyEvent.META_SHIFT_ON;
            // Virtual Shift keeps the existing left-Shift default; physical sides stay intact.
            if (!event.isShiftPressed()) effectiveMetaState |= KeyEvent.META_SHIFT_LEFT_ON;
        }
        if (applyExtraKeys && mClient.readFnKey()) effectiveMetaState |= KeyEvent.META_FUNCTION_ON;

        int result = event.getUnicodeChar(effectiveMetaState);
        if (TERMINAL_VIEW_KEY_LOGGING_ENABLED)
            mClient.logInfo(LOG_TAG, "KeyEvent#getUnicodeChar(" + effectiveMetaState + ") returned: " + result);
        if (result == 0) {
            return false;
        }

        if (applyExtraKeys) finalizeComposingIfActive();
        int oldCombiningAccent = mCombiningAccent;
        if (shortcut) {
            mCombiningAccent = NO_COMBINING_ACCENT;
            // A layout dead key still represents its uncombined character in a terminal shortcut.
            result &= KeyCharacterMap.COMBINING_ACCENT_MASK;
        }
        if ((result & KeyCharacterMap.COMBINING_ACCENT) != 0) {
            // If entered combining accent previously, write it out:
            if (hasPendingCombiningAccent())
                inputCodePoint(event.getDeviceId(), mCombiningAccent, controlDown, leftAltDown, null, 0, null, false);
            mCombiningAccent = result & KeyCharacterMap.COMBINING_ACCENT_MASK;
        } else {
            if (hasPendingCombiningAccent()) {
                int combinedChar = KeyCharacterMap.getDeadChar(mCombiningAccent, result);
                if (combinedChar > 0) result = combinedChar;
                mCombiningAccent = NO_COMBINING_ACCENT;
            }
            KeyHandler.KittyKey textKey = null;
            if (mEmulator.isKittyKeyboardEnabled()) {
                // Right Alt is used by the keyboard layout (AltGr), rather than a terminal Alt shortcut.
                if (rightAltDownFromEvent && !leftAltDown) keyMod &= ~KeyHandler.KEYMOD_ALT;
                textKey = kittyTextKey(event, effectiveMetaState, shortcut ? NO_COMBINING_ACCENT : oldCombiningAccent,
                    result, shiftDown);
            }
            inputCodePoint(event.getDeviceId(), result, controlDown, leftAltDown, textKey, keyMod, event, false);
        }

        if (mCombiningAccent != oldCombiningAccent) invalidate();

        return true;
    }

    // Keep the layout's unshifted key before legacy Ctrl mapping destroys its identity.
    private KeyHandler.KittyKey kittyTextKey(KeyEvent event, int metaState, int accent, int codePoint, boolean shift) {
        int unshifted = event.getUnicodeChar(metaState & ~(KeyEvent.META_SHIFT_MASK | KeyEvent.META_CAPS_LOCK_ON));
        boolean deadKey = (unshifted & KeyCharacterMap.COMBINING_ACCENT) != 0;
        if (accent != NO_COMBINING_ACCENT || unshifted <= 0 || deadKey)
            unshifted = Character.toLowerCase(codePoint);
        int shifted = 0, baseLayout = 0;
        if ((mEmulator.getKittyKeyboardFlags() & KeyHandler.KITTY_REPORT_ALTERNATE_KEYS) != 0 &&
            accent == NO_COMBINING_ACCENT && unshifted > 0 && !deadKey) {
            if (shift) shifted = event.getUnicodeChar(metaState & ~KeyEvent.META_CAPS_LOCK_ON);
            if (event.getAction() == KeyEvent.ACTION_DOWN && (event.getFlags() & KeyEvent.FLAG_SOFT_KEYBOARD) == 0)
                baseLayout = KeyHandler.getKittyBaseLayoutCodePoint(event.getKeyCode());
        }
        return new KeyHandler.KittyKey(unshifted, shifted, baseLayout);
    }

    public void inputCodePoint(int eventSource, int codePoint, boolean controlDownFromEvent, boolean leftAltDownFromEvent) {
        if (mTermSession == null) return;
        finalizeComposingIfActive();
        boolean controlDown = controlDownFromEvent || mClient.readControlKey();
        boolean altDown = leftAltDownFromEvent || mClient.readAltKey();
        boolean shiftDown = mEmulator != null && mEmulator.isKittyKeyboardEnabled() && mClient.readShiftKey();
        inputCodePoint(eventSource, codePoint, controlDown, altDown,
            null, shiftDown ? KeyHandler.KEYMOD_SHIFT : 0, null, false);
    }

    private void inputCodePoint(int eventSource, int codePoint, boolean controlDown,
                               boolean altDown, KeyHandler.KittyKey textKey, int keyMod, KeyEvent event,
                               boolean literalControlFromIme) {
        if (TERMINAL_VIEW_KEY_LOGGING_ENABLED) {
            mClient.logInfo(LOG_TAG, "inputCodePoint(eventSource=" + eventSource + ", codePoint=" + codePoint +
                ", controlDown=" + controlDown + ", altDown=" + altDown + ")");
        }

        if (mTermSession == null) return;

        if (hasPendingCombiningAccent() && (altDown || (controlDown && !literalControlFromIme))) {
            mCombiningAccent = NO_COMBINING_ACCENT;
            invalidate();
        }

        // Ensure cursor is shown when a key is pressed down like long hold on (arrow) keys
        if (mEmulator != null)
            mEmulator.setCursorBlinkState(true);

        if (mClient.onCodePoint(codePoint, controlDown, mTermSession)) {
            if (event != null) cancelKittyKey(event);
            return;
        }

        boolean rememberTextKey = false;
        if (!literalControlFromIme && mEmulator != null && mEmulator.isKittyKeyboardEnabled()) {
            if (textKey == null) textKey = new KeyHandler.KittyKey(Character.toLowerCase(codePoint), 0, 0);
            if (controlDown) keyMod |= KeyHandler.KEYMOD_CTRL;
            if (altDown) keyMod |= KeyHandler.KEYMOD_ALT;
            int eventType = event != null && event.getRepeatCount() > 0 ?
                KeyHandler.KEY_EVENT_REPEAT : KeyHandler.KEY_EVENT_PRESS;
            String kittyCode = KeyHandler.getKittyCodePoint(textKey, keyMod,
                mEmulator.getKittyKeyboardFlags(), eventType);
            rememberTextKey = KeyHandler.getKittyCodePoint(textKey.codePoint, keyMod) != null;
            if (kittyCode != null) {
                if (rememberTextKey) writeKittyKey(kittyCode, event, textKey, keyMod, null);
                else mTermSession.tryWrite(kittyCode);
                // Recognized input is consumed even on rejection; never retry through legacy input.
                return;
            }
        }

        if (controlDown) {
            if (codePoint >= 'a' && codePoint <= 'z') {
                codePoint = codePoint - 'a' + 1;
            } else if (codePoint >= 'A' && codePoint <= 'Z') {
                codePoint = codePoint - 'A' + 1;
            } else if (codePoint == ' ' || codePoint == '2') {
                codePoint = 0;
            } else if (codePoint == '[' || codePoint == '3') {
                codePoint = 27; // ^[ (Esc)
            } else if (codePoint == '\\' || codePoint == '4') {
                codePoint = 28;
            } else if (codePoint == ']' || codePoint == '5') {
                codePoint = 29;
            } else if (codePoint == '^' || codePoint == '6') {
                codePoint = 30; // control-^
            } else if (codePoint == '_' || codePoint == '7' || codePoint == '/') {
                // "Ctrl-/ sends 0x1f which is equivalent of Ctrl-_ since the days of VT102"
                // - http://apple.stackexchange.com/questions/24261/how-do-i-send-c-that-is-control-slash-to-the-terminal
                codePoint = 31;
            } else if (codePoint == '8') {
                codePoint = 127; // DEL
            }
        }

        if (codePoint > -1) {
            // If not virtual or soft keyboard.
            if (eventSource > KEY_EVENT_SOURCE_SOFT_KEYBOARD) {
                // Work around bluetooth keyboards sending funny unicode characters instead
                // of the more normal ones from ASCII that terminal programs expect - the
                // desire to input the original characters should be low.
                switch (codePoint) {
                    case 0x02DC: // SMALL TILDE.
                        codePoint = 0x007E; // TILDE (~).
                        break;
                    case 0x02CB: // MODIFIER LETTER GRAVE ACCENT.
                        codePoint = 0x0060; // GRAVE ACCENT (`).
                        break;
                    case 0x02C6: // MODIFIER LETTER CIRCUMFLEX ACCENT.
                        codePoint = 0x005E; // CIRCUMFLEX ACCENT (^).
                        break;
                }
            }

            // If left alt, send escape before the code point to make e.g. Alt+B and Alt+F work in readline:
            if (rememberTextKey) writeKittyCodePoint(altDown, codePoint, event, textKey, keyMod);
            else mTermSession.tryWriteCodePoint(altDown, codePoint);
        }
    }

    /** Input the specified keyCode if applicable and return if the input was consumed. */
    public boolean handleKeyCode(int keyCode, int keyMod) {
        return handleKeyCode(keyCode, keyMod, null);
    }

    private boolean handleKeyCode(int keyCode, int keyMod, KeyEvent event) {
        // Ensure cursor is shown when a key is pressed down like long hold on (arrow) keys
        if (mEmulator != null)
            mEmulator.setCursorBlinkState(true);

        if (handleKeyCodeAction(keyCode, keyMod)) {
            if (event != null) cancelKittyKey(event);
            return true;
        }

        TerminalEmulator term = mTermSession.getEmulator();
        String code = KeyHandler.getCode(keyCode, keyMod, term.isCursorKeysApplicationMode(),
            term.isKeypadApplicationMode(), term.getKittyKeyboardFlags(),
            event != null && event.getRepeatCount() > 0 ? KeyHandler.KEY_EVENT_REPEAT : KeyHandler.KEY_EVENT_PRESS);
        if (code == null) return false;
        if (event != null && !KeyEvent.isModifierKey(keyCode)) finalizeComposingIfActive();
        String releaseCode = KeyHandler.getCode(keyCode, keyMod, term.isCursorKeysApplicationMode(),
            term.isKeypadApplicationMode(), term.getKittyKeyboardFlags(), KeyHandler.KEY_EVENT_RELEASE);
        if (releaseCode != null) writeKittyKey(code, event, null, keyMod, releaseCode);
        else mTermSession.tryWrite(code);
        return true;
    }

    public boolean handleKeyCodeAction(int keyCode, int keyMod) {
        boolean shiftDown = (keyMod & KeyHandler.KEYMOD_SHIFT) != 0;

        switch (keyCode) {
            case KeyEvent.KEYCODE_PAGE_UP:
            case KeyEvent.KEYCODE_PAGE_DOWN:
                // shift+page_up and shift+page_down should scroll scrollback history instead of
                // scrolling command history or changing pages
                if (shiftDown) {
                    finalizeComposingIfActive();
                    stopFling();
                    long time = SystemClock.uptimeMillis();
                    MotionEvent motionEvent = MotionEvent.obtain(time, time, MotionEvent.ACTION_DOWN, 0, 0, 0);
                    doScroll(motionEvent, keyCode == KeyEvent.KEYCODE_PAGE_UP ? -mEmulator.mRows : mEmulator.mRows);
                    motionEvent.recycle();
                    return true;
                }
        }

       return false;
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
        if (TERMINAL_VIEW_KEY_LOGGING_ENABLED)
            mClient.logInfo(LOG_TAG, "onKeyUp(keyCode=" + keyCode + ", event=" + event + ")");

        pruneKittyKeyPresses();
        // Do not return for BACK: the client may be exiting the activity.
        if (mEmulator == null && keyCode != KeyEvent.KEYCODE_BACK) return true;
        KittyKeyPress press = mKittyKeyPresses.remove(event);
        try {
            if (mClient.onKeyUp(keyCode, event)) {
                invalidate();
                return true;
            } else if (event.isSystem() && (!mClient.shouldBackButtonBeMappedToEscape() || keyCode != KeyEvent.KEYCODE_BACK)) {
                return super.onKeyUp(keyCode, event);
            } else if (keyCode == KeyEvent.KEYCODE_LANGUAGE_SWITCH) {
                return super.onKeyUp(keyCode, event);
            }
            if (press != null && mKittyKeyPresses.isCurrent(press) && event.getDownTime() == press.downTime &&
                (mEmulator.getKittyKeyboardFlags() & KeyHandler.KITTY_REPORT_EVENTS) != 0 && !event.isCanceled()) {
                int modifiers = kittyEventModifiers(event) | press.virtualModifiers;
                if (press.textKey != null && (event.getMetaState() & KeyEvent.META_ALT_RIGHT_ON) != 0 &&
                    (event.getMetaState() & KeyEvent.META_ALT_LEFT_ON) == 0)
                    modifiers &= ~KeyHandler.KEYMOD_ALT;
                String code = press.textKey == null ? KeyHandler.getKittyReleaseCode(press.releaseCode, modifiers) :
                    KeyHandler.getKittyCodePoint(press.textKey, modifiers,
                        mEmulator.getKittyKeyboardFlags(), KeyHandler.KEY_EVENT_RELEASE);
                if (code != null) press.reservation.writeRelease(code);
            }
            return true;
        } finally {
            if (press != null) press.reservation.cancel();
        }
    }

    @Override
    protected void onFocusChanged(boolean gainFocus, int direction, android.graphics.Rect previouslyFocusedRect) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect);
        if (!gainFocus) {
            clearKittyKeyPresses();
            invalidateInputConnection();
        } else {
            refreshImeComposingPreference();
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        if (!hasWindowFocus) {
            mIme.windowFocusLost = true;
            clearKittyKeyPresses();
            // Android can keep serving the same ordinary OFF editor across a window focus round trip.
            if (mIme.invalidateOnWindowFocusLoss) invalidateInputConnection();
            else if (mIme.honeyboard && mIme.connection != null) mIme.connection.getEditable().clear();
        } else {
            mIme.windowFocusLost = false;
            // Non-IME windows can leave Android serving the invalidated connection on return.
            // Rebind the selected editor without asking the keyboard to become visible.
            if (hasWindowFocus()) refreshImeComposingPreference();
        }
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

            char[] preview = mIme.composingEnabled && hasFocus() ? mIme.previewChars : null;
            mRenderer.render(mEmulator, canvas, mTopRow, sel[0], sel[1], sel[2], sel[3], preview != null);
            if (mAccessibilityEnabled && mAccessibilityTextDirty && isAttachedToWindow() && isShown()) {
                mAccessibilityTextDirty = false;
                TerminalRendererState state = mEmulator.getRendererState();
                // A completed synchronized frame has no transcript, just as in TerminalRenderer.
                int top = Math.max(mTopRow, -state.getScreen().getActiveTranscriptRows());
                if (mAccessibleViewport == null || mAccessibleViewport.lines.length != state.getRows())
                    mAccessibleViewport = new AccessibleViewport(state.getRows());
                if (mAccessibleViewport.update(mEmulator, state.getScreen(), top, state.getColumns()))
                    setContentDescription(state.getScreen().getSelectedText(0, top, state.getColumns(),
                        top + state.getRows() - 1));
            }

            // render the text selection handles
            renderTextSelection();
            if (preview != null) {
                mRenderer.renderComposingText(mEmulator.getRendererState(), canvas, mTopRow,
                    preview, 0, preview.length, mIme.previewCursor);
            }
        }
    }

    public TerminalSession getCurrentSession() {
        return mTermSession;
    }

    private void onAccessibilityStateChanged(boolean enabled) {
        mAccessibilityEnabled = enabled;
        mAccessibilityTextDirty = enabled;
        if (enabled) invalidate();
        else {
            mAccessibleViewport = null;
            setContentDescription(null);
        }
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
        if (mTopRow != topRow) mAccessibilityTextDirty = true;
        mTopRow = topRow;
        if (mEmulator != null) mEmulator.setTopRow(topRow);
    }



    /**
     * Define functions required for AutoFill API
     */
    @Override
    public void autofill(AutofillValue value) {
        try {
            if (mTermSession != null && mTermSession == mAutoFill.session && value.isText()) {
                mTermSession.write(value.getTextValue().toString());
            }
        } finally {
            resetAutoFill();
        }
    }

    @Override
    public int getAutofillType() {
        return mAutoFill.type;
    }

    @Override
    public String[] getAutofillHints() {
        return mAutoFill.hints;
    }

    @Override
    public AutofillValue getAutofillValue() {
        return AutofillValue.forText("");
    }

    @Override
    public int getImportantForAutofill() {
        return mAutoFill.importance;
    }

    private synchronized void resetAutoFill() {
        // Restore none type so that AutoFill UI isn't shown anymore.
        mAutoFill.type = AUTOFILL_TYPE_NONE;
        mAutoFill.importance = IMPORTANT_FOR_AUTOFILL_NO;
        mAutoFill.hints = new String[0];
        mAutoFill.session = null;
    }

    public AutofillManager getAutoFillManagerService() {
        try {
            Context context = getContext();
            if (context == null) return null;
            return context.getSystemService(AutofillManager.class);
        } catch (Exception e) {
            mClient.logStackTraceWithMessage(LOG_TAG, "Failed to get AutofillManager service", e);
            return null;
        }
    }

    public boolean isAutoFillEnabled() {
        try {
            AutofillManager autofillManager = getAutoFillManagerService();
            return autofillManager != null && autofillManager.isEnabled();
        } catch (Exception e) {
            mClient.logStackTraceWithMessage(LOG_TAG, "Failed to check if Autofill is enabled", e);
            return false;
        }
    }

    public synchronized void requestAutoFillUsername() {
        requestAutoFill(new String[]{View.AUTOFILL_HINT_USERNAME});
    }

    public synchronized void requestAutoFillPassword() {
        requestAutoFill(new String[]{View.AUTOFILL_HINT_PASSWORD});
    }

    public synchronized void requestAutoFill(String[] autoFillHints) {
        if (mTermSession == null || autoFillHints == null || autoFillHints.length < 1) return;

        try {
            AutofillManager autofillManager = getAutoFillManagerService();
            if (autofillManager != null && autofillManager.isEnabled()) {
                // Update type that will be returned by `getAutofillType()` so that AutoFill UI is shown.
                mAutoFill.type = AUTOFILL_TYPE_TEXT;
                // Update importance that will be returned by `getImportantForAutofill()` so that
                // AutoFill considers the view as important.
                mAutoFill.importance = IMPORTANT_FOR_AUTOFILL_YES;
                // Update hints that will be returned by `getAutofillHints()` for which to show AutoFill UI.
                mAutoFill.hints = autoFillHints;
                mAutoFill.session = mTermSession;
                autofillManager.requestAutofill(this);
            }
        } catch (Exception e) {
            resetAutoFill();
            mClient.logStackTraceWithMessage(LOG_TAG, "Failed to request Autofill", e);
        }
    }

    public synchronized void cancelRequestAutoFill() {
        if (mAutoFill.type == AUTOFILL_TYPE_NONE) return;

        resetAutoFill();
        try {
            AutofillManager autofillManager = getAutoFillManagerService();
            if (autofillManager != null && autofillManager.isEnabled()) {
                autofillManager.cancel();
            }
        } catch (Exception e) {
            mClient.logStackTraceWithMessage(LOG_TAG, "Failed to cancel Autofill request", e);
        }
    }





    /**
     * Set terminal cursor blinker rate. It must be between {@link #TERMINAL_CURSOR_BLINK_RATE_MIN}
     * and {@link #TERMINAL_CURSOR_BLINK_RATE_MAX}, otherwise it will be disabled.
     *
     * The {@link #setTerminalCursorBlinkerState(boolean, boolean)} must be called after this
     * for changes to take effect if not disabling.
     *
     * @param blinkRate The value to set.
     * @return Returns {@code true} if setting blinker rate was successfully set, otherwise [@code false}.
     */
    public synchronized boolean setTerminalCursorBlinkerRate(int blinkRate) {
        boolean result;

        // If cursor blinking rate is not valid
        if (blinkRate != 0 && (blinkRate < TERMINAL_CURSOR_BLINK_RATE_MIN || blinkRate > TERMINAL_CURSOR_BLINK_RATE_MAX)) {
            mClient.logError(LOG_TAG, "The cursor blink rate must be in between " + TERMINAL_CURSOR_BLINK_RATE_MIN + "-" + TERMINAL_CURSOR_BLINK_RATE_MAX + ": " + blinkRate);
            mCursorBlinker.rate = 0;
            result = false;
        } else {
            mClient.logVerbose(LOG_TAG, "Setting cursor blinker rate to " + blinkRate);
            mCursorBlinker.rate = blinkRate;
            result = true;
        }

        if (mCursorBlinker.rate == 0) {
            mClient.logVerbose(LOG_TAG, "Cursor blinker disabled");
            setTerminalCursorBlinkerState(false, false);
            invalidate();
        }

        return result;
    }

    /**
     * Sets whether cursor blinker should be started or stopped. Cursor blinker will only be
     * started if {@link #mCursorBlinker.rate} does not equal 0 and is between
     * {@link #TERMINAL_CURSOR_BLINK_RATE_MIN} and {@link #TERMINAL_CURSOR_BLINK_RATE_MAX}.
     *
     * This should be called when the view holding this activity is resumed or stopped so that
     * cursor blinker does not run when activity is not visible. If you call this on onResume()
     * to start cursor blinking, then ensure that {@link #mEmulator} is set, otherwise wait for the
     * {@link TerminalViewClient#onEmulatorSet()} event after calling {@link #attachSession(TerminalSession)}
     * for the first session added in the activity since blinking will not start if {@link #mEmulator}
     * is not set, like if activity is started again after exiting it with double back press. Do not
     * call this directly after {@link #attachSession(TerminalSession)} since {@link #updateSize()}
     * may return without setting {@link #mEmulator} since width/height may be 0. Its called again in
     * {@link #onSizeChanged(int, int, int, int)}. Calling on onResume() if emulator is already set
     * is necessary, since onEmulatorSet() may not be called after activity is started after device
     * display timeout with double tap and not power button.
     *
     * It should also be called on the
     * {@link com.termux.terminal.TerminalSessionClient#onTerminalCursorStateChange(boolean)}
     * callback when cursor is enabled or disabled so that blinker is disabled if cursor is not
     * to be shown. It should also be checked if activity is visible if blinker is to be started
     * before calling this.
     *
     * It should also be called after terminal is reset with {@link TerminalSession#reset()} in case
     * cursor blinker was disabled before reset due to call to
     * {@link com.termux.terminal.TerminalSessionClient#onTerminalCursorStateChange(boolean)}.
     *
     * How cursor blinker starting works is by registering a {@link Runnable} with the looper of
     * the main thread of the app which when run, toggles the cursor blinking state and re-registers
     * itself to be called with the delay set by {@link #mCursorBlinker.rate}. When cursor
     * blinking needs to be disabled, we just cancel any callbacks registered. We don't run our own
     * "thread" and let the thread for the main looper do the work for us, whose usage is also
     * required to update the UI, since it also handles other calls to update the UI as well based
     * on a queue.
     *
     * Note that when moving cursor in text editors like nano, the cursor state is quickly
     * toggled `-> off -> on`, which would call this very quickly sequentially. So that if cursor
     * is moved 2 or more times quickly, like long hold on arrow keys, it would trigger
     * `-> off -> on -> off -> on -> ...`, and the "on" callback at index 2 is automatically
     * cancelled by next "off" callback at index 3 before getting a chance to be run. For this case
     * we log only if {@link #TERMINAL_VIEW_KEY_LOGGING_ENABLED} is enabled, otherwise would clutter
     * the log. We don't start the blinking with a delay to immediately show cursor in case it was
     * previously not visible.
     *
     * @param start If cursor blinker should be started or stopped.
     * @param startOnlyIfCursorEnabled If set to {@code true}, then it will also be checked if the
     *                                 cursor is even enabled by {@link TerminalEmulator} before
     *                                 starting the cursor blinker.
     */
    public synchronized boolean isTerminalCursorBlinkerRunning() {
        return mCursorBlinker.isRunning();
    }

    public synchronized void setTerminalCursorBlinkerState(boolean start, boolean startOnlyIfCursorEnabled) {
        // Stop any existing cursor blinker callbacks
        stopTerminalCursorBlinker();

        if (mEmulator == null) return;

        mEmulator.setCursorBlinkingEnabled(false);

        if (start) {
            if (!isShown()) return;
            // If cursor blinker is not enabled or is not valid
            if (!mCursorBlinker.hasValidRate()) return;
            // If cursor blinder is to be started only if cursor is enabled
            else if (startOnlyIfCursorEnabled && ! mEmulator.isCursorEnabled()) {
                if (TERMINAL_VIEW_KEY_LOGGING_ENABLED && mClient != null)
                    mClient.logVerbose(LOG_TAG, "Ignoring call to start cursor blinker since cursor is not enabled");
                return;
            }

            // Start cursor blinker runnable
            if (TERMINAL_VIEW_KEY_LOGGING_ENABLED && mClient != null)
                mClient.logVerbose(LOG_TAG, "Starting cursor blinker with the blink rate " + mCursorBlinker.rate);
            mEmulator.setCursorBlinkingEnabled(true);
            mCursorBlinker.start(mEmulator);
        }
    }

    /**
     * Cancel the terminal cursor blinker callbacks
     */
    private void stopTerminalCursorBlinker() {
        if (TERMINAL_VIEW_KEY_LOGGING_ENABLED && mClient != null) mClient.logVerbose(LOG_TAG, "Stopping cursor blinker");
        mCursorBlinker.stop();
    }

    private class TerminalCursorBlinkerRunnable implements Runnable {

        private TerminalEmulator mEmulator;
        private final int mBlinkRate;

        // Initialize with false so that initial blink state is visible after toggling
        boolean mCursorVisible = false;

        public TerminalCursorBlinkerRunnable(TerminalEmulator emulator, int blinkRate) {
            mEmulator = emulator;
            mBlinkRate = blinkRate;
        }

        public void setEmulator(TerminalEmulator emulator) {
            mEmulator = emulator;
        }

        public void run() {
            boolean reschedule = false;
            try {
                if (mCursorBlinker.runnable != this || !isShown()) {
                    if (mCursorBlinker.runnable == this) mCursorBlinker.runnable = null;
                    if (mEmulator != null) mEmulator.setCursorBlinkingEnabled(false);
                    return;
                }
                if (mEmulator != null) {
                    // Toggle the blink state and then invalidate() the view so
                    // that onDraw() is called, which then calls TerminalRenderer.render()
                    // which checks with TerminalEmulator.shouldCursorBeVisible() to decide whether
                    // to draw the cursor or not
                    mCursorVisible = !mCursorVisible;
                    //mClient.logVerbose(LOG_TAG, "Toggling cursor blink state to " + mCursorVisible);
                    mEmulator.setCursorBlinkState(mCursorVisible);
                    // Keep Android's last recorded display list visible throughout a synchronized frame.
                    // The completed-frame notification (or watchdog) will invalidate the view afterwards.
                    if (!mEmulator.isSynchronizedOutputActive()) invalidate();
                }
                reschedule = true;
            } finally {
                // Recall the Runnable after mBlinkRate milliseconds only while still active and visible
                if (reschedule && mCursorBlinker.runnable == this && isShown()) {
                    mCursorBlinker.handler.postDelayed(this, mBlinkRate);
                } else {
                    if (mCursorBlinker.runnable == this) mCursorBlinker.runnable = null;
                    if (mEmulator != null) mEmulator.setCursorBlinkingEnabled(false);
                }
            }
        }
    }



    /**
     * Define functions required for text selection and its handles.
     */
    TextSelectionCursorController getTextSelectionCursorController() {
        if (mTextSelectionCursorController == null) {
            mTextSelectionCursorController = new TextSelectionCursorController(this);

            final ViewTreeObserver observer = getViewTreeObserver();
            if (observer != null) {
                observer.addOnTouchModeChangeListener(mTextSelectionCursorController);
            }
        }

        return mTextSelectionCursorController;
    }

    private void showTextSelectionCursors(MotionEvent event) {
        getTextSelectionCursorController().show(event);
    }

    private boolean hideTextSelectionCursors() {
        return getTextSelectionCursorController().hide();
    }

    private void renderTextSelection() {
        if (mTextSelectionCursorController != null)
            mTextSelectionCursorController.render();
    }

    public boolean isSelectingText() {
        if (mTextSelectionCursorController != null) {
            return mTextSelectionCursorController.isActive();
        } else {
            return false;
        }
    }

    /** Get the currently selected text if selecting. */
    public String getSelectedText() {
        if (isSelectingText() && mTextSelectionCursorController != null)
            return mTextSelectionCursorController.getSelectedText();
        else
            return null;
    }

    /** Get the selected text stored before "MORE" button was pressed on the context menu. */
    @Nullable
    public String getStoredSelectedText() {
        return mTextSelectionCursorController != null ? mTextSelectionCursorController.getStoredSelectedText() : null;
    }

    /** Unset the selected text stored before "MORE" button was pressed on the context menu. */
    public void unsetStoredSelectedText() {
        if (mTextSelectionCursorController != null) mTextSelectionCursorController.unsetStoredSelectedText();
    }

    private ActionMode getTextSelectionActionMode() {
        if (mTextSelectionCursorController != null) {
            return mTextSelectionCursorController.getActionMode();
        } else {
            return null;
        }
    }

    public void startTextSelectionMode(MotionEvent event) {
        if (!isAttachedToWindow() || getWindowToken() == null || !requestFocus()) {
            return;
        }

        showTextSelectionCursors(event);
        mClient.copyModeChanged(isSelectingText());

        invalidate();
    }

    /** Complete a dismissed selection on the UI thread, using its original session for Copy. */
    public void completeSelectionAction(TerminalSelectionSnapshot snapshot, String resolvedText) {
        if (snapshot.action == TerminalSelectionSnapshot.Action.COPY) {
            snapshot.session.onCopyTextToClipboard(resolvedText);
        } else {
            getTextSelectionCursorController().setStoredSelectedText(resolvedText);
            showContextMenu();
        }
    }

    public void stopTextSelectionMode() {
        mToolbarGesture = ToolbarGesture.NONE;
        mToolbarFromHandle = false;
        removeCallbacks(mShowFloatingToolbar);
        if (mTextSelectionCursorController != null && mTextSelectionCursorController.finish()) {
            mClient.copyModeChanged(isSelectingText());
            invalidate();
        }
    }

    private void dismissTextSelectionMode() {
        if (hideTextSelectionCursors()) {
            mToolbarGesture = ToolbarGesture.NONE;
            mToolbarFromHandle = false;
            removeCallbacks(mShowFloatingToolbar);
            mClient.copyModeChanged(isSelectingText());
            invalidate();
        }
    }

    private void decrementYTextSelectionCursors(int decrement) {
        if (mTextSelectionCursorController != null) {
            mTextSelectionCursorController.decrementYTextSelectionCursors(decrement);
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        mAccessibilityManager.addAccessibilityStateChangeListener(mAccessibilityListener);
        onAccessibilityStateChanged(mAccessibilityManager.isEnabled());

        if (mTextSelectionCursorController != null) {
            getViewTreeObserver().addOnTouchModeChangeListener(mTextSelectionCursorController);
        }
        refreshImeComposingPreference();
    }

    @Override
    protected void onDetachedFromWindow() {
        mAccessibilityManager.removeAccessibilityStateChangeListener(mAccessibilityListener);
        if (mRenderer != null) mRenderer.clearRowCache();
        mAccessibleViewport = null;
        cancelRequestAutoFill();
        cancelPendingInputGesture();
        resetMouseInput();
        setTerminalCursorBlinkerState(false, false);
        super.onDetachedFromWindow();
        clearKittyKeyPresses();
        invalidateInputConnection();

        if (mTextSelectionCursorController != null) {
            // Might solve the following exception
            // android.view.WindowLeaked: Activity com.termux.app.TermuxActivity has leaked window android.widget.PopupWindow
            stopTextSelectionMode();

            getViewTreeObserver().removeOnTouchModeChangeListener(mTextSelectionCursorController);
            mTextSelectionCursorController.onDetached();
        }
    }



    /**
     * Define functions required for long hold toolbar.
     */
    private final Runnable mShowFloatingToolbar = new Runnable() {
        @Override
        public void run() {
            if (getTextSelectionActionMode() != null) {
                getTextSelectionActionMode().hide(0);  // hide off.
            }
        }
    };

    private void showFloatingToolbar() {
        if (getTextSelectionActionMode() != null) {
            int delay = ViewConfiguration.getDoubleTapTimeout();
            postDelayed(mShowFloatingToolbar, delay);
        }
    }

    void hideFloatingToolbar() {
        if (getTextSelectionActionMode() != null) {
            removeCallbacks(mShowFloatingToolbar);
            getTextSelectionActionMode().hide(-1);
        }
    }

    private boolean hasToolbarPointer() {
        return mToolbarGesture == ToolbarGesture.DOWN || mToolbarGesture == ToolbarGesture.DRAGGING;
    }

    public void updateFloatingToolbarVisibility(MotionEvent event) {
        updateFloatingToolbarVisibility(event, false);
    }

    public void updateFloatingToolbarVisibility(MotionEvent event, boolean fromSelectionHandle) {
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
                    int slop = ViewConfiguration.get(getContext()).getScaledTouchSlop();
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
                mToolbarGesture = ToolbarGesture.NONE;
                mToolbarFromHandle = false;
                showFloatingToolbar();
                break;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                mToolbarGesture = ToolbarGesture.NONE;
                mToolbarFromHandle = false;
                showFloatingToolbar();
                break;
        }
    }

}
