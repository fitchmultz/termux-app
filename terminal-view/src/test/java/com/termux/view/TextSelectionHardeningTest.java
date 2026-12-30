package com.termux.view;

import android.app.Activity;
import android.graphics.Rect;
import android.os.Looper;
import android.os.SystemClock;
import android.view.ActionMode;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.widget.LinearLayout;

import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalOutput;
import com.termux.terminal.TerminalSessionClient;
import com.termux.view.textselection.TextSelectionCursorController;import com.termux.view.textselection.TerminalSelectionSnapshot;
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
import org.robolectric.shadows.ShadowSystemClock;
import org.robolectric.shadows.ShadowView;
import org.robolectric.util.ReflectionHelpers;

import java.lang.reflect.Proxy;
import java.time.Duration;

import static com.termux.view.TerminalRendererTest.append;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, shadows = {TerminalViewTest.NoPty.class, TextSelectionHardeningTest.RecordingView.class})
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class TextSelectionHardeningTest {

    @Implements(TerminalView.class)
    public static class RecordingView extends ShadowView {
        static View invalidateTarget;
        static int invalidateCount;

        @Implementation
        protected void invalidate() {
            if (realView == invalidateTarget) invalidateCount++;
            super.invalidate();
        }
    }

    private ActivityController<Activity> activityController;
    private TerminalView view;

    @Before
    public void setUp() {
        RecordingView.invalidateTarget = null;
        RecordingView.invalidateCount = 0;
        activityController = Robolectric.buildActivity(Activity.class).setup();
        view = createTerminalView(activityController.get());
        activityController.get().setContentView(view);
        view.layout(0, 0, 400, 400);
        assertTrue(view.requestFocus());
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    @After
    public void tearDown() {
        activityController.close();
    }

    private static TerminalEmulator newEmulator(int cols, int rows, int transcript) {
        TerminalOutput output = new TerminalOutput() {
            @Override public void write(byte[] data, int offset, int count) {}
            @Override public void titleChanged(String oldTitle, String newTitle) {}
            @Override public void onCopyTextToClipboard(String text) {}
            @Override public void onPasteTextFromClipboard() {}
            @Override public void onBell() {}
            @Override public void onColorsChanged() {}
        };
        TerminalSessionClient client = (TerminalSessionClient) Proxy.newProxyInstance(
            TerminalSessionClient.class.getClassLoader(), new Class<?>[]{TerminalSessionClient.class},
            (proxy, method, args) -> null);
        return new TerminalEmulator(output, cols, rows, 10, 20, transcript, client);
    }

    private TerminalView createTerminalView(Activity activity) {
        TerminalView tv = new TerminalView(activity, null);
        tv.setTerminalViewClient((TerminalViewClient) Proxy.newProxyInstance(
            TerminalViewClient.class.getClassLoader(), new Class<?>[]{TerminalViewClient.class},
            (proxy, method, args) -> method.getName().equals("isTerminalViewSelected")));
        tv.setTextSize(18);
        tv.mEmulator = newEmulator(40, 12, 100);
        tv.setFocusableInTouchMode(true);
        return tv;
    }

    private void startSelectionAt(TerminalView target, int col, int row) {
        float x = (col + 0.5f) * target.mRenderer.getFontWidth();
        float y = target.getPointY(row) + target.mRenderer.getFontLineSpacing() * 0.5f;
        long now = SystemClock.uptimeMillis();
        MotionEvent press = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0);
        try {
            target.startTextSelectionMode(press);
        } finally {
            press.recycle();
        }
    }

    private int[] selectors(TextSelectionCursorController controller) {
        int[] sel = new int[4];
        controller.getSelectors(sel);
        return sel;
    }

    private MotionEvent singlePointerEvent(long downTime, int action, int pointerId, float rawX, float rawY) {
        MotionEvent.PointerProperties p = new MotionEvent.PointerProperties();
        p.id = pointerId;
        p.toolType = MotionEvent.TOOL_TYPE_FINGER;
        MotionEvent.PointerCoords c = new MotionEvent.PointerCoords();
        c.x = rawX;
        c.y = rawY;
        return MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, 1,
            new MotionEvent.PointerProperties[]{p}, new MotionEvent.PointerCoords[]{c},
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
    }

    private MotionEvent twoPointerEvent(long downTime, int action,
                                        int id0, float x0, float y0,
                                        int id1, float x1, float y1) {
        MotionEvent.PointerProperties p0 = new MotionEvent.PointerProperties();
        p0.id = id0;
        p0.toolType = MotionEvent.TOOL_TYPE_FINGER;
        MotionEvent.PointerProperties p1 = new MotionEvent.PointerProperties();
        p1.id = id1;
        p1.toolType = MotionEvent.TOOL_TYPE_FINGER;
        MotionEvent.PointerCoords c0 = new MotionEvent.PointerCoords();
        c0.x = x0;
        c0.y = y0;
        MotionEvent.PointerCoords c1 = new MotionEvent.PointerCoords();
        c1.x = x1;
        c1.y = y1;
        return MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, 2,
            new MotionEvent.PointerProperties[]{p0, p1}, new MotionEvent.PointerCoords[]{c0, c1},
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
    }

    // S14-1: Split-pane Pane B offset horizontally must use view-local clip and window-space posX.
    @Test
    @Config(qualifiers = "w1000dp-h1000dp")
    public void splitPaneRightOffsetHandleOrientationUsesWindowCoordinates() {
        Activity activity = activityController.get();
        LinearLayout split = new LinearLayout(activity);
        split.setOrientation(LinearLayout.HORIZONTAL);

        View paneA = new View(activity);
        TerminalView paneB = createTerminalView(activity);
        split.addView(paneA, new LinearLayout.LayoutParams(500, 400));
        split.addView(paneB, new LinearLayout.LayoutParams(500, 400));
        activity.setContentView(split);
        split.measure(
            View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY));
        split.layout(0, 0, 1000, 400);
        assertTrue(paneB.requestFocus());
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        int[] loc = new int[2];
        paneB.getLocationInWindow(loc);
        assertEquals(500, loc[0]);
        assertEquals(500, paneB.getLeft());
        assertEquals(500, paneB.getWidth());

        append(paneB.mEmulator, "                    middle                    ");
        startSelectionAt(paneB, 22, 0);
        assertTrue(paneB.isSelectingText());

        TextSelectionCursorController controller = paneB.getTextSelectionCursorController();
        TextSelectionHandleView startHandle = ReflectionHelpers.getField(controller, "mStartHandle");
        TextSelectionHandleView endHandle = ReflectionHelpers.getField(controller, "mEndHandle");

        // In the middle of Pane B, handles keep their natural orientations.
        assertEquals(TextSelectionHandleView.LEFT, (int) ReflectionHelpers.getField(startHandle, "mOrientation"));
        assertEquals(TextSelectionHandleView.RIGHT, (int) ReflectionHelpers.getField(endHandle, "mOrientation"));

        // At Pane B's left edge (local posX = 0), start handle must flip to RIGHT.
        startHandle.positionAtCursor(0, 0, true);
        assertEquals(TextSelectionHandleView.RIGHT, (int) ReflectionHelpers.getField(startHandle, "mOrientation"));

        // At Pane B's right edge (local posX near width=500), end handle must flip to LEFT.
        ReflectionHelpers.callInstanceMethod(endHandle, "moveTo",
            ReflectionHelpers.ClassParameter.from(int.class, paneB.getWidth()),
            ReflectionHelpers.ClassParameter.from(int.class, paneB.getPointY(1)),
            ReflectionHelpers.ClassParameter.from(boolean.class, true));
        assertEquals(TextSelectionHandleView.LEFT, (int) ReflectionHelpers.getField(endHandle, "mOrientation"));

        // Back in the middle of Pane B, start handle restores LEFT.
        startHandle.positionAtCursor(20, 0, true);
        assertEquals(TextSelectionHandleView.LEFT, (int) ReflectionHelpers.getField(startHandle, "mOrientation"));
    }

    // S14-2: Orientation flip while dragging must immediately place tip at anchor and keep drag offset continuous.
    @Test
    public void orientationFlipDuringDragKeepsTipAnchoredAndDoesNotTeleport() {
        append(view.mEmulator, "0123456789abcdefghij0123456789");
        startSelectionAt(view, 15, 0);
        TextSelectionCursorController controller = view.getTextSelectionCursorController();
        TextSelectionHandleView startHandle = ReflectionHelpers.getField(controller, "mStartHandle");

        // Position start handle well inside the view so orientation is LEFT.
        int midCol = 15;
        startHandle.positionAtCursor(midCol, 0, true);
        assertTrue(startHandle.isShowing());
        assertEquals(TextSelectionHandleView.LEFT, (int) ReflectionHelpers.getField(startHandle, "mOrientation"));
        float leftHotspot = ReflectionHelpers.getField(startHandle, "mHotspotX");

        // Start dragging at current mPointX.
        int initialPointX = ReflectionHelpers.getField(startHandle, "mPointX");
        long downTime = SystemClock.uptimeMillis();
        float startRawX = initialPointX + 20f;
        float startRawY = 30f;
        MotionEvent down = singlePointerEvent(downTime, MotionEvent.ACTION_DOWN, 0, startRawX, startRawY);
        startHandle.onTouchEvent(down);
        down.recycle();
        assertTrue(startHandle.isDragging());
        float offsetBeforeFlip = ReflectionHelpers.getField(startHandle, "mTouchToWindowOffsetX");

        // Advance time beyond throttle and move handle to left edge (x = 0) to trigger LEFT -> RIGHT flip while showing.
        ShadowSystemClock.advanceBy(Duration.ofMillis(100));
        ReflectionHelpers.callInstanceMethod(startHandle, "moveTo",
            ReflectionHelpers.ClassParameter.from(int.class, 0),
            ReflectionHelpers.ClassParameter.from(int.class, view.getPointY(1)),
            ReflectionHelpers.ClassParameter.from(boolean.class, false));

        assertEquals(TextSelectionHandleView.RIGHT, (int) ReflectionHelpers.getField(startHandle, "mOrientation"));
        float rightHotspot = ReflectionHelpers.getField(startHandle, "mHotspotX");
        assertNotEquals(leftHotspot, rightHotspot, 0.01f);

        // Tip must align with anchor x=0 using NEW hotspot immediately (no 1-frame shift).
        int pointXAfterFlip = ReflectionHelpers.getField(startHandle, "mPointX");
        assertEquals((int) (0 - rightHotspot), pointXAfterFlip);

        // Touch-to-window offset must compensate for hotspot delta so next MOVE doesn't teleport.
        float offsetAfterFlip = ReflectionHelpers.getField(startHandle, "mTouchToWindowOffsetX");
        assertEquals(offsetBeforeFlip + (rightHotspot - leftHotspot), offsetAfterFlip, 0.01f);
    }

    // S14-3: onGetContentRect guards inactive/null emulator, spans multiline width, uses inclusive end on single line,
    // anchors top/bottom properly, and clamps to view-local [0, height].
    @Test
    @Config(qualifiers = "w1000dp-h1000dp")
    public void onGetContentRectCoversSelectionBoundsInViewLocalCoordinatesAndGuardsInactive() {
        Activity activity = activityController.get();
        LinearLayout verticalSplit = new LinearLayout(activity);
        verticalSplit.setOrientation(LinearLayout.VERTICAL);

        View topPane = new View(activity);
        TerminalView bottomPane = createTerminalView(activity);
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

        // Single-line selection: inclusive (mSelX2 + 1), top = getPointY(mSelY1), bottom = getPointY(mSelY2 + 1) + handleHeight.
        Rect rect = new Rect();
        callback2.onGetContentRect(actionMode, bottomPane, rect);
        assertEquals(Math.round(5 * fontWidth), rect.left);
        assertEquals(Math.round((8 + 1) * fontWidth), rect.right);
        assertEquals(bottomPane.getPointY(1), rect.top);
        assertEquals(bottomPane.getPointY(2) + handleHeight, rect.bottom);

        // Multiline selection: spans full view width [0, width].
        ReflectionHelpers.setField(controller, "mSelY1", 0);
        ReflectionHelpers.setField(controller, "mSelX1", 15);
        ReflectionHelpers.setField(controller, "mSelY2", 2);
        ReflectionHelpers.setField(controller, "mSelX2", 2);
        callback2.onGetContentRect(actionMode, bottomPane, rect);
        assertEquals(0, rect.left);
        assertEquals(bottomPane.getWidth(), rect.right);
        assertEquals(bottomPane.getPointY(0), rect.top);
        assertEquals(Math.min(bottomPane.getHeight(), bottomPane.getPointY(3) + handleHeight), rect.bottom);

        // Clamping above viewport (negative y) and below view height (must clamp to height=400, NOT getBottom()=800).
        ReflectionHelpers.setField(controller, "mSelY1", -5);
        ReflectionHelpers.setField(controller, "mSelY2", 25);
        callback2.onGetContentRect(actionMode, bottomPane, rect);
        assertEquals(0, rect.top);
        assertEquals(bottomPane.getHeight(), rect.bottom);

        // Null emulator guard: sets empty rect without throwing.
        TerminalEmulator savedEmulator = bottomPane.mEmulator;
        bottomPane.mEmulator = null;
        rect.set(1, 2, 3, 4);
        callback2.onGetContentRect(actionMode, bottomPane, rect);
        assertTrue(rect.isEmpty());
        bottomPane.mEmulator = savedEmulator;

        // Inactive guard: sets empty rect.
        bottomPane.stopTextSelectionMode();
        rect.set(10, 20, 30, 40);
        callback2.onGetContentRect(null, bottomPane, rect);
        assertTrue(rect.isEmpty());
    }

    // S14-4: Both start and end handles snap to whole wide-glyph boundaries including lead/trail/right-margin/collision.
    @Test
    public void updatePositionSnapsBothHandlesToWholeWideGlyphBoundaries() {
        view.mEmulator = newEmulator(10, 6, 100);
        // Row 0: "ab界cd   界" -> cols: 0='a',1='b',2-3='界',4='c',5='d',6=' ',7=' ',8-9='界' (right margin!)
        // Row 1: "nextline"
        append(view.mEmulator, "ab界cd  界nextline");
        startSelectionAt(view, 0, 0);
        TextSelectionCursorController controller = view.getTextSelectionCursorController();
        TextSelectionHandleView startHandle = ReflectionHelpers.getField(controller, "mStartHandle");
        TextSelectionHandleView endHandle = ReflectionHelpers.getField(controller, "mEndHandle");
        int row0Y = view.getPointY(0) + view.mRenderer.getFontLineSpacing() / 2;
        int row1Y = view.getPointY(1) + view.mRenderer.getFontLineSpacing() / 2;

        // 1. End handle dragged onto lead half (col 2) of '界' (cols 2..3) snaps to trail col 3.
        ReflectionHelpers.setField(controller, "mSelY1", 0);
        ReflectionHelpers.setField(controller, "mSelY2", 0);
        ReflectionHelpers.setField(controller, "mSelX1", 0);
        ReflectionHelpers.setField(controller, "mSelX2", 1);
        controller.updatePosition(endHandle, colCenterX(2), row0Y);
        assertArrayEquals(new int[]{0, 0, 0, 3}, selectors(controller));
        assertEquals("ab界", controller.getSelectedText());

        // 2. Start handle dragged onto trail half (col 3) when mSelX2=5 snaps forward to col 4.
        ReflectionHelpers.setField(controller, "mSelX1", 0);
        ReflectionHelpers.setField(controller, "mSelX2", 5);
        controller.updatePosition(startHandle, colCenterX(3), row0Y);
        assertArrayEquals(new int[]{0, 0, 4, 5}, selectors(controller));
        assertEquals("cd", controller.getSelectedText());

        // 3. Start handle dragged onto trail half (col 3) colliding with mSelX2=3 snaps left to lead col 2.
        ReflectionHelpers.setField(controller, "mSelX1", 0);
        ReflectionHelpers.setField(controller, "mSelX2", 3);
        controller.updatePosition(startHandle, colCenterX(3), row0Y);
        assertArrayEquals(new int[]{0, 0, 2, 3}, selectors(controller));
        assertEquals("界", controller.getSelectedText());

        // 4. Start handle dragged onto trail half at right margin (col 9, last col) snaps left to lead col 8.
        ReflectionHelpers.setField(controller, "mSelY1", 0);
        ReflectionHelpers.setField(controller, "mSelY2", 1);
        ReflectionHelpers.setField(controller, "mSelX1", 0);
        ReflectionHelpers.setField(controller, "mSelX2", 3);
        controller.updatePosition(startHandle, colCenterX(9), row0Y);
        assertArrayEquals(new int[]{0, 1, 8, 3}, selectors(controller));

        // 5. End handle dragged left past mSelX1=2 (lead of '界') still snaps to trail col 3 (whole wide glyph).
        ReflectionHelpers.setField(controller, "mSelY1", 0);
        ReflectionHelpers.setField(controller, "mSelY2", 0);
        ReflectionHelpers.setField(controller, "mSelX1", 2);
        ReflectionHelpers.setField(controller, "mSelX2", 5);
        controller.updatePosition(endHandle, colCenterX(0), row0Y);
        assertArrayEquals(new int[]{0, 0, 2, 3}, selectors(controller));
        assertEquals("界", controller.getSelectedText());
    }

    private int colCenterX(int col) {
        return Math.round((col + 0.5f) * view.mRenderer.getFontWidth());
    }

    // S14-5: updatePosition guards !isActive()/null emulator; handle onTouchEvent guards !isActive() and MOVE when !mIsDragging.
    @Test
    public void inactiveControllerAndNonDraggingHandleIgnoreStaleUpdatesAndMoves() {
        append(view.mEmulator, "alpha beta");
        startSelectionAt(view, 1, 0);
        TextSelectionCursorController controller = view.getTextSelectionCursorController();
        TextSelectionHandleView startHandle = ReflectionHelpers.getField(controller, "mStartHandle");

        // Orphan ACTION_MOVE while active but NOT dragging must not mutate selection.
        int[] initial = selectors(controller);
        assertFalse(startHandle.isDragging());
        long now = SystemClock.uptimeMillis();
        MotionEvent orphanMove = singlePointerEvent(now, MotionEvent.ACTION_MOVE, 0, 350f, 350f);
        startHandle.onTouchEvent(orphanMove);
        orphanMove.recycle();
        assertArrayEquals(initial, selectors(controller));

        // Null emulator guard in updatePosition while active.
        TerminalEmulator saved = view.mEmulator;
        view.mEmulator = null;
        controller.updatePosition(startHandle, 50, 50);
        assertArrayEquals(initial, selectors(controller));
        view.mEmulator = saved;

        // After stopping selection, updatePosition and handle touch events must be ignored.
        view.stopTextSelectionMode();
        assertFalse(controller.isActive());
        controller.updatePosition(startHandle, 50, 50);
        assertArrayEquals(new int[]{-1, -1, -1, -1}, selectors(controller));

        MotionEvent staleDown = singlePointerEvent(now, MotionEvent.ACTION_DOWN, 0, 50f, 50f);
        assertFalse(startHandle.onTouchEvent(staleDown));
        staleDown.recycle();
        assertFalse(startHandle.isDragging());

        MotionEvent staleMove = singlePointerEvent(now, MotionEvent.ACTION_MOVE, 0, 100f, 100f);
        assertFalse(startHandle.onTouchEvent(staleMove));
        staleMove.recycle();
        assertArrayEquals(new int[]{-1, -1, -1, -1}, selectors(controller));
    }

    // S14-6: Prevent mSelY1 > mSelY2 inversion on eviction, CSI 3 J, and alt-screen switch.
    @Test
    public void evictionClearScrollbackAndAltScreenStopSelectionWithoutInvertingRows() {
        view.mEmulator = newEmulator(20, 5, 20);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 15; i++) sb.append("line").append(i).append("\r\n");
        append(view.mEmulator, sb.toString());
        int history = view.mEmulator.getScreen().getActiveTranscriptRows();
        assertTrue(history >= 5);

        // Case 1: decrementYTextSelectionCursors pushes selection before oldest -> stops selection.
        view.setTopRow(-history);
        startSelectionAt(view, 1, -history);
        assertTrue(view.isSelectingText());
        TextSelectionCursorController controller = view.getTextSelectionCursorController();
        controller.decrementYTextSelectionCursors(1);
        assertFalse(view.isSelectingText());

        // Case 2: CSI 3 J clears scrollback while selection is in scrollback -> updatePosition stops instead of inverting.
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

        // Case 3: Alt-screen switch drops transcript to 0 -> updatePosition stops instead of inverting.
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

    // S14-7: Dragging horizontally on top visible row does not trigger runaway upward auto-scroll.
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

        // Drag horizontally along top visible row (y >= 0).
        for (int col = 2; col < 10; col++) {
            controller.updatePosition(endHandle, colCenterX(col), topRowMidY);
        }
        assertEquals("Horizontal drag on top visible row must not auto-scroll up", 0, view.getTopRow());

        // Dragging strictly above viewport (y < 0) scrolls up by 1.
        controller.updatePosition(endHandle, colCenterX(5), -5);
        assertEquals(-1, view.getTopRow());

        // Dragging below viewport scrolls back down by 1.
        int belowBottomY = view.mEmulator.mRows * view.mRenderer.getFontLineSpacing() + view.mRenderer.getFontLineSpacing();
        controller.updatePosition(endHandle, colCenterX(5), belowBottomY);
        assertEquals(0, view.getTopRow());
    }

    // S14-8: show() guards detached / tokenless TerminalView against BadTokenException.
    @Test
    public void showOnDetachedOrTokenlessViewDoesNotThrowOrActivate() {
        TerminalView detached = createTerminalView(activityController.get());
        detached.layout(0, 0, 400, 400);
        assertFalse(detached.isAttachedToWindow());
        assertNull(detached.getWindowToken());

        append(detached.mEmulator, "hello world");
        long now = SystemClock.uptimeMillis();
        MotionEvent press = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 20f, 10f, 0);
        try {
            TextSelectionCursorController controller = detached.getTextSelectionCursorController();
            controller.show(press);
            assertFalse(controller.isActive());

            TextSelectionHandleView startHandle = ReflectionHelpers.getField(controller, "mStartHandle");
            ReflectionHelpers.setField(startHandle, "mIsDragging", true);
            startHandle.show();
            assertFalse(startHandle.isShowing());
        } finally {
            press.recycle();
        }
    }

    // S14-10: Active pointer tracking and smooth ACTION_POINTER_UP handoff prevent jumps.
    @Test
    public void multiTouchPointerHandoffTracksActivePointerWithoutJumping() {
        append(view.mEmulator, "alpha beta gamma delta epsilon");
        startSelectionAt(view, 1, 0); // "alpha" -> cols 0..4
        TextSelectionCursorController controller = view.getTextSelectionCursorController();
        TextSelectionHandleView endHandle = ReflectionHelpers.getField(controller, "mEndHandle");
        assertTrue(endHandle.isShowing());

        int startPointX = ReflectionHelpers.getField(endHandle, "mPointX");
        int startPointY = ReflectionHelpers.getField(endHandle, "mPointY");
        long downTime = SystemClock.uptimeMillis();

        // Pointer 0 presses handle.
        float p0X = startPointX + 10f;
        float p0Y = startPointY + 10f;
        MotionEvent down = singlePointerEvent(downTime, MotionEvent.ACTION_DOWN, 0, p0X, p0Y);
        endHandle.onTouchEvent(down);
        down.recycle();

        // Pointer 0 drags across multiple columns (+5 * fontWidth) without rendering, while pointer 1 is far away (+200px).
        float fontWidth = view.mRenderer.getFontWidth();
        float p0DraggedX = p0X + 5f * fontWidth;
        float p1X = p0X + 200f;
        float p1Y = p0Y;
        MotionEvent moveWithTwo = twoPointerEvent(downTime, MotionEvent.ACTION_MOVE,
            0, p0DraggedX, p0Y,
            1, p1X, p1Y);
        endHandle.onTouchEvent(moveWithTwo);
        moveWithTwo.recycle();

        int colBeforeHandoff = selectors(controller)[3];
        assertTrue("Expected multi-column drag before handoff, got " + colBeforeHandoff,
            colBeforeHandoff >= 8);

        // Pointer 0 lifts (ACTION_POINTER_UP at index 0) BEFORE controller.render() updates mPointX/mPointY.
        MotionEvent pointerUp = twoPointerEvent(downTime,
            MotionEvent.ACTION_POINTER_UP | (0 << MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            0, p0DraggedX, p0Y,
            1, p1X, p1Y);
        endHandle.onTouchEvent(pointerUp);
        pointerUp.recycle();

        // A stationary replacement pointer must preserve the exact unsnapped drag position (0-column jump).
        MotionEvent stationaryMove = singlePointerEvent(downTime, MotionEvent.ACTION_MOVE, 1, p1X, p1Y);
        endHandle.onTouchEvent(stationaryMove);
        stationaryMove.recycle();
        assertEquals("Stationary replacement pointer must preserve selection column without snapping back",
            colBeforeHandoff, selectors(controller)[3]);

        // Moving replacement pointer at non-zero pointer index continues dragging smoothly.
        MotionEvent indexedMove = twoPointerEvent(downTime, MotionEvent.ACTION_MOVE,
            2, p1X - 150f, p1Y,
            1, p1X + 2f * fontWidth, p1Y);
        endHandle.onTouchEvent(indexedMove);
        indexedMove.recycle();
        assertEquals(colBeforeHandoff + 2, selectors(controller)[3]);

        // hide() resets active pointer id.
        endHandle.hide();
        assertEquals(MotionEvent.INVALID_POINTER_ID, (int) ReflectionHelpers.getField(endHandle, "mActivePointerId"));
    }

    // S14-11: ACTION_UP and ACTION_CANCEL invalidate TerminalView so off-bounds handles hide immediately.
    @Test
    public void releaseAndCancelInvalidateTerminalViewSoOffBoundsHandleHides() {
        int[] actions = {MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL};
        for (int endAction : actions) {
            append(view.mEmulator, "alpha beta");
            startSelectionAt(view, 1, 0);
            TextSelectionCursorController controller = view.getTextSelectionCursorController();
            TextSelectionHandleView endHandle = ReflectionHelpers.getField(controller, "mEndHandle");
            assertTrue(endHandle.isShowing());

            long downTime = SystemClock.uptimeMillis();
            MotionEvent down = singlePointerEvent(downTime, MotionEvent.ACTION_DOWN, 0, 50f, 30f);
            endHandle.onTouchEvent(down);
            down.recycle();
            assertTrue(endHandle.isDragging());

            // Move selection row off the bottom of the view while dragging: handle stays visible during drag.
            ReflectionHelpers.setField(controller, "mSelY2", 100);
            controller.render();
            assertTrue("Dragging handle stays shown even off-bounds", endHandle.isShowing());

            RecordingView.invalidateTarget = view;
            RecordingView.invalidateCount = 0;
            MotionEvent end = singlePointerEvent(downTime, endAction, 0, 50f, 30f);
            endHandle.onTouchEvent(end);
            end.recycle();

            assertFalse(endHandle.isDragging());
            assertTrue("TerminalView.invalidate() must be called on action " + endAction,
                RecordingView.invalidateCount > 0);

            // Rendering after invalidation hides the off-bounds handle.
            controller.render();
            assertFalse("Off-bounds handle must hide after release/cancel", endHandle.isShowing());
            view.stopTextSelectionMode();
        }
    }

    // R21-6: DEC 2026 synchronized output reads scrollback rows from live buffer while preserving presented visible rows.
    @Test
    public void scrollbackSelectionReadsLiveTranscriptDuringDec2026WhilePreservingPresentedVisibleRows() {
        view.mEmulator = newEmulator(20, 5, 50);
        append(view.mEmulator, "hist0\r\nhist1\r\nvis0\r\nvis1\r\nvis2\r\nvis3\r\nvis4");
        assertTrue(view.mEmulator.getScreen().getActiveTranscriptRows() >= 2);

        TextSelectionCursorController controller = view.getTextSelectionCursorController();
        // Start synchronized output and mutate visible rows in the live buffer.
        append(view.mEmulator, "\033[?2026h\033[HMODIFIED");
        assertTrue(view.mEmulator.isSynchronizedOutputActive());
        assertEquals(0, view.mEmulator.getRendererState().getScreen().getActiveTranscriptRows());

        // Case 1: Pure scrollback selection (-2..-1) reads from live scrollback instead of returning "".
        ReflectionHelpers.setField(controller, "mSelY1", -2);
        ReflectionHelpers.setField(controller, "mSelY2", -1);
        ReflectionHelpers.setField(controller, "mSelX1", 0);
        ReflectionHelpers.setField(controller, "mSelX2", 4);
        assertEquals("hist0\nhist1", controller.getSelectedText());

        // Case 2: Selection spanning scrollback (-1) into visible row (0) joins live scrollback with presented visible row.
        ReflectionHelpers.setField(controller, "mSelY1", -1);
        ReflectionHelpers.setField(controller, "mSelY2", 0);
        ReflectionHelpers.setField(controller, "mSelX1", 0);
        ReflectionHelpers.setField(controller, "mSelX2", 3);
        assertEquals("hist1\nvis0", controller.getSelectedText());

        // Case 3: Pure visible selection (0..0) stays on presented snapshot (never exposes "MODIFIED").
        ReflectionHelpers.setField(controller, "mSelY1", 0);
        ReflectionHelpers.setField(controller, "mSelY2", 0);
        ReflectionHelpers.setField(controller, "mSelX1", 0);
        ReflectionHelpers.setField(controller, "mSelX2", 3);
        assertEquals("vis0", controller.getSelectedText());

        // Case 4: TerminalSelectionSnapshot.rawFallbackText matches for scrollback and spanning selections.
        TerminalSelectionSnapshot pureScrollback = ReflectionHelpers.callConstructor(
            TerminalSelectionSnapshot.class,
            ReflectionHelpers.ClassParameter.from(TerminalSelectionSnapshot.Action.class, TerminalSelectionSnapshot.Action.COPY),
            ReflectionHelpers.ClassParameter.from(com.termux.terminal.TerminalSession.class, null),
            ReflectionHelpers.ClassParameter.from(com.termux.terminal.TerminalRendererState.class, view.mEmulator.getRendererState()),
            ReflectionHelpers.ClassParameter.from(com.termux.terminal.TerminalBuffer.class, view.mEmulator.getScreen()),
            ReflectionHelpers.ClassParameter.from(int.class, view.getPresentedTopRow()),
            ReflectionHelpers.ClassParameter.from(boolean.class, false),
            ReflectionHelpers.ClassParameter.from(int.class, 0),
            ReflectionHelpers.ClassParameter.from(int.class, -2),
            ReflectionHelpers.ClassParameter.from(int.class, 4),
            ReflectionHelpers.ClassParameter.from(int.class, -1));
        assertEquals("hist0\nhist1", pureScrollback.rawFallbackText);

        TerminalSelectionSnapshot spanning = ReflectionHelpers.callConstructor(
            TerminalSelectionSnapshot.class,
            ReflectionHelpers.ClassParameter.from(TerminalSelectionSnapshot.Action.class, TerminalSelectionSnapshot.Action.COPY),
            ReflectionHelpers.ClassParameter.from(com.termux.terminal.TerminalSession.class, null),
            ReflectionHelpers.ClassParameter.from(com.termux.terminal.TerminalRendererState.class, view.mEmulator.getRendererState()),
            ReflectionHelpers.ClassParameter.from(com.termux.terminal.TerminalBuffer.class, view.mEmulator.getScreen()),
            ReflectionHelpers.ClassParameter.from(int.class, view.getPresentedTopRow()),
            ReflectionHelpers.ClassParameter.from(boolean.class, false),
            ReflectionHelpers.ClassParameter.from(int.class, 0),
            ReflectionHelpers.ClassParameter.from(int.class, -1),
            ReflectionHelpers.ClassParameter.from(int.class, 3),
            ReflectionHelpers.ClassParameter.from(int.class, 0));
        assertEquals("hist1\nvis0", spanning.rawFallbackText);

        // Case 5: Wrapped line crossing row -1 into row 0 joins without inserting an extra newline.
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

    // S14-12: checkChangedOrientation uses uptimeMillis() and ACTION_UP forces a final orientation check.
    @Test
    public void orientationThrottleUsesUptimeMillisAndFinalCheckRunsOnActionUp() {
        append(view.mEmulator, "0123456789abcdefghij0123456789");
        startSelectionAt(view, 15, 0);
        TextSelectionCursorController controller = view.getTextSelectionCursorController();
        TextSelectionHandleView startHandle = ReflectionHelpers.getField(controller, "mStartHandle");

        // Place start handle in middle -> LEFT.
        startHandle.positionAtCursor(15, 0, true);
        assertEquals(TextSelectionHandleView.LEFT, (int) ReflectionHelpers.getField(startHandle, "mOrientation"));

        long downTime = SystemClock.uptimeMillis();
        MotionEvent down = singlePointerEvent(downTime, MotionEvent.ACTION_DOWN, 0, 150f, 30f);
        startHandle.onTouchEvent(down);
        down.recycle();

        // Part A: Advancing uptimeMillis by 60ms (without advancing thread CPU time) must lift the 50ms throttle.
        ShadowSystemClock.advanceBy(Duration.ofMillis(60));
        startHandle.positionAtCursor(0, 0, false);
        assertEquals("Orientation must update after 60ms uptimeMillis elapsed",
            TextSelectionHandleView.RIGHT, (int) ReflectionHelpers.getField(startHandle, "mOrientation"));

        // Move back to middle after another 60ms -> restores LEFT.
        ShadowSystemClock.advanceBy(Duration.ofMillis(60));
        startHandle.positionAtCursor(15, 0, false);
        assertEquals(TextSelectionHandleView.LEFT, (int) ReflectionHelpers.getField(startHandle, "mOrientation"));

        // Part B: Fast drag to left edge within 10ms (< 50ms throttle) followed immediately by ACTION_UP.
        ShadowSystemClock.advanceBy(Duration.ofMillis(10));
        ReflectionHelpers.setField(controller, "mSelX1", 0);
        controller.render();
        // Still throttled during drag (< 50ms).
        assertEquals(TextSelectionHandleView.LEFT, (int) ReflectionHelpers.getField(startHandle, "mOrientation"));

        // Release finger -> final forced orientation check must flip handle to RIGHT instead of locking LEFT!
        MotionEvent up = singlePointerEvent(downTime, MotionEvent.ACTION_UP, 0, 0f, 30f);
        startHandle.onTouchEvent(up);
        up.recycle();
        controller.render();
        assertEquals("Fast edge drag must not stay locked in wrong orientation after ACTION_UP",
            TextSelectionHandleView.RIGHT, (int) ReflectionHelpers.getField(startHandle, "mOrientation"));
    }
}
