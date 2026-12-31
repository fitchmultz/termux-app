package com.termux.app.terminal;

import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.ExtractedTextRequest;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;

import org.junit.Test;
import org.robolectric.Shadows;

import static org.junit.Assert.*;

/** Real terminal connections and an independent native EditText, without a child PTY. */
public class TerminalHoneyboardInputTest extends TerminalImeComposingFixture {
    private void monitor(InputConnection input, int token) {
        ExtractedTextRequest request = new ExtractedTextRequest();
        request.token = token;
        ExtractedText text = input.getExtractedText(request, InputConnection.GET_EXTRACTED_TEXT_MONITOR);
        assertNotNull(text);
        assertEquals("xx", text.text.toString());
        assertEquals(1, text.selectionStart);
        assertEquals(1, text.selectionEnd);
    }

    private void assertVirtualExtracted(int token) {
        assertTrue(RecordingImm.extractedTokens.contains(token));
        assertNotNull(RecordingImm.extracted);
        assertEquals("xx", RecordingImm.extracted.text.toString());
        assertEquals(1, RecordingImm.extracted.selectionStart);
        assertEquals(1, RecordingImm.extracted.selectionEnd);
    }

    @Test public void virtualBoundariesAreMetadataAndPreserveSamsungInputFlags() {
        EditorInfo attrs = new EditorInfo();
        InputConnection input = terminal.onCreateInputConnection(attrs);
        assertEquals(android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD |
            android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, attrs.inputType);
        assertEquals(1, attrs.initialSelStart);
        assertEquals(1, attrs.initialSelEnd);
        assertEquals("x", attrs.getInitialTextBeforeCursor(1, 0).toString());
        assertEquals("x", attrs.getInitialTextAfterCursor(1, 0).toString());
        assertEquals("x", input.getTextBeforeCursor(100, 0).toString());
        assertEquals("x", input.getTextAfterCursor(100, 0).toString());
        assertEquals("", input.getTextBeforeCursor(0, 0).toString());
        assertNull(input.getSelectedText(0));
        monitor(input, 17);
        input.commitText("hello", 1);
        assertEquals("hello", received(session));
        idle();
        assertTrue(RecordingImm.selections.contains(terminal));
        assertVirtualExtracted(17);
        input.setComposingText("한", 1);
        input.finishComposingText();
        assertEquals("한", received(session));
        input.deleteSurroundingText(2, 0);
        assertEquals("IMM key dispatch must remain asynchronous", "", received(session));
        idle();
        assertEquals("\u007f\u007f", received(session));
        assertEquals("", received(otherSession));
    }

    @Test public void focusedSessionNavigationRestartsHoneyboardWithoutShowingTheKeyboard() {
        InputConnection old = terminal.onCreateInputConnection(new EditorInfo());
        old.setComposingText("old draft", 1);
        monitor(old, 41);
        InputMethodManager imm = activity.getSystemService(InputMethodManager.class);
        assertFalse(Shadows.shadowOf(imm).isSoftInputVisible());
        RecordingImm.clear();
        assertTrue(terminal.attachSession(otherSession));
        assertTrue(terminal.hasFocus());
        idle();
        assertSingleRestart();
        assertFalse(Shadows.shadowOf(imm).isSoftInputVisible());
        assertTrue(RecordingImm.selections.isEmpty());
        assertTrue(RecordingImm.extractedTokens.isEmpty());

        // restartInput is recorded, not a fake framework rebind. Supply Android's new callback.
        EditorInfo attrs = new EditorInfo();
        InputConnection current = terminal.onCreateInputConnection(attrs);
        old.closeConnection();
        assertEquals("", received(session));
        assertEquals("", received(otherSession));
        assertEquals(1, attrs.initialSelStart);
        assertEquals(1, attrs.initialSelEnd);
        assertEquals("x", current.getTextBeforeCursor(1, 0).toString());
        assertEquals("x", current.getTextAfterCursor(1, 0).toString());
        monitor(current, 42);
        current.commitText("new target", 1);
        idle();
        assertVirtualExtracted(42);
        assertFalse(RecordingImm.extractedTokens.contains(41));
        assertEquals("", received(session));
        assertEquals("new target", received(otherSession));
    }

    @Test public void nullAndRapidSessionReplacementsRestartOnlyTheFinalFocusedDestination() {
        InputConnection old = terminal.onCreateInputConnection(new EditorInfo());
        old.setComposingText("old draft", 1);
        RecordingImm.clear();
        terminal.attachSession(null);
        terminal.attachSession(otherSession);
        terminal.attachSession(session);
        idle();
        assertSingleRestart();
        assertSame(session, terminal.getCurrentSession());
        old.closeConnection();
        assertEquals("", received(session));
        assertEquals("", received(otherSession));

        InputConnection current = terminal.onCreateInputConnection(new EditorInfo());
        assertEquals("x", current.getTextAfterCursor(1, 0).toString());
        current.commitText("final target", 1);
        assertEquals("final target", received(session));
        assertEquals("", received(otherSession));
    }

    @Test public void queuedSessionRestartCannotStealPaneOrNativeEditorFocus() {
        InputConnection old = terminal.onCreateInputConnection(new EditorInfo());
        old.setComposingText("old draft", 1);
        RecordingImm.clear();
        terminal.attachSession(otherSession);
        assertTrue(other.requestFocus());
        idle();
        assertTrue(RecordingImm.restarts.isEmpty());
        old.closeConnection();

        InputConnection otherInput = other.onCreateInputConnection(new EditorInfo());
        otherInput.setComposingText("other draft", 1);
        other.attachSession(session);
        assertTrue(editor.requestFocus());
        InputConnection nativeInput = editor.onCreateInputConnection(new EditorInfo());
        nativeInput.setComposingText("native draft", 1);
        idle();
        assertTrue(RecordingImm.restarts.isEmpty());
        otherInput.closeConnection();
        assertEquals("native draft", editor.getText().toString());
        assertEquals("", received(session));
        assertEquals("", received(otherSession));
    }

    @Test public void nonHoneyboardSessionNavigationRebindsOffInputToTheNewSession() {
        setDefaultIme("com.example.keyboard/.Ime");
        controller.windowFocusChanged(true);
        InputConnection input = terminal.onCreateInputConnection(new EditorInfo());
        input.setComposingText("normal close", 1);
        input.closeConnection();
        assertEquals("normal close", received(session));
        InputConnection old = terminal.onCreateInputConnection(new EditorInfo());
        old.setComposingText("legacy draft", 1);
        RecordingImm.clear();
        assertTrue(terminal.attachSession(otherSession));
        assertFalse(old.commitText("stale", 1));
        idle();
        assertSingleRestart();

        // Supply Android's replacement callback only for the view that requested a restart.
        EditorInfo attrs = new EditorInfo();
        InputConnection current = RecordingImm.restarts.get(0).onCreateInputConnection(attrs);
        assertEquals(-1, attrs.initialSelStart);
        assertFalse(old.commitText("late", 1));
        old.closeConnection();
        assertTrue(current.commitText("abc", 1));
        assertEquals("", received(session));
        assertEquals("abc", received(otherSession));
    }

    @Test public void otherInputMethodsRetainRealEditableSelectionAndComposition() {
        setDefaultIme("com.example.keyboard/.Ime");
        EditorInfo attrs = new EditorInfo();
        InputConnection input = terminal.onCreateInputConnection(attrs);
        assertEquals(-1, attrs.initialSelStart);
        input.setComposingText("ab", 1);
        input.setSelection(1, 1);
        assertEquals("a", input.getTextBeforeCursor(10, 0).toString());
        assertEquals("b", input.getTextAfterCursor(10, 0).toString());
        input.finishComposingText();
        assertEquals("ab", received(session));
        idle();
        assertFalse(RecordingImm.selections.contains(terminal));
    }

    @Test public void replacedClosedAndReattachedConnectionsCannotPublishQueuedMetadata() {
        InputConnection first = terminal.onCreateInputConnection(new EditorInfo());
        monitor(first, 11);
        first.commitText("a", 1);
        InputConnection second = terminal.onCreateInputConnection(new EditorInfo());
        monitor(second, 22);
        second.commitText("b", 1);
        second.closeConnection();
        InputConnection third = terminal.onCreateInputConnection(new EditorInfo());
        monitor(third, 33);
        third.commitText("c", 1);
        terminal.attachSession(otherSession);
        idle();
        assertFalse(RecordingImm.selections.contains(terminal));
        assertTrue(RecordingImm.extractedTokens.isEmpty());
        assertEquals("abc", received(session));
        assertEquals("", received(otherSession));
    }

    @Test public void paneAndNativeEditorFocusDoNotReuseAnOldTerminalVirtualContext() {
        InputConnection input = terminal.onCreateInputConnection(new EditorInfo());
        monitor(input, 44);
        input.commitText("one", 1);
        assertTrue(other.requestFocus());
        idle();
        assertFalse(RecordingImm.selections.contains(terminal));
        InputConnection otherInput = other.onCreateInputConnection(new EditorInfo());
        assertEquals("x", otherInput.getTextAfterCursor(1, 0).toString());
        otherInput.commitText("two", 1);
        assertTrue(editor.requestFocus());
        idle();
        assertFalse(RecordingImm.selections.contains(other));
        EditorInfo ignoredTerminalAttrs = new EditorInfo();
        InputConnection unselected = other.onCreateInputConnection(ignoredTerminalAttrs);
        assertEquals(-1, ignoredTerminalAttrs.initialSelStart);
        assertEquals("", unselected.getTextAfterCursor(1, 0).toString());
        InputConnection editorInput = editor.onCreateInputConnection(new EditorInfo());
        assertNotNull(editorInput);
        editorInput.setComposingText("native draft", 1);
        editorInput.finishComposingText();
        assertEquals("native draft", editor.getText().toString());
        assertEquals("one", received(session));
        assertEquals("two", received(otherSession));
    }
}
