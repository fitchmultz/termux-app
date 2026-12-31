package com.termux.view;

import android.app.Activity;
import android.os.Looper;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;

import com.termux.terminal.KeyHandler;
import com.termux.terminal.TerminalSession;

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
import org.robolectric.shadows.ShadowSystemClock;
import org.robolectric.util.ReflectionHelpers;

import java.lang.reflect.Proxy;
import java.time.Duration;

import static com.termux.view.TerminalViewTestSupport.MountedView;
import static com.termux.view.TerminalViewTestSupport.NoPty;
import static com.termux.view.TerminalViewTestSupport.append;
import static com.termux.view.TerminalViewTestSupport.attachSized;
import static com.termux.view.TerminalViewTestSupport.dispatchTouch;
import static com.termux.view.TerminalViewTestSupport.mountTerminalView;
import static com.termux.view.TerminalViewTestSupport.pointerEvent;
import static com.termux.view.TerminalViewTestSupport.readInput;
import static com.termux.view.TerminalViewTestSupport.singlePointerEvent;
import static com.termux.view.TerminalViewTestSupport.twoPointerEvent;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, shadows = {NoPty.class})
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class TerminalViewPointerAndScrollTest {

    private static final class RecordingGestureListener implements GestureAndScaleRecognizer.Listener {
        int downs, scrolls, flings, scales, scaleEnds, ups, taps;
        boolean longPressed;

        @Override public boolean onSingleTapUp(MotionEvent e) { taps++; return true; }
        @Override public boolean onScroll(MotionEvent e2, float dx, float dy) { scrolls++; return true; }
        @Override public boolean onFling(MotionEvent e, float vx, float vy) { flings++; return true; }
        @Override public boolean onScale(float fx, float fy, float scale) { scales++; return true; }
        @Override public void onScaleEnd() { scaleEnds++; }
        @Override public boolean onDown(float x, float y) { downs++; return false; }
        @Override public boolean onUp(MotionEvent e) { ups++; return false; }
        @Override public void onLongPress(MotionEvent e) { longPressed = true; }
    }

    private ActivityController<Activity> activity;
    private TerminalView view;
    private FrameLayout parent;
    private int taps;
    private int scales;

    @Before
    public void setUp() {
        activity = Robolectric.buildActivity(Activity.class).setup();
        TerminalViewClient client = (TerminalViewClient) Proxy.newProxyInstance(
            TerminalViewClient.class.getClassLoader(), new Class<?>[]{TerminalViewClient.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "isTerminalViewSelected" -> true;
                case "onSingleTapUp" -> { taps++; yield false; }
                case "onScale" -> { scales++; yield args[0]; }
                default -> method.getReturnType() == boolean.class ? false : null;
            });
        MountedView mounted = mountTerminalView(activity.get(), 480, 180, client);
        parent = mounted.parent();
        view = mounted.view();
    }

    @After
    public void tearDown() {
        activity.close();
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
        try {
            view.startTextSelectionMode(event);
        } finally {
            event.recycle();
        }
    }

    private float columnX(int column) {
        return (column - 0.5f) * view.mRenderer.getFontWidth();
    }

    private static String sgr(int button, int column, char end) {
        return "\033[<" + button + ";" + column + ";1" + end;
    }

    private void touch(long time, int action) {
        dispatchTouch(view, MotionEvent.obtain(time, time, action, 10, 10, 0));
    }

    private void wheel(int column, float vertical, float horizontal) {
        mouse(0, MotionEvent.ACTION_SCROLL, column, 0, vertical, horizontal);
    }

    private void mouse(long down, int action, int column, int buttons, float vertical, float horizontal) {
        MotionEvent event = pointerEvent(down, SystemClock.uptimeMillis(), action,
            columnX(column), view.mRenderer.getFontLineSpacing(),
            buttons, vertical, horizontal, InputDevice.SOURCE_MOUSE, MotionEvent.TOOL_TYPE_MOUSE);
        try {
            if (action == MotionEvent.ACTION_SCROLL) view.onGenericMotionEvent(event);
            else view.onTouchEvent(event);
        } finally {
            event.recycle();
        }
    }

    private boolean scrollFromSource(int source, long down, int column, float vertical, float horizontal) {
        MotionEvent event = pointerEvent(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_SCROLL,
            columnX(column), view.mRenderer.getFontLineSpacing(),
            0, vertical, horizontal, source, MotionEvent.TOOL_TYPE_FINGER);
        try {
            return view.onGenericMotionEvent(event);
        } finally {
            event.recycle();
        }
    }

    private void finger(long down, int action, float... positions) {
        MotionEvent event = positions.length == 2
            ? singlePointerEvent(down, SystemClock.uptimeMillis(), action, 0, positions[0], positions[1])
            : twoPointerEvent(down, SystemClock.uptimeMillis(), action,
                0, positions[0], positions[1], 1, positions[2], positions[3]);
        dispatchTouch(view, event);
    }

    private static void send(GestureAndScaleRecognizer recognizer, MotionEvent event) {
        try {
            recognizer.onTouchEvent(event);
        } finally {
            event.recycle();
        }
    }

    @Test
    public void multiPointerPinchSuppressesScrollFlingLongPressAndTap() {
        RecordingGestureListener listener = new RecordingGestureListener();
        GestureAndScaleRecognizer recognizer = new GestureAndScaleRecognizer(activity.get(), listener);

        long down = SystemClock.uptimeMillis();
        send(recognizer, singlePointerEvent(down, down, MotionEvent.ACTION_DOWN, 0, 100f, 100f));
        send(recognizer, twoPointerEvent(down, down + 10,
            MotionEvent.ACTION_POINTER_DOWN | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            0, 100f, 100f, 1, 100f, 260f));

        // Pinch apart while translating downward quickly enough to trigger scroll + fling if unsuppressed.
        for (int step = 1; step <= 6; step++) {
            float dy = step * 30f;
            float spread = step * 25f;
            send(recognizer, twoPointerEvent(down, down + 10 + step * 10L, MotionEvent.ACTION_MOVE,
                0, 100f, 100f + dy - spread, 1, 100f, 260f + dy + spread));
        }
        send(recognizer, twoPointerEvent(down, down + 80,
            MotionEvent.ACTION_POINTER_UP | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            0, 100f, 130f, 1, 100f, 590f));
        send(recognizer, singlePointerEvent(down, down + 90, MotionEvent.ACTION_MOVE, 0, 100f, 190f));
        send(recognizer, singlePointerEvent(down, down + 100, MotionEvent.ACTION_UP, 0, 100f, 190f));

        Shadows.shadowOf(Looper.getMainLooper()).idleFor(
            Duration.ofMillis(ViewConfiguration.getLongPressTimeout() + 100L));

        assertTrue("Pinch gesture must still deliver onScale callbacks", listener.scales > 0);
        assertEquals("Pinch gesture must not trigger onScroll", 0, listener.scrolls);
        assertEquals("Pinch gesture must not trigger onFling", 0, listener.flings);
        assertEquals("Pinch gesture must not trigger onUp", 0, listener.ups);
        assertEquals("Pinch gesture must not trigger onSingleTapUp", 0, listener.taps);
        assertFalse("Pinch gesture must cancel pending long press", listener.longPressed);

        long tapDown = SystemClock.uptimeMillis();
        send(recognizer, singlePointerEvent(tapDown, tapDown, MotionEvent.ACTION_DOWN, 0, 50f, 50f));
        send(recognizer, singlePointerEvent(tapDown, tapDown + 15, MotionEvent.ACTION_UP, 0, 50f, 50f));
        assertEquals("Single-finger tap after pinch must still work", 1, listener.taps);
    }

    @Test
    public void scaleGestureEndInvokesListenerOnScaleEnd() {
        RecordingGestureListener listener = new RecordingGestureListener();
        GestureAndScaleRecognizer recognizer = new GestureAndScaleRecognizer(activity.get(), listener);

        long down = SystemClock.uptimeMillis();
        send(recognizer, singlePointerEvent(down, down, MotionEvent.ACTION_DOWN, 0, 100f, 100f));
        send(recognizer, twoPointerEvent(down, down + 10,
            MotionEvent.ACTION_POINTER_DOWN | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            0, 100f, 100f, 1, 100f, 260f));
        for (int step = 1; step <= 6; step++) {
            float spread = step * 30f;
            send(recognizer, twoPointerEvent(down, down + 10 + step * 10L, MotionEvent.ACTION_MOVE,
                0, 100f, 100f - spread, 1, 100f, 260f + spread));
        }
        assertEquals("onScaleEnd must not fire before pinch ends", 0, listener.scaleEnds);

        send(recognizer, twoPointerEvent(down, down + 80,
            MotionEvent.ACTION_POINTER_UP | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            0, 100f, 100f - 180f, 1, 100f, 260f + 180f));
        send(recognizer, singlePointerEvent(down, down + 90, MotionEvent.ACTION_UP, 0, 100f, 100f - 180f));

        assertTrue("Pinch gesture must have triggered onScale", listener.scales > 0);
        assertEquals("Completing pinch gesture must invoke onScaleEnd once", 1, listener.scaleEnds);
    }

    @Test
    public void ordinaryTapIsImmediateWithoutOpeningTwiceOrAfterCancel() {
        attachSized(view);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        long time = SystemClock.uptimeMillis();
        touch(time, MotionEvent.ACTION_DOWN);
        touch(time + 10, MotionEvent.ACTION_UP);
        assertEquals(1, taps);
        touch(time + 100, MotionEvent.ACTION_DOWN);
        touch(time + 110, MotionEvent.ACTION_UP);
        assertEquals(1, taps);
        touch(time + 500, MotionEvent.ACTION_DOWN);
        touch(time + 510, MotionEvent.ACTION_CANCEL);
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        assertEquals(1, taps);
    }

    @Test
    public void trackedTouchSendsOneMousePairInsteadOfOpeningALink() {
        TerminalSession session = attachSized(view);
        append(view.mEmulator, "\033[?1000h\033[?1006h");
        long time = SystemClock.uptimeMillis();
        touch(time, MotionEvent.ACTION_DOWN);
        touch(time + 10, MotionEvent.ACTION_UP);
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        assertEquals(0, taps);
        assertEquals("\033[<0;1;1M\033[<0;1;1m", readInput(session));
    }

    @Test
    public void pendingFlingStopsBeforeScrollingTheAltScreen() {
        TerminalSession session = attachSized(view);
        fillHistory();
        view.setTopRow(-5);
        view.mGestureRecognizer.mListener.onFling(null, 0, 4000);
        assertFalse(view.mScroller.isFinished());
        append(view.mEmulator, "\033[?1049h");
        ReflectionHelpers.callInstanceMethod(view, "advanceFling");
        assertTrue(view.mScroller.isFinished());
        view.mGestureRecognizer.mListener.onFling(null, 0, 4000);
        assertTrue(view.mScroller.isFinished());
        assertEquals("", readInput(session));
    }

    @Test
    public void enteringSelectionStopsAPendingFlingOnItsNextFrame() {
        attachSized(view);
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

    @Test
    public void wheelScrollWithNonZeroDeltaStopsActiveFling() {
        attachSized(view);
        fillHistory();
        view.setTopRow(-20);
        view.mGestureRecognizer.mListener.onFling(null, 0, 4000);
        assertFalse(view.mScroller.isFinished());

        wheel(1, 0f, 0f);
        assertFalse(view.mScroller.isFinished());

        wheel(1, -1f, 0f);
        assertTrue(view.mScroller.isFinished());
        assertEquals(-17, view.getTopRow());
        ShadowSystemClock.advanceBy(Duration.ofMillis(50));
        ReflectionHelpers.callInstanceMethod(view, "advanceFling");
        assertEquals(-17, view.getTopRow());
    }

    @Test
    public void shiftPageUpAndPageDownStopActiveFling() {
        attachSized(view);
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

    @Test
    public void screenUpdateTailResetAndExternalTopRowChangeStopActiveFling() {
        attachSized(view);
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

        view.setTopRow(-15);
        view.mGestureRecognizer.mListener.onFling(null, 0, 4000);
        assertFalse(view.mScroller.isFinished());
        view.setTopRow(-2);
        ShadowSystemClock.advanceBy(Duration.ofMillis(50));
        ReflectionHelpers.callInstanceMethod(view, "advanceFling");
        assertTrue(view.mScroller.isFinished());
        assertEquals(-2, view.getTopRow());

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

    @Test
    public void wheelAxesAccumulateAndHorizontalNeverBecomesVertical() {
        TerminalSession session = attachSized(view);
        tracking();
        wheel(1, 0.25f, -0.25f);
        assertEquals("", readInput(session));
        wheel(1, 0.75f, -0.75f);
        assertEquals(sgr(64, 1, 'M').repeat(3) + sgr(66, 1, 'M'), readInput(session));
        wheel(1, 0, 1);
        assertEquals(sgr(67, 1, 'M'), readInput(session));
        wheel(1, 0.75f, 0.75f);
        assertEquals("", readInput(session));
        TerminalSession next = attachSized(view);
        tracking();
        wheel(1, 0.25f, 0.25f);
        assertEquals("", readInput(next));
        parent.removeView(view);
        parent.addView(view);
        wheel(1, 0.75f, 0.75f);
        assertEquals("", readInput(next));
        append(view.mEmulator, "\033[?1002l\033[?1049h");
        wheel(1, 0, 1);
        assertEquals("", readInput(next));
    }

    @Test
    public void primaryMouseDragSendsOneMoveAndCancelReleasesIt() {
        TerminalSession session = attachSized(view);
        tracking();
        long down = SystemClock.uptimeMillis();
        mouse(down, MotionEvent.ACTION_DOWN, 1, MotionEvent.BUTTON_PRIMARY, 0, 0);
        mouse(down, MotionEvent.ACTION_MOVE, 7, MotionEvent.BUTTON_PRIMARY, 0, 0);
        mouse(down, MotionEvent.ACTION_CANCEL, 7, 0, 0, 0);
        mouse(down, MotionEvent.ACTION_CANCEL, 7, 0, 0, 0);
        assertEquals(sgr(0, 1, 'M') + sgr(32, 7, 'M') + sgr(0, 7, 'm'), readInput(session));
    }

    @Test
    public void physicalWheelUsesTheLatestPointerEvenWithTheSameDownTime() {
        TerminalSession session = attachSized(view);
        tracking();
        long down = SystemClock.uptimeMillis();
        mouse(down, MotionEvent.ACTION_SCROLL, 1, 0, 1, 0);
        mouse(down, MotionEvent.ACTION_SCROLL, 7, 0, -1, 0);
        assertEquals(sgr(64, 1, 'M').repeat(3) + sgr(65, 7, 'M').repeat(3), readInput(session));
    }

    @Test
    public void anActivePinchDoesNotScrollTheTranscript() {
        attachSized(view);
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

    @Test
    public void touchpadScrollEventsScrollTranscriptAndReportTrackedSgrWheel() {
        TerminalSession session = attachSized(view);
        fillHistory();
        view.setTopRow(0);

        assertTrue(scrollFromSource(InputDevice.SOURCE_TOUCHPAD, 0, 1, 1f, 0f));
        assertEquals(-3, view.getTopRow());

        tracking();
        long down = SystemClock.uptimeMillis();
        assertTrue(scrollFromSource(InputDevice.SOURCE_TOUCHPAD, down, 1, 1f, -1f));
        assertTrue(scrollFromSource(InputDevice.SOURCE_TOUCHPAD, down, 7, -1f, 0f));
        assertEquals(sgr(64, 1, 'M').repeat(3) + sgr(66, 1, 'M') + sgr(65, 7, 'M').repeat(3), readInput(session));
    }

    @Test
    public void getColumnAndRowReturnsIndependentCoordinatesAcrossCallsAndMouseEvents() {
        TerminalSession session = attachSized(view);
        tracking();
        MotionEvent e1 = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, columnX(2), view.mRenderer.getFontLineSpacing(), 0);
        MotionEvent e2 = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, columnX(6), view.mRenderer.getFontLineSpacing(), 0);
        try {
            int[] first = view.getColumnAndRow(e1, false);
            int[] second = view.getColumnAndRow(e2, false);
            wheel(5, 1f, 0f);
            assertNotSame(first, second);
            assertEquals(1, first[0]);
            assertEquals(5, second[0]);
            assertEquals(sgr(64, 5, 'M').repeat(3), readInput(session));
        } finally {
            e1.recycle();
            e2.recycle();
        }
    }
}
