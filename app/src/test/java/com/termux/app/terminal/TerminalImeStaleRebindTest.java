package com.termux.app.terminal;

import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.ExtractedTextRequest;
import android.view.inputmethod.InputConnection;
import android.widget.LinearLayout;

import com.termux.shared.termux.terminal.TermuxTerminalViewClientBase;
import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;

import org.junit.Test;

import static org.junit.Assert.*;

/** Cold-start adoption, stale connection isolation, and missed-rebind tap retry. */
public class TerminalImeStaleRebindTest extends TerminalImeComposingFixture {
    private void tap(TerminalView view) {
        long now = SystemClock.uptimeMillis();
        MotionEvent down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 10, 10, 0);
        MotionEvent up = MotionEvent.obtain(now + 10, now + 10, MotionEvent.ACTION_UP, 10, 10, 0);
        view.onTouchEvent(down);
        view.onTouchEvent(up);
        down.recycle();
        up.recycle();
    }

    @Test public void coldStartUnboundConnectionAdoptsFirstSessionWithoutLeakingPreAttachText() {
        TerminalView cold = new TerminalView(activity, null);
        cold.setFocusableInTouchMode(true);
        cold.setTextSize(16);
        final boolean[] ctrlLit = {true};
        cold.setTerminalViewClient(new TermuxTerminalViewClientBase() {
            @Override public boolean shouldEnforceCharBasedInput() { return true; }
            @Override public boolean shouldEnableImeComposing() { return false; }
            @Override public boolean isTerminalViewSelected() { return !editor.hasFocus(); }
            @Override public boolean readControlKey() {
                boolean active = ctrlLit[0];
                ctrlLit[0] = false;
                return active;
            }
        });
        LinearLayout parent = (LinearLayout) terminal.getParent();
        parent.addView(cold, new LinearLayout.LayoutParams(900, 300));
        parent.measure(View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY));
        parent.layout(0, 0, 900, 1000);
        assertTrue(cold.requestFocus());
        idle();
        assertNull(cold.getCurrentSession());

        EditorInfo attrs = new EditorInfo();
        InputConnection c1 = cold.onCreateInputConnection(attrs);
        assertEquals(1, attrs.initialSelStart);
        assertTrue(c1.commitText("pre", 1));
        assertTrue(ctrlLit[0]);

        TerminalSession first = TestSessions.create(null);
        RecordingImm.clear();
        assertTrue(cold.attachSession(first));
        idle();
        assertTrue("Cold-start null -> firstSession must keep the valid unbound connection", RecordingImm.restarts.isEmpty());
        ctrlLit[0] = false;
        assertTrue(c1.commitText("p", 1));
        assertEquals("p", received(first));

        // Real session switches must still strictly isolate writes and preserve CTRL.
        ctrlLit[0] = true;
        RecordingImm.clear();
        assertTrue(cold.attachSession(otherSession));
        assertFalse(c1.commitText("x", 1));
        assertTrue("Stale write must not consume one-shot CTRL", ctrlLit[0]);
        idle();
        assertSingleRestart(cold);
        assertEquals("", received(first));
        assertEquals("", received(otherSession));
    }

    @Test public void connectionCreatedDuringPostBindNullGapDoesNotAdoptReplacementSession() {
        terminal.attachSession(null);
        InputConnection duringNull = terminal.onCreateInputConnection(new EditorInfo());
        RecordingImm.clear();
        terminal.attachSession(otherSession);
        assertFalse(duringNull.commitText("leak", 1));
        idle();
        assertSingleRestart();
        assertEquals("", received(session));
        assertEquals("", received(otherSession));
    }

    @Test public void explicitTapRetriesMissedRebindAfterStaleWriteAndDroppedRecoveryWithoutAffectingHealthyEditors() {
        controller.windowFocusChanged(true);
        InputConnection c1 = terminal.onCreateInputConnection(new EditorInfo());
        assertTrue(c1.setComposingText("buffered", 1));
        RecordingImm.clear();

        // Drive a real session transition that requests restartInput before supplying C2.
        assertTrue(terminal.attachSession(otherSession));
        idle();
        assertSingleRestart();
        terminal.onCreateInputConnection(new EditorInfo());
        RecordingImm.clear();

        // Stale Honeyboard connection must not expose buffered Editable text.
        assertEquals("", c1.getTextBeforeCursor(10, 0).toString());
        assertEquals("", c1.getTextAfterCursor(10, 0).toString());
        assertNull(c1.getSelectedText(0));
        assertNull(c1.getExtractedText(new ExtractedTextRequest(), 0));

        // Framework continues calling non-closed C1; automatic recovery fires once and is dropped.
        assertFalse(c1.commitText("u", 1));
        idle();
        assertSingleRestart();
        assertFalse(c1.commitText("p", 1));
        idle();
        assertEquals("A stale editor may request recovery at most once on its own behalf",
            1, RecordingImm.restarts.size());
        assertEquals("", received(session));
        assertEquals("", received(otherSession));

        // Explicit tap retries recovery while C2 has never accepted a write.
        RecordingImm.clear();
        tap(terminal);
        idle();
        assertSingleRestart();

        // Even after a replacement C3 is created (still unwritten), an immediate tap with NO extra
        // failed commit still retries recovery, and selection-only/empty cleanup callbacks do not confirm C3.
        InputConnection c3 = terminal.onCreateInputConnection(new EditorInfo());
        RecordingImm.clear();
        assertTrue(c3.setSelection(1, 1));
        assertTrue(c3.finishComposingText());
        assertTrue(c3.commitText("", 1));
        tap(terminal);
        idle();
        assertSingleRestart();

        // C1 stays spent on its own behalf even across replacement creation.
        RecordingImm.clear();
        assertFalse(c1.commitText("q", 1));
        idle();
        assertTrue("Stale C1 must stay spent across replacement creation", RecordingImm.restarts.isEmpty());

        InputConnection c4 = terminal.onCreateInputConnection(new EditorInfo());
        c1.closeConnection();
        assertEquals("", received(session));
        assertEquals("", received(otherSession));
        assertTrue(c4.commitText("ok", 1));
        assertEquals("", received(session));
        assertEquals("ok", received(otherSession));

        // Healthy replacement editor is not restarted by subsequent taps.
        RecordingImm.clear();
        tap(terminal);
        idle();
        assertTrue(RecordingImm.restarts.isEmpty());

        // Healthy replacement that already accepted a write after a stale write is also left intact.
        enabled = true;
        terminal.attachSession(session);
        idle();
        InputConnection staleComposing = terminal.onCreateInputConnection(new EditorInfo());
        terminal.attachSession(otherSession);
        idle();
        InputConnection activeComposing = terminal.onCreateInputConnection(new EditorInfo());
        RecordingImm.clear();
        assertFalse(staleComposing.commitText("late", 1));
        idle();
        assertEquals(1, RecordingImm.restarts.size());
        RecordingImm.clear();
        assertTrue(activeComposing.setComposingText("한", 1));
        assertEquals("한", preview());
        tap(terminal);
        idle();
        assertTrue("Tapping a healthy composing replacement must not restart or drop preedit",
            RecordingImm.restarts.isEmpty());
        assertEquals("한", preview());
        assertTrue(activeComposing.finishComposingText());
        assertEquals("한", received(otherSession));
        assertEquals("", received(session));
    }

    @Test public void missedRebindSurvivesStaleCloseAndSharedQueueAndClearsOnSessionChange() {
        controller.windowFocusChanged(true);
        InputConnection c0 = terminal.onCreateInputConnection(new EditorInfo());
        InputConnection c1 = terminal.onCreateInputConnection(new EditorInfo());
        assertTrue(terminal.attachSession(otherSession));
        idle();
        InputConnection c2 = terminal.onCreateInputConnection(new EditorInfo());
        RecordingImm.clear();

        // Multiple stale sources share one queued restart; closing the first must not cancel it.
        assertFalse(c0.commitText("a", 1));
        assertFalse(c1.commitText("b", 1));
        c0.closeConnection();
        idle();
        assertSingleRestart();

        // Closing the remaining stale source without real input or session change keeps tap retry alive.
        RecordingImm.clear();
        c1.closeConnection();
        tap(terminal);
        idle();
        assertSingleRestart();

        // Replacement creation alone does not clear missedRebind either.
        terminal.onCreateInputConnection(new EditorInfo());
        RecordingImm.clear();
        tap(terminal);
        idle();
        assertSingleRestart();

        // Trigger stale write on C2 after switching back to session without closing C2 first:
        // a real session switch must clear missedRebind so subsequent replacements aren't restarted.
        assertTrue(terminal.attachSession(session));
        idle();
        InputConnection c3 = terminal.onCreateInputConnection(new EditorInfo());
        RecordingImm.clear();
        assertFalse(c2.commitText("late2", 1));
        idle();
        assertEquals(1, RecordingImm.restarts.size());
        assertTrue(terminal.attachSession(otherSession));
        idle();
        terminal.onCreateInputConnection(new EditorInfo());
        c3.closeConnection();
        RecordingImm.clear();
        for (int i = 0; i < 3; i++) {
            tap(terminal);
            idle();
            assertTrue("Unrelated session switch must not leave stale tap retries behind",
                RecordingImm.restarts.isEmpty());
        }
    }

    @Test public void emptyStaleCallbacksDoNotRestartReplacementOrArmTapRecovery() {
        controller.windowFocusChanged(true);
        InputConnection c1 = terminal.onCreateInputConnection(new EditorInfo());
        InputConnection c2 = terminal.onCreateInputConnection(new EditorInfo());
        RecordingImm.clear();

        // Empty cleanup callbacks from stale C1 before C2's first write must not recover or arm tap retry.
        assertFalse(c1.finishComposingText());
        assertFalse(c1.commitText("", 1));
        assertFalse(c1.setComposingText("", 1));
        assertFalse(c1.deleteSurroundingText(0, 0));
        assertFalse(c1.deleteSurroundingTextInCodePoints(0, 0));
        assertFalse(c1.sendKeyEvent(null));
        idle();
        assertTrue("Empty stale callbacks must not restart healthy C2", RecordingImm.restarts.isEmpty());

        tap(terminal);
        idle();
        assertTrue("Empty stale callbacks must not arm tap recovery", RecordingImm.restarts.isEmpty());

        // Real stale input on C1 still triggers one-shot recovery without hurting C2.
        assertFalse(c1.commitText("x", 1));
        idle();
        assertSingleRestart();
        assertTrue(c2.commitText("ok", 1));
        assertEquals("ok", received(session));

        // Non-empty stale finishComposingText() also still counts as real unaccepted input.
        InputConnection c3 = terminal.onCreateInputConnection(new EditorInfo());
        assertTrue(c3.setComposingText("buf", 1));
        InputConnection c4 = terminal.onCreateInputConnection(new EditorInfo());
        RecordingImm.clear();
        assertFalse(c3.finishComposingText());
        idle();
        assertSingleRestart();
        assertTrue(c4.commitText("!", 1));
        assertEquals("!", received(session));
    }

    @Test public void singleTapUpOnFocusedTerminalWithInvalidatedConnectionRequestsRestart() {
        controller.windowFocusChanged(true);
        InputConnection old = terminal.onCreateInputConnection(new EditorInfo());
        old.closeConnection();
        assertTrue(terminal.hasFocus());
        RecordingImm.clear();

        tap(terminal);
        idle();

        assertSingleRestart();
        InputConnection current = terminal.onCreateInputConnection(new EditorInfo());
        assertTrue(current.commitText("tap", 1));
        assertEquals("tap", received(session));
    }

    @Test public void closingReplacedStaleConnectionDoesNotTriggerRestart() {
        controller.windowFocusChanged(true);
        InputConnection old = terminal.onCreateInputConnection(new EditorInfo());
        InputConnection current = terminal.onCreateInputConnection(new EditorInfo());
        RecordingImm.clear();
        old.closeConnection();
        idle();
        assertTrue(RecordingImm.restarts.isEmpty());
        assertTrue(current.commitText("alive", 1));
        assertEquals("alive", received(session));
    }
}
