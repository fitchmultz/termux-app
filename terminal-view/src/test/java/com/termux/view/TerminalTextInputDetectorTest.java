package com.termux.view;

import com.termux.terminal.TerminalEmulator;
import com.termux.view.TerminalTextInputDetector.TextInputRegion;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import static com.termux.view.TerminalRendererTest.append;
import static com.termux.view.TerminalRendererTest.newTerminal;
import static com.termux.view.TerminalTextInputDetector.RegionKind.*;
import static com.termux.view.TerminalTextInputDetector.detectActiveTextInputRegion;
import static com.termux.view.TerminalTextInputDetector.isReplyActionTap;
import static com.termux.view.TerminalTextInputDetector.shouldInterceptMouseTrackedTap;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class TerminalTextInputDetectorTest {
    private static final String CARET = "\033[?25l\033[7m \033[0m";
    private static final String RULE = "─".repeat(16);

    private static TerminalEmulator screen(int cols, int col, int row, String... lines) {
        TerminalEmulator terminal = newTerminal();
        terminal.resize(cols, lines.length, 11, 22);
        append(terminal, String.join("\r\n", lines) + "\033[" + (row + 1) + ";" + (col + 1) + "H");
        return terminal;
    }

    @Test public void hiddenCursorWithInverseSpaceFocusesOnlyItsLine() {
        TerminalEmulator terminal = screen(16, 3, 1, "output", "pi " + CARET, "status");
        assertEquals(new TextInputRegion(CURSOR_LINE, 1, 1, 0, 15), detectActiveTextInputRegion(terminal));
        assertFalse(shouldInterceptMouseTrackedTap(true, terminal, 15, 1));
        assertTrue(shouldInterceptMouseTrackedTap(true, terminal, 3, 0));
    }

    @Test public void wideCaretAtLastColumnAnchorsToLeadAfterCombinedText() {
        TerminalEmulator terminal = screen(9, 8, 1, "output", "e\u0301日    \033[?25l\033[7m界\033[0m");
        assertEquals(new TextInputRegion(CURSOR_LINE, 1, 1, 0, 8), detectActiveTextInputRegion(terminal));
    }

    @Test public void wideCaretWithBothCellsInverseIsNotAHighlight() {
        // A wide glyph retains the previous style of its trailing cell.
        TerminalEmulator terminal = screen(16, 0, 0, "\033[?25l\033[7m  \r界\033[0m", "status");
        assertEquals(new TextInputRegion(CURSOR_LINE, 0, 0, 0, 15), detectActiveTextInputRegion(terminal));
    }

    @Test public void wideGlyphTrailsCountTowardTheInverseRun() {
        TerminalEmulator highlight = screen(16, 0, 1, RULE, "\033[?25l\033[7m🔥 item\033[0m", RULE);
        assertNull(detectActiveTextInputRegion(highlight));
        assertTrue(shouldInterceptMouseTrackedTap(true, highlight, 0, 1));
        TerminalEmulator caret = screen(16, 0, 1, RULE, "\033[?25l\033[7m日\033[0m", RULE);
        assertEquals(new TextInputRegion(BORDERED_EDITOR, 0, 2, 0, 15), detectActiveTextInputRegion(caret));
        assertFalse(shouldInterceptMouseTrackedTap(true, caret, 0, 1));
    }

    @Test public void replyOnlyMatchesTheTwoRowsAboveTheEditorWithinItsPane() {
        TerminalEmulator terminal = screen(16, 0, 4, "Reply", "  Reply", "          Reply", RULE, CARET, RULE);
        TextInputRegion region = detectActiveTextInputRegion(terminal);
        assertTrue(isReplyActionTap(terminal, region, 3, 1));
        assertTrue(isReplyActionTap(terminal, region, 11, 2));
        assertFalse(isReplyActionTap(terminal, region, 3, 0));
        assertFalse(isReplyActionTap(terminal, null, 3, 1));
        TextInputRegion left = new TextInputRegion(BORDERED_EDITOR, 3, 5, 0, 7);
        assertFalse(isReplyActionTap(terminal, left, 2, 2));
        assertFalse(isReplyActionTap(terminal, left, 10, 1));
    }

    @Test public void inverseHighlightIsNotACaretEvenAtItsEdges() {
        for (int col = 3; col <= 5; col++) {
            TerminalEmulator terminal = screen(16, col, 1, RULE, "   \033[?25l\033[7mCPU\033[0m", RULE);
            assertNull(detectActiveTextInputRegion(terminal));
            assertTrue(shouldInterceptMouseTrackedTap(true, terminal, col, 1));
            assertFalse(shouldInterceptMouseTrackedTap(false, terminal, col, 1));
        }
    }

    @Test public void visibleUnborderedCursorKeepsTapAnywhereEvenDuringBlinkOff() {
        TerminalEmulator terminal = screen(16, 2, 1, "output", "$ ");
        terminal.setCursorBlinkingEnabled(true);
        terminal.setCursorBlinkState(false);
        assertEquals(new TextInputRegion(CURSOR_LINE, 1, 1, 0, 15), detectActiveTextInputRegion(terminal));
        assertFalse(shouldInterceptMouseTrackedTap(true, terminal, 0, 0));
        assertTrue(shouldInterceptMouseTrackedTap(true, null, 0, 0));
        assertFalse(shouldInterceptMouseTrackedTap(false, null, 0, 0));
    }

    @Test public void annotatedEditorBordersRemainTappableEvenWithSelectorLikeText() {
        for (String annotation : new String[]{"── ⠼ Working ──", "─── ↓ 3 more ───"}) {
            int cols = annotation.length();
            TerminalEmulator terminal = screen(cols, 2, 2, "output", annotation, "> " + CARET,
                "", "→ next", "─".repeat(cols), "footer");
            assertEquals(new TextInputRegion(BORDERED_EDITOR, 1, 5, 0, cols - 1), detectActiveTextInputRegion(terminal));
            assertFalse(shouldInterceptMouseTrackedTap(true, terminal, 0, 1));
            assertFalse(shouldInterceptMouseTrackedTap(true, terminal, cols - 1, 5));
            assertTrue(shouldInterceptMouseTrackedTap(true, terminal, 0, 6));
        }
    }

    @Test public void markdownBlockquotesAndIndentedContinuationsDoNotNarrowTheEditor() {
        TerminalEmulator terminal = screen(16, 2, 2, RULE, "", "> " + CARET, "", "  - draft", "→text", RULE);
        assertEquals(new TextInputRegion(BORDERED_EDITOR, 0, 6, 0, 15), detectActiveTextInputRegion(terminal));
        assertFalse(shouldInterceptMouseTrackedTap(true, terminal, 4, 4));
    }

    @Test public void modelAndResumeSelectorsFocusOnlyTheirSearchPrompt() {
        TerminalEmulator model = screen(16, 2, 1, RULE, "> " + CARET, "", "  other", "→ model", RULE);
        assertEquals(new TextInputRegion(EMBEDDED_PROMPT, 1, 1, 0, 15), detectActiveTextInputRegion(model));
        assertFalse(shouldInterceptMouseTrackedTap(true, model, 0, 1));
        assertTrue(shouldInterceptMouseTrackedTap(true, model, 2, 4));

        TerminalEmulator resume = screen(16, 2, 4, RULE, "", "Resume session", "", "> " + CARET,
            "", " › session", RULE);
        assertEquals(new TextInputRegion(EMBEDDED_PROMPT, 4, 4, 0, 15), detectActiveTextInputRegion(resume));
        assertTrue(shouldInterceptMouseTrackedTap(true, resume, 2, 6));
    }

    @Test public void ctrlFBoxExcludesWallsAndNavigationButtons() {
        TerminalEmulator terminal = screen(16, 7, 2, RULE, "  ╭──────────╮", "  │ e\u0301日" + CARET + "     │",
            "  ╰─── ▲ ▼ ──╯", RULE);
        assertEquals(new TextInputRegion(BOXED_INPUT, 2, 2, 3, 12), detectActiveTextInputRegion(terminal));
        assertFalse(shouldInterceptMouseTrackedTap(true, terminal, 12, 2));
        assertTrue(shouldInterceptMouseTrackedTap(true, terminal, 2, 2));
        assertTrue(shouldInterceptMouseTrackedTap(true, terminal, 7, 3));
    }

    @Test public void tmuxDividersScopeTheEditorToItsPane() {
        TerminalEmulator terminal = screen(16, 6, 1, "foo├────────┤bar", "   │x " + CARET + "     │   ",
            "   ├────────┤   ");
        assertEquals(new TextInputRegion(BORDERED_EDITOR, 0, 2, 4, 11), detectActiveTextInputRegion(terminal));
        assertFalse(shouldInterceptMouseTrackedTap(true, terminal, 4, 0));
        assertTrue(shouldInterceptMouseTrackedTap(true, terminal, 12, 1));
        assertTrue(shouldInterceptMouseTrackedTap(true, terminal, 2, 1));
    }
}
