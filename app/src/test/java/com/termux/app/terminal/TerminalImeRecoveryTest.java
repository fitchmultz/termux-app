package com.termux.app.terminal;

import android.view.KeyEvent;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.ExtractedTextRequest;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.LinearLayout;

import org.junit.Test;
import org.robolectric.Shadows;

import static org.junit.Assert.*;

/** Window focus, view lifecycle, and deferred IME restart recovery. */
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
            assertNull(old.getExtractedText(new ExtractedTextRequest(), 0));
            assertFalse(old.finishComposingText());
            assertEquals("", received(session));
        }

        controller.windowFocusChanged(true);
        assertTrue(terminal.hasWindowFocus());
        assertFalse(Shadows.shadowOf(imm).isSoftInputVisible());
        assertEquals("", received(session));
        assertEquals("", received(otherSession));

        if (composing) {
            assertSingleRestart();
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
        assertSingleRestart();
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
        assertSingleRestart();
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
        assertSingleRestart();
        old.closeConnection();
        InputConnection current = terminal.onCreateInputConnection(new EditorInfo());
        assertTrue(current.commitText("recovered", 1));
        assertEquals("recovered", received(session));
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
        assertSingleRestart();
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
        assertSingleRestart();
        old.closeConnection();
        reattached.closeConnection();
        InputConnection current = terminal.onCreateInputConnection(new EditorInfo());
        current.commitText("reattached target", 1);
        assertEquals("", received(session));
        assertEquals("reattached target", received(otherSession));
    }

    @Test public void windowFocusRecoveryDoesNotAddNonHoneyboardLegacyRestart() {
        setDefaultIme("com.example.ime/.Keyboard");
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
