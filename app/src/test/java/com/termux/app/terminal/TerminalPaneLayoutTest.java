package com.termux.app.terminal;

import android.app.Activity;
import android.os.Bundle;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.SeekBar;

import com.termux.shared.termux.terminal.io.TerminalExtraKeys;
import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;

import org.junit.Test;
import org.robolectric.Robolectric;
import org.robolectric.Shadows;
import org.robolectric.shadows.ShadowAlertDialog;
import org.robolectric.shadows.ShadowPopupMenu;
import org.robolectric.util.ReflectionHelpers;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.Assert.*;

public class TerminalPaneLayoutTest extends TerminalPaneLayoutFixture {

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
    public void swapKeepsSelectionCursorBlinkerAndTheFocusedKeyboardConnection() {
        TerminalPaneLayout panes = layout(activities.build(Activity.class).setup().visible().get());
        panes.showSession(session("Agent"));
        TerminalSession second = session("Tests");
        panes.openBeside(second);
        TestActivities.size(panes, 900, 1000);
        TerminalView terminal = panes.getActiveTerminal();
        assertTrue(terminal.requestFocus());
        InputConnection keyboard = terminal.onCreateInputConnection(new EditorInfo());
        assertNotNull(keyboard);
        terminal.setTerminalCursorBlinkerRate(500);
        terminal.setTerminalCursorBlinkerState(true, true);
        MotionEvent press = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN,
            terminal.mRenderer.getFontWidth(), terminal.getPointY(2) - 1, 0);
        terminal.startTextSelectionMode(press);
        press.recycle();
        assertTrue(terminal.isSelectingText());
        assertTrue(terminal.isTerminalCursorBlinkerRunning());
        String selection = terminal.getSelectedText();

        panes.swap();
        TestActivities.size(panes, 900, 1000);

        assertSame(terminal.getParent(), panes.getChildAt(0));
        assertSame(terminal, panes.findFocus());
        assertTrue(terminal.isSelectingText());
        assertEquals(selection, terminal.getSelectedText());
        assertTrue(terminal.isTerminalCursorBlinkerRunning());
        terminal.stopTextSelectionMode();
        assertTrue(keyboard.commitText("x", 1));
        assertEquals("x", input(second));
    }

    @Test
    public void layoutChangesCancelAnOlderDividerFrame() {
        List<Consumer<TerminalPaneLayout>> changes = List.of(
            panes -> panes.setFraction(0.5f),
            TerminalPaneLayout::singlePane,
            panes -> panes.removeSession(panes.getTerminals()[0].getCurrentSession()),
            TerminalPaneLayout::toggleMaximize,
            panes -> panes.setSplitOrientation(LinearLayout.VERTICAL),
            TerminalPaneLayout::swap,
            panes -> {
                Bundle state = panes.saveState();
                panes.restoreState(state, handle -> {
                    for (TerminalView terminal : panes.getTerminals()) {
                        TerminalSession session = terminal.getCurrentSession();
                        if (session.mHandle.equals(handle)) return session;
                    }
                    return null;
                });
            },
            panes -> TestActivities.size(panes, 400, 1000),
            panes -> ((Activity) panes.getContext()).setContentView(new View(panes.getContext())));
        for (int i = 0; i < changes.size(); i++) {
            try (var controller = Robolectric.buildActivity(Activity.class).setup().visible()) {
                TerminalPaneLayout panes = layout(controller.get());
                panes.showSession(session("Agent"));
                panes.openBeside(session("Tests"));
                TestActivities.size(panes, 900, 1000);
                drag(panes, MotionEvent.ACTION_MOVE, 0.3f);
                changes.get(i).accept(panes);
                Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32));
                assertEquals("Change " + i + " must discard the previous drag", 0.5f, panes.getFraction(), 0);
            }
        }
    }

    @Test
    public void splitOptionsReplacePopupsAndDialogsAndIgnoreResizeWhileCollapsed() {
        Activity activity = activities.build(Activity.class).setup().visible().get();
        TerminalPaneLayout panes = layout(activity);
        panes.showSession(session("Agent"));
        panes.openBeside(session("Tests"));
        TestActivities.size(panes, 900, 1000);
        panes.showOptions(panes, () -> {});
        PopupMenu firstMenu = ShadowPopupMenu.getLatestPopupMenu();
        panes.showOptions(panes, () -> {});
        assertFalse(Shadows.shadowOf(firstMenu).isShowing());
        PopupMenu menu = ShadowPopupMenu.getLatestPopupMenu();
        assertTrue(Shadows.shadowOf(menu).getOnMenuItemClickListener().onMenuItemClick(menu.getMenu().findItem(6)));
        var resize = ShadowAlertDialog.getLatestAlertDialog();
        SeekBar slider = (SeekBar) Shadows.shadowOf(resize).getView();
        var drag = Shadows.shadowOf(slider).getOnSeekBarChangeListener();
        drag.onProgressChanged(slider, 35, true);
        assertEquals(0.6f, panes.getFraction(), 0);
        panes.toggleMaximize();
        drag.onProgressChanged(slider, 10, true);
        assertEquals(0.6f, panes.getFraction(), 0);
        panes.showOptions(panes, () -> {});
        assertFalse(resize.isShowing());
        PopupMenu detachedMenu = ShadowPopupMenu.getLatestPopupMenu();
        Shadows.shadowOf(detachedMenu).getOnMenuItemClickListener().onMenuItemClick(detachedMenu.getMenu().findItem(6));
        var detachedResize = ShadowAlertDialog.getLatestAlertDialog();
        activity.setContentView(new View(activity));
        assertFalse(Shadows.shadowOf(detachedMenu).isShowing());
        assertFalse(detachedResize.isShowing());
        assertNull(ReflectionHelpers.getField(panes, "resizeDialog"));
        assertNull(ReflectionHelpers.getField(panes, "optionsMenu"));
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
    public void foldingMaximizingAndSwappingKeepTheActiveSessionAndRestoreThePair() {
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
        panes.setFraction(0.35f);
        panes.setSplitOrientation(LinearLayout.VERTICAL);
        panes.swap();
        TestActivities.size(panes, 400, 1000);
        assertFalse(panes.isShowingBoth());
        assertSame(b, panes.getActiveTerminal().getCurrentSession());
        assertTrue(a.isRunning());
        assertEquals(panes.getHeight(), ((View) panes.getActiveTerminal().getParent()).getHeight());
        assertEquals(-6, panes.getActiveTerminal().getTopRow());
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
    public void restoreDropsStaleAndDuplicateSlotsBeforePublishingFinalGeometry() {
        TerminalPaneLayout panes = layout(activities.build(Activity.class).setup().get());
        TerminalSession a = session("Agent"), b = session("Tests");
        panes.showSession(a);
        panes.openBeside(b);
        Bundle state = panes.saveState();
        state.putBoolean("reversed", true);
        state.putBoolean("maximized", true);
        state.putBoolean("autoVertical", true);
        state.putInt("orientation", LinearLayout.VERTICAL);
        state.putFloat("fraction", 0.7f);
        int[] callbacks = {0};
        panes.setOnActiveChanged(terminal -> {
            callbacks[0]++;
            assertSame(a, terminal.getCurrentSession());
            assertNull(panes.getTerminals()[1].getCurrentSession());
            assertSame(panes.getTerminals()[1].getParent(), panes.getChildAt(0));
            assertEquals(LinearLayout.VERTICAL, panes.getOrientation());
            assertEquals(0.7f, panes.getFraction(), 0);
        });
        panes.restoreState(state, handle -> a); // Two persisted handles now resolve to one live session.
        assertEquals(1, callbacks[0]);
        assertFalse(panes.isPaired());
        assertFalse(panes.saveState().getBoolean("maximized"));
        assertFalse(panes.saveState().getBoolean("autoVertical"));

        panes.setOnActiveChanged(null);
        panes.openBeside(b);
        panes.restoreState(state, handle -> a.mHandle.equals(handle) ? a : null);
        assertNull(panes.getTerminals()[1].getCurrentSession());
        assertSame(a, panes.getActiveTerminal().getCurrentSession());
    }

    @Test
    public void removingASplitSessionClearsMaximizeAndAutomaticStacking() {
        TerminalPaneLayout panes = layout(activities.build(Activity.class).setup().get());
        TestActivities.size(panes, 400, 1000);
        TerminalSession a = session("Agent");
        panes.showSession(a);
        panes.openBeside(session("Tests"));
        panes.toggleMaximize();
        assertTrue(panes.saveState().getBoolean("maximized"));
        assertTrue(panes.saveState().getBoolean("autoVertical"));
        panes.removeSession(a);
        assertFalse(panes.isPaired());
        assertFalse(panes.saveState().getBoolean("maximized"));
        assertFalse(panes.saveState().getBoolean("autoVertical"));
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

        // Maximizing hides the inactive pane (first) and notifies visibility listener to reconcile blinkers.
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
}
