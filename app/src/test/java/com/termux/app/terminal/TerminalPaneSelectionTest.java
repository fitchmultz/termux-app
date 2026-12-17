package com.termux.app.terminal;

import android.view.ActionMode;
import android.view.MotionEvent;
import android.view.View;

import com.termux.app.TermuxActivity;
import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;
import com.termux.view.textselection.TextSelectionCursorController;
import com.termux.view.textselection.TextSelectionHandleView;

import org.junit.Test;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.shadows.ShadowSystemClock;
import org.robolectric.util.ReflectionHelpers;

import java.time.Duration;

import static org.junit.Assert.*;

public class TerminalPaneSelectionTest extends TerminalPaneLayoutFixture {
    private void assertForegroundSelectionAfterOutput(boolean scrollLocked, boolean selectOldest) {
        ActivityController<TermuxActivity> controller = activities.build(TermuxActivity.class);
        TermuxActivity activity = notificationActivity(controller);
        controller.visible();
        TestActivities.size(activity.getTerminalPanes(), 900, 1000);
        TerminalSession session = session("Agent");
        session.updateTerminalSessionClient(activity.getTermuxTerminalSessionClient());
        activity.getTerminalPanes().showSession(session);
        output(session, lines(180));
        TerminalView terminal = activity.getTerminalView();
        int history = session.getEmulator().getScreen().getActiveTranscriptRows();
        assertEquals("The transcript must be full before selection", 100 - session.getEmulator().mRows, history);
        assertTrue(history > 3);
        int top = selectOldest ? -history : -3;
        terminal.setTopRow(top);
        if (scrollLocked) scrollKey(activity).onTerminalExtraKeyButtonClick(null, "SCROLL", false, false, false, false);
        long now = android.os.SystemClock.uptimeMillis();
        MotionEvent press = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN,
            6 * terminal.mRenderer.getFontWidth(), terminal.getPointY(top + 1) - 1, 0);
        terminal.startTextSelectionMode(press);
        press.recycle();
        assertTrue("Enter selection through the real view/controller", terminal.isSelectingText());
        String selected = terminal.getSelectedText();
        assertNotNull(selected);
        assertFalse(selected.isEmpty());
        ShadowSystemClock.advanceBy(Duration.ofMillis(300));

        TestActivities.markCreated(activity);
        output(session, "background\r\n");
        assertTrue(terminal.isSelectingText());
        assertEquals(top, terminal.getTopRow());
        assertEquals(history, session.getEmulator().getScreen().getActiveTranscriptRows());
        TestActivities.markStarted(activity);
        activity.getTermuxTerminalSessionClient().onStart();
        if (selectOldest) {
            assertFalse("Evicted selection must be cancelled", terminal.isSelectingText());
            assertEquals(scrollLocked ? -history : 0, terminal.getTopRow());
        } else {
            assertTrue(terminal.isSelectingText());
            assertEquals(-4, terminal.getTopRow());
            assertEquals("Retained selection must follow its text, not the viewport", selected, terminal.getSelectedText());
        }
        terminal.stopTextSelectionMode();
    }

    @Test
    public void foregroundSelectionEvictionRecoversToBottom() {
        assertForegroundSelectionAfterOutput(false, true);
    }

    @Test
    public void foregroundSelectionEvictionRespectsScrollLock() {
        assertForegroundSelectionAfterOutput(true, true);
    }

    @Test
    public void foregroundRetainedSelectionStaysAnchored() {
        assertForegroundSelectionAfterOutput(false, false);
    }

    @Test
    public void selectionOwnershipEndsImmediatelyOnRetargetDetachAndFrameworkFinish() {
        for (int ending = 0; ending < 3; ending++) {
            ActivityController<TermuxActivity> activityController = activities.build(TermuxActivity.class);
            TermuxActivity activity = notificationActivity(activityController);
            activityController.visible();
            TerminalPaneLayout panes = activity.getTerminalPanes();
            TestActivities.size(panes, 900, 1000);
            panes.showSession(session("Old selection"));
            TerminalView terminal = panes.getActiveTerminal();
            long now = android.os.SystemClock.uptimeMillis();
            MotionEvent press = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN,
                terminal.mRenderer.getFontWidth(), terminal.getPointY(1) - 1, 0);
            terminal.startTextSelectionMode(press);
            press.recycle();
            TextSelectionCursorController selection = ReflectionHelpers.getField(terminal, "mTextSelectionCursorController");
            assertTrue(selection.isActive());
            ActionMode mode = selection.getActionMode();
            assertNotNull(mode);

            if (ending == 0) panes.showSession(session("Replacement"));
            else if (ending == 1) activity.setContentView(new View(activity));
            else mode.finish();

            assertFalse("Selection belongs to its original attachment/action mode", terminal.isSelectingText());
            assertNull(selection.getActionMode());
            assertNull(terminal.getSelectedText());
            TextSelectionHandleView start = ReflectionHelpers.getField(selection, "mStartHandle");
            TextSelectionHandleView end = ReflectionHelpers.getField(selection, "mEndHandle");
            assertFalse(start.isShowing());
            assertFalse(end.isShowing());
            terminal.stopTextSelectionMode();
            mode.finish();
            assertFalse("Repeated and stale completion must be harmless", selection.isActive());
        }
    }
}
