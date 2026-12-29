package com.termux.app.terminal;

import android.provider.Settings;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;

import org.junit.Test;

import static org.junit.Assert.*;

public class TerminalImePreferenceTest extends TerminalImeComposingFixture {
    @Test public void enablingPreferenceAfterLegacyWindowLossRequestsOnRebindOnReturn() {
        Settings.Secure.putString(activity.getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD,
            "com.example.ime/.Keyboard");
        controller.windowFocusChanged(true);
        InputConnection old = terminal.onCreateInputConnection(new EditorInfo());
        old.setComposingText("legacy draft", 1);
        RecordingImm.clear();
        controller.windowFocusChanged(false);
        enabled = true;
        terminal.refreshImeComposingPreference();
        assertTrue(RecordingImm.restarts.isEmpty());
        controller.windowFocusChanged(true);
        assertEquals(1, RecordingImm.restarts.size());
        assertSame(terminal, RecordingImm.restarts.get(0));
        // Prove the restart request before supplying the framework's replacement callback.
        EditorInfo attrs = new EditorInfo();
        InputConnection current = terminal.onCreateInputConnection(attrs);
        old.closeConnection();
        assertEquals("", received(session));
        assertEquals(0, attrs.initialSelStart);
        current.setComposingText("new draft", 1);
        assertEquals("new draft", preview());
        current.finishComposingText();
        assertEquals("new draft", received(session));
    }

    @Test public void naturalOnReplacementBeforeQueuedRecoveryCancelsOnlyTheOldLegacyDraft() {
        Settings.Secure.putString(activity.getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD,
            "com.example.ime/.Keyboard");
        InputConnection old = terminal.onCreateInputConnection(new EditorInfo());
        old.setComposingText("old draft", 1);
        enabled = true;
        terminal.refreshImeComposingPreference();
        InputConnection current = terminal.onCreateInputConnection(new EditorInfo());
        current.setComposingText("new draft", 1);
        old.closeConnection();
        idle();
        assertTrue("A naturally supplied ON connection supersedes the queued restart", RecordingImm.restarts.isEmpty());
        assertEquals("", received(session));
        assertEquals("new draft", preview());
        current.finishComposingText();
        assertEquals("new draft", received(session));
    }

    @Test public void queuedPreferenceRefreshCoalescesAndRechecksAnOffRoundTrip() {
        Settings.Secure.putString(activity.getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD,
            "com.example.ime/.Keyboard");
        InputConnection legacy = terminal.onCreateInputConnection(new EditorInfo());
        legacy.setComposingText("retained legacy", 1);
        enabled = true;
        terminal.refreshImeComposingPreference();
        terminal.refreshImeComposingPreference();
        enabled = false;
        idle();
        assertTrue("A cancelled enable must not manufacture an ordinary OFF restart", RecordingImm.restarts.isEmpty());
        legacy.closeConnection();
        assertEquals("No admitted enable means legacy closure is unchanged", "retained legacy", received(session));
        terminal.onCreateInputConnection(new EditorInfo());
        enabled = true;
        terminal.refreshImeComposingPreference();
        terminal.refreshImeComposingPreference();
        assertTrue(RecordingImm.restarts.isEmpty());
        idle();
        assertEquals(1, RecordingImm.restarts.size());
    }

    @Test public void preferenceRecoveryFollowsFinalSessionAndDoesNotStealANativeEditor() {
        Settings.Secure.putString(activity.getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD,
            "com.example.ime/.Keyboard");
        InputConnection old = terminal.onCreateInputConnection(new EditorInfo());
        old.setComposingText("old draft", 1);
        enabled = true;
        terminal.refreshImeComposingPreference();
        terminal.attachSession(null);
        terminal.refreshImeComposingPreference();
        terminal.attachSession(otherSession);
        terminal.refreshImeComposingPreference();
        terminal.refreshImeComposingPreference();
        idle();
        assertEquals(1, RecordingImm.restarts.size());
        assertSame(otherSession, terminal.getCurrentSession());
        old.closeConnection();
        InputConnection current = terminal.onCreateInputConnection(new EditorInfo());
        current.setComposingText("new draft", 1);
        RecordingImm.clear();
        enabled = false;
        terminal.refreshImeComposingPreference();
        assertTrue(editor.requestFocus());
        InputConnection nativeInput = editor.onCreateInputConnection(new EditorInfo());
        nativeInput.setComposingText("native draft", 1);
        idle();
        assertTrue(RecordingImm.restarts.isEmpty());
        assertTrue(editor.hasFocus());
        assertEquals("native draft", editor.getText().toString());
        assertEquals("", received(session));
        assertEquals("", received(otherSession));
    }

    @Test public void enablingPreferenceWhileTheWindowHasNoSessionWaitsForARealTarget() {
        Settings.Secure.putString(activity.getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD,
            "com.example.ime/.Keyboard");
        controller.windowFocusChanged(true);
        terminal.onCreateInputConnection(new EditorInfo());
        controller.windowFocusChanged(false);
        terminal.attachSession(null);
        enabled = true;
        terminal.refreshImeComposingPreference();
        controller.windowFocusChanged(true);
        assertTrue(RecordingImm.restarts.isEmpty());
        terminal.attachSession(otherSession);
        idle();
        assertEquals(1, RecordingImm.restarts.size());
        InputConnection current = terminal.onCreateInputConnection(new EditorInfo());
        current.setComposingText("on draft", 1);
        RecordingImm.clear();
        controller.windowFocusChanged(false);
        enabled = false;
        terminal.refreshImeComposingPreference();
        assertTrue(RecordingImm.restarts.isEmpty());
        controller.windowFocusChanged(true);
        assertEquals(1, RecordingImm.restarts.size());
        current.closeConnection();
        InputConnection off = terminal.onCreateInputConnection(new EditorInfo());
        off.setComposingText("off draft", 1);
        assertNull(preview());
        off.finishComposingText();
        assertEquals("off draft", received(otherSession));
        assertEquals("", received(session));
    }

    @Test public void admittedOnRebindCancelsOldLegacyDraftEvenAfterPreferenceReturnsOff() {
        Settings.Secure.putString(activity.getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD,
            "com.example.ime/.Keyboard");
        controller.windowFocusChanged(true);
        InputConnection old = terminal.onCreateInputConnection(new EditorInfo());
        old.setComposingText("old legacy draft", 1);
        controller.windowFocusChanged(false);
        enabled = true;
        controller.windowFocusChanged(true);
        assertEquals(1, RecordingImm.restarts.size());
        enabled = false;
        InputConnection off = terminal.onCreateInputConnection(new EditorInfo());
        old.closeConnection();
        assertEquals("", received(session));
        off.setComposingText("current OFF draft", 1);
        off.closeConnection();
        assertEquals("current OFF draft", received(session));
    }
}
