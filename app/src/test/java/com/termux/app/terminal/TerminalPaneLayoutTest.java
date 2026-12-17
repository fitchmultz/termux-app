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
}
