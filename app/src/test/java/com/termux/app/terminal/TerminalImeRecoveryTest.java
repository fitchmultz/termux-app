package com.termux.app.terminal;

import android.os.SystemClock;
import android.provider.Settings;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.LinearLayout;

import com.termux.shared.termux.terminal.TermuxTerminalViewClientBase;
import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;

import org.junit.Test;
import org.robolectric.Shadows;

import static org.junit.Assert.*;

public class TerminalImeRecoveryTest extends TerminalImeComposingFixture {
    @Test public void replacedClosedReattachedAndBackgroundConnectionsCannotReplayPreedit() {
        enabled = true;
        InputConnection old = terminal.onCreateInputConnection(new EditorInfo());
        old.setComposingText("old", 1);
        InputConnection current = terminal.onCreateInputConnection(new EditorInfo());
        assertFalse(old.commitText("late", 1));
        assertNull(preview());
        current.setComposingText("pane", 1);
        RecordingImm.clear();
        terminal.attachSession(otherSession);
        assertFalse(current.finishComposingText());
        idle();
        assertTrue("Replacing the session in an already-focused view must request a fresh served connection",
            RecordingImm.restarts.contains(terminal));
        // Robolectric records IMM.restartInput; supply the new connection Android would request.
        current = terminal.onCreateInputConnection(new EditorInfo());
        current.setComposingText("closed", 1);
        current.closeConnection();
        assertFalse(current.commitText("late", 1));
        current = terminal.onCreateInputConnection(new EditorInfo());
        current.setComposingText("background", 1);
        terminal.onWindowFocusChanged(false);
        assertFalse(current.finishComposingText());
        idle();
        assertNull(preview());
        assertEquals("", received(session));
        assertEquals("", received(otherSession));
    }

    private void assertWindowFocusRecovery(boolean composing) {
        enabled = composing;
        controller.windowFocusChanged(true);
        assertTrue(terminal.hasWindowFocus());
        InputConnection old = terminal.onCreateInputConnection(new EditorInfo());
        old.setComposingText("old draft", 1);
        InputMethodManager imm = activity.getSystemService(InputMethodManager.class);
        assertFalse(Shadows.shadowOf(imm).isSoftInputVisible());
        RecordingImm.clear();

        // Synthetic root-focus callbacks, not a notification-shade or full system-IMM test.
        // The controller updates real AttachInfo before dispatch and drains its posted work.
        controller.windowFocusChanged(false);
        assertFalse(terminal.hasWindowFocus());
        assertTrue(terminal.hasFocus());
        assertNull(preview());
        assertTrue(RecordingImm.restarts.isEmpty());
        terminal.refreshImeComposingPreference();
        assertTrue(RecordingImm.restarts.isEmpty());
        if (composing) assertFalse(old.commitText("late", 1));
        else {
            assertEquals("", old.getTextBeforeCursor(10, 0).toString());
            assertEquals("", old.getTextAfterCursor(10, 0).toString());
            assertNull(old.getSelectedText(0));
            assertNull(old.getExtractedText(new android.view.inputmethod.ExtractedTextRequest(), 0));
            assertFalse(old.finishComposingText());
            assertEquals("", received(session));
        }

        controller.windowFocusChanged(true);
        assertTrue(terminal.hasWindowFocus());
        assertFalse(Shadows.shadowOf(imm).isSoftInputVisible());
        assertEquals("", received(session));
        assertEquals("", received(otherSession));

        if (composing) {
            assertEquals(1, RecordingImm.restarts.size());
            assertSame(terminal, RecordingImm.restarts.get(0));
            // Only after proving production requested restart, supply Android's replacement callback.
            // The recording shadow does not emulate system IMM rebinding or keyboard visibility policy.
            EditorInfo attrs = new EditorInfo();
            InputConnection current = terminal.onCreateInputConnection(attrs);
            old.closeConnection();
            assertEquals("", received(session));
            assertEquals(0, attrs.initialSelStart);
            current.setComposingText("new draft", 1);
            assertEquals("new draft", preview());
            current.finishComposingText();
            assertEquals("new draft", received(session));
            assertTerminalBackspace(current, false);
        } else {
            // Non-composing Honeyboard survives WINDOW_FOCUS_GAIN_REPORT_ONLY with no framework rebind,
            // and the pending draft discarded on focus loss must not flush on regain.
            assertTrue(RecordingImm.restarts.isEmpty());
            assertEquals("x", old.getTextBeforeCursor(1, 0).toString());
            assertEquals("x", old.getTextAfterCursor(1, 0).toString());
            assertTrue(old.finishComposingText());
            assertEquals("", received(session));
            assertTrue(old.commitText("new target", 1));
            assertEquals("new target", received(session));
            assertTerminalBackspace(old, false);
        }
    }

    @Test public void honeyboardCloseDuringWindowFocusLossDoesNotFlushPendingDraftAndRestartsOnRegain() {
        enabled = false;
        controller.windowFocusChanged(true);
        InputConnection old = terminal.onCreateInputConnection(new EditorInfo());
        assertTrue(old.setComposingText("old draft", 1));
        RecordingImm.clear();

        controller.windowFocusChanged(false);
        assertFalse(terminal.hasWindowFocus());
        assertTrue(terminal.hasFocus());
        assertFalse(old.finishComposingText());
        assertFalse(old.setComposingText("late draft", 1));
        old.closeConnection();
        assertEquals("", received(session));
        assertEquals("", received(otherSession));

        controller.windowFocusChanged(true);
        idle();
        assertEquals(1, RecordingImm.restarts.size());
        assertSame(terminal, RecordingImm.restarts.get(0));
        InputConnection current = terminal.onCreateInputConnection(new EditorInfo());
        assertTrue(current.commitText("after regain", 1));
        assertEquals("after regain", received(session));
    }

    @Test public void windowFocusRegainRequestsComposingRecoveryWithoutReplayingDraftOrShowingKeyboard() {
        assertWindowFocusRecovery(true);
    }

    @Test public void windowFocusRegainKeepsHoneyboardConnectionWithoutFrameworkRebind() {
        assertWindowFocusRecovery(false);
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
        parent.measure(android.view.View.MeasureSpec.makeMeasureSpec(900, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(1000, android.view.View.MeasureSpec.EXACTLY));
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
        assertEquals(1, RecordingImm.restarts.size());
        assertSame(cold, RecordingImm.restarts.get(0));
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
        assertEquals(1, RecordingImm.restarts.size());
        assertSame(terminal, RecordingImm.restarts.get(0));
        assertEquals("", received(session));
        assertEquals("", received(otherSession));
    }

    @Test public void focusLossAndRegainWithoutRebindRequestsRestartAndRecovers() {
        controller.windowFocusChanged(true);
        InputConnection old = terminal.onCreateInputConnection(new EditorInfo());
        assertTrue(old.commitText("a", 1));
        assertEquals("a", received(session));
        RecordingImm.clear();

        assertTrue(other.requestFocus());
        idle();
        assertFalse(old.commitText("unfocused", 1));
        assertTrue(RecordingImm.restarts.isEmpty());

        assertTrue(terminal.requestFocus());
        idle();
        assertEquals(1, RecordingImm.restarts.size());
        assertSame(terminal, RecordingImm.restarts.get(0));
        InputConnection current = terminal.onCreateInputConnection(new EditorInfo());
        old.closeConnection();
        assertTrue(current.commitText("b", 1));
        assertEquals("b", received(session));
    }

    @Test public void windowFocusGainWhileUnfocusedPreservesPendingRestartUntilRefocus() {
        enabled = true;
        controller.windowFocusChanged(true);
        InputConnection old = terminal.onCreateInputConnection(new EditorInfo());
        old.setComposingText("draft", 1);
        RecordingImm.clear();
        controller.windowFocusChanged(false);
        assertTrue(other.requestFocus());
        controller.windowFocusChanged(true);
        idle();
        assertFalse(RecordingImm.restarts.contains(terminal));

        assertTrue(terminal.requestFocus());
        idle();
        assertEquals(1, RecordingImm.restarts.size());
        assertSame(terminal, RecordingImm.restarts.get(0));
        old.closeConnection();
        InputConnection current = terminal.onCreateInputConnection(new EditorInfo());
        assertTrue(current.commitText("recovered", 1));
        assertEquals("recovered", received(session));
    }

    private void tap(TerminalView view) {
        long now = SystemClock.uptimeMillis();
        MotionEvent down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 10, 10, 0);
        MotionEvent up = MotionEvent.obtain(now + 10, now + 10, MotionEvent.ACTION_UP, 10, 10, 0);
        view.onTouchEvent(down);
        view.onTouchEvent(up);
        down.recycle();
        up.recycle();
    }

    @Test public void explicitTapRetriesMissedRebindAfterStaleWriteAndDroppedRecoveryWithoutAffectingHealthyEditors() {
        controller.windowFocusChanged(true);
        InputConnection c1 = terminal.onCreateInputConnection(new EditorInfo());
        assertTrue(c1.setComposingText("buffered", 1));
        RecordingImm.clear();

        // Drive a real session transition that requests restartInput before supplying C2.
        assertTrue(terminal.attachSession(otherSession));
        idle();
        assertEquals(1, RecordingImm.restarts.size());
        assertSame(terminal, RecordingImm.restarts.get(0));
        terminal.onCreateInputConnection(new EditorInfo());
        RecordingImm.clear();

        // Stale Honeyboard connection must not expose buffered Editable text.
        assertEquals("", c1.getTextBeforeCursor(10, 0).toString());
        assertEquals("", c1.getTextAfterCursor(10, 0).toString());
        assertNull(c1.getSelectedText(0));
        assertNull(c1.getExtractedText(new android.view.inputmethod.ExtractedTextRequest(), 0));

        // Framework continues calling non-closed C1; automatic recovery fires once and is dropped.
        assertFalse(c1.commitText("u", 1));
        idle();
        assertEquals(1, RecordingImm.restarts.size());
        assertSame(terminal, RecordingImm.restarts.get(0));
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
        assertEquals(1, RecordingImm.restarts.size());
        assertSame(terminal, RecordingImm.restarts.get(0));

        // Even after a replacement C3 is created (still unwritten), an immediate tap with NO extra
        // failed commit still retries recovery, and selection-only/empty cleanup callbacks do not confirm C3.
        InputConnection c3 = terminal.onCreateInputConnection(new EditorInfo());
        RecordingImm.clear();
        assertTrue(c3.setSelection(1, 1));
        assertTrue(c3.finishComposingText());
        assertTrue(c3.commitText("", 1));
        tap(terminal);
        idle();
        assertEquals(1, RecordingImm.restarts.size());
        assertSame(terminal, RecordingImm.restarts.get(0));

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
        assertEquals(1, RecordingImm.restarts.size());
        assertSame(terminal, RecordingImm.restarts.get(0));

        // Closing the remaining stale source without real input or session change keeps tap retry alive.
        RecordingImm.clear();
        c1.closeConnection();
        tap(terminal);
        idle();
        assertEquals(1, RecordingImm.restarts.size());
        assertSame(terminal, RecordingImm.restarts.get(0));

        // Replacement creation alone does not clear missedRebind either.
        terminal.onCreateInputConnection(new EditorInfo());
        RecordingImm.clear();
        tap(terminal);
        idle();
        assertEquals(1, RecordingImm.restarts.size());
        assertSame(terminal, RecordingImm.restarts.get(0));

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
        assertEquals(1, RecordingImm.restarts.size());
        assertSame(terminal, RecordingImm.restarts.get(0));
        assertTrue(c2.commitText("ok", 1));
        assertEquals("ok", received(session));

        // Non-empty stale finishComposingText() also still counts as real unaccepted input.
        InputConnection c3 = terminal.onCreateInputConnection(new EditorInfo());
        assertTrue(c3.setComposingText("buf", 1));
        InputConnection c4 = terminal.onCreateInputConnection(new EditorInfo());
        RecordingImm.clear();
        assertFalse(c3.finishComposingText());
        idle();
        assertEquals(1, RecordingImm.restarts.size());
        assertSame(terminal, RecordingImm.restarts.get(0));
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

        assertEquals(1, RecordingImm.restarts.size());
        assertSame(terminal, RecordingImm.restarts.get(0));
        InputConnection current = terminal.onCreateInputConnection(new EditorInfo());
        assertTrue(current.commitText("tap", 1));
        assertEquals("tap", received(session));
    }

    @Test public void staleNonClosedConnectionRejectsWriteAndRestartsWithoutPreInvalidatingNewerConnection() {
        controller.windowFocusChanged(true);
        InputConnection c1 = terminal.onCreateInputConnection(new EditorInfo());
        InputConnection c2 = terminal.onCreateInputConnection(new EditorInfo());
        RecordingImm.clear();

        assertFalse(c1.commitText("u", 1));
        assertFalse(c1.commitText("p", 1));
        idle();
        assertEquals(1, RecordingImm.restarts.size());
        assertSame(terminal, RecordingImm.restarts.get(0));
        assertEquals("", received(session));

        // Repeated calls at the same generation are rate-limited.
        assertFalse(c1.commitText("i", 1));
        idle();
        assertEquals(1, RecordingImm.restarts.size());

        // C2 was not pre-invalidated, so if Android was actually serving C2 it remains usable.
        assertTrue(c2.commitText("ok", 1));
        assertEquals("ok", received(session));
        c1.closeConnection();
        idle();
        assertEquals(1, RecordingImm.restarts.size());
    }

    @Test public void staleNonClosedConnectionAfterDroppedRestartHealsWithoutCrossSessionLeak() {
        controller.windowFocusChanged(true);
        InputConnection c1 = terminal.onCreateInputConnection(new EditorInfo());
        RecordingImm.clear();
        terminal.attachSession(otherSession);
        idle();
        assertEquals(1, RecordingImm.restarts.size());
        RecordingImm.clear();

        assertFalse(c1.commitText("u", 1));
        idle();
        assertEquals(1, RecordingImm.restarts.size());
        assertSame(terminal, RecordingImm.restarts.get(0));
        assertEquals("", received(session));
        assertEquals("", received(otherSession));

        // Same generation does not spin if Android drops restartInput again.
        assertFalse(c1.commitText("p", 1));
        idle();
        assertEquals(1, RecordingImm.restarts.size());

        // Closing the stale connection must not manufacture a restart.
        c1.closeConnection();
        idle();
        assertEquals(1, RecordingImm.restarts.size());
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

    @Test public void windowFocusRecoveryDefersBackgroundAndNullTargetsAndKeepsFinalRapidSession() {
        enabled = true;
        controller.windowFocusChanged(true);
        InputConnection old = terminal.onCreateInputConnection(new EditorInfo());
        old.setComposingText("old draft", 1);
        RecordingImm.clear();
        controller.windowFocusChanged(false);
        terminal.attachSession(null);
        controller.windowFocusChanged(true);
        assertNull(terminal.getCurrentSession());
        assertTrue(RecordingImm.restarts.isEmpty());

        controller.windowFocusChanged(false);
        terminal.attachSession(otherSession);
        terminal.attachSession(session);
        idle();
        assertFalse(terminal.hasWindowFocus());
        assertTrue(RecordingImm.restarts.isEmpty());
        assertFalse(old.commitText("late", 1));
        controller.windowFocusChanged(true);
        assertEquals(1, RecordingImm.restarts.size());
        assertSame(terminal, RecordingImm.restarts.get(0));
        assertSame(session, terminal.getCurrentSession());
        InputConnection current = terminal.onCreateInputConnection(new EditorInfo());
        old.closeConnection();
        current.commitText("final target", 1);
        assertEquals("final target", received(session));
        assertEquals("", received(otherSession));
    }

    @Test public void windowFocusRecoveryDoesNotStealNativeEditorOrPaneFocus() {
        enabled = true;
        controller.windowFocusChanged(true);
        InputConnection old = terminal.onCreateInputConnection(new EditorInfo());
        old.setComposingText("old draft", 1);
        RecordingImm.clear();
        controller.windowFocusChanged(false);
        assertTrue(other.requestFocus());
        controller.windowFocusChanged(true);
        assertTrue(other.hasFocus());
        assertFalse(RecordingImm.restarts.contains(terminal));
        RecordingImm.clear();

        controller.windowFocusChanged(false);
        assertTrue(editor.requestFocus());
        InputConnection nativeInput = editor.onCreateInputConnection(new EditorInfo());
        nativeInput.setComposingText("native draft", 1);
        controller.windowFocusChanged(true);
        assertTrue(editor.hasFocus());
        assertTrue(RecordingImm.restarts.isEmpty());
        old.closeConnection();
        nativeInput.finishComposingText();
        assertEquals("native draft", editor.getText().toString());
        assertEquals("", received(session));
        assertEquals("", received(otherSession));
    }

    @Test public void reattachedViewThatMissedWindowGainCanStillRebindAfterSessionNavigation() {
        enabled = true;
        controller.windowFocusChanged(true);
        InputConnection old = terminal.onCreateInputConnection(new EditorInfo());
        old.setComposingText("old draft", 1);
        controller.windowFocusChanged(false);
        LinearLayout parent = (LinearLayout) terminal.getParent();
        int index = parent.indexOfChild(terminal);
        LinearLayout.LayoutParams params = (LinearLayout.LayoutParams) terminal.getLayoutParams();
        parent.removeView(terminal);
        controller.windowFocusChanged(true);
        parent.addView(terminal, index, params);
        assertTrue(terminal.requestFocus());
        assertTrue(terminal.hasWindowFocus());
        InputConnection reattached = terminal.onCreateInputConnection(new EditorInfo());
        reattached.setComposingText("reattached draft", 1);
        RecordingImm.clear();
        terminal.attachSession(otherSession);
        idle();
        assertEquals(1, RecordingImm.restarts.size());
        assertSame(terminal, RecordingImm.restarts.get(0));
        old.closeConnection();
        reattached.closeConnection();
        InputConnection current = terminal.onCreateInputConnection(new EditorInfo());
        current.commitText("reattached target", 1);
        assertEquals("", received(session));
        assertEquals("reattached target", received(otherSession));
    }

    @Test public void windowFocusRecoveryDoesNotAddNonHoneyboardLegacyRestart() {
        Settings.Secure.putString(activity.getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD,
            "com.example.ime/.Keyboard");
        controller.windowFocusChanged(true);
        InputConnection legacy = terminal.onCreateInputConnection(new EditorInfo());
        legacy.setComposingText("legacy draft", 1);
        RecordingImm.clear();
        controller.windowFocusChanged(false);
        controller.windowFocusChanged(true);
        assertTrue(RecordingImm.restarts.isEmpty());
        legacy.commitText("legacy commit", 1);
        assertEquals("legacy commit", received(session));
        assertNull(preview());
    }

    @Test public void deferredRestartCannotDiscardNewPreeditOnTheSameConnection() {
        enabled = true;
        InputConnection input = terminal.onCreateInputConnection(new EditorInfo());
        input.setComposingText("a", 1);
        terminal.onKeyDown(KeyEvent.KEYCODE_DPAD_LEFT, new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT));
        assertEquals("a\033[D", received(session));
        input.setComposingText("b", 1);
        RecordingImm.clear();
        idle();
        assertFalse(RecordingImm.restarts.contains(terminal));
        assertEquals("b", preview());
        input.finishComposingText();
        assertEquals("b", received(session));
    }

    @Test public void nullAndRapidSessionReplacementsRestartOnlyTheFinalFocusedDestination() {
        enabled = true;
        InputConnection input = terminal.onCreateInputConnection(new EditorInfo());
        input.setComposingText("not replayed", 1);
        RecordingImm.clear();
        terminal.attachSession(null);
        terminal.attachSession(otherSession);
        terminal.attachSession(session);
        idle();
        assertEquals(1, java.util.Collections.frequency(RecordingImm.restarts, terminal));
        assertSame(session, terminal.getCurrentSession());
        assertFalse(input.commitText("late", 1));
        assertEquals("", received(session));
        assertEquals("", received(otherSession));
    }

    @Test public void deferredRestartCannotDisruptPaneOrIndependentNativeEditorComposition() {
        enabled = true;
        InputConnection input = terminal.onCreateInputConnection(new EditorInfo());
        input.setComposingText("가", 1);
        terminal.onKeyDown(KeyEvent.KEYCODE_DPAD_LEFT, new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT));
        assertEquals("가\033[D", received(session));
        assertTrue(other.requestFocus());
        assertTrue(editor.requestFocus());
        RecordingImm.clear();
        idle();
        assertFalse(RecordingImm.restarts.contains(terminal));
        assertFalse(input.commitText("late", 1));
        InputConnection nativeInput = editor.onCreateInputConnection(new EditorInfo());
        nativeInput.setComposingText("native draft", 1);
        nativeInput.finishComposingText();
        assertEquals("native draft", editor.getText().toString());
        assertEquals("", received(session));
        assertEquals("", received(otherSession));
    }
}
