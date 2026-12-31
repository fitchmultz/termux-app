package com.termux.view;

import android.app.Activity;
import android.graphics.Rect;
import android.os.Looper;
import android.os.SystemClock;
import android.view.ActionMode;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalRendererState;
import com.termux.terminal.TerminalSession;
import com.termux.view.textselection.TerminalSelectionSnapshot;
import com.termux.view.textselection.TextSelectionCursorController;
import com.termux.view.textselection.TextSelectionHandleView;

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
import org.robolectric.shadow.api.Shadow;
import org.robolectric.util.ReflectionHelpers;

import java.lang.reflect.Proxy;
import java.time.Duration;

import static com.termux.view.TerminalViewTestSupport.MountedView;
import static com.termux.view.TerminalViewTestSupport.NoPty;
import static com.termux.view.TerminalViewTestSupport.append;
import static com.termux.view.TerminalViewTestSupport.attachSized;
import static com.termux.view.TerminalViewTestSupport.createSelectionView;
import static com.termux.view.TerminalViewTestSupport.dispatchTouch;
import static com.termux.view.TerminalViewTestSupport.mountTerminalView;
import static com.termux.view.TerminalViewTestSupport.newEmulator;
import static com.termux.view.TerminalViewTestSupport.newTerminal;
import static com.termux.view.TerminalViewTestSupport.pointerEvent;
import static com.termux.view.TerminalViewTestSupport.selectors;
import static com.termux.view.TerminalViewTestSupport.singlePointerEvent;
import static com.termux.view.TerminalViewTestSupport.startSelectionAt;
import static com.termux.view.TerminalViewTestSupport.twoPointerEvent;
import static org.junit.Assert.*;
import static org.robolectric.util.ReflectionHelpers.ClassParameter.from;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, qualifiers = "w1000dp-h1000dp",
    shadows = {NoPty.class, TextSelectionControllerTest.RecordingFloatingActionMode.class})
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class TextSelectionControllerTest {

    @Implements(className = "com.android.internal.view.FloatingActionMode", isInAndroidSdk = false)
    public static class RecordingFloatingActionMode {
        int hides;
        int shows;

        @Implementation
        protected void hide(long duration) {
            if (duration == 0) shows++;
            else hides++;
        }
    }

    private ActivityController<Activity> activityController;
    private FrameLayout parent;
    private TerminalView view;
    private boolean interceptLongPress;
    private int longPresses;

    @Before
    public void setUp() {
        activityController = Robolectric.buildActivity(Activity.class).setup();
        MountedView mounted = mountTerminalView(activityController.get(), 400, 400, selectionClient());
        parent = mounted.parent();
        view = mounted.view();
        view.mEmulator = newEmulator(40, 12, 100);
        view.layout(0, 0, 400, 400);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    @After
    public void tearDown() {
        activityController.close();
    }

    private TerminalViewClient selectionClient() {
        return (TerminalViewClient) Proxy.newProxyInstance(
            TerminalViewClient.class.getClassLoader(), new Class<?>[]{TerminalViewClient.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "isTerminalViewSelected" -> true;
                case "onLongPress" -> { longPresses++; yield interceptLongPress; }
                default -> method.getReturnType() == boolean.class ? false : null;
            });
    }

    private int[] selectAt(TextSelectionCursorController selection, int column) {
        MotionEvent tap = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN,
            (column + 0.5f) * view.mRenderer.mFontWidth, view.mRenderer.mFontLineSpacingAndAscent + 1, 0);
        try {
            selection.setInitialTextSelectionPosition(tap);
            return selectors(selection);
        } finally {
            tap.recycle();
        }
    }

    private int colCenterX(int col) {
        return Math.round((col + 0.5f) * view.mRenderer.getFontWidth());
    }

    private static void touch(View target, long down, int action, float x, float y, int pointerId) {
        dispatchTouch(target, singlePointerEvent(down, SystemClock.uptimeMillis(), action, pointerId, x, y));
    }

    @Test
    public void tappingASpaceDoesNotSelectEitherNeighboringWord() {
        append(view.mEmulator, "one two");
        TextSelectionCursorController selection = new TextSelectionCursorController(view);
        assertArrayEquals(new int[]{0, 0, 3, 3}, selectAt(selection, 3));
        assertEquals("", selection.getSelectedText());
        assertArrayEquals(new int[]{0, 0, 7, 7}, selectAt(selection, 7));
        assertEquals("", selection.getSelectedText());
    }

    @Test
    public void wordSelectionUsesCellBoundariesAcrossWideAndCombiningCharacters() {
        append(view.mEmulator, "x 界e\u0301❤️! y");
        TextSelectionCursorController selection = new TextSelectionCursorController(view);
        for (int col = 2; col < 8; col++) {
            assertArrayEquals(new int[]{0, 0, 2, 7}, selectAt(selection, col));
            assertEquals("界e\u0301❤️!", selection.getSelectedText());
        }
    }

    @Test
    public void selectionUsesPresentedRowsWhileParserSwitchesScreens() {
        view.mEmulator = newTerminal();
        append(view.mEmulator, "history\r\nvisible\r\n2\r\n3\r\n4\r\n5");
        view.setTopRow(-1);
        append(view.mEmulator, "\033[?2026h\033[?1049h\033[Hhidden");
        TextSelectionCursorController selection = view.getTextSelectionCursorController();
        assertArrayEquals(new int[]{0, 0, 0, 6}, selectAt(selection, 1));
        assertEquals("visible", selection.getSelectedText());
    }

    @Test
    public void scrollbackSelectionReadsLiveTranscriptDuringDec2026WhilePreservingPresentedVisibleRows() {
        view.mEmulator = newEmulator(20, 5, 50);
        append(view.mEmulator, "hist0\r\nhist1\r\nvis0\r\nvis1\r\nvis2\r\nvis3\r\nvis4");
        assertTrue(view.mEmulator.getScreen().getActiveTranscriptRows() >= 2);

        TextSelectionCursorController controller = view.getTextSelectionCursorController();
        append(view.mEmulator, "\033[?2026h\033[HMODIFIED");
        assertTrue(view.mEmulator.isSynchronizedOutputActive());
        assertEquals(0, view.mEmulator.getRendererState().getScreen().getActiveTranscriptRows());

        ReflectionHelpers.setField(controller, "mSelY1", -2);
        ReflectionHelpers.setField(controller, "mSelY2", -1);
        ReflectionHelpers.setField(controller, "mSelX1", 0);
        ReflectionHelpers.setField(controller, "mSelX2", 4);
        assertEquals("hist0\nhist1", controller.getSelectedText());

        ReflectionHelpers.setField(controller, "mSelY1", -1);
        ReflectionHelpers.setField(controller, "mSelY2", 0);
        ReflectionHelpers.setField(controller, "mSelX1", 0);
        ReflectionHelpers.setField(controller, "mSelX2", 3);
        assertEquals("hist1\nvis0", controller.getSelectedText());

        ReflectionHelpers.setField(controller, "mSelY1", 0);
        ReflectionHelpers.setField(controller, "mSelY2", 0);
        ReflectionHelpers.setField(controller, "mSelX1", 0);
        ReflectionHelpers.setField(controller, "mSelX2", 3);
        assertEquals("vis0", controller.getSelectedText());

        TerminalSelectionSnapshot pureScrollback = ReflectionHelpers.callConstructor(
            TerminalSelectionSnapshot.class,
            from(TerminalSelectionSnapshot.Action.class, TerminalSelectionSnapshot.Action.COPY),
            from(TerminalSession.class, null),
            from(TerminalRendererState.class, view.mEmulator.getRendererState()),
            from(TerminalBuffer.class, view.mEmulator.getScreen()),
            from(int.class, view.getPresentedTopRow()),
            from(boolean.class, false),
            from(int.class, 0), from(int.class, -2), from(int.class, 4), from(int.class, -1));
        assertEquals("hist0\nhist1", pureScrollback.rawFallbackText);

        TerminalSelectionSnapshot spanning = ReflectionHelpers.callConstructor(
            TerminalSelectionSnapshot.class,
            from(TerminalSelectionSnapshot.Action.class, TerminalSelectionSnapshot.Action.COPY),
            from(TerminalSession.class, null),
            from(TerminalRendererState.class, view.mEmulator.getRendererState()),
            from(TerminalBuffer.class, view.mEmulator.getScreen()),
            from(int.class, view.getPresentedTopRow()),
            from(boolean.class, false),
            from(int.class, 0), from(int.class, -1), from(int.class, 3), from(int.class, 0));
        assertEquals("hist1\nvis0", spanning.rawFallbackText);

        // Wrapped line crossing row -1 into row 0 joins without inserting an extra newline.
        view.mEmulator = newEmulator(6, 3, 20);
        append(view.mEmulator, "aaaaaaWRAP00\r\nline1\r\nline2");
        assertTrue(view.mEmulator.getScreen().getLineWrap(-1));
        append(view.mEmulator, "\033[?2026h\033[HXXXXXX");
        ReflectionHelpers.setField(controller, "mSelY1", -1);
        ReflectionHelpers.setField(controller, "mSelY2", 0);
        ReflectionHelpers.setField(controller, "mSelX1", 0);
        ReflectionHelpers.setField(controller, "mSelX2", 5);
        assertEquals("aaaaaaWRAP00", controller.getSelectedText());
    }

    @Test
    public void narrowingCancelsSelectionBeforeComplexRowIsReflowed() {
        attachSized(view);
        append(view.mEmulator, "界       selected");
        MotionEvent tap = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN,
            10 * view.mRenderer.mFontWidth, view.mRenderer.mFontLineSpacingAndAscent + 1, 0);
        try {
            view.startTextSelectionMode(tap);
        } finally {
            tap.recycle();
        }
        assertEquals("selected", view.getSelectedText());
        view.layout(0, 0, 32, 100);
        assertFalse(view.isSelectingText());
        assertNull(view.getSelectedText());
    }

    @Test
    public void selectionOffscreenIsClearedWhenItsStartIsEvicted() {
        attachSized(view);
        append(view.mEmulator, "history\r\n".repeat(120));
        view.onScreenUpdated();
        int oldest = -view.mEmulator.getScreen().getActiveTranscriptRows();
        view.setTopRow(oldest);
        MotionEvent press = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN,
            0.5f * view.mRenderer.getFontWidth(), view.getPointY(oldest + 1) - 1, 0);
        try {
            view.startTextSelectionMode(press);
        } finally {
            press.recycle();
        }
        assertTrue(view.isSelectingText());
        assertFalse(view.getSelectedText().isEmpty());

        MotionEvent scroll = pointerEvent(0, SystemClock.uptimeMillis(), MotionEvent.ACTION_SCROLL,
            0.5f * view.mRenderer.getFontWidth(), view.mRenderer.getFontLineSpacing(),
            0, -1f, 0f, InputDevice.SOURCE_MOUSE, MotionEvent.TOOL_TYPE_MOUSE);
        try {
            view.onGenericMotionEvent(scroll);
        } finally {
            scroll.recycle();
        }
        assertEquals(oldest + 3, view.getTopRow());
        append(view.mEmulator, "more\r\n");
        view.onScreenUpdated();
        assertFalse(view.isSelectingText());
        assertEquals(0, view.getTopRow());
    }

    @Test
    public void evictionClearScrollbackAndAltScreenStopSelectionWithoutInvertingRows() {
        view.mEmulator = newEmulator(20, 5, 20);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 15; i++) sb.append("line").append(i).append("\r\n");
        append(view.mEmulator, sb.toString());
        int history = view.mEmulator.getScreen().getActiveTranscriptRows();
        assertTrue(history >= 5);

        view.setTopRow(-history);
        startSelectionAt(view, 1, -history);
        assertTrue(view.isSelectingText());
        TextSelectionCursorController controller = view.getTextSelectionCursorController();
        controller.decrementYTextSelectionCursors(1);
        assertFalse(view.isSelectingText());

        // CSI 3 J clears scrollback while selection is in scrollback -> updatePosition stops instead of inverting.
        view.setTopRow(-3);
        startSelectionAt(view, 1, -3);
        assertTrue(view.isSelectingText());
        view.setTopRow(0);
        append(view.mEmulator, "\033[3J");
        assertEquals(0, view.mEmulator.getScreen().getActiveTranscriptRows());
        TextSelectionHandleView startHandle = ReflectionHelpers.getField(controller, "mStartHandle");
        controller.updatePosition(startHandle, colCenterX(2), view.getPointY(0) + 5);
        assertFalse(view.isSelectingText());
        int[] selAfterClear = selectors(controller);
        assertTrue("Must not invert mSelY1 > mSelY2", selAfterClear[0] <= selAfterClear[1]);

        // Alt-screen switch drops transcript to 0 -> updatePosition stops instead of inverting.
        for (int i = 0; i < 10; i++) append(view.mEmulator, "hist" + i + "\r\n");
        assertTrue(view.mEmulator.getScreen().getActiveTranscriptRows() >= 3);
        view.setTopRow(-2);
        startSelectionAt(view, 1, -2);
        assertTrue(view.isSelectingText());
        view.setTopRow(0);
        append(view.mEmulator, "\033[?1049h");
        assertEquals(0, view.mEmulator.getScreen().getActiveTranscriptRows());
        controller.updatePosition(startHandle, colCenterX(2), view.getPointY(0) + 5);
        assertFalse(view.isSelectingText());
        int[] selAfterAlt = selectors(controller);
        assertTrue("Must not invert mSelY1 > mSelY2", selAfterAlt[0] <= selAfterAlt[1]);
    }

    @Test
    public void updatePositionSnapsBothHandlesToWholeWideGlyphBoundaries() {
        view.mEmulator = newEmulator(10, 6, 100);
        // Row 0: 0='a', 1='b', 2-3='界', 4='c', 5='d', 6=' ', 7=' ', 8-9='界'; Row 1: "nextline"
        append(view.mEmulator, "ab界cd  界nextline");
        startSelectionAt(view, 0, 0);
        TextSelectionCursorController controller = view.getTextSelectionCursorController();
        TextSelectionHandleView startHandle = ReflectionHelpers.getField(controller, "mStartHandle");
        TextSelectionHandleView endHandle = ReflectionHelpers.getField(controller, "mEndHandle");
        int row0Y = view.getPointY(0) + view.mRenderer.getFontLineSpacing() / 2;

        ReflectionHelpers.setField(controller, "mSelY1", 0);
        ReflectionHelpers.setField(controller, "mSelY2", 0);
        ReflectionHelpers.setField(controller, "mSelX1", 0);
        ReflectionHelpers.setField(controller, "mSelX2", 1);
        controller.updatePosition(endHandle, colCenterX(2), row0Y);
        assertArrayEquals(new int[]{0, 0, 0, 3}, selectors(controller));
        assertEquals("ab界", controller.getSelectedText());

        ReflectionHelpers.setField(controller, "mSelX1", 0);
        ReflectionHelpers.setField(controller, "mSelX2", 5);
        controller.updatePosition(startHandle, colCenterX(3), row0Y);
        assertArrayEquals(new int[]{0, 0, 4, 5}, selectors(controller));
        assertEquals("cd", controller.getSelectedText());

        ReflectionHelpers.setField(controller, "mSelX1", 0);
        ReflectionHelpers.setField(controller, "mSelX2", 3);
        controller.updatePosition(startHandle, colCenterX(3), row0Y);
        assertArrayEquals(new int[]{0, 0, 2, 3}, selectors(controller));
        assertEquals("界", controller.getSelectedText());

        ReflectionHelpers.setField(controller, "mSelY1", 0);
        ReflectionHelpers.setField(controller, "mSelY2", 1);
        ReflectionHelpers.setField(controller, "mSelX1", 0);
        ReflectionHelpers.setField(controller, "mSelX2", 3);
        controller.updatePosition(startHandle, colCenterX(9), row0Y);
        assertArrayEquals(new int[]{0, 1, 8, 3}, selectors(controller));

        ReflectionHelpers.setField(controller, "mSelY1", 0);
        ReflectionHelpers.setField(controller, "mSelY2", 0);
        ReflectionHelpers.setField(controller, "mSelX1", 2);
        ReflectionHelpers.setField(controller, "mSelX2", 5);
        controller.updatePosition(endHandle, colCenterX(0), row0Y);
        assertArrayEquals(new int[]{0, 0, 2, 3}, selectors(controller));
        assertEquals("界", controller.getSelectedText());
    }

    @Test
    public void horizontalDragOnTopVisibleRowDoesNotAutoScrollUp() {
        view.mEmulator = newEmulator(20, 5, 30);
        for (int i = 0; i < 15; i++) append(view.mEmulator, "row" + i + " words here\r\n");
        assertTrue(view.mEmulator.getScreen().getActiveTranscriptRows() > 5);
        view.setTopRow(0);

        startSelectionAt(view, 1, 0);
        TextSelectionCursorController controller = view.getTextSelectionCursorController();
        TextSelectionHandleView endHandle = ReflectionHelpers.getField(controller, "mEndHandle");
        int topRowMidY = view.mRenderer.getFontLineSpacing() / 2;

        for (int col = 2; col < 10; col++) {
            controller.updatePosition(endHandle, colCenterX(col), topRowMidY);
        }
        assertEquals("Horizontal drag on top visible row must not auto-scroll up", 0, view.getTopRow());

        controller.updatePosition(endHandle, colCenterX(5), -5);
        assertEquals(-1, view.getTopRow());

        int belowBottomY = view.mEmulator.mRows * view.mRenderer.getFontLineSpacing() + view.mRenderer.getFontLineSpacing();
        controller.updatePosition(endHandle, colCenterX(5), belowBottomY);
        assertEquals(0, view.getTopRow());
    }

    @Test
    public void onGetContentRectCoversSelectionBoundsInViewLocalCoordinatesAndGuardsInactive() {
        Activity activity = activityController.get();
        LinearLayout verticalSplit = new LinearLayout(activity);
        verticalSplit.setOrientation(LinearLayout.VERTICAL);

        View topPane = new View(activity);
        TerminalView bottomPane = createSelectionView(activity, selectionClient());
        verticalSplit.addView(topPane, new LinearLayout.LayoutParams(400, 400));
        verticalSplit.addView(bottomPane, new LinearLayout.LayoutParams(400, 400));
        activity.setContentView(verticalSplit);
        verticalSplit.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY));
        verticalSplit.layout(0, 0, 400, 800);
        assertTrue(bottomPane.requestFocus());
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(400, bottomPane.getTop());
        assertEquals(800, bottomPane.getBottom());
        assertEquals(400, bottomPane.getHeight());

        append(bottomPane.mEmulator, "row0\r\nrow1 word\r\nrow2 tail\r\nrow3");
        startSelectionAt(bottomPane, 6, 1); // "word" at cols 5..8 on row 1
        TextSelectionCursorController controller = bottomPane.getTextSelectionCursorController();
        ActionMode actionMode = controller.getActionMode();
        assertNotNull(actionMode);
        ActionMode.Callback2 callback2 = ReflectionHelpers.getField(actionMode, "mCallback");
        assertNotNull(callback2);

        int handleHeight = ReflectionHelpers.getField(controller, "mHandleHeight");
        float fontWidth = bottomPane.mRenderer.getFontWidth();

        Rect rect = new Rect();
        callback2.onGetContentRect(actionMode, bottomPane, rect);
        assertEquals(Math.round(5 * fontWidth), rect.left);
        assertEquals(Math.round((8 + 1) * fontWidth), rect.right);
        assertEquals(bottomPane.getPointY(1), rect.top);
        assertEquals(bottomPane.getPointY(2) + handleHeight, rect.bottom);

        ReflectionHelpers.setField(controller, "mSelY1", 0);
        ReflectionHelpers.setField(controller, "mSelX1", 15);
        ReflectionHelpers.setField(controller, "mSelY2", 2);
        ReflectionHelpers.setField(controller, "mSelX2", 2);
        callback2.onGetContentRect(actionMode, bottomPane, rect);
        assertEquals(0, rect.left);
        assertEquals(bottomPane.getWidth(), rect.right);
        assertEquals(bottomPane.getPointY(0), rect.top);
        assertEquals(Math.min(bottomPane.getHeight(), bottomPane.getPointY(3) + handleHeight), rect.bottom);

        // Must clamp to view-local height (400), not getBottom() (800).
        ReflectionHelpers.setField(controller, "mSelY1", -5);
        ReflectionHelpers.setField(controller, "mSelY2", 25);
        callback2.onGetContentRect(actionMode, bottomPane, rect);
        assertEquals(0, rect.top);
        assertEquals(bottomPane.getHeight(), rect.bottom);

        TerminalEmulator savedEmulator = bottomPane.mEmulator;
        bottomPane.mEmulator = null;
        rect.set(1, 2, 3, 4);
        callback2.onGetContentRect(actionMode, bottomPane, rect);
        assertTrue(rect.isEmpty());
        bottomPane.mEmulator = savedEmulator;

        bottomPane.stopTextSelectionMode();
        rect.set(10, 20, 30, 40);
        callback2.onGetContentRect(null, bottomPane, rect);
        assertTrue(rect.isEmpty());
    }

    @Test
    public void detachedViewCannotStartSelectionOrRunAQueuedLongPress() {
        interceptLongPress = true;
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

    @Test
    public void inactiveControllerAndNonDraggingHandleIgnoreStaleUpdatesAndMoves() {
        append(view.mEmulator, "alpha beta");
        startSelectionAt(view, 1, 0);
        TextSelectionCursorController controller = view.getTextSelectionCursorController();
        TextSelectionHandleView startHandle = ReflectionHelpers.getField(controller, "mStartHandle");

        int[] initial = selectors(controller);
        assertFalse(startHandle.isDragging());
        long now = SystemClock.uptimeMillis();
        dispatchTouch(startHandle, singlePointerEvent(now, now, MotionEvent.ACTION_MOVE, 0, 350f, 350f));
        assertArrayEquals(initial, selectors(controller));

        TerminalEmulator saved = view.mEmulator;
        view.mEmulator = null;
        controller.updatePosition(startHandle, 50, 50);
        assertArrayEquals(initial, selectors(controller));
        view.mEmulator = saved;

        view.stopTextSelectionMode();
        assertFalse(controller.isActive());
        controller.updatePosition(startHandle, 50, 50);
        assertArrayEquals(new int[]{-1, -1, -1, -1}, selectors(controller));

        MotionEvent staleDown = singlePointerEvent(now, now, MotionEvent.ACTION_DOWN, 0, 50f, 50f);
        try {
            assertFalse(startHandle.onTouchEvent(staleDown));
        } finally {
            staleDown.recycle();
        }
        assertFalse(startHandle.isDragging());

        MotionEvent staleMove = singlePointerEvent(now, now, MotionEvent.ACTION_MOVE, 0, 100f, 100f);
        try {
            assertFalse(startHandle.onTouchEvent(staleMove));
        } finally {
            staleMove.recycle();
        }
        assertArrayEquals(new int[]{-1, -1, -1, -1}, selectors(controller));
    }

    @Test
    public void selectionToolbarStaysVisibleThroughLongPressJitterButHidesForAHandleDrag() {
        append(view.mEmulator, "one two");
        long down = SystemClock.uptimeMillis();
        float x = view.mRenderer.mFontWidth;
        float y = view.getPointY(1) - 1;
        int slop = ViewConfiguration.get(view.getContext()).getScaledTouchSlop();

        touch(view, down, MotionEvent.ACTION_DOWN, x, y, 0);
        var looper = Shadows.shadowOf(Looper.getMainLooper());
        looper.idleFor(Duration.ofMillis(ViewConfiguration.getLongPressTimeout()));
        assertEquals("one", view.getSelectedText());
        TextSelectionCursorController selection = view.getTextSelectionCursorController();
        ActionMode mode = selection.getActionMode();
        assertNotNull(mode);
        RecordingFloatingActionMode toolbar = Shadow.extract(mode);

        toolbar.hides = 0;
        touch(view, down, MotionEvent.ACTION_MOVE, x + slop + 1, y, 0);
        assertEquals(0, toolbar.hides);
        touch(view, down, MotionEvent.ACTION_UP, x, y, 0);
        assertEquals("one", view.getSelectedText());

        Duration toolbarDelay = Duration.ofMillis(ViewConfiguration.getDoubleTapTimeout());
        looper.idleFor(toolbarDelay); // Let the initial selection's dismissal grace period expire.
        toolbar.shows = 0;
        TextSelectionHandleView handle = ReflectionHelpers.getField(selection, "mEndHandle");
        down = SystemClock.uptimeMillis();
        touch(handle, down, MotionEvent.ACTION_DOWN, x, y, 0);
        touch(handle, down, MotionEvent.ACTION_MOVE, x + slop / 2f, y, 0);
        assertEquals(0, toolbar.hides);
        touch(handle, down, MotionEvent.ACTION_MOVE, x + slop + 1, y, 0);
        assertEquals(1, toolbar.hides);
        String draggedSelection = view.getSelectedText();
        assertNotNull(draggedSelection);

        // The terminal and the handle are different touch windows; each sees only its own pointer.
        long tap = SystemClock.uptimeMillis();
        touch(view, tap, MotionEvent.ACTION_DOWN, x, y, 1);
        touch(view, tap, MotionEvent.ACTION_UP, x, y, 1);
        looper.idleFor(toolbarDelay);
        assertEquals(draggedSelection, view.getSelectedText());
        assertEquals(0, toolbar.shows);

        touch(handle, down, MotionEvent.ACTION_UP, x + slop + 1, y, 0);
        looper.idleFor(toolbarDelay);
        assertEquals(1, toolbar.shows);

        // A handle drag preempts a finger already resting on the terminal and stays hidden across a handle pointer handoff.
        toolbar.hides = 0;
        toolbar.shows = 0;
        long heldDown = SystemClock.uptimeMillis();
        touch(view, heldDown, MotionEvent.ACTION_DOWN, x, y, 0);
        long handleDown = SystemClock.uptimeMillis();
        touch(handle, handleDown, MotionEvent.ACTION_DOWN, x, y, 1);
        touch(handle, handleDown, MotionEvent.ACTION_MOVE, x + slop + 1, y, 1);
        assertEquals(1, toolbar.hides);
        touch(view, heldDown, MotionEvent.ACTION_UP, x, y, 0);
        looper.idleFor(toolbarDelay);
        assertEquals(0, toolbar.shows);

        dispatchTouch(handle, twoPointerEvent(handleDown, SystemClock.uptimeMillis(), MotionEvent.ACTION_POINTER_UP,
            1, x + slop + 1, y, 2, x + slop + 2, y));
        looper.idleFor(toolbarDelay);
        assertEquals(0, toolbar.shows);
        touch(handle, handleDown, MotionEvent.ACTION_UP, x + slop + 2, y, 2);
        looper.idleFor(toolbarDelay);
        assertEquals(1, toolbar.shows);
    }
}
