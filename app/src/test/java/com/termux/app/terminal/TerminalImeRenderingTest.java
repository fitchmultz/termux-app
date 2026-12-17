package com.termux.app.terminal;

import android.graphics.Bitmap;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;

import com.termux.terminal.TextStyle;

import org.junit.Rule;
import org.junit.Test;

import static org.junit.Assert.*;

public class TerminalImeRenderingTest extends TerminalImeComposingFixture {
    @Rule public final TestArtifacts artifacts = new TestArtifacts();

    /**
     * Synthetic candidate OFF/ON evidence through the actual served InputConnection and
     * TerminalView draw path. This is neither a Fold16 baseline nor a physical-device capture.
     * The client flag is test-local; no app, shared Pi, or device preference is changed.
     */
    @Test public void captureSyntheticCandidateCjkPreeditOffAndOn() throws Exception {
        Bitmap off = captureSyntheticCandidatePreedit(false);
        Bitmap on = captureSyntheticCandidatePreedit(true);
        // Compare only the prompt's preedit area, not the deliberately different mode label.
        int left = (int) Math.floor(4 * terminal.mRenderer.getFontWidth());
        int top = 8 * terminal.mRenderer.getFontLineSpacing();
        int right = (int) Math.ceil(24 * terminal.mRenderer.getFontWidth());
        int bottom = top + 2 * terminal.mRenderer.getFontLineSpacing();
        boolean changedAtPrompt = false;
        for (int y = top; y < bottom && !changedAtPrompt; y++) {
            for (int x = left; x < right; x++) {
                if (off.getPixel(x, y) != on.getPixel(x, y)) {
                    changedAtPrompt = true;
                    break;
                }
            }
        }
        assertTrue("Opt-in preedit must change native pixels at the completed prompt", changedAtPrompt);
    }

    private Bitmap captureSyntheticCandidatePreedit(boolean optIn) throws Exception {
        enabled = optIn;
        terminal.refreshImeComposingPreference();
        idle();
        assertTrue(terminal.requestFocus());
        assertTrue(terminal.hasFocus());
        terminal.setTerminalCursorBlinkerRate(0);
        terminal.setTerminalCursorBlinkerState(false, false);
        // Finish the terminal frame before requesting composition: the preview must use this
        // completed cursor/palette, not a hand-positioned string or a live partial snapshot.
        output("\033[?2026h\033[2J\033[H\033]10;#d5deeb\007\033]11;#101923\007"
            + "\033[1;36mSYNTHETIC CANDIDATE / CJK PREEDIT " + (optIn ? "ON" : "OFF") + "\033[0m\r\n"
            + "\033[90mNative TerminalView / not a physical-device capture\033[0m\r\n\r\n"
            + "\033[32m$ \033[0mpython greeting.py\r\n"
            + "\033[90m# The draft is held by the IME, not sent to the PTY.\033[0m\r\n"
            + "\033[36mprint\033[0m(\033[33m\"Choose a greeting\"\033[0m)\r\n\r\n"
            + "\033[90mWaiting for uncommitted CJK input at this prompt:\033[0m\r\n"
            + "\033[32m>>> \033[0m\033[?2026l");
        terminal.onScreenUpdated();
        terminal.setBackgroundColor(session.getEmulator().getPalette()[TextStyle.COLOR_INDEX_BACKGROUND]);
        assertFalse(session.getEmulator().isSynchronizedOutputActive());
        assertEquals(8, session.getEmulator().getRendererState().getCursorRow());
        assertEquals(4, session.getEmulator().getRendererState().getCursorCol());
        assertEquals(0, terminal.getTopRow());

        String draft = "한글 漢字 かな";
        InputConnection input = terminal.onCreateInputConnection(new EditorInfo());
        assertTrue(input.setComposingText(draft, 1));
        idle();
        if (optIn) assertEquals(draft, preview());
        else assertNull(preview());
        assertEquals("Preedit must remain uncommitted in both modes", "", received(session));
        assertFalse(session.getEmulator().getScreen().getTranscriptText().contains(draft));
        assertEquals(8, session.getEmulator().getRendererState().getCursorRow());
        assertEquals(4, session.getEmulator().getRendererState().getCursorCol());

        Bitmap bitmap = artifacts.render(terminal);
        artifacts.capture(bitmap, "ime-preedit-" + (optIn ? "on" : "off"));
        return bitmap;
    }

    @Test public void composingOverlayUsesCompletedCursorPaletteAndStyleDuringSynchronizedOutput() {
        enabled = true;
        InputConnection input = terminal.onCreateInputConnection(new EditorInfo());
        input.setComposingText("漢字😀é", 1);
        input.setSelection(1, 1);
        Bitmap completed = artifacts.render(terminal);
        input.setSelection(2, 2);
        output("\033[?2026h\033[3;12H\033[7m\033]10;#00ff00\007\033]11;#ff0000\007");
        assertTrue(session.getEmulator().isSynchronizedOutputActive());
        input.setSelection(1, 1);
        Bitmap during = artifacts.render(terminal);
        assertTrue("IME redraw may move its own cursor, but must not expose live terminal state", completed.sameAs(during));
        output("\033[?2026l");
        Bitmap finished = artifacts.render(terminal);
        assertFalse(completed.sameAs(finished));
        assertEquals("", received(session));
    }
}
