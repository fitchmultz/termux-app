package com.termux.app.terminal;

import android.app.Activity;
import android.os.Bundle;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;
import android.widget.LinearLayout;

import com.termux.shared.termux.terminal.io.TerminalExtraKeys;
import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;

import org.junit.Rule;
import org.junit.Test;
import org.robolectric.Shadows;

import java.nio.charset.StandardCharsets;

import static org.junit.Assert.*;

public class TerminalPaneLayoutTest extends TerminalPaneLayoutFixture {
    @Rule public final TestArtifacts artifacts = new TestArtifacts();

    private static class Keys extends TerminalExtraKeys {
        Keys(TerminalView terminal) { super(terminal); }
        void type(String text) { onTerminalExtraKeyButtonClick(null, text, false, false, false, false); }
    }

    @Test
    public void dividerCoalescesMovesAndFlushesFinalPositionOnUpOrCancel() {
        TerminalPaneLayout panes = layout(activities.build(Activity.class).setup().get());
        panes.showSession(session("Agent"));
        panes.openBeside(session("Tests"));
        TestActivities.size(panes, 900, 1000);
        panes.setSplitOrientation(LinearLayout.HORIZONTAL);
        TestActivities.size(panes, 900, 1000);
        panes.refreshTitles();
        panes.setFraction(0.50001f);
        assertFalse(panes.isLayoutRequested());

        drag(panes, MotionEvent.ACTION_DOWN, 0.5f);
        drag(panes, MotionEvent.ACTION_MOVE, 0.4f);
        drag(panes, MotionEvent.ACTION_MOVE, 0.3f);
        assertEquals(0.5f, panes.getFraction(), 0f);
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(32));
        assertEquals(0.3f, panes.getFraction(), 0.001f);
        drag(panes, MotionEvent.ACTION_MOVE, 0.6f);
        drag(panes, MotionEvent.ACTION_UP, 0.7f);
        assertEquals(0.7f, panes.getFraction(), 0.001f);
        drag(panes, MotionEvent.ACTION_DOWN, 0.7f);
        drag(panes, MotionEvent.ACTION_MOVE, 0.45f);
        drag(panes, MotionEvent.ACTION_CANCEL, 0f);
        assertEquals(0.45f, panes.getFraction(), 0.001f);
    }

    private static void drag(TerminalPaneLayout panes, int action, float fraction) {
        int[] location = new int[2];
        panes.getLocationOnScreen(location);
        MotionEvent event = MotionEvent.obtain(0, 0, action, location[0] + panes.getWidth() * fraction, 0, 0);
        panes.getChildAt(1).dispatchTouchEvent(event);
        event.recycle();
    }

    @Test
    public void touchingFocusedPaneDoesNotRequestLayout() {
        TerminalPaneLayout panes = layout(activities.build(Activity.class).setup().get());
        panes.showSession(session("Agent"));
        panes.openBeside(session("Tests"));
        TestActivities.size(panes, 900, 1000);
        TerminalView active = panes.getActiveTerminal();
        assertTrue(active.hasFocus());
        assertFalse(panes.isLayoutRequested());
        MotionEvent down = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 10, 10, 0);
        active.dispatchTouchEvent(down);
        down.recycle();
        assertFalse(panes.isLayoutRequested());
    }

    @Test
    public void touchFocusRoutesExtraKeysWithoutReattachingOrDuplicatingSessions() {
        Activity activity = activities.build(Activity.class).setup().get();
        TerminalPaneLayout panes = layout(activity);
        TerminalSession a = session("Agent"), b = session("Tests");
        Keys keys = new Keys(panes.getActiveTerminal());
        panes.setOnActiveChanged(keys::setTerminalView);
        panes.showSession(a);
        panes.openBeside(b);
        TestActivities.size(panes, 900, 1000);
        keys.type("b");
        assertEquals("", input(a));
        assertEquals("b", input(b));
        TerminalView first = panes.getTerminals()[0];
        byte[] history = new String(new char[100]).replace("\0", "output line\r\n").getBytes(StandardCharsets.UTF_8);
        a.getEmulator().append(history, history.length);
        first.setTopRow(-2);
        MotionEvent down = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 10, 10, 0);
        first.dispatchTouchEvent(down);
        down.recycle();
        keys.type("a");
        assertSame(first, panes.getActiveTerminal());
        assertEquals("a", input(a));
        assertEquals(-2, first.getTopRow());
        assertEquals("", input(b));
        assertSame(a, first.getCurrentSession());
        assertSame(b, panes.getTerminals()[1].getCurrentSession());
        panes.showSession(b);
        assertSame(b, panes.getActiveTerminal().getCurrentSession());
        assertTrue("Selecting an existing pane must move keyboard focus", panes.getActiveTerminal().hasFocus());
        assertSame(a, first.getCurrentSession());
        panes.setFontSize(panes.getActiveTerminal(), 24);
        assertEquals(16, panes.getFontSize(first));
        assertEquals(24, panes.getFontSize(panes.getActiveTerminal()));
        activity.finish();
    }

    @Test
    public void delayedTapCannotStealFocusFromTheNewPane() {
        Activity activity = activities.build(Activity.class).setup().get();
        TerminalPaneLayout panes = layout(activity);
        panes.showSession(session("Agent"));
        panes.openBeside(session("Tests"));
        TestActivities.size(panes, 900, 1000);
        TerminalView first = panes.getTerminals()[0], second = panes.getTerminals()[1];
        long time = android.os.SystemClock.uptimeMillis();
        MotionEvent down = MotionEvent.obtain(time, time, MotionEvent.ACTION_DOWN, 10, 10, 0);
        MotionEvent up = MotionEvent.obtain(time, time + 1, MotionEvent.ACTION_UP, 10, 10, 0);
        first.dispatchTouchEvent(down);
        first.dispatchTouchEvent(up);
        second.dispatchTouchEvent(down);
        down.recycle();
        up.recycle();
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(350));
        assertSame(second, panes.getActiveTerminal());
        assertTrue("An older pane's delayed click must not regain keyboard focus", second.hasFocus());
        activity.finish();
    }

    @Test
    public void foldingMaximizingAndSwappingKeepTheActiveSessionAndRestoreThePair() throws Exception {
        Activity activity = activities.build(Activity.class).setup().get();
        TerminalPaneLayout panes = layout(activity);
        TerminalSession a = session("Agent"), b = session("Tests");
        panes.showSession(a);
        panes.openBeside(b);
        TestActivities.size(panes, 900, 1000);
        history(a);
        history(b);
        panes.getTerminals()[0].setTopRow(-3);
        panes.getTerminals()[1].setTopRow(-6);
        assertTrue(panes.isShowingBoth());
        assertNotEquals(a.getEmulator().mColumns, 80);
        artifacts.capture(panes, "split-wide");
        panes.setFraction(0.35f);
        panes.setSplitOrientation(LinearLayout.VERTICAL);
        panes.swap();
        TestActivities.size(panes, 400, 1000);
        assertFalse(panes.isShowingBoth());
        assertSame(b, panes.getActiveTerminal().getCurrentSession());
        assertTrue(a.isRunning());
        assertEquals(panes.getHeight(), ((View) panes.getActiveTerminal().getParent()).getHeight());
        assertEquals(-6, panes.getActiveTerminal().getTopRow());
        artifacts.capture(panes, "split-cover");
        TestActivities.size(panes, 900, 1000);
        assertTrue(panes.isShowingBoth());
        assertEquals(LinearLayout.VERTICAL, panes.getOrientation());
        assertEquals(0.35f, panes.getFraction(), 0.001f);
        panes.toggleMaximize();
        assertFalse(panes.isShowingBoth());
        panes.toggleMaximize();
        TestActivities.size(panes, 900, 1000);
        assertTrue(panes.isShowingBoth());
        assertEquals(-3, panes.getTerminals()[0].getTopRow());
        assertEquals(-6, panes.getTerminals()[1].getTopRow());
        panes.setFraction(0.01f);
        assertEquals(0.25f, panes.getFraction(), 0);
        panes.setFraction(0.99f);
        assertEquals(0.75f, panes.getFraction(), 0);
        activity.finish();
    }

    @Test
    public void activityStateRestoresExistingSessionsAndRemovalDoesNotStealFocus() {
        Activity activity = activities.build(Activity.class).setup().get();
        TerminalPaneLayout panes = layout(activity);
        TerminalSession a = session("Agent"), b = session("Tests"), background = session("Background");
        panes.showSession(a);
        panes.openBeside(b);
        panes.setFontSize(panes.getActiveTerminal(), 20);
        TestActivities.size(panes, 900, 1000);
        history(a);
        history(b);
        panes.getTerminals()[0].setTopRow(-3);
        panes.getTerminals()[1].setTopRow(-6);
        Bundle state = panes.saveState();
        activity.finish();
        Activity replacement = activities.build(Activity.class).setup().get();
        TerminalPaneLayout restored = unmeasuredLayout(replacement);
        restored.restoreState(state, handle -> a.mHandle.equals(handle) ? a : b.mHandle.equals(handle) ? b : null);
        assertNull(restored.getActiveTerminal().mEmulator);
        TestActivities.size(restored, 900, 1000);
        assertNotSame(panes.getActiveTerminal(), restored.getActiveTerminal());
        assertEquals(-3, restored.getTerminals()[0].getTopRow());
        assertEquals(-6, restored.getTerminals()[1].getTopRow());
        assertSame(b, restored.getActiveTerminal().getCurrentSession());
        assertTrue(restored.isShowingBoth());
        assertEquals(20, restored.getFontSize(restored.getActiveTerminal()));
        restored.removeSession(background);
        assertSame(b, restored.getActiveTerminal().getCurrentSession());
        restored.removeSession(a);
        assertSame(b, restored.getActiveTerminal().getCurrentSession());
        assertFalse(restored.isPaired());
        restored.openBeside(a);
        restored.removeSession(a);
        assertSame(b, restored.getActiveTerminal().getCurrentSession());
        replacement.finish();
    }

    @Test
    public void hiddenSplitPanePausesCursorBlinkerAndResumesOnRestore() {
        Activity activity = activities.build(Activity.class).setup().get();
        TerminalPaneLayout panes = layout(activity);
        TerminalSession a = session("Agent"), b = session("Tests");
        panes.showSession(a);
        panes.openBeside(b);
        TestActivities.size(panes, 900, 1000);
        int[] visibilityCallbacks = {0};
        panes.setOnPaneVisibilityChanged(() -> {
            visibilityCallbacks[0]++;
            for (TerminalView terminal : panes.getTerminals()) {
                if (!terminal.isShown()) {
                    assertFalse("Hidden pane blinker must already be paused before visibility callback runs",
                        terminal.isTerminalCursorBlinkerRunning());
                }
                terminal.setTerminalCursorBlinkerRate(500);
                terminal.setTerminalCursorBlinkerState(terminal.isShown(), true);
            }
        });
        TerminalView first = panes.getTerminals()[0], second = panes.getTerminals()[1];
        first.setTerminalCursorBlinkerRate(500);
        second.setTerminalCursorBlinkerRate(500);
        first.setTerminalCursorBlinkerState(true, true);
        second.setTerminalCursorBlinkerState(true, true);
        assertTrue(first.isTerminalCursorBlinkerRunning());
        assertTrue(second.isTerminalCursorBlinkerRunning());

        // Maximizing hides the inactive pane (first), pauses its blinker, and notifies visibility listener.
        panes.toggleMaximize();
        assertFalse(panes.isShowingBoth());
        assertEquals(1, visibilityCallbacks[0]);
        assertFalse(first.isTerminalCursorBlinkerRunning());
        assertTrue(first.mEmulator.shouldCursorBeVisible());
        assertTrue(second.isTerminalCursorBlinkerRunning());
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500));
        assertTrue("Hidden pane cursor must not blink while paused", first.mEmulator.shouldCursorBeVisible());
        assertFalse("Visible pane cursor must keep blinking", second.mEmulator.shouldCursorBeVisible());

        // Restoring split invokes onPaneVisibilityChanged (matching TermuxActivity) and resumes blinker cleanly.
        panes.toggleMaximize();
        assertTrue(panes.isShowingBoth());
        assertEquals(2, visibilityCallbacks[0]);
        assertTrue(first.isTerminalCursorBlinkerRunning());
        assertTrue(second.isTerminalCursorBlinkerRunning());
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500));
        assertFalse("Restored pane cursor must resume blinking", first.mEmulator.shouldCursorBeVisible());
        activity.finish();
    }

    @Test
    public void layoutConstructionDoesNotCrashWhenTerminalKeyLoggingIsEnabled() {
        Activity activity = activities.build(Activity.class).setup().get();
        TerminalView probe = new TerminalView(activity, null);
        probe.setIsTerminalViewKeyLoggingEnabled(true);
        try {
            // Reproduces Activity recreation with key logging enabled before TermuxActivity sets mClient.
            TerminalPaneLayout recreated = new TerminalPaneLayout(activity, null);
            assertNotNull(recreated.getActiveTerminal());
        } finally {
            probe.setIsTerminalViewKeyLoggingEnabled(false);
            activity.finish();
        }
    }
}
