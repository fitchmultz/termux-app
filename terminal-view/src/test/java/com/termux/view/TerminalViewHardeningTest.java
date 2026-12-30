package com.termux.view;

import android.app.Activity;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.InputType;
import android.graphics.Typeface;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.autofill.AutofillManager;
import android.view.autofill.AutofillValue;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;

import com.termux.terminal.KeyHandler;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowInputMethodManager;
import org.robolectric.shadows.ShadowSystemClock;
import org.robolectric.util.ReflectionHelpers;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static com.termux.view.TerminalRendererTest.append;
import static org.junit.Assert.*;
import static org.robolectric.util.ReflectionHelpers.ClassParameter.from;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, shadows = {TerminalViewTest.NoPty.class, TerminalViewHardeningTest.Autofill.class, TerminalViewHardeningTest.RecordingImm.class})
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class TerminalViewHardeningTest {
    @Implements(AutofillManager.class)
    public static class Autofill {
        int requests, cancellations;
        @Implementation protected boolean isEnabled() { return true; }
        @Implementation protected void requestAutofill(View view) { requests++; }
        @Implementation protected void cancel() { cancellations++; }
    }

    @Implements(InputMethodManager.class)
    public static class RecordingImm extends ShadowInputMethodManager {
        static final List<View> restarts = new ArrayList<>();
        static void clear() { restarts.clear(); }
        @Implementation protected void restartInput(View view) { restarts.add(view); }
    }

    private ActivityController<Activity> activity;
    private TerminalView view;
    private FrameLayout parent;
    private boolean composing;
    private boolean charBased = true;
    private int longPresses, scales;
    private final Set<String> latched = new HashSet<>();

    @Before public void setUp() {
        RecordingImm.clear();
        activity = Robolectric.buildActivity(Activity.class).setup();
        view = new TerminalView(activity.get(), null);
        view.setTerminalViewClient((TerminalViewClient) Proxy.newProxyInstance(
            TerminalViewClient.class.getClassLoader(), new Class<?>[]{TerminalViewClient.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "isTerminalViewSelected" -> true;
                case "shouldEnforceCharBasedInput" -> charBased;
                case "shouldEnableImeComposing" -> composing;
                case "readControlKey", "readAltKey", "readShiftKey", "readFnKey" -> latched.remove(method.getName());
                case "onLongPress" -> { longPresses++; yield true; }
                case "onScale" -> { scales++; yield args[0]; }
                default -> method.getReturnType() == boolean.class ? false : null;
            }));
        view.setTextSize(18);
        view.setFocusableInTouchMode(true);
        parent = new FrameLayout(activity.get());
        parent.addView(view, new FrameLayout.LayoutParams(480, 180));
        activity.get().setContentView(parent);
        assertTrue(view.requestFocus());
    }

    @After public void close() {
        activity.close();
    }

    private TerminalSession attach() {
        TerminalSessionClient client = (TerminalSessionClient) Proxy.newProxyInstance(
            TerminalSessionClient.class.getClassLoader(), new Class<?>[]{TerminalSessionClient.class},
            (proxy, method, args) -> null);
        TerminalSession session = new TerminalSession("", "", new String[0], new String[0], 100, client);
        ReflectionHelpers.setField(session, "mShellState", TerminalSession.ShellState.RUNNING);
        ReflectionHelpers.setField(session, "mEmulator", new TerminalEmulator(session, 24, 5, 11, 22, 100, client));
        view.attachSession(session);
        return session;
    }

    private TerminalSession attachSized() {
        TerminalSession session = attach();
        view.layout(0, 0, 480, 180);
        return session;
    }

    private BaseInputConnection editor() {
        return (BaseInputConnection) view.onCreateInputConnection(new EditorInfo());
    }

    private static String input(TerminalSession session) {
        byte[] bytes = new byte[4096];
        int size = ReflectionHelpers.callInstanceMethod(ReflectionHelpers.getField(session, "mTerminalToProcessIOQueue"),
            "read", from(byte[].class, bytes), from(boolean.class, false));
        return new String(bytes, 0, size, StandardCharsets.UTF_8);
    }

    @Test public void autofillRequiresALiveRequestOwnedByTheCurrentAttachment() {
        Autofill service = org.robolectric.shadow.api.Shadow.extract(view.getAutoFillManagerService());
        view.requestAutoFillPassword();
        assertEquals(0, service.requests);
        TerminalSession old = attachSized();
        TerminalSession target = attachSized();
        view.attachSession(old);
        assertEquals(0, service.cancellations);
        view.requestAutoFillPassword();
        view.attachSession(target);
        view.autofill(AutofillValue.forText("old secret"));
        assertEquals("", input(old));
        assertEquals("", input(target));
        assertEquals(1, service.cancellations);
        view.requestAutoFillUsername();
        view.autofill(AutofillValue.forText("account"));
        view.autofill(AutofillValue.forText("repeated"));
        assertEquals("account", input(target));
        assertEquals(View.AUTOFILL_TYPE_NONE, view.getAutofillType());
        view.requestAutoFillPassword();
        parent.removeView(view);
        view.autofill(AutofillValue.forText("detached secret"));
        assertEquals("", input(target));
        assertEquals(2, service.cancellations);
    }

    @Test public void malformedUtf16ReplacesOnlyUnpairedSurrogates() {
        TerminalSession session = attachSized();
        assertTrue(editor().commitText("a\uDC00b\uD800c\uD83D\uDE03\uD800", 1));
        assertEquals("a\uFFFDb\uFFFDc😃\uFFFD", input(session));
    }

    @Test public void pendingFlingStopsBeforeScrollingTheAltScreen() {
        TerminalSession session = attachSized();
        fillHistory();
        view.setTopRow(-5);
        view.mGestureRecognizer.mListener.onFling(null, 0, 4000);
        assertFalse(view.mScroller.isFinished());
        append(view.mEmulator, "\033[?1049h");
        ReflectionHelpers.callInstanceMethod(view, "advanceFling");
        assertTrue(view.mScroller.isFinished());
        view.mGestureRecognizer.mListener.onFling(null, 0, 4000);
        assertTrue(view.mScroller.isFinished());
        assertEquals("", input(session));
    }

    @Test public void enteringSelectionStopsAPendingFlingOnItsNextFrame() {
        attachSized();
        fillHistory();
        view.setTopRow(-5);
        view.mGestureRecognizer.mListener.onFling(null, 0, 4000);
        assertFalse(view.mScroller.isFinished());
        select(-5);
        assertTrue(view.isSelectingText());
        ReflectionHelpers.callInstanceMethod(view, "advanceFling");
        assertTrue(view.mScroller.isFinished());
        assertEquals(-5, view.getTopRow());
    }

    @Test public void wheelAxesAccumulateAndHorizontalNeverBecomesVertical() {
        TerminalSession session = attachSized();
        tracking();
        wheel(1, 0.25f, -0.25f);
        assertEquals("", input(session));
        wheel(1, 0.75f, -0.75f);
        assertEquals(sgr(64, 1, 'M').repeat(3) + sgr(66, 1, 'M'), input(session));
        wheel(1, 0, 1);
        assertEquals(sgr(67, 1, 'M'), input(session));
        wheel(1, 0.75f, 0.75f);
        assertEquals("", input(session));
        TerminalSession next = attachSized();
        tracking();
        wheel(1, 0.25f, 0.25f);
        assertEquals("", input(next));
        parent.removeView(view);
        parent.addView(view);
        wheel(1, 0.75f, 0.75f);
        assertEquals("", input(next));
        append(view.mEmulator, "\033[?1002l\033[?1049h");
        wheel(1, 0, 1);
        assertEquals("", input(next));
    }

    @Test public void primaryMouseDragSendsOneMoveAndCancelReleasesIt() {
        TerminalSession session = attachSized();
        tracking();
        long down = SystemClock.uptimeMillis();
        mouse(down, MotionEvent.ACTION_DOWN, 1, MotionEvent.BUTTON_PRIMARY, 0, 0);
        mouse(down, MotionEvent.ACTION_MOVE, 7, MotionEvent.BUTTON_PRIMARY, 0, 0);
        mouse(down, MotionEvent.ACTION_CANCEL, 7, 0, 0, 0);
        mouse(down, MotionEvent.ACTION_CANCEL, 7, 0, 0, 0);
        assertEquals(sgr(0, 1, 'M') + sgr(32, 7, 'M') + sgr(0, 7, 'm'), input(session));
    }

    @Test public void physicalWheelUsesTheLatestPointerEvenWithTheSameDownTime() {
        TerminalSession session = attachSized();
        tracking();
        long down = SystemClock.uptimeMillis();
        mouse(down, MotionEvent.ACTION_SCROLL, 1, 0, 1, 0);
        mouse(down, MotionEvent.ACTION_SCROLL, 7, 0, -1, 0);
        assertEquals(sgr(64, 1, 'M').repeat(3) + sgr(65, 7, 'M').repeat(3), input(session));
    }

    @Test public void earlyCommitIsDiscardedWhenItsSessionBecomesSized() {
        TerminalSession session = attach();
        assertNull(view.mEmulator);
        BaseInputConnection editor = editor();
        assertTrue(editor.commitText("typed before layout", 1));
        view.layout(0, 0, 480, 180);
        assertNotNull(view.mEmulator);
        assertTrue(editor.finishComposingText());
        assertEquals("", input(session));
        assertTrue(editor.commitText("ready", 1));
        assertEquals("ready", input(session));
    }

    @Test public void nullCommitDoesNotReplacePreedit() {
        TerminalSession session = attachSized();
        composing = true;
        BaseInputConnection editor = editor();
        assertTrue(editor.setComposingText("한", 1));
        assertFalse(editor.commitText(null, 1));
        assertEquals("", input(session));
        assertTrue(editor.finishComposingText());
        assertEquals("한", input(session));
    }

    @Test public void detachedViewCannotStartSelectionOrRunAQueuedLongPress() {
        attachSized();
        append(view.mEmulator, "word");
        long now = SystemClock.uptimeMillis();
        MotionEvent press = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 5, 5, 0);
        try {
            view.onTouchEvent(press);
            parent.removeView(view);
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ViewConfiguration.getLongPressTimeout()));
            assertEquals(0, longPresses);
            view.startTextSelectionMode(press);
            assertFalse(view.isSelectingText());
        } finally {
            press.recycle();
        }
    }

    @Test public void disablingOrDetachingTheBlinkerRestoresTheVisibleCursor() {
        attachSized();
        view.setTerminalCursorBlinkerRate(500);
        view.setTerminalCursorBlinkerState(true, true);
        view.mEmulator.setCursorBlinkState(false);
        assertFalse(view.mEmulator.shouldCursorBeVisible());
        view.setTerminalCursorBlinkerRate(0);
        assertTrue(view.mEmulator.shouldCursorBeVisible());
        view.setTerminalCursorBlinkerRate(500);
        view.setTerminalCursorBlinkerState(true, true);
        view.mEmulator.setCursorBlinkState(false);
        parent.removeView(view);
        assertFalse(view.isTerminalCursorBlinkerRunning());
        assertTrue(view.mEmulator.shouldCursorBeVisible());
    }

    @Test public void oneShotShiftReachesKittyAndModifierOnlyEventsDoNotConsumeLatches() {
        TerminalSession session = attachSized();
        append(view.mEmulator, "\033[>1u");
        latched.add("readShiftKey");
        latched.add("readAltKey");
        assertTrue(editor().commitText("a", 1));
        assertEquals("\033[97;4u", input(session));
        latched.add("readShiftKey");
        latched.add("readAltKey");
        latched.add("readFnKey");
        key(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON, 0);
        assertEquals(Set.of("readShiftKey", "readAltKey", "readFnKey"), latched);
        assertTrue(key(KeyEvent.KEYCODE_A, 0, 'a'));
        assertEquals("\033[97;4u", input(session));
        assertTrue(latched.isEmpty());
    }

    @Test public void unhandledLocksLeavePreeditPendingButNavigationFlushesItFirst() {
        TerminalSession session = attachSized();
        composing = true;
        BaseInputConnection editor = editor();
        assertTrue(editor.setComposingText("日本", 1));
        assertFalse(key(KeyEvent.KEYCODE_CAPS_LOCK, 0, 0));
        assertFalse(key(KeyEvent.KEYCODE_NUM_LOCK, 0, 0));
        assertFalse(key(KeyEvent.KEYCODE_KANA, 0, 0));
        assertEquals("", input(session));
        assertTrue(key(KeyEvent.KEYCODE_DPAD_RIGHT, 0, 0));
        assertEquals("日本\033[C", input(session));
    }

    @Test public void anActivePinchDoesNotScrollTheTranscript() {
        attachSized();
        fillHistory();
        view.setTopRow(-5);
        ViewConfiguration configuration = ViewConfiguration.get(view.getContext());
        float span = Math.max(100, configuration.getScaledMinimumScalingSpan()) + 2 * configuration.getScaledTouchSlop();
        long down = SystemClock.uptimeMillis();
        finger(down, MotionEvent.ACTION_DOWN, 10, 22);
        finger(down, MotionEvent.ACTION_POINTER_DOWN | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT), 10, 22, 70, 22);
        finger(down, MotionEvent.ACTION_MOVE, 10, 22, 10 + span, 22);
        assertTrue(view.mGestureRecognizer.isInProgress());
        int before = view.getTopRow();
        finger(down, MotionEvent.ACTION_MOVE, 10, 68, 30 + span, 90);
        assertTrue(scales > 0);
        assertEquals(before, view.getTopRow());
    }

    @Test public void controlAndLeftAltShortcutsDoNotCombineButAltGrStillCan() {
        TerminalSession session = attachSized();
        int dead = KeyCharacterMap.COMBINING_ACCENT | '\u00b4';
        assertTrue(key(KeyEvent.KEYCODE_APOSTROPHE, 0, dead));
        assertTrue(key(KeyEvent.KEYCODE_E, KeyEvent.META_CTRL_ON, 'e'));
        assertEquals("\u0005", input(session));
        assertTrue(key(KeyEvent.KEYCODE_APOSTROPHE, 0, dead));
        assertTrue(key(KeyEvent.KEYCODE_E, KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON, 'e'));
        assertEquals("\033e", input(session));
        assertTrue(key(KeyEvent.KEYCODE_APOSTROPHE, 0, dead));
        assertTrue(key(KeyEvent.KEYCODE_E, KeyEvent.META_ALT_ON | KeyEvent.META_ALT_RIGHT_ON, 'e'));
        assertEquals("é", input(session));
        assertTrue(key(KeyEvent.KEYCODE_APOSTROPHE, 0, dead));
        view.inputCodePoint(TerminalView.KEY_EVENT_SOURCE_VIRTUAL_KEYBOARD, 'e', true, false);
        assertTrue(key(KeyEvent.KEYCODE_E, 0, 'e'));
        assertEquals("\u0005e", input(session));

        append(view.mEmulator, "\033[>1u");
        assertTrue(key(KeyEvent.KEYCODE_APOSTROPHE, 0, dead));
        assertTrue(key(KeyEvent.KEYCODE_GRAVE, KeyEvent.META_ALT_ON | KeyEvent.META_ALT_RIGHT_ON,
            KeyCharacterMap.COMBINING_ACCENT | '^'));
        assertEquals("´", input(session));
        assertTrue(key(KeyEvent.KEYCODE_E, 0, 'e'));
        assertEquals("ê", input(session));
    }

    @Test public void selectionOffscreenIsClearedWhenItsStartIsEvicted() {
        attachSized();
        fillHistory();
        int oldest = -view.mEmulator.getScreen().getActiveTranscriptRows();
        view.setTopRow(oldest);
        select(oldest);
        assertTrue(view.isSelectingText());
        assertFalse(view.getSelectedText().isEmpty());
        wheel(1, -1, 0);
        assertEquals(oldest + 3, view.getTopRow());
        append(view.mEmulator, "more\r\n");
        view.onScreenUpdated();
        assertFalse(view.isSelectingText());
        assertEquals(0, view.getTopRow());
    }

    private static byte[] inputBytes(TerminalSession session) {
        byte[] bytes = new byte[4096];
        int size = ReflectionHelpers.callInstanceMethod(ReflectionHelpers.getField(session, "mTerminalToProcessIOQueue"),
            "read", from(byte[].class, bytes), from(boolean.class, false));
        byte[] result = new byte[size];
        System.arraycopy(bytes, 0, result, 0, size);
        return result;
    }

    // R21-1: Active OFF connections restart when charBased or Honeyboard changes, while cancelled round-trips stay no-ops.
    @Test public void offConnectionRestartsWhenCharBasedOrHoneyboardChangesAndSkipsCancelledRoundTrip() {
        Settings.Secure.putString(activity.get().getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD,
            "com.samsung.android.honeyboard/.Ime");
        composing = false;
        charBased = true;
        TerminalSession session = attachSized();
        activity.windowFocusChanged(true);
        EditorInfo attrs = new EditorInfo();
        InputConnection legacy = view.onCreateInputConnection(attrs);
        assertEquals(1, attrs.initialSelStart);
        assertEquals(InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, attrs.inputType);
        RecordingImm.clear();

        // Cancelled charBased toggle before idle does not restart or invalidate the active OFF connection.
        charBased = false;
        view.refreshImeComposingPreference();
        charBased = true;
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertTrue(RecordingImm.restarts.isEmpty());
        assertTrue(legacy.commitText("kept", 1));
        assertEquals("kept", input(session));

        // Real charBased toggle triggers restartInput and invalidates the old OFF connection.
        charBased = false;
        view.refreshImeComposingPreference();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(1, RecordingImm.restarts.size());
        assertSame(view, RecordingImm.restarts.get(0));
        assertFalse(legacy.commitText("stale", 1));
        assertEquals("", input(session));

        EditorInfo nextAttrs = new EditorInfo();
        InputConnection afterCharToggle = view.onCreateInputConnection(nextAttrs);
        assertEquals(InputType.TYPE_NULL, nextAttrs.inputType);
        assertEquals(1, nextAttrs.initialSelStart);
        RecordingImm.clear();

        // Switching away from Honeyboard triggers restartInput so stale Honeyboard metadata is dropped.
        Settings.Secure.putString(activity.get().getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD,
            "com.example.ime/.Gboard");
        view.refreshImeComposingPreference();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(1, RecordingImm.restarts.size());
        assertFalse(afterCharToggle.commitText("stale", 1));

        EditorInfo gboardAttrs = new EditorInfo();
        view.onCreateInputConnection(gboardAttrs);
        assertEquals(-1, gboardAttrs.initialSelStart);
        RecordingImm.clear();

        // Switching back to Honeyboard triggers restartInput again.
        Settings.Secure.putString(activity.get().getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD,
            "com.samsung.android.honeyboard/.Ime");
        view.refreshImeComposingPreference();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(1, RecordingImm.restarts.size());

        // Active ON composing connection ignores charBased/Honeyboard changes.
        composing = true;
        view.onCreateInputConnection(new EditorInfo());
        RecordingImm.clear();
        charBased = true;
        Settings.Secure.putString(activity.get().getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD,
            "com.example.ime/.Gboard");
        view.refreshImeComposingPreference();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertTrue(RecordingImm.restarts.isEmpty());
    }

    // R21-2: Non-zero scroll-wheel events stop an active fling before scrolling.
    @Test public void wheelScrollWithNonZeroDeltaStopsActiveFling() {
        attachSized();
        fillHistory();
        view.setTopRow(-20);
        view.mGestureRecognizer.mListener.onFling(null, 0, 4000);
        assertFalse(view.mScroller.isFinished());

        // Zero-delta scroll event must not abort the active fling.
        wheel(1, 0f, 0f);
        assertFalse(view.mScroller.isFinished());

        // Non-zero vertical scroll stops the fling and preserves the wheel-scrolled topRow.
        wheel(1, -1f, 0f);
        assertTrue(view.mScroller.isFinished());
        assertEquals(-17, view.getTopRow());
        ShadowSystemClock.advanceBy(Duration.ofMillis(50));
        ReflectionHelpers.callInstanceMethod(view, "advanceFling");
        assertEquals(-17, view.getTopRow());
    }

    // R21-3: Shift+PageUp and Shift+PageDown stop an active fling before scrolling.
    @Test public void shiftPageUpAndPageDownStopActiveFling() {
        attachSized();
        fillHistory();
        view.setTopRow(-20);
        view.mGestureRecognizer.mListener.onFling(null, 0, 4000);
        assertFalse(view.mScroller.isFinished());

        assertTrue(view.handleKeyCodeAction(KeyEvent.KEYCODE_PAGE_DOWN, KeyHandler.KEYMOD_SHIFT));
        assertTrue(view.mScroller.isFinished());
        int afterPageDown = -20 + view.mEmulator.mRows;
        assertEquals(afterPageDown, view.getTopRow());
        ShadowSystemClock.advanceBy(Duration.ofMillis(50));
        ReflectionHelpers.callInstanceMethod(view, "advanceFling");
        assertEquals(afterPageDown, view.getTopRow());

        view.mGestureRecognizer.mListener.onFling(null, 0, -4000);
        assertFalse(view.mScroller.isFinished());
        assertTrue(view.handleKeyCodeAction(KeyEvent.KEYCODE_PAGE_UP, KeyHandler.KEYMOD_SHIFT));
        assertTrue(view.mScroller.isFinished());
        assertEquals(afterPageDown - view.mEmulator.mRows, view.getTopRow());
    }

    // R21-4: Automatic tail reset on output and external topRow changes stop an active fling.
    @Test public void screenUpdateTailResetAndExternalTopRowChangeStopActiveFling() {
        attachSized();
        fillHistory();
        view.setTopRow(-15);
        view.mGestureRecognizer.mListener.onFling(null, 0, 4000);
        assertFalse(view.mScroller.isFinished());

        append(view.mEmulator, "new output\r\n");
        view.onScreenUpdated();
        assertEquals(0, view.getTopRow());
        assertTrue(view.mScroller.isFinished());
        ShadowSystemClock.advanceBy(Duration.ofMillis(50));
        ReflectionHelpers.callInstanceMethod(view, "advanceFling");
        assertEquals(0, view.getTopRow());

        // External setTopRow between fling frames also aborts the fling instead of jumping back.
        view.setTopRow(-15);
        view.mGestureRecognizer.mListener.onFling(null, 0, 4000);
        assertFalse(view.mScroller.isFinished());
        view.setTopRow(-2);
        ShadowSystemClock.advanceBy(Duration.ofMillis(50));
        ReflectionHelpers.callInstanceMethod(view, "advanceFling");
        assertTrue(view.mScroller.isFinished());
        assertEquals(-2, view.getTopRow());

        // Clearing scrollback (CSI 3 J) during an active fling stops the scroller immediately on clamp.
        view.setTopRow(-15);
        view.mGestureRecognizer.mListener.onFling(null, 0, 4000);
        assertFalse(view.mScroller.isFinished());
        append(view.mEmulator, "\033[3J");
        assertEquals(0, view.mEmulator.getScreen().getActiveTranscriptRows());
        view.onScreenUpdated();
        assertEquals(0, view.getTopRow());
        assertTrue("CSI 3 J scrollback clamp must stop active fling immediately", view.mScroller.isFinished());
        ShadowSystemClock.advanceBy(Duration.ofMillis(50));
        ReflectionHelpers.callInstanceMethod(view, "advanceFling");
        assertEquals(0, view.getTopRow());
    }

    // R21-7: Lazy default TerminalRenderer avoids NPE when setTypeface or attachSession+layout precedes setTextSize.
    @Test public void attachSessionLayoutAndSetTypefaceInitializeDefaultRendererBeforeSetTextSize() {
        TerminalView typefaceFirst = new TerminalView(activity.get(), null);
        typefaceFirst.setTerminalViewClient(view.mClient);
        assertNull(typefaceFirst.mRenderer);
        typefaceFirst.setTypeface(Typeface.SERIF);
        assertNotNull(typefaceFirst.mRenderer);
        assertEquals(Typeface.SERIF, typefaceFirst.mRenderer.mTypeface);
        assertTrue(typefaceFirst.mRenderer.mTextSize > 0);

        TerminalView layoutFirst = new TerminalView(activity.get(), null);
        layoutFirst.setTerminalViewClient(view.mClient);
        assertNull(layoutFirst.mRenderer);
        TerminalSessionClient client = (TerminalSessionClient) Proxy.newProxyInstance(
            TerminalSessionClient.class.getClassLoader(), new Class<?>[]{TerminalSessionClient.class},
            (proxy, method, args) -> null);
        TerminalSession session = new TerminalSession("", "", new String[0], new String[0], 100, client);
        ReflectionHelpers.setField(session, "mShellState", TerminalSession.ShellState.RUNNING);
        ReflectionHelpers.setField(session, "mEmulator", new TerminalEmulator(session, 24, 5, 11, 22, 100, client));
        layoutFirst.attachSession(session);
        layoutFirst.layout(0, 0, 480, 180);
        assertNotNull(layoutFirst.mRenderer);
        assertNotNull(layoutFirst.mEmulator);
        assertTrue(layoutFirst.mEmulator.mColumns >= 4);
        assertTrue(layoutFirst.mEmulator.mRows >= 4);
    }

    // R21-8: Touchpad ACTION_SCROLL scrolls transcript when untracked and emits SGR wheel events when tracked.
    @Test public void touchpadScrollEventsScrollTranscriptAndReportTrackedSgrWheel() {
        TerminalSession session = attachSized();
        fillHistory();
        view.setTopRow(0);

        assertTrue(scrollFromSource(InputDevice.SOURCE_TOUCHPAD, 0, 1, 1f, 0f));
        assertEquals(-3, view.getTopRow());

        tracking();
        long down = SystemClock.uptimeMillis();
        assertTrue(scrollFromSource(InputDevice.SOURCE_TOUCHPAD, down, 1, 1f, -1f));
        assertTrue(scrollFromSource(InputDevice.SOURCE_TOUCHPAD, down, 7, -1f, 0f));
        assertEquals(sgr(64, 1, 'M').repeat(3) + sgr(66, 1, 'M') + sgr(65, 7, 'M').repeat(3), input(session));
    }

    // R21-10: IME-committed NUL sends 0x00 instead of backtick 0x60 while preserving other C0 controls.
    @Test public void imeCommittedNulSendsZeroByteInsteadOfBacktick() {
        TerminalSession session = attachSized();
        BaseInputConnection ic = editor();
        assertTrue(ic.commitText("\u0000", 1));
        assertArrayEquals(new byte[]{0x00}, inputBytes(session));

        // Kitty keyboard mode also preserves literal C0 NUL from IME.
        append(view.mEmulator, "\033[>1u");
        assertTrue(ic.commitText("\u0000", 1));
        assertArrayEquals(new byte[]{0x00}, inputBytes(session));

        // Existing C0 control mappings remain intact.
        assertTrue(ic.commitText("\u0001\n\u001c\u001d\u001e\u001f", 1));
        assertArrayEquals(new byte[]{0x01, 0x0d, 0x1c, 0x1d, 0x1e, 0x1f}, inputBytes(session));
    }

    // R21-11: sendMouseEventCode reuses scratch array while public getColumnAndRow keeps returning fresh arrays.
    @Test public void sendMouseEventCodeReusesScratchCoordinatesWhileGetColumnAndRowReturnsFreshArrays() {
        TerminalSession session = attachSized();
        tracking();
        int[] scratch = ReflectionHelpers.getField(view, "mMouseColumnAndRow");
        assertNotNull(scratch);
        wheel(5, 1f, 0f);
        assertEquals(4, scratch[0]);
        assertEquals(sgr(64, 5, 'M').repeat(3), input(session));
        assertSame(scratch, ReflectionHelpers.getField(view, "mMouseColumnAndRow"));

        MotionEvent e1 = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, columnX(2), view.mRenderer.getFontLineSpacing(), 0);
        MotionEvent e2 = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, columnX(6), view.mRenderer.getFontLineSpacing(), 0);
        try {
            int[] first = view.getColumnAndRow(e1, false);
            int[] second = view.getColumnAndRow(e2, false);
            assertNotSame(first, second);
            assertNotSame(scratch, first);
            assertEquals(1, first[0]);
            assertEquals(5, second[0]);
        } finally {
            e1.recycle();
            e2.recycle();
        }
    }

    private boolean scrollFromSource(int source, long down, int column, float vertical, float horizontal) {
        MotionEvent.PointerProperties pointer = new MotionEvent.PointerProperties();
        pointer.id = 0;
        pointer.toolType = MotionEvent.TOOL_TYPE_FINGER;
        MotionEvent.PointerCoords coords = new MotionEvent.PointerCoords();
        coords.x = columnX(column);
        coords.y = view.mRenderer.getFontLineSpacing();
        coords.setAxisValue(MotionEvent.AXIS_VSCROLL, vertical);
        coords.setAxisValue(MotionEvent.AXIS_HSCROLL, horizontal);
        MotionEvent event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_SCROLL, 1,
            new MotionEvent.PointerProperties[]{pointer}, new MotionEvent.PointerCoords[]{coords},
            0, 0, 1, 1, 0, 0, source, 0);
        try {
            return view.onGenericMotionEvent(event);
        } finally {
            event.recycle();
        }
    }

    private boolean key(int code, int meta, int unicode) {
        long now = SystemClock.uptimeMillis();
        return view.onKeyDown(code, new KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, meta) {
            @Override public int getUnicodeChar(int effectiveMeta) {
                return (effectiveMeta & KeyEvent.META_SHIFT_ON) != 0 ? Character.toUpperCase(unicode) : unicode;
            }
        });
    }

    private void fillHistory() {
        append(view.mEmulator, "history\r\n".repeat(120));
        view.onScreenUpdated();
    }

    private void tracking() {
        append(view.mEmulator, "\033[?1002h\033[?1006h");
    }

    private void select(int row) {
        long now = SystemClock.uptimeMillis();
        MotionEvent event = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN,
            columnX(1), view.getPointY(row + 1) - 1, 0);
        try { view.startTextSelectionMode(event); } finally { event.recycle(); }
    }

    private float columnX(int column) {
        return (column - 0.5f) * view.mRenderer.getFontWidth();
    }

    private static String sgr(int button, int column, char end) {
        return "\033[<" + button + ";" + column + ";1" + end;
    }

    private void wheel(int column, float vertical, float horizontal) {
        mouse(0, MotionEvent.ACTION_SCROLL, column, 0, vertical, horizontal);
    }

    private void mouse(long down, int action, int column, int buttons, float vertical, float horizontal) {
        MotionEvent.PointerProperties pointer = new MotionEvent.PointerProperties();
        pointer.id = 0;
        pointer.toolType = MotionEvent.TOOL_TYPE_MOUSE;
        MotionEvent.PointerCoords coords = new MotionEvent.PointerCoords();
        coords.x = columnX(column);
        coords.y = view.mRenderer.getFontLineSpacing();
        coords.setAxisValue(MotionEvent.AXIS_VSCROLL, vertical);
        coords.setAxisValue(MotionEvent.AXIS_HSCROLL, horizontal);
        MotionEvent event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, 1,
            new MotionEvent.PointerProperties[]{pointer}, new MotionEvent.PointerCoords[]{coords},
            0, buttons, 1, 1, 0, 0, InputDevice.SOURCE_MOUSE, 0);
        try {
            if (action == MotionEvent.ACTION_SCROLL) view.onGenericMotionEvent(event);
            else view.onTouchEvent(event);
        } finally {
            event.recycle();
        }
    }

    private void finger(long down, int action, float... positions) {
        int count = positions.length / 2;
        MotionEvent.PointerProperties[] pointers = new MotionEvent.PointerProperties[count];
        MotionEvent.PointerCoords[] coordinates = new MotionEvent.PointerCoords[count];
        for (int i = 0; i < count; i++) {
            pointers[i] = new MotionEvent.PointerProperties();
            pointers[i].id = i;
            pointers[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
            coordinates[i] = new MotionEvent.PointerCoords();
            coordinates[i].x = positions[i * 2];
            coordinates[i].y = positions[i * 2 + 1];
        }
        MotionEvent event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, count,
            pointers, coordinates, 0, 0, 1, 1, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
        try { view.onTouchEvent(event); } finally { event.recycle(); }
    }
}
