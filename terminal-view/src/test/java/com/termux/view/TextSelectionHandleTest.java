package com.termux.view;

import android.app.Activity;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.widget.LinearLayout;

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
import org.robolectric.shadows.ShadowSystemClock;
import org.robolectric.util.ReflectionHelpers;

import java.lang.reflect.Proxy;
import java.time.Duration;

import static com.termux.view.TerminalViewTestSupport.NoPty;
import static com.termux.view.TerminalViewTestSupport.append;
import static com.termux.view.TerminalViewTestSupport.createSelectionView;
import static com.termux.view.TerminalViewTestSupport.dispatchTouch;
import static com.termux.view.TerminalViewTestSupport.mountTerminalView;
import static com.termux.view.TerminalViewTestSupport.newEmulator;
import static com.termux.view.TerminalViewTestSupport.selectors;
import static com.termux.view.TerminalViewTestSupport.singlePointerEvent;
import static com.termux.view.TerminalViewTestSupport.startSelectionAt;
import static com.termux.view.TerminalViewTestSupport.twoPointerEvent;
import static org.junit.Assert.*;
import static org.robolectric.util.ReflectionHelpers.ClassParameter.from;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, qualifiers = "w1000dp-h1000dp", shadows = {NoPty.class})
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class TextSelectionHandleTest {

    private ActivityController<Activity> activityController;
    private TerminalView view;

    @Before
    public void setUp() {
        activityController = Robolectric.buildActivity(Activity.class).setup();
        view = mountTerminalView(activityController.get(), 400, 400, selectedClient()).view();
        view.mEmulator = newEmulator(40, 12, 100);
        view.layout(0, 0, 400, 400);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    @After
    public void tearDown() {
        activityController.close();
    }

    private static TerminalViewClient selectedClient() {
        return (TerminalViewClient) Proxy.newProxyInstance(
            TerminalViewClient.class.getClassLoader(), new Class<?>[]{TerminalViewClient.class},
            (proxy, method, args) -> method.getName().equals("isTerminalViewSelected"));
    }

    @Test
    public void splitPaneRightOffsetHandleOrientationUsesWindowCoordinates() {
        Activity activity = activityController.get();
        LinearLayout split = new LinearLayout(activity);
        split.setOrientation(LinearLayout.HORIZONTAL);

        View paneA = new View(activity);
        TerminalView paneB = createSelectionView(activity, selectedClient());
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

        assertEquals(TextSelectionHandleView.LEFT, (int) ReflectionHelpers.getField(startHandle, "mOrientation"));
        assertEquals(TextSelectionHandleView.RIGHT, (int) ReflectionHelpers.getField(endHandle, "mOrientation"));

        startHandle.positionAtCursor(0, 0, true);
        assertEquals(TextSelectionHandleView.RIGHT, (int) ReflectionHelpers.getField(startHandle, "mOrientation"));

        ReflectionHelpers.callInstanceMethod(endHandle, "moveTo",
            from(int.class, paneB.getWidth()), from(int.class, paneB.getPointY(1)), from(boolean.class, true));
        assertEquals(TextSelectionHandleView.LEFT, (int) ReflectionHelpers.getField(endHandle, "mOrientation"));

        startHandle.positionAtCursor(20, 0, true);
        assertEquals(TextSelectionHandleView.LEFT, (int) ReflectionHelpers.getField(startHandle, "mOrientation"));
    }

    @Test
    public void orientationFlipDuringDragKeepsTipAnchoredAndDoesNotTeleport() {
        append(view.mEmulator, "0123456789abcdefghij0123456789");
        startSelectionAt(view, 15, 0);
        TextSelectionCursorController controller = view.getTextSelectionCursorController();
        TextSelectionHandleView startHandle = ReflectionHelpers.getField(controller, "mStartHandle");

        startHandle.positionAtCursor(15, 0, true);
        assertTrue(startHandle.isShowing());
        assertEquals(TextSelectionHandleView.LEFT, (int) ReflectionHelpers.getField(startHandle, "mOrientation"));
        float leftHotspot = ReflectionHelpers.getField(startHandle, "mHotspotX");

        int initialPointX = ReflectionHelpers.getField(startHandle, "mPointX");
        long downTime = SystemClock.uptimeMillis();
        dispatchTouch(startHandle, singlePointerEvent(downTime, downTime, MotionEvent.ACTION_DOWN, 0, initialPointX + 20f, 30f));
        assertTrue(startHandle.isDragging());
        float offsetBeforeFlip = ReflectionHelpers.getField(startHandle, "mTouchToWindowOffsetX");

        ShadowSystemClock.advanceBy(Duration.ofMillis(100));
        ReflectionHelpers.callInstanceMethod(startHandle, "moveTo",
            from(int.class, 0), from(int.class, view.getPointY(1)), from(boolean.class, false));

        assertEquals(TextSelectionHandleView.RIGHT, (int) ReflectionHelpers.getField(startHandle, "mOrientation"));
        float rightHotspot = ReflectionHelpers.getField(startHandle, "mHotspotX");
        assertNotEquals(leftHotspot, rightHotspot, 0.01f);

        int pointXAfterFlip = ReflectionHelpers.getField(startHandle, "mPointX");
        assertEquals((int) (0 - rightHotspot), pointXAfterFlip);

        float offsetAfterFlip = ReflectionHelpers.getField(startHandle, "mTouchToWindowOffsetX");
        assertEquals(offsetBeforeFlip + (rightHotspot - leftHotspot), offsetAfterFlip, 0.01f);
    }

    @Test
    public void showOnDetachedOrTokenlessViewDoesNotThrowOrActivate() {
        TerminalView detached = createSelectionView(activityController.get(), selectedClient());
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

        float p0X = startPointX + 10f;
        float p0Y = startPointY + 10f;
        dispatchTouch(endHandle, singlePointerEvent(downTime, downTime, MotionEvent.ACTION_DOWN, 0, p0X, p0Y));

        float fontWidth = view.mRenderer.getFontWidth();
        float p0DraggedX = p0X + 5f * fontWidth;
        float p1X = p0X + 200f;
        dispatchTouch(endHandle, twoPointerEvent(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE,
            0, p0DraggedX, p0Y, 1, p1X, p0Y));

        int colBeforeHandoff = selectors(controller)[3];
        assertTrue("Expected multi-column drag before handoff, got " + colBeforeHandoff, colBeforeHandoff >= 8);

        // Pointer 0 lifts before controller.render() updates mPointX/mPointY.
        dispatchTouch(endHandle, twoPointerEvent(downTime, SystemClock.uptimeMillis(),
            MotionEvent.ACTION_POINTER_UP | (0 << MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            0, p0DraggedX, p0Y, 1, p1X, p0Y));

        // Stationary replacement pointer must preserve the exact unsnapped drag position.
        dispatchTouch(endHandle, singlePointerEvent(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, 1, p1X, p0Y));
        assertEquals("Stationary replacement pointer must preserve selection column without snapping back",
            colBeforeHandoff, selectors(controller)[3]);

        // Moving replacement pointer at non-zero pointer index continues dragging smoothly.
        dispatchTouch(endHandle, twoPointerEvent(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE,
            2, p1X - 150f, p0Y, 1, p1X + 2f * fontWidth, p0Y));
        assertEquals(colBeforeHandoff + 2, selectors(controller)[3]);

        endHandle.hide();
        assertEquals(MotionEvent.INVALID_POINTER_ID, (int) ReflectionHelpers.getField(endHandle, "mActivePointerId"));
    }

    @Test
    public void releaseAndCancelInvalidateTerminalViewSoOffBoundsHandleHides() {
        for (int endAction : new int[]{MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL}) {
            view.mEmulator = newEmulator(40, 12, 100);
            append(view.mEmulator, "alpha beta");
            startSelectionAt(view, 1, 0);
            TextSelectionCursorController controller = view.getTextSelectionCursorController();
            TextSelectionHandleView endHandle = ReflectionHelpers.getField(controller, "mEndHandle");
            assertTrue(endHandle.isShowing());

            long downTime = SystemClock.uptimeMillis();
            dispatchTouch(endHandle, singlePointerEvent(downTime, downTime, MotionEvent.ACTION_DOWN, 0, 50f, 30f));
            assertTrue(endHandle.isDragging());

            ReflectionHelpers.setField(controller, "mSelY2", 100);
            controller.render();
            assertTrue("Dragging handle stays shown even off-bounds", endHandle.isShowing());

            Shadows.shadowOf(view).clearWasInvalidated();
            dispatchTouch(endHandle, singlePointerEvent(downTime, SystemClock.uptimeMillis(), endAction, 0, 50f, 30f));

            assertFalse(endHandle.isDragging());
            assertTrue("TerminalView.invalidate() must be called on action " + endAction,
                Shadows.shadowOf(view).wasInvalidated());

            controller.render();
            assertFalse("Off-bounds handle must hide after release/cancel", endHandle.isShowing());
            view.stopTextSelectionMode();
        }
    }

    @Test
    public void orientationThrottleUsesUptimeMillisAndFinalCheckRunsOnActionUp() {
        append(view.mEmulator, "0123456789abcdefghij0123456789");
        startSelectionAt(view, 15, 0);
        TextSelectionCursorController controller = view.getTextSelectionCursorController();
        TextSelectionHandleView startHandle = ReflectionHelpers.getField(controller, "mStartHandle");

        startHandle.positionAtCursor(15, 0, true);
        assertEquals(TextSelectionHandleView.LEFT, (int) ReflectionHelpers.getField(startHandle, "mOrientation"));

        long downTime = SystemClock.uptimeMillis();
        dispatchTouch(startHandle, singlePointerEvent(downTime, downTime, MotionEvent.ACTION_DOWN, 0, 150f, 30f));

        // Advancing uptimeMillis by 60ms lifts the 50ms throttle.
        ShadowSystemClock.advanceBy(Duration.ofMillis(60));
        startHandle.positionAtCursor(0, 0, false);
        assertEquals("Orientation must update after 60ms uptimeMillis elapsed",
            TextSelectionHandleView.RIGHT, (int) ReflectionHelpers.getField(startHandle, "mOrientation"));

        ShadowSystemClock.advanceBy(Duration.ofMillis(60));
        startHandle.positionAtCursor(15, 0, false);
        assertEquals(TextSelectionHandleView.LEFT, (int) ReflectionHelpers.getField(startHandle, "mOrientation"));

        // Fast edge drag within 10ms (< 50ms throttle) followed immediately by ACTION_UP must flip orientation.
        ShadowSystemClock.advanceBy(Duration.ofMillis(10));
        ReflectionHelpers.setField(controller, "mSelX1", 0);
        controller.render();
        assertEquals(TextSelectionHandleView.LEFT, (int) ReflectionHelpers.getField(startHandle, "mOrientation"));

        dispatchTouch(startHandle, singlePointerEvent(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, 0, 0f, 30f));
        controller.render();
        assertEquals("Fast edge drag must not stay locked in wrong orientation after ACTION_UP",
            TextSelectionHandleView.RIGHT, (int) ReflectionHelpers.getField(startHandle, "mOrientation"));
    }
}
