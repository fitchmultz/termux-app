package com.termux.app.terminal;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.os.SystemClock;
import android.view.ContextMenu;
import android.view.MotionEvent;
import android.widget.EditText;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;
import com.termux.view.textselection.TerminalSelectionSnapshot.Action;
import com.termux.view.textselection.TextSelectionCursorController;

import org.junit.Before;
import org.junit.Test;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.util.ReflectionHelpers;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class TermuxPiSelectionActionTest extends KeyboardNavigationFixture {
    private static final String RAW = "rendered";
    private static final String SOURCE = "**rendered**\n  source";
    private final BlockingQueue<Runnable> posted = new LinkedBlockingQueue<>();
    private final AtomicInteger lookups = new AtomicInteger();
    private ActivityController<TermuxActivity> controller;
    private TermuxActivity activity;
    private TerminalView terminal;
    private TerminalSession other;
    private ClipboardManager clipboard;
    private ContextMenu contextMenu;
    private String reply = SOURCE;

    @Before public void setupSelection() {
        other = session("shell");
        TerminalSession pi = session("Pi");
        controller = start();
        activity = controller.get();
        idle();
        terminal = activity.getTerminalView();
        assertSame(pi, terminal.getCurrentSession());
        clipboard = activity.getSystemService(ClipboardManager.class);
        clipboard.setPrimaryClip(ClipData.newPlainText("text", "original"));
        terminal.setOnCreateContextMenuListener((menu, view, info) -> {
            activity.onCreateContextMenu(menu, view, info);
            contextMenu = menu;
        });
        String size = pi.getEmulator().getColumns() + ":::" + pi.getEmulator().getRows();
        PiSelectionResolver resolver = new PiSelectionResolver(pid -> {
            lookups.incrementAndGet();
            return "/dev/pts/9";
        }, (lookup, args) -> switch (args[0]) {
            case "list-clients" -> "/dev/pts/9:::@1:::" + size + ":::" + size + ":::off:::bottom::::::";
            case "list-panes" -> "%7:::0:::0:::" + size + ":::0:::0:::node:::/tmp/pmx-aB0Xz9/s:::sid";
            default -> null;
        }, (lookup, path, request) -> reply, posted::add, SystemClock::elapsedRealtime);
        activity.getTermuxTerminalViewClient().setPiSelectionResolverForTesting(resolver);
        output("\033[?1000h\033[H" + RAW);
    }

    private void output(String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        terminal.mEmulator.append(bytes, bytes.length);
    }

    private TextSelectionCursorController startSelection() {
        long now = SystemClock.uptimeMillis();
        MotionEvent press = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN,
            terminal.mRenderer.getFontWidth(), terminal.getPointY(1) - 1, 0);
        terminal.startTextSelectionMode(press);
        press.recycle();
        assertEquals(RAW, terminal.getSelectedText());
        return ReflectionHelpers.getField(terminal, "mTextSelectionCursorController");
    }

    private void select(Action action) {
        TextSelectionCursorController selection = startSelection();
        int id = action == Action.COPY ? selection.ACTION_COPY : selection.ACTION_MORE;
        assertTrue(selection.getActionMode().getMenu().performIdentifierAction(id, 0));
        assertFalse(terminal.isSelectingText());
    }

    private Runnable nextCompletion() throws InterruptedException {
        Runnable callback = posted.poll(5, TimeUnit.SECONDS);
        assertNotNull("Expected a selection result on the main thread", callback);
        return callback;
    }

    private String clipboardText() {
        return clipboard.getPrimaryClip().getItemAt(0).getText().toString();
    }

    @Test public void copyUsesSourceAndFallsBackToCapturedTextOnMiss() throws Exception {
        select(Action.COPY);
        assertEquals("original", clipboardText());
        nextCompletion().run();
        assertEquals(SOURCE, clipboardText());

        reply = null;
        select(Action.COPY);
        output("\033[Hchanged!");
        nextCompletion().run();
        assertEquals(RAW, clipboardText());
    }

    private void chooseMoreItem(int title) throws InterruptedException {
        select(Action.MORE);
        assertNull(contextMenu);
        nextCompletion().run();
        assertEquals(SOURCE, terminal.getStoredSelectedText());
        assertNotNull(contextMenu);
        for (int i = 0; i < contextMenu.size(); i++) {
            var item = contextMenu.getItem(i);
            if (activity.getString(title).contentEquals(item.getTitle())) {
                assertTrue(activity.onContextItemSelected(item));
                return;
            }
        }
        fail("Missing context menu item: " + activity.getString(title));
    }

    @Test public void moreSharesSourceText() throws Exception {
        chooseMoreItem(R.string.action_share_selected_text);
        Intent chooser = Shadows.shadowOf(activity).getNextStartedActivity();
        assertEquals(Intent.ACTION_CHOOSER, chooser.getAction());
        Intent send = chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class);
        assertEquals(Intent.ACTION_SEND, send.getAction());
        assertEquals(SOURCE, send.getStringExtra(Intent.EXTRA_TEXT));
    }

    @Test public void moreStagesSourceTextInEvidenceDock() throws Exception {
        chooseMoreItem(R.string.evidence_selection);
        assertTrue(activity.isEvidenceDockVisible());
        EditText editor = activity.findViewById(R.id.terminal_toolbar_stacked_text_input);
        assertEquals(SOURCE, editor.getText().toString());
    }

    @Test public void stopDiscardsAlreadyPostedMore() throws Exception {
        select(Action.MORE);
        Runnable stale = nextCompletion();
        controller.pause().stop();
        stale.run();
        assertNull(contextMenu);
        assertNull(terminal.getStoredSelectedText());
    }

    @Test public void stopFlushesPendingCopyBeforeActivityLosesClipboardAccess() throws Exception {
        select(Action.COPY);
        Runnable stale = nextCompletion();
        controller.pause().stop();
        assertEquals(RAW, clipboardText());
        stale.run();
        assertEquals(RAW, clipboardText());
    }

    @Test public void switchingPanesKeepsCopyButCancelsMoreEvenAfterSwitchingBack() throws Exception {
        select(Action.COPY);
        Runnable copy = nextCompletion();
        activity.getTerminalPanes().openBeside(other);
        assertNotSame(terminal, activity.getTerminalView());
        copy.run();
        assertEquals(SOURCE, clipboardText());

        activity.getTerminalPanes().activate(terminal);
        select(Action.MORE);
        Runnable stale = nextCompletion();
        activity.getTerminalPanes().focusPairedPane();
        activity.getTerminalPanes().activate(terminal);
        stale.run();
        assertNull(contextMenu);
        assertNull(terminal.getStoredSelectedText());
    }

    @Test public void tappingAwayCancelsMoreWithoutDroppingCopy() throws Exception {
        for (Action action : new Action[]{Action.MORE, Action.COPY}) {
            select(action);
            Runnable result = nextCompletion();
            long now = SystemClock.uptimeMillis();
            for (int type : new int[]{MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP}) {
                MotionEvent event = MotionEvent.obtain(now, now + type, type, 10, terminal.getPointY(3) - 1, 0);
                terminal.dispatchTouchEvent(event);
                event.recycle();
            }
            result.run();
            assertNull(contextMenu);
            assertNull(terminal.getStoredSelectedText());
        }
        assertEquals(SOURCE, clipboardText());
    }

    @Test public void pendingMoreCannotReplaceANewSelection() throws Exception {
        select(Action.MORE);
        Runnable stale = nextCompletion();
        startSelection();
        stale.run();
        assertTrue(terminal.isSelectingText());
        assertNull(contextMenu);
        assertNull(terminal.getStoredSelectedText());
    }

    @Test public void newerCopySupersedesAlreadyPostedResult() throws Exception {
        select(Action.COPY);
        Runnable stale = nextCompletion();
        reply = "newer";
        select(Action.COPY);
        nextCompletion().run();
        stale.run();
        assertEquals("newer", clipboardText());
    }

    @Test public void untrackedShellCopiesSynchronouslyWithoutWorker() {
        output("\033[?1000l");
        select(Action.COPY);
        assertEquals(RAW, clipboardText());
        assertEquals(0, lookups.get());
        assertTrue(posted.isEmpty());
    }
}
