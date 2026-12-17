package com.termux.app.terminal;

import android.content.Context;
import android.content.SharedPreferences;
import android.provider.Settings;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;

import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;
import com.termux.shared.termux.settings.preferences.TermuxPreferenceConstants.TERMUX_APP;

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

    @Test public void preferenceDefaultsOffAndRefreshDoesNotStealEditorFocus() throws Exception {
        // Prime the shared preference map before build opens it in two modes.
        Context packageContext = activity.createPackageContext(TermuxConstants.TERMUX_PACKAGE_NAME,
            Context.CONTEXT_RESTRICTED);
        assertEquals(TermuxConstants.TERMUX_PACKAGE_NAME, packageContext.getPackageName());
        SharedPreferences primed = packageContext.getSharedPreferences(
            TermuxConstants.TERMUX_DEFAULT_PREFERENCES_FILE_BASENAME_WITHOUT_EXTENSION, Context.MODE_PRIVATE);
        assertTrue("The isolated preference fixture must start empty", primed.getAll().isEmpty());
        assertFalse(primed.contains(TERMUX_APP.KEY_IME_COMPOSING_ENABLED));
        TermuxAppSharedPreferences preferences = TermuxAppSharedPreferences.build(activity, true);
        assertNotNull(preferences);
        assertSame("The initial-load barrier must cover the production preference backend",
            primed, preferences.getSharedPreferences());
        assertFalse(preferences.isImeComposingEnabled());
        preferences.setImeComposingEnabled(true);
        assertTrue(preferences.isImeComposingEnabled());
        preferences.setImeComposingEnabled(false);
        assertFalse(preferences.isImeComposingEnabled());
        terminal.onCreateInputConnection(new EditorInfo());
        enabled = true;
        terminal.refreshImeComposingPreference();
        idle();
        assertTrue(RecordingImm.restarts.contains(terminal));
        terminal.onCreateInputConnection(new EditorInfo());
        assertTrue(editor.requestFocus());
        RecordingImm.clear();
        enabled = false;
        terminal.refreshImeComposingPreference();
        assertTrue(editor.hasFocus());
        assertTrue(RecordingImm.restarts.isEmpty());
    }
}
