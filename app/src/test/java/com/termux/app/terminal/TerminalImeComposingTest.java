package com.termux.app.terminal;

import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.Spanned;
import android.view.KeyEvent;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.ExtractedTextRequest;
import android.view.inputmethod.InputConnection;

import org.junit.Test;
import org.robolectric.util.ReflectionHelpers;

import static org.junit.Assert.*;

public class TerminalImeComposingTest extends TerminalImeComposingFixture {
    private int previewCursor() { return ReflectionHelpers.getField(imeConnection(), "previewCursor"); }

    @Test public void offPreservesLegacyInputTypesFinishAndNoPreview() {
        EditorInfo attrs = new EditorInfo();
        InputConnection input = terminal.onCreateInputConnection(attrs);
        assertEquals(InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, attrs.inputType);
        input.setComposingText("world", 1);
        assertNull(preview());
        input.finishComposingText();
        assertEquals("world", received(session));
        input.commitText("\n", 1);
        assertEquals("\r", received(session));
        enforce = false;
        input = terminal.onCreateInputConnection(attrs = new EditorInfo());
        assertEquals(InputType.TYPE_NULL, attrs.inputType);
        input.setComposingText("legacy", 1);
        input.finishComposingText();
        assertEquals("legacy", received(session));
        assertNull(preview());
    }

    @Test public void offDoesNotAddLegacyImeRestartAndStaleHoneyboardCloseCannotFlushIntoNewSession() {
        Settings.Secure.putString(activity.getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD, "com.example.ime/.Keyboard");
        InputConnection legacy = terminal.onCreateInputConnection(new EditorInfo());
        legacy.setComposingText("legacy draft", 1);
        RecordingImm.clear();
        terminal.attachSession(otherSession);
        idle();
        assertTrue("OFF non-Honeyboard input must not gain session-change restarts", RecordingImm.restarts.isEmpty());
        Settings.Secure.putString(activity.getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD,
            "com.samsung.android.honeyboard/.service.HoneyBoardService");
        InputConnection honeyboard = terminal.onCreateInputConnection(new EditorInfo());
        honeyboard.setComposingText("old Honeyboard draft", 1);
        terminal.attachSession(session);
        honeyboard.closeConnection();
        idle();
        assertEquals("", received(session));
        assertEquals("", received(otherSession));
    }

    @Test public void onUsesRealComposingSpansAndSelectionEvenWithHoneyboard() {
        enabled = true;
        EditorInfo attrs = new EditorInfo();
        InputConnection input = terminal.onCreateInputConnection(attrs);
        assertEquals(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_NORMAL | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
            attrs.inputType);
        assertEquals(0, attrs.initialSelStart);
        assertEquals("", input.getTextAfterCursor(10, 0).toString());
        String composing = "한字😀";
        input.setComposingText(composing, 1);
        assertEquals(composing, preview());
        input.setSelection(1, 1);
        assertEquals(1, previewCursor());
        assertEquals("한", input.getTextBeforeCursor(10, 0).toString());
        assertEquals("字😀", input.getTextAfterCursor(10, 0).toString());
        ExtractedTextRequest request = new ExtractedTextRequest();
        request.token = 19;
        ExtractedText text = input.getExtractedText(request, InputConnection.GET_EXTRACTED_TEXT_MONITOR);
        assertEquals(composing, text.text.toString());
        assertEquals(1, text.selectionStart);
        terminal.onKeyDown(KeyEvent.KEYCODE_SHIFT_LEFT, new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SHIFT_LEFT));
        assertEquals(composing, preview());
        assertEquals("", received(session));
        idle();
        assertEquals(0, RecordingImm.composingStart);
        assertEquals(composing.length(), RecordingImm.composingEnd);
        assertEquals(1, RecordingImm.selectionStart);
        assertEquals(composing, RecordingImm.extracted.text.toString());
        input.commitText("韓字", 1);
        assertEquals("韓字", received(session));
        assertNull(preview());
        input.finishComposingText();
        assertEquals("", received(session));
    }

    @Test public void composingRegionAndDeletionFollowEditableStateWithoutPtyBackspaces() {
        enabled = true;
        InputConnection input = terminal.onCreateInputConnection(new EditorInfo());
        input.setComposingText("abc", 1);
        input.setComposingRegion(1, 3);
        input.setSelection(2, 2);
        assertEquals("bc", preview());
        assertEquals(1, previewCursor());
        input.deleteSurroundingText(1, 0);
        assertEquals("bc", preview());
        assertEquals("", received(session));
        input.finishComposingText();
        assertEquals("bc", received(session));
        input.deleteSurroundingTextInCodePoints(1, 0);
        assertEquals("IMM key dispatch must remain asynchronous", "", received(session));
        idle();
        assertEquals("Code-point Backspace outside preedit must reach the terminal", "\u007f", received(session));
        input.commitText("😀", 1);
        assertEquals("😀", received(session));
        input.deleteSurroundingTextInCodePoints(1, 0);
        assertEquals("", received(session));
        idle();
        assertEquals("\u007f", received(session));
        input.setComposingText("", 1);
        assertNull(preview());
        input.finishComposingText();
        assertEquals("", received(session));
    }

    @Test public void collapsedAndClippedComposingRegionsFinishPendingTextBeforeEitherBackspaceApi() {
        enabled = true;
        int[][] regions = {{0, 0}, {1, 1}, {3, 3}, {-7, -1}, {8, 12}, {12, 8}};
        for (int[] region : regions) {
            for (boolean codePoints : new boolean[]{false, true}) {
                InputConnection input = terminal.onCreateInputConnection(new EditorInfo());
                input.setComposingText("abc", 1);
                assertEquals("", received(session));
                assertTrue(input.setComposingRegion(region[0], region[1]));
                Editable editable = ((BaseInputConnection) input).getEditable();
                assertEquals("No invisible pending text may remain after a collapsed region", 0, editable.length());
                assertNull(preview());
                assertEquals(-1, BaseInputConnection.getComposingSpanStart(editable));
                assertEquals(-1, BaseInputConnection.getComposingSpanEnd(editable));
                input.finishComposingText();
                terminal.onKeyDown(KeyEvent.KEYCODE_DPAD_LEFT,
                    new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT));
                assertTrue(codePoints ? input.deleteSurroundingTextInCodePoints(1, 0) : input.deleteSurroundingText(1, 0));
                assertEquals("Text must precede navigation, with no duplicate finish or early Backspace", "abc\033[D", received(session));
                idle();
                assertEquals("\u007f", received(session));
                input.finishComposingText();
                assertEquals("", received(session));
                input.commitText("next", 1);
                assertEquals("next", received(session));
                assertEquals("", received(otherSession));
            }
        }
    }

    @Test public void ordinaryReversedComposingRegionsStayActiveAndEmptyRegionsDoNotSendText() {
        enabled = true;
        int[][] regions = {{0, 2}, {2, 0}, {1, 3}, {3, 1}, {5, -2}};
        String[] previews = {"ab", "ab", "bc", "bc", "abc"};
        for (int i = 0; i < regions.length; i++) {
            InputConnection input = terminal.onCreateInputConnection(new EditorInfo());
            input.setComposingText("abc", 1);
            assertTrue(input.setComposingRegion(regions[i][0], regions[i][1]));
            assertEquals(previews[i], preview());
            assertEquals("abc", ((BaseInputConnection) input).getEditable().toString());
            assertEquals("", received(session));
            input.finishComposingText();
            assertEquals("abc", received(session));
            input.finishComposingText();
            assertTrue(input.setComposingRegion(regions[i][0], regions[i][1]));
            assertNull(preview());
            assertEquals(0, ((BaseInputConnection) input).getEditable().length());
            assertEquals("", received(session));
        }
    }

    @Test public void emptyReplacementOfAPartialCompositionDoesNotHideItsPendingPrefixOrSuffix() {
        enabled = true;
        int[][] regions = {{0, 2}, {1, 2}, {1, 3}};
        String[] retained = {"c", "ac", "a"};
        for (int i = 0; i < regions.length; i++) {
            InputConnection input = terminal.onCreateInputConnection(new EditorInfo());
            input.setComposingText("abc", 1);
            input.setComposingRegion(regions[i][0], regions[i][1]);
            input.setComposingText("", 1);
            assertEquals(retained[i], received(session));
            assertEquals(0, ((BaseInputConnection) input).getEditable().length());
            assertNull(preview());
            input.finishComposingText();
            assertEquals("", received(session));
            assertTerminalBackspace(input, true);
        }
        InputConnection input = terminal.onCreateInputConnection(new EditorInfo());
        input.setComposingText("abc", 1);
        input.setComposingText("", 1);
        input.finishComposingText();
        assertEquals("Replacing the entire draft with empty text remains cancellation", "", received(session));
    }

    @Test public void collapsedRegionFinalizationPreservesOffAndStaleConnectionCancellation() {
        for (String ime : new String[]{"com.example.ime/.Keyboard", "com.samsung.android.honeyboard/.Ime"}) {
            Settings.Secure.putString(activity.getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD, ime);
            InputConnection off = terminal.onCreateInputConnection(new EditorInfo());
            off.setComposingText("legacy", 1);
            off.setComposingRegion(1, 1);
            assertEquals("legacy", ((BaseInputConnection) off).getEditable().toString());
            assertEquals("", received(session));
            off.finishComposingText();
            assertEquals("legacy", received(session));
        }
        enabled = true;
        InputConnection old = terminal.onCreateInputConnection(new EditorInfo());
        old.setComposingText("cancelled", 1);
        terminal.attachSession(otherSession);
        assertFalse(old.setComposingRegion(0, 0));
        assertFalse(old.setComposingText("", 1));
        old.closeConnection();
        assertEquals("", received(session));
        assertEquals("", received(otherSession));
    }

    @Test public void emptyComposingTextAndRegionUseTerminalBackspaceForBothDeletionApis() {
        enabled = true;
        for (boolean emptyRegion : new boolean[]{false, true}) {
            for (boolean codePoints : new boolean[]{false, true}) {
                InputConnection input = terminal.onCreateInputConnection(new EditorInfo());
                if (emptyRegion) {
                    assertTrue(input.setComposingRegion(0, 0));
                } else {
                    assertTrue(input.setComposingText("draft", 1));
                    assertTrue(input.setComposingText("", 1));
                }
                Editable editable = ((BaseInputConnection) input).getEditable();
                assertEquals(0, editable.length());
                // AOSP's default builder rejects zero-length EXCLUSIVE_EXCLUSIVE spans.
                assertEquals(-1, BaseInputConnection.getComposingSpanStart(editable));
                assertEquals(-1, BaseInputConnection.getComposingSpanEnd(editable));
                assertNull(preview());
                assertTerminalBackspace(input, codePoints);
            }
        }
    }

    @Test public void syntheticZeroLengthComposingMarkerDoesNotSuppressEitherTerminalBackspaceApi() {
        enabled = true;
        for (boolean codePoints : new boolean[]{false, true}) {
            InputConnection input = terminal.onCreateInputConnection(new EditorInfo());
            assertTrue(input.setComposingText("draft", 1));
            Editable editable = ((BaseInputConnection) input).getEditable();
            // Defensive synthetic state, not a claim that ordinary empty composing APIs create it.
            // Retain the real framework COMPOSING marker with flags that permit an empty span.
            for (Object span : editable.getSpans(0, editable.length(), Object.class)) {
                if ((editable.getSpanFlags(span) & Spanned.SPAN_COMPOSING) != 0)
                    editable.setSpan(span, 0, 0, Spanned.SPAN_INCLUSIVE_INCLUSIVE | Spanned.SPAN_COMPOSING);
            }
            editable.clear();
            assertEquals(0, BaseInputConnection.getComposingSpanStart(editable));
            assertEquals(0, BaseInputConnection.getComposingSpanEnd(editable));
            assertTrue(input.setSelection(0, 0));
            assertNull(preview());
            assertTerminalBackspace(input, codePoints);
        }
    }

    @Test public void activeComposingCodePointDeletionPreservesSurrogatesAndDoesNotSendPtyBackspaces() {
        enabled = true;
        InputConnection input = terminal.onCreateInputConnection(new EditorInfo());
        input.setComposingText("😀字", 1);
        input.setComposingRegion(2, 3);
        input.setSelection(3, 3);
        input.deleteSurroundingTextInCodePoints(1, 0);
        assertEquals("字", ((BaseInputConnection) input).getEditable().toString());
        assertEquals("字", preview());
        idle();
        assertEquals("", received(session));
        input.finishComposingText();
        assertEquals("字", received(session));
    }

    @Test public void offKeepsLegacyEmptyCompositionDeletionBehavior() {
        InputConnection input = terminal.onCreateInputConnection(new EditorInfo());
        input.setComposingText("", 1);
        assertTerminalBackspace(input, false);
        input.deleteSurroundingTextInCodePoints(1, 0);
        idle();
        assertEquals("", received(session));
    }

    @Test public void negotiatedLiteralControlsPasteAndBypassNavigationCommitExactlyOnce() {
        enabled = true;
        InputConnection input = terminal.onCreateInputConnection(new EditorInfo());
        for (int flags : new int[]{1, 7}) {
            output("\033[>" + flags + "u\033[?2004h");
            input.setComposingText("한\t\n", 1);
            input.finishComposingText();
            assertEquals("한\t\r", received(session));
            input.commitText("\n", 1);
            assertEquals("\r", received(session));
            input.commitText("first\nsecond", 1);
            assertEquals("\033[200~first\rsecond\033[201~", received(session));
            input.setComposingText("가", 1);
            terminal.onKeyDown(KeyEvent.KEYCODE_DPAD_LEFT, new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT));
            assertEquals("가\033[D", received(session));
            input.finishComposingText();
            assertEquals("", received(session));
            terminal.onKeyDown(KeyEvent.KEYCODE_ENTER,
                new KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0, KeyEvent.META_SHIFT_ON));
            assertEquals("\033[13;2u", received(session));
            output("\033[<u");
        }
    }
}
