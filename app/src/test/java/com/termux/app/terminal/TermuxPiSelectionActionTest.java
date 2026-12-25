package com.termux.app.terminal;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.os.SystemClock;
import android.view.ContextMenu;
import android.view.InputDevice;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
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
        installResolver((lookup, path, request) -> reply);
        output("\033[?1000h\033[H" + RAW);
    }

    private PiSelectionResolver installResolver(PiSelectionResolver.SocketClient socket) {
        String size = terminal.mEmulator.getColumns() + ":::" + terminal.mEmulator.getRows();
        PiSelectionResolver resolver = new PiSelectionResolver(pid -> {
            lookups.incrementAndGet();
            return "/dev/pts/9";
        }, (lookup, args) -> switch (args[0]) {
            case "list-clients" -> "/dev/pts/9:::@1:::" + size + ":::" + size + ":::off:::bottom::::::";
            case "list-panes" -> "%7:::0:::0:::" + size + ":::0:::0:::node:::/tmp/pmx-aB0Xz9/s:::sid";
            default -> null;
        }, socket, posted::add, SystemClock::elapsedRealtime);
        activity.getTermuxTerminalViewClient().setPiSelectionResolverForTesting(resolver);
        return resolver;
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

    @Test public void pasteImmediatelyAfterCopyUsesNewTextAndIgnoresLateSource() throws Exception {
        clipboard.setPrimaryClip(ClipData.newPlainText("text", "stale"));
        CountDownLatch copying = new CountDownLatch(1);
        CompletableFuture<String> reply = new CompletableFuture<>();
        PiSelectionResolver resolver = installResolver((lookup, path, request) -> {
            copying.countDown();
            return reply.join();
        });
        try {
            select(Action.COPY);
            assertTrue(copying.await(5, TimeUnit.SECONDS));
            assertEquals("stale", clipboardText());
            TextSelectionCursorController selection = startSelection();
            assertTrue(selection.getActionMode().getMenu().performIdentifierAction(selection.ACTION_PASTE, 0));
            assertEquals(RAW, input(terminal.getCurrentSession()));
            assertEquals(RAW, clipboardText());
        } finally {
            reply.complete(SOURCE);
        }
        // Wait for the late result to pass through the single worker before checking the UI queue.
        ExecutorService worker = ReflectionHelpers.getField(resolver, "worker");
        worker.submit(() -> {}).get(5, TimeUnit.SECONDS);
        assertTrue(posted.isEmpty());
        assertEquals(RAW, clipboardText());
    }

    @Test public void pendingCopyEnablesSelectionPasteEvenWithAnEmptyClipboard() throws Exception {
        clipboard.clearPrimaryClip();
        select(Action.COPY);
        Runnable late = nextCompletion();
        TextSelectionCursorController selection = startSelection();
        assertTrue(selection.getActionMode().getMenu().performIdentifierAction(selection.ACTION_PASTE, 0));
        assertEquals(RAW, input(terminal.getCurrentSession()));
        late.run();
        assertEquals(RAW, clipboardText());
    }

    private void assertPasteFlushesCopy(Runnable paste) throws InterruptedException {
        clipboard.setPrimaryClip(ClipData.newPlainText("text", "stale"));
        select(Action.COPY);
        Runnable late = nextCompletion();
        paste.run();
        assertEquals(RAW, input(terminal.getCurrentSession()));
        late.run();
        assertEquals(RAW, clipboardText());
    }

    @Test public void menuExtraKeyAndMiddleClickPasteFlushAlreadyPostedCopies() throws Exception {
        assertPasteFlushesCopy(activity.getTermuxTerminalViewClient()::doPaste);
        assertPasteFlushesCopy(() -> activity.getTermuxTerminalExtraKeys()
            .onTerminalExtraKeyButtonClick(null, "PASTE", false, false, false, false));
        assertPasteFlushesCopy(() -> {
            long now = SystemClock.uptimeMillis();
            MotionEvent.PointerProperties mouse = new MotionEvent.PointerProperties();
            mouse.id = 0;
            mouse.toolType = MotionEvent.TOOL_TYPE_MOUSE;
            MotionEvent click = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 1,
                new MotionEvent.PointerProperties[]{mouse}, new MotionEvent.PointerCoords[]{new MotionEvent.PointerCoords()},
                0, MotionEvent.BUTTON_TERTIARY, 1, 1, 0, 0, InputDevice.SOURCE_MOUSE, 0);
            terminal.onTouchEvent(click);
            click.recycle();
        });
    }

    @Test public void composePasteKeyAlsoFlushesPendingCopy() throws Exception {
        select(Action.COPY);
        Runnable late = nextCompletion();
        activity.toggleTerminalToolbarTextInput();
        idle();
        activity.getTermuxTerminalExtraKeys().onTerminalExtraKeyButtonClick(null, "PASTE", false, false, false, false);
        EditText editor = activity.findViewById(R.id.terminal_toolbar_stacked_text_input);
        assertEquals(RAW, editor.getText().toString());
        late.run();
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
