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

    @Test public void composingPreeditChangesPromptPixelsOnlyWhenEnabled() {
        output("\033[?25l$ ");
        terminal.setBackgroundColor(session.getEmulator().getPalette()[TextStyle.COLOR_INDEX_BACKGROUND]);
        Bitmap prompt = artifacts.render(terminal);

        String draft = "한글 漢字 かな";
        InputConnection off = terminal.onCreateInputConnection(new EditorInfo());
        assertTrue(off.setComposingText(draft, 1));
        assertTrue("Disabled preedit must leave the prompt unchanged", prompt.sameAs(artifacts.render(terminal)));

        enabled = true;
        InputConnection on = terminal.onCreateInputConnection(new EditorInfo());
        assertTrue(on.setComposingText(draft, 1));
        assertFalse("Enabled preedit must paint pixels at the prompt", prompt.sameAs(artifacts.render(terminal)));
        assertEquals("Preedit must remain uncommitted in both modes", "", received(session));
    }

    @Test public void composingOverlayUsesCompletedCursorPaletteAndStyleDuringSynchronizedOutput() {
        enabled = true;
        InputConnection input = terminal.onCreateInputConnection(new EditorInfo());
        Bitmap beforePreedit = artifacts.render(terminal);
        assertTrue(input.setComposingText("漢字😀é", 1));
        input.setSelection(1, 1);
        Bitmap completed = artifacts.render(terminal);
        assertFalse("The completed frame must include composing pixels", beforePreedit.sameAs(completed));

        output("\033[?2026h\033[3;12H\033[7m \b\033]10;#00ff00\007\033]11;#ff0000\007");
        assertTrue(session.getEmulator().isSynchronizedOutputActive());
        Bitmap during = artifacts.render(terminal);
        assertTrue("IME redraw must not expose live terminal state", completed.sameAs(during));
        output("\033[?2026l");
        Bitmap finished = artifacts.render(terminal);
        assertFalse(completed.sameAs(finished));
        assertEquals("", received(session));
    }
}
