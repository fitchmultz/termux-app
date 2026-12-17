package com.termux.app.terminal;

import android.app.Activity;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.view.View;

import com.termux.app.TermuxActivity;
import com.termux.app.terminal.io.TermuxTerminalExtraKeys;
import com.termux.terminal.KeyHandler;
import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;

import org.junit.Rule;
import org.junit.Test;

import static org.junit.Assert.*;

public class TerminalPaneScrollTest extends TerminalPaneLayoutFixture {
    @Rule public final TestArtifacts artifacts = new TestArtifacts();

    private int pageUp(TerminalView terminal) {
        assertTrue(terminal.handleKeyCodeAction(android.view.KeyEvent.KEYCODE_PAGE_UP, KeyHandler.KEYMOD_SHIFT));
        assertTrue(terminal.getTopRow() < 0);
        return terminal.getTopRow();
    }

    @Test
    public void alternateBufferReportsOneArrowPerScrolledRow() {
        TerminalPaneLayout panes = layout(activities.build(Activity.class).setup().get());
        TerminalSession session = session("Pager");
        panes.showSession(session);
        byte[] alternate = "\033[?1049h".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        session.getEmulator().append(alternate, alternate.length);
        TerminalView terminal = panes.getActiveTerminal();
        int rows = session.getEmulator().mRows;
        terminal.handleKeyCodeAction(android.view.KeyEvent.KEYCODE_PAGE_UP, KeyHandler.KEYMOD_SHIFT);
        terminal.handleKeyCodeAction(android.view.KeyEvent.KEYCODE_PAGE_DOWN, KeyHandler.KEYMOD_SHIFT);
        assertEquals("\033[A".repeat(rows) + "\033[B".repeat(rows), input(session));
        assertEquals(0, terminal.getTopRow());
    }

    @Test
    public void sessionSwitchAndPaneReopeningRestoreIndependentScrollOffsets() {
        Activity activity = activities.build(Activity.class).setup().get();
        TerminalPaneLayout panes = layout(activity);
        TerminalSession a = session("Agent"), b = session("Tests"), c = session("Background");
        panes.showSession(a);
        history(a);
        int topA = pageUp(panes.getActiveTerminal());
        panes.showSession(c);
        assertEquals(0, panes.getActiveTerminal().getTopRow());
        panes.showSession(a);
        assertEquals(topA, panes.getActiveTerminal().getTopRow());

        panes.openBeside(b);
        TestActivities.size(panes, 900, 1000);
        history(b);
        panes.getActiveTerminal().setTopRow(-3);
        panes.singlePane();
        TestActivities.size(panes, 900, 1000);
        panes.showSession(a);
        assertEquals(topA, panes.getActiveTerminal().getTopRow());
        panes.openBeside(b);
        TestActivities.size(panes, 900, 1000);
        assertEquals(-3, panes.getActiveTerminal().getTopRow());
        assertEquals(topA, panes.getTerminals()[1].getTopRow());
        activity.finish();
    }

    @Test
    public void keyboardHeightAndColumnReflowKeepOffsetsWithinRemainingHistory() {
        Activity activity = activities.build(Activity.class).setup().get();
        TerminalPaneLayout panes = layout(activity);
        TerminalSession session = session("Agent");
        panes.showSession(session);
        history(session);
        TerminalView terminal = panes.getActiveTerminal();
        int top = pageUp(terminal);
        int rows = session.getEmulator().mRows;
        TestActivities.size(panes, 900, 600);
        assertTrue(session.getEmulator().mRows < rows);
        assertEquals(top, terminal.getTopRow());
        TestActivities.size(panes, 900, 1000);
        assertEquals(top, terminal.getTopRow());
        int columns = session.getEmulator().mColumns;
        TestActivities.size(panes, 700, 1000);
        assertTrue(session.getEmulator().mColumns < columns);
        assertEquals(top, terminal.getTopRow());
        TestActivities.size(panes, 700, 1700);
        int remaining = session.getEmulator().getScreen().getActiveTranscriptRows();
        assertTrue(remaining < -top);
        assertEquals(-remaining, terminal.getTopRow());
        terminal.setTopRow(0);
        TestActivities.size(panes, 900, 1000);
        assertEquals(0, terminal.getTopRow());
        activity.finish();
    }

    @Test
    public void scrollKeyRetainsOutputAnchorAndEvictionWhileNormalOutputStillFollows() {
        TermuxActivity activity = notificationActivity();
        TerminalPaneLayout panes = activity.getTerminalPanes();
        TerminalSession session = session("Agent"), other = session("Other");
        session.updateTerminalSessionClient(activity.getTermuxTerminalSessionClient());
        panes.showSession(session);
        output(session, lines(180));
        TerminalView terminal = panes.getActiveTerminal();
        terminal.setTopRow(-3);
        TermuxTerminalExtraKeys keys = scrollKey(activity);
        keys.onTerminalExtraKeyButtonClick(null, "SCROLL", false, false, false, false);
        assertTrue(session.getEmulator().isAutoScrollDisabled());
        String anchor = session.getEmulator().getScreen().getSelectedText(0, -3, 20, -3);
        output(session, "next\r\n");
        assertEquals(-4, terminal.getTopRow());
        assertEquals(anchor, session.getEmulator().getScreen().getSelectedText(0, -4, 20, -4));
        panes.showSession(other);
        assertFalse(other.getEmulator().isAutoScrollDisabled());
        output(session, "detached\r\n");
        panes.showSession(session);
        assertEquals(-5, terminal.getTopRow());
        assertEquals(anchor, session.getEmulator().getScreen().getSelectedText(0, -5, 20, -5));
        panes.showSession(other);
        panes.showSession(session);
        assertEquals(-5, terminal.getTopRow());
        output(session, "attached again\r\n");
        assertEquals(-6, terminal.getTopRow());
        output(session, lines(180));
        int oldest = -session.getEmulator().getScreen().getActiveTranscriptRows();
        assertEquals(oldest, terminal.getTopRow());
        panes.showSession(other);
        panes.showSession(session);
        assertEquals(oldest, terminal.getTopRow());
        keys.onTerminalExtraKeyButtonClick(null, "SCROLL", false, false, false, false);
        output(session, "follow\r\n");
        assertEquals(0, terminal.getTopRow());
        panes.showSession(other);
        panes.showSession(session);
        assertEquals(0, terminal.getTopRow());
    }

    @Test
    public void alternateScreenAndClearedHistoryCannotRestoreInvalidScrollRows() {
        TermuxActivity activity = notificationActivity();
        TerminalPaneLayout panes = activity.getTerminalPanes();
        TerminalSession session = session("Agent"), other = session("Other");
        session.updateTerminalSessionClient(activity.getTermuxTerminalSessionClient());
        panes.showSession(session);
        output(session, lines(180));
        TerminalView terminal = panes.getActiveTerminal();
        pageUp(terminal);
        panes.showSession(other);
        output(session, "\033[?1049h");
        panes.showSession(session);
        assertEquals(0, terminal.getTopRow());
        terminal.handleKeyCodeAction(android.view.KeyEvent.KEYCODE_PAGE_UP, KeyHandler.KEYMOD_SHIFT);
        assertEquals(0, terminal.getTopRow());
        assertTrue(input(session).contains("\033[A"));
        output(session, "\033[?1049l");
        assertEquals(0, terminal.getTopRow());
        pageUp(terminal);
        panes.showSession(other);
        output(session, "\033[3J");
        panes.showSession(session);
        assertEquals(0, terminal.getTopRow());
        output(session, lines(180));
        pageUp(terminal);
        output(session, "\033c");
        assertEquals(0, terminal.getTopRow());
        panes.showSession(other);
        panes.showSession(session);
        assertEquals(0, terminal.getTopRow());
    }

    @Test
    public void reattachingAndResizingDuringSynchronizedOutputKeepTheCompletedPresentation() {
        TermuxActivity activity = notificationActivity();
        TerminalPaneLayout panes = activity.getTerminalPanes();
        TerminalSession session = session("Agent"), other = session("Other");
        session.updateTerminalSessionClient(activity.getTermuxTerminalSessionClient());
        panes.showSession(session);
        output(session, lines(180));
        TerminalView terminal = panes.getActiveTerminal();
        Bitmap completed = artifacts.render(terminal);
        int top = -3;
        terminal.setTopRow(top);
        output(session, "\033[?2026h\033[2J\033[HUNFINISHED");
        panes.showSession(other);
        panes.showSession(session);
        assertEquals(top, terminal.getTopRow());
        TestActivities.size(panes, 900, 600);
        assertEquals(top, terminal.getTopRow());
        TestActivities.size(panes, 900, 1000);
        Bitmap deferred = artifacts.render(terminal);
        assertTrue("Only the completed visible frame may be presented", completed.sameAs(deferred));
        assertEquals(top, terminal.getTopRow());
        output(session, "\033[?2026l");
        assertEquals(0, terminal.getTopRow());
        Bitmap committed = artifacts.render(terminal);
        assertFalse(completed.sameAs(committed));
    }

    @Test
    public void restoringScrollLockDuringSynchronizedOutputDefersPendingShiftUntilCommit() {
        TermuxActivity activity = notificationActivity();
        TerminalPaneLayout panes = activity.getTerminalPanes();
        TerminalSession session = session("Agent"), other = session("Other");
        session.updateTerminalSessionClient(activity.getTermuxTerminalSessionClient());
        panes.showSession(session);
        output(session, lines(180));
        TerminalView terminal = panes.getActiveTerminal();
        terminal.setTopRow(-3);
        scrollKey(activity).onTerminalExtraKeyButtonClick(null, "SCROLL", false, false, false, false);
        panes.showSession(other);
        output(session, "\033[?2026hnext\r\n");
        panes.showSession(session);
        assertEquals(-3, terminal.getTopRow());
        TestActivities.size(panes, 900, 600);
        assertEquals(-3, terminal.getTopRow());
        output(session, "\033[?2026l");
        assertEquals(-4, terminal.getTopRow());
        output(session, "next\r\n");
        assertEquals(-5, terminal.getTopRow());
    }

    @Test
    public void foregroundRefreshAfterActivityReplacementPreservesTheRestoredOffset() {
        TermuxActivity activity = notificationActivity();
        TerminalPaneLayout panes = activity.getTerminalPanes();
        TerminalSession session = session("Agent");
        session.updateTerminalSessionClient(activity.getTermuxTerminalSessionClient());
        panes.showSession(session);
        output(session, lines(180));
        TerminalView original = panes.getActiveTerminal();
        original.setTopRow(-3);
        Bundle state = panes.saveState();
        activity.setContentView(new View(activity));

        TermuxActivity replacement = notificationActivity();
        session.updateTerminalSessionClient(replacement.getTermuxTerminalSessionClient());
        TerminalPaneLayout restored = replacement.getTerminalPanes();
        restored.restoreState(state, handle -> session.mHandle.equals(handle) ? session : null);
        assertNotSame(original, restored.getActiveTerminal());
        assertEquals(-3, restored.getActiveTerminal().getTopRow());
        replacement.getTermuxTerminalSessionClient().onStart();
        assertEquals(-3, restored.getActiveTerminal().getTopRow());
        replacement.getTermuxTerminalSessionClient().onStart();
        assertEquals(-3, restored.getActiveTerminal().getTopRow());
        output(session, "new output\r\n");
        assertEquals(0, restored.getActiveTerminal().getTopRow());
    }

    @Test
    public void foregroundRefreshReconcilesBackgroundScrollLockOnceAndDefersSynchronizedOutput() {
        TermuxActivity activity = notificationActivity();
        TerminalSession session = session("Agent");
        session.updateTerminalSessionClient(activity.getTermuxTerminalSessionClient());
        activity.getTerminalPanes().showSession(session);
        output(session, lines(180));
        TerminalView terminal = activity.getTerminalView();
        terminal.setTopRow(-3);
        scrollKey(activity).onTerminalExtraKeyButtonClick(null, "SCROLL", false, false, false, false);
        TestActivities.markCreated(activity);
        output(session, "background\r\n");
        assertEquals(-3, terminal.getTopRow());
        TestActivities.markStarted(activity);
        activity.getTermuxTerminalSessionClient().onStart();
        assertEquals(-4, terminal.getTopRow());
        activity.getTermuxTerminalSessionClient().onStart();
        assertEquals(-4, terminal.getTopRow());

        TestActivities.markCreated(activity);
        output(session, "\033[?2026hnext\r\n");
        TestActivities.markStarted(activity);
        activity.getTermuxTerminalSessionClient().onStart();
        assertEquals(-4, terminal.getTopRow());
        output(session, "\033[?2026l");
        assertEquals(-5, terminal.getTopRow());
        activity.getTermuxTerminalSessionClient().onStart();
        assertEquals(-5, terminal.getTopRow());
        output(session, "next\r\n");
        assertEquals(-6, terminal.getTopRow());
    }
}
