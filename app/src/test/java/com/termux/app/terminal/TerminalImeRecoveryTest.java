package com.termux.app.terminal;

import android.provider.Settings;
import android.view.KeyEvent;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.LinearLayout;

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
        else assertEquals("", old.getTextAfterCursor(1, 0).toString());

        controller.windowFocusChanged(true);
        assertTrue(terminal.hasWindowFocus());
        assertEquals(1, RecordingImm.restarts.size());
        assertSame(terminal, RecordingImm.restarts.get(0));
        assertFalse(Shadows.shadowOf(imm).isSoftInputVisible());
        assertEquals("", received(session));
        assertEquals("", received(otherSession));

        // Only after proving production requested restart, supply Android's replacement callback.
        // The recording shadow does not emulate system IMM rebinding or keyboard visibility policy.
        EditorInfo attrs = new EditorInfo();
        InputConnection current = terminal.onCreateInputConnection(attrs);
        old.closeConnection();
        assertEquals("", received(session));
        if (composing) {
            assertEquals(0, attrs.initialSelStart);
            current.setComposingText("new draft", 1);
            assertEquals("new draft", preview());
            current.finishComposingText();
            assertEquals("new draft", received(session));
        } else {
            assertEquals(1, attrs.initialSelStart);
            assertEquals("x", current.getTextBeforeCursor(1, 0).toString());
            assertEquals("x", current.getTextAfterCursor(1, 0).toString());
            current.commitText("new target", 1);
            assertEquals("new target", received(session));
        }
        assertTerminalBackspace(current, false);
    }

    @Test public void windowFocusRegainRequestsComposingRecoveryWithoutReplayingDraftOrShowingKeyboard() {
        assertWindowFocusRecovery(true);
    }

    @Test public void windowFocusRegainRequestsHoneyboardMetadataRecoveryWithoutShowingKeyboard() {
        assertWindowFocusRecovery(false);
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
