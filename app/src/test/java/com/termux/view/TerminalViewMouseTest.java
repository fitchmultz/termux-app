package com.termux.view;

import android.app.Activity;
import android.app.Application;
import android.os.Looper;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.accessibility.AccessibilityManager;

import com.termux.shared.termux.terminal.TermuxTerminalSessionClientBase;
import com.termux.shared.termux.terminal.TermuxTerminalViewClientBase;
import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalOutput;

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
import org.robolectric.annotation.LooperMode;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowSystemClock;
import org.robolectric.util.ReflectionHelpers;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
public class TerminalViewMouseTest {
    @Implements(value = TerminalBuffer.class, isInAndroidSdk = false)
    public static class CountingBuffer {
        @RealObject private TerminalBuffer buffer;
        int selections, historyReads;

        @Implementation protected String getSelectedText(int x1, int y1, int x2, int y2) {
            selections++;
            return buffer.getSelectedText(x1, y1, x2, y2, true);
        }

        @Implementation protected int getActiveTranscriptRows() {
            historyReads++;
            return Shadow.directlyOn(buffer, TerminalBuffer.class, "getActiveTranscriptRows");
        }
    }

    private final RecordingOutput output = new RecordingOutput();
    private TerminalView view;
    private ActivityController<Activity> activity;

    @Before
    public void setUp() {
        activity = Robolectric.buildActivity(Activity.class).setup().visible();
        view = new TerminalView(activity.get(), null);
        view.setTerminalViewClient(new TermuxTerminalViewClientBase());
        view.setTextSize(16);
        assertTrue("Gesture coordinates require real font width", view.mRenderer.mFontWidth > 0);
        assertTrue("Gesture coordinates require real line spacing", view.mRenderer.mFontLineSpacing > 0);
        view.mEmulator = new TerminalEmulator(output, 80, 24, 8, 16, null,
            new TermuxTerminalSessionClientBase());
        view.mGestureRecognizer.mListener.onDown(0, 0);
        activity.get().setContentView(view);
    }

    @After
    public void tearDown() {
        view.mScroller.abortAnimation();
        activity.pause().stop().destroy();
    }

    private void input(String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        view.mEmulator.append(bytes, bytes.length);
    }

    private MotionEvent event(long down, int action, float column, float row, int source) {
        MotionEvent event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
            column * view.mRenderer.mFontWidth,
            view.mRenderer.mFontLineSpacingAndAscent + row * view.mRenderer.mFontLineSpacing, 0);
        event.setSource(source);
        return event;
    }

    private void scroll(float columns, float rows) {
        MotionEvent event = event(1, MotionEvent.ACTION_MOVE, 2.5f, 3.5f, InputDevice.SOURCE_TOUCHSCREEN);
        view.mGestureRecognizer.mListener.onScroll(event,
            columns * view.mRenderer.mFontWidth, rows * view.mRenderer.mFontLineSpacing);
        event.recycle();
    }

    @Test
    public void horizontalFractionalMotionUsesRightWheelAndLocksAxis() {
        input("\033[?1000h\033[?1006h");
        scroll(0.4f, 0);
        assertEquals("", output.text());
        scroll(0.7f, 0);
        assertEquals("\033[<67;3;4M", output.text());
        scroll(1, 4);
        assertEquals("\033[<67;3;4M\033[<67;3;4M", output.text());
    }

    @Test
    public void negativeMotionUsesLeftWheelThroughLegacyEncoder() {
        input("\033[?1002h");
        scroll(-2.25f, 0);
        assertEquals("\033[Mb#$\033[Mb#$", output.text());
    }

    @Test
    public void verticalGestureKeepsUpWheelOriginAndAxis() {
        input("\033[?1000h\033[?1006h");
        scroll(0, -1);
        MotionEvent event = event(1, MotionEvent.ACTION_MOVE, 9.5f, 8.5f, InputDevice.SOURCE_TOUCHSCREEN);
        view.mGestureRecognizer.mListener.onScroll(event, 100, -view.mRenderer.mFontLineSpacing);
        event.recycle();
        assertEquals("\033[<64;3;4M\033[<64;3;4M", output.text());
    }

    @Test
    public void trackingOffDoesNotSendHorizontalWheel() {
        scroll(4, 0);
        assertEquals("", output.text());
        assertEquals(0, view.getTopRow());
    }

    @Test
    public void mouseDragStillSendsMotionRatherThanWheelIn1002And1003() {
        input("\033[?1002h\033[?1006h");
        MotionEvent event = event(1, MotionEvent.ACTION_MOVE, 2.5f, 3.5f, InputDevice.SOURCE_MOUSE);
        view.mGestureRecognizer.mListener.onScroll(event, 100, 0);
        event.recycle();
        assertEquals("\033[<32;3;4M", output.text());

        input("\033[?1003h");
        MotionEvent second = event(2, MotionEvent.ACTION_MOVE, 4.5f, 5.5f, InputDevice.SOURCE_MOUSE);
        view.mGestureRecognizer.mListener.onScroll(second, 100, 0);
        second.recycle();
        assertEquals("\033[<32;3;4M\033[<32;5;6M", output.text());
    }

    @Test
    public void horizontalGestureDoesNotStartVerticalFling() {
        input("\033[?1000h\033[?1006h");
        scroll(2, 0);
        MotionEvent event = event(1, MotionEvent.ACTION_UP, 2.5f, 3.5f, InputDevice.SOURCE_TOUCHSCREEN);
        view.mGestureRecognizer.mListener.onFling(event, -1000, 2000);
        event.recycle();
        assertTrue(view.mScroller.isFinished());
        assertEquals("\033[<67;3;4M\033[<67;3;4M", output.text());
    }

    private void assertTrackedVerticalReleaseStops(int mode) {
        input("\033[?" + mode + "h\033[?1006h");
        scroll(0, 2);
        String actualRows = "\033[<65;3;4M\033[<65;3;4M";
        assertEquals(actualRows, output.text());
        MotionEvent up = event(1, MotionEvent.ACTION_UP, 2.5f, 3.5f, InputDevice.SOURCE_TOUCHSCREEN);
        view.mGestureRecognizer.mListener.onFling(up, 0, -2000);
        up.recycle();
        assertTrue(view.mScroller.isFinished());
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS);
        assertEquals(actualRows, output.text());
    }

    @Test
    public void tracked1000VerticalReleaseDoesNotAddWheelRows() { assertTrackedVerticalReleaseStops(1000); }

    @Test
    public void tracked1002VerticalReleaseDoesNotAddWheelRows() { assertTrackedVerticalReleaseStops(1002); }

    @Test
    public void tracked1003VerticalReleaseDoesNotAddWheelRows() { assertTrackedVerticalReleaseStops(1003); }

    private void prepareScrollback() {
        for (int i = 0; i < 60; i++) input("row\r\n");
        view.onScreenUpdated();
        assertTrue(view.mEmulator.getScreen().getActiveTranscriptRows() > 0);
    }

    @Test
    @Config(shadows = CountingBuffer.class)
    public void scrollClampsOncePerDelta() {
        prepareScrollback();
        int oldest = -view.mEmulator.getScreen().getActiveTranscriptRows();
        CountingBuffer buffer = Shadow.extract(view.mEmulator.getScreen());
        buffer.historyReads = 0;
        view.doScroll(null, -100);
        assertEquals(oldest, view.getTopRow());
        assertEquals(1, buffer.historyReads);
        view.doScroll(null, 100);
        assertEquals(0, view.getTopRow());
        assertEquals(2, buffer.historyReads);
    }

    private void frame() {
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS);
    }

    @Test
    @Config(shadows = CountingBuffer.class)
    public void accessibilityBuildsOnlyOncePerVisibleFrameAndUsesCompletedOutput() {
        AccessibilityManager manager = activity.get().getSystemService(AccessibilityManager.class);
        Shadows.shadowOf(manager).setEnabled(true);
        CountingBuffer buffer = Shadow.extract(view.mEmulator.getScreen());
        input("first");
        view.onScreenUpdated();
        input(" second");
        view.onScreenUpdated();
        assertEquals(0, buffer.selections);
        frame();
        assertEquals(1, buffer.selections);
        assertEquals("first second", view.getContentDescription().toString().trim());

        view.setVisibility(View.GONE);
        input(" third");
        view.onScreenUpdated();
        view.onScreenUpdated();
        frame();
        assertEquals(1, buffer.selections);
        view.setVisibility(View.VISIBLE);
        frame();
        assertEquals(2, buffer.selections);
        assertEquals("first second third", view.getContentDescription().toString().trim());

        input(" completed");
        view.onScreenUpdated();
        input("\033[?2026h pending");
        frame();
        assertEquals("first second third completed", view.getContentDescription().toString().trim());
        input("\033[?2026l");
        view.onScreenUpdated();
        frame();
        assertTrue(view.getContentDescription().toString().contains("pending"));

        Shadows.shadowOf(manager).setEnabled(false);
        int before = buffer.selections;
        input(" disabled");
        view.onScreenUpdated();
        frame();
        assertEquals(before, buffer.selections);
    }

    @Test
    @Config(shadows = CountingBuffer.class)
    public void accessibilityFollowsScrollAndCatchesUpAfterReattach() {
        Shadows.shadowOf(activity.get().getSystemService(AccessibilityManager.class)).setEnabled(true);
        for (int i = 0; i < 40; i++) input("row " + i + "\r\n");
        view.onScreenUpdated();
        frame();
        assertTrue(view.getContentDescription().toString().startsWith("row 17\n"));
        view.doScroll(null, -10);
        frame();
        assertEquals(24, view.getContentDescription().toString().split("\n").length);
        assertTrue(view.getContentDescription().toString().startsWith("row 7\n"));

        CountingBuffer buffer = Shadow.extract(view.mEmulator.getScreen());
        activity.get().setContentView(new View(activity.get()));
        int before = buffer.selections;
        input("detached");
        view.onScreenUpdated();
        frame();
        assertEquals(before, buffer.selections);
        activity.get().setContentView(view);
        frame();
        assertTrue(view.getContentDescription().toString().endsWith("detached"));
    }

    private void runFlingFrame(int elapsedMillis) {
        // Run exactly one frame without draining the animation to completion.
        Runnable flingFrame = ReflectionHelpers.getField(view, "mFlingFrame");
        view.removeCallbacks(flingFrame);
        ShadowSystemClock.advanceBy(Duration.ofMillis(elapsedMillis));
        flingFrame.run();
    }

    @Test
    public void naturalFlingCompletionAppliesFinalRowAndClearsVelocity() {
        prepareScrollback();
        MotionEvent up = event(1, MotionEvent.ACTION_UP, 2.5f, 3.5f, InputDevice.SOURCE_TOUCHSCREEN);
        view.mGestureRecognizer.mListener.onFling(up, 0, 2000);
        up.recycle();
        runFlingFrame(16);
        assertTrue(view.getFrameContentVelocity() > 0f);
        int destination = view.mScroller.getFinalY();
        assertTrue(view.getTopRow() > destination);
        runFlingFrame(view.mScroller.getDuration());
        assertTrue(view.mScroller.isFinished());
        assertEquals(destination, view.getTopRow());
        assertEquals(0f, view.getFrameContentVelocity(), 0f);
    }

    @Test
    public void touchStopsFlingAndAllowsImmediateRefling() {
        prepareScrollback();
        MotionEvent up = event(1, MotionEvent.ACTION_UP, 2.5f, 3.5f, InputDevice.SOURCE_TOUCHSCREEN);
        view.mGestureRecognizer.mListener.onFling(up, 0, 2000);
        assertFalse(view.mScroller.isFinished());
        runFlingFrame(16);
        assertTrue(view.getTopRow() < 0);
        assertFalse("The first fling must still be moving", view.mScroller.isFinished());
        assertEquals(Math.abs(view.mScroller.getCurrVelocity()) * view.mRenderer.getFontLineSpacing(),
            view.getFrameContentVelocity(), 0.01f);
        MotionEvent down = event(2, MotionEvent.ACTION_DOWN, 2.5f, 3.5f, InputDevice.SOURCE_TOUCHSCREEN);
        view.onTouchEvent(down);
        down.recycle();
        assertTrue(view.mScroller.isFinished());
        assertEquals(0, view.getFrameContentVelocity(), 0);
        view.mGestureRecognizer.mListener.onFling(up, 0, -2000);
        up.recycle();
        assertFalse(view.mScroller.isFinished());
        assertEquals(0, view.mScroller.getFinalY());
    }

    @Test
    public void trackingOffScrollbackStillStartsFling() {
        prepareScrollback();
        MotionEvent up = event(1, MotionEvent.ACTION_UP, 2.5f, 3.5f, InputDevice.SOURCE_TOUCHSCREEN);
        view.mGestureRecognizer.mListener.onFling(up, 0, 2000);
        up.recycle();
        try {
            assertFalse(view.mScroller.isFinished());
        } finally {
            view.mScroller.abortAnimation();
        }
    }

    @Test
    public void enablingTrackingAbortsAnUntrackedFlingWithoutWheelReports() {
        prepareScrollback();
        MotionEvent up = event(1, MotionEvent.ACTION_UP, 2.5f, 3.5f, InputDevice.SOURCE_TOUCHSCREEN);
        view.mGestureRecognizer.mListener.onFling(up, 0, 2000);
        up.recycle();
        input("\033[?1000h\033[?1006h");
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS);
        assertTrue(view.mScroller.isFinished());
        assertEquals("", output.text());
    }

    @Test
    public void nextDownClearsCancelledGestureFractionAndAxis() {
        input("\033[?1000h\033[?1006h");
        scroll(0.8f, 0);
        MotionEvent cancel = event(1, MotionEvent.ACTION_CANCEL, 2.5f, 3.5f, InputDevice.SOURCE_TOUCHSCREEN);
        view.onTouchEvent(cancel);
        cancel.recycle();
        MotionEvent down = event(2, MotionEvent.ACTION_DOWN, 2.5f, 3.5f, InputDevice.SOURCE_TOUCHSCREEN);
        view.onTouchEvent(down);
        down.recycle();
        scroll(0.3f, 0);
        assertEquals("", output.text());
    }

    @Test
    public void actualTouchSwipeDoesNotAlsoProduceVerticalWheelOrLeftTap() {
        input("\033[?1000h\033[?1006h");
        long time = SystemClock.uptimeMillis();
        MotionEvent down = event(time, MotionEvent.ACTION_DOWN, 30.5f, 3.5f, InputDevice.SOURCE_TOUCHSCREEN);
        view.onTouchEvent(down);
        down.recycle();
        MotionEvent move = event(time, MotionEvent.ACTION_MOVE, 10.5f, 3.5f, InputDevice.SOURCE_TOUCHSCREEN);
        view.onTouchEvent(move);
        move.recycle();
        MotionEvent up = event(time, MotionEvent.ACTION_UP, 10.5f, 3.5f, InputDevice.SOURCE_TOUCHSCREEN);
        view.onTouchEvent(up);
        up.recycle();
        assertFalse(output.text().isEmpty());
        assertFalse(output.text().contains("\033[<0;"));
        assertFalse(output.text().contains("\033[<64;"));
        assertFalse(output.text().contains("\033[<65;"));
        assertTrue(output.text().contains("\033[<67;"));
    }

    @Test
    public void cursorYUsesActualFontAscentAcrossFontSizesAndScrollback() {
        prepareScrollback();
        view.setTopRow(-5);
        for (int textSize : new int[]{12, 28, 56}) {
            view.setTextSize(textSize);
            MotionEvent sample = event(1, MotionEvent.ACTION_DOWN, 2.5f, 7.5f, InputDevice.SOURCE_TOUCHSCREEN);
            int expectedRow = view.getColumnAndRow(sample, true)[1];
            assertEquals(2, expectedRow);
            assertEquals(expectedRow, view.getCursorY(sample.getY()));
            sample.recycle();
        }
    }

    private static final class RecordingOutput extends TerminalOutput {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        String text() { return new String(bytes.toByteArray(), StandardCharsets.UTF_8); }
        @Override public void write(byte[] data, int offset, int count) { bytes.write(data, offset, count); }
        @Override public void titleChanged(String oldTitle, String newTitle) { }
        @Override public void onCopyTextToClipboard(String text) { }
        @Override public void onPasteTextFromClipboard() { }
        @Override public void onBell() { }
        @Override public void onColorsChanged() { }
    }
}
