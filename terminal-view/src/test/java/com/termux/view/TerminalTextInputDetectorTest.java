package com.termux.view;

import com.termux.terminal.TerminalEmulator;
import com.termux.view.TerminalTextInputDetector.RegionKind;
import com.termux.view.TerminalTextInputDetector.TextInputRegion;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import static com.termux.view.TerminalTextInputDetector.RegionKind.*;
import static com.termux.view.TerminalTextInputDetector.detectActiveTextInputRegion;
import static com.termux.view.TerminalTextInputDetector.isReplyActionTap;
import static com.termux.view.TerminalTextInputDetector.shouldInterceptMouseTrackedTap;
import static com.termux.view.TerminalViewTestSupport.append;
import static com.termux.view.TerminalViewTestSupport.newTerminal;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class TerminalTextInputDetectorTest {
    private static final String CARET = "\033[?25l\033[7m \033[0m";
    private static final String RULE = "─".repeat(16);

    private static TerminalEmulator screen(int cols, int col, int row, String... lines) {
        TerminalEmulator terminal = newTerminal();
        terminal.resize(cols, lines.length, 11, 22);
        append(terminal, String.join("\r\n", lines) + "\033[" + (row + 1) + ";" + (col + 1) + "H");
        return terminal;
    }

    @Test
    public void hiddenCursorWithInverseSpaceFocusesOnlyItsLine() {
        TerminalEmulator terminal = screen(16, 3, 1, "output", "pi " + CARET, "status");
        assertEquals(new TextInputRegion(CURSOR_LINE, 1, 1, 0, 15), detectActiveTextInputRegion(terminal));
        assertFalse(shouldInterceptMouseTrackedTap(true, terminal, 15, 1));
        assertTrue(shouldInterceptMouseTrackedTap(true, terminal, 3, 0));
    }

    @Test
    public void wideCaretAtLastColumnAnchorsToLeadAfterCombinedText() {
        TerminalEmulator terminal = screen(9, 8, 1, "output", "e\u0301日    \033[?25l\033[7m界\033[0m");
        assertEquals(new TextInputRegion(CURSOR_LINE, 1, 1, 0, 8), detectActiveTextInputRegion(terminal));
    }

    @Test
    public void wideCaretWithBothCellsInverseIsNotAHighlight() {
        // A wide glyph retains the previous style of its trailing cell.
        TerminalEmulator terminal = screen(16, 0, 0, "\033[?25l\033[7m  \r界\033[0m", "status");
        assertEquals(new TextInputRegion(CURSOR_LINE, 0, 0, 0, 15), detectActiveTextInputRegion(terminal));
    }

    @Test
    public void wideGlyphTrailsCountTowardTheInverseRun() {
        TerminalEmulator highlight = screen(16, 0, 1, RULE, "\033[?25l\033[7m🔥 item\033[0m", RULE);
        assertNull(detectActiveTextInputRegion(highlight));
        assertTrue(shouldInterceptMouseTrackedTap(true, highlight, 0, 1));
        TerminalEmulator caret = screen(16, 0, 1, RULE, "\033[?25l\033[7m日\033[0m", RULE);
        assertEquals(new TextInputRegion(BORDERED_EDITOR, 0, 2, 0, 15), detectActiveTextInputRegion(caret));
        assertFalse(shouldInterceptMouseTrackedTap(true, caret, 0, 1));
    }

    @Test
    public void inverseHighlightIsNotACaretEvenAtItsEdges() {
        for (int col = 3; col <= 5; col++) {
            TerminalEmulator terminal = screen(16, col, 1, RULE, "   \033[?25l\033[7mCPU\033[0m", RULE);
            assertNull(detectActiveTextInputRegion(terminal));
            assertTrue(shouldInterceptMouseTrackedTap(true, terminal, col, 1));
            assertFalse(shouldInterceptMouseTrackedTap(false, terminal, col, 1));
        }
    }

    @Test
    public void visibleUnborderedCursorKeepsTapAnywhereEvenDuringBlinkOff() {
        TerminalEmulator terminal = screen(16, 2, 1, "output", "$ ");
        terminal.setCursorBlinkingEnabled(true);
        terminal.setCursorBlinkState(false);
        assertEquals(new TextInputRegion(CURSOR_LINE, 1, 1, 0, 15), detectActiveTextInputRegion(terminal));
        assertFalse(shouldInterceptMouseTrackedTap(true, terminal, 0, 0));
        assertTrue(shouldInterceptMouseTrackedTap(true, null, 0, 0));
        assertFalse(shouldInterceptMouseTrackedTap(false, null, 0, 0));
    }

    @Test
    public void replyActionMatchesOnlyExactTrimmedReplyWithinTwoRowsAboveEditorPane() {
        TerminalEmulator pane = screen(16, 0, 4, "Reply", "  Reply  ", "          Reply", RULE, CARET, RULE);
        TextInputRegion region = detectActiveTextInputRegion(pane);
        assertEquals(new TextInputRegion(BORDERED_EDITOR, 3, 5, 0, 15), region);
        assertTrue(isReplyActionTap(pane, region, 3, 1));
        assertTrue(isReplyActionTap(pane, region, 11, 2));
        assertFalse(isReplyActionTap(pane, region, 3, 0));
        assertFalse(isReplyActionTap(pane, null, 3, 1));

        TextInputRegion leftPane = new TextInputRegion(BORDERED_EDITOR, 3, 5, 0, 7);
        assertFalse(isReplyActionTap(pane, leftPane, 2, 2));
        assertFalse(isReplyActionTap(pane, leftPane, 10, 1));

        String wideRule = "─".repeat(20);
        TerminalEmulator transcript = screen(20, 0, 3, "Reply sent", "Waiting for Reply", wideRule, CARET, wideRule);
        TextInputRegion transcriptRegion = detectActiveTextInputRegion(transcript);
        assertEquals(new TextInputRegion(BORDERED_EDITOR, 2, 4, 0, 19), transcriptRegion);
        assertFalse("Transcript line 'Reply sent' must not match Reply action",
            isReplyActionTap(transcript, transcriptRegion, 2, 0));
        assertFalse("Transcript line 'Waiting for Reply' must not match Reply action",
            isReplyActionTap(transcript, transcriptRegion, 2, 1));
    }

    @Test
    public void annotatedEditorBordersRemainTappableEvenWithSelectorLikeText() {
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

    @Test
    public void embeddedPromptClassificationHandlesIndentedImmediateAndBlockquoteBoundaries() {
        record PromptCase(String name, int cursorRow, RegionKind expectedKind, int expectedTop, int expectedBottom,
                          int tapCol, int tapRow, boolean expectIntercept, String... lines) {}

        PromptCase[] cases = {
            new PromptCase("model selector 0-indent", 1, EMBEDDED_PROMPT, 1, 1, 2, 4, true,
                RULE, "> " + CARET, "", "  other", "→ model", RULE),
            new PromptCase("resume selector framed dialog", 4, EMBEDDED_PROMPT, 4, 4, 2, 6, true,
                RULE, "", "Resume session", "", "> " + CARET, "", " › session", RULE),
            new PromptCase("indented 2-space arrow", 1, EMBEDDED_PROMPT, 1, 1, 2, 3, true,
                RULE, "> " + CARET, "", "  → model", RULE),
            new PromptCase("indented 4-space second row", 1, EMBEDDED_PROMPT, 1, 1, 4, 4, true,
                RULE, "> " + CARET, "", "  other", "    › pick", RULE),
            new PromptCase("framed immediate allow", 4, EMBEDDED_PROMPT, 4, 4, 2, 5, true,
                RULE, "", "Allow tool?", "", "> " + CARET, "  → Allow", "    Deny", RULE),
            new PromptCase("framed immediate yes", 4, EMBEDDED_PROMPT, 4, 4, 2, 5, true,
                RULE, "", "Confirm", "", "> " + CARET, "  › Yes", RULE),
            new PromptCase("markdown blockquote with blank and non-space arrow", 2, BORDERED_EDITOR, 0, 6, 4, 4, false,
                RULE, "", "> " + CARET, "", "  - draft", "→text", RULE),
            new PromptCase("markdown blockquote immediate arrow without header", 1, BORDERED_EDITOR, 0, 3, 2, 2, false,
                RULE, "> " + CARET, "  → item", RULE),
            new PromptCase("padded blockquote immediate arrow without header", 2, BORDERED_EDITOR, 0, 4, 2, 3, false,
                RULE, "", "> " + CARET, "  → item", RULE),
            new PromptCase("blockquote continuation lines", 1, BORDERED_EDITOR, 0, 5, 2, 3, false,
                RULE, "> " + CARET, "  continuation", "  - item", "→text", RULE),
            new PromptCase("over-indented 5-space arrow", 1, BORDERED_EDITOR, 0, 4, 5, 3, false,
                RULE, "> " + CARET, "", "     → deep", RULE),
        };

        for (PromptCase c : cases) {
            TerminalEmulator terminal = screen(16, 2, c.cursorRow, c.lines);
            assertEquals(c.name, new TextInputRegion(c.expectedKind, c.expectedTop, c.expectedBottom, 0, 15),
                detectActiveTextInputRegion(terminal));
            assertFalse(c.name + " prompt line tap", shouldInterceptMouseTrackedTap(true, terminal, 0, c.cursorRow));
            assertEquals(c.name + " action/body tap", c.expectIntercept,
                shouldInterceptMouseTrackedTap(true, terminal, c.tapCol, c.tapRow));
        }
    }

    @Test
    public void boxedInputRecognizesCornerStylesAndExcludesWallsAndNavigationButtons() {
        record BoxCase(String name, int cursorCol, int insideCol, String... lines) {}

        BoxCase[] cases = {
            new BoxCase("rounded ctrl-f with combining/wide glyph and nav buttons", 7, 12,
                RULE, "  ╭──────────╮", "  │ e\u0301日" + CARET + "     │", "  ╰─── ▲ ▼ ──╯", RULE),
            new BoxCase("heavy box corners", 9, 8,
                RULE, "  ┏━━━━━━━━━━┓", "  ┃ query" + CARET + "   ┃", "  ┗━━━━━━━━━━┛", RULE),
        };

        for (BoxCase c : cases) {
            TerminalEmulator terminal = screen(16, c.cursorCol, 2, c.lines);
            assertEquals(c.name, new TextInputRegion(BOXED_INPUT, 2, 2, 3, 12),
                detectActiveTextInputRegion(terminal));
            assertFalse(c.name + " inside", shouldInterceptMouseTrackedTap(true, terminal, c.insideCol, 2));
            assertTrue(c.name + " left wall", shouldInterceptMouseTrackedTap(true, terminal, 2, 2));
            assertTrue(c.name + " top border", shouldInterceptMouseTrackedTap(true, terminal, 7, 1));
            assertTrue(c.name + " bottom border", shouldInterceptMouseTrackedTap(true, terminal, 7, 3));
        }
    }

    @Test
    public void tmuxDividersScopeBorderedEditorToItsPaneAcrossBoxDrawingWeights() {
        record PaneCase(String name, String top, String mid, String bottom) {}

        PaneCase[] cases = {
            new PaneCase("light", "foo├────────┤bar", "   │x " + CARET + "     │   ", "   ├────────┤   "),
            new PaneCase("heavy", "foo┣━━━━━━━━┫bar", "   ┃x " + CARET + "     ┃   ", "   ┣━━━━━━━━┫   "),
            new PaneCase("double", "foo╠════════╣bar", "   ║x " + CARET + "     ║   ", "   ╠════════╣   "),
            new PaneCase("mixed heavy", "foo┝━━━━━━━━┥bar", "   │x " + CARET + "     │   ", "   ┿━━━━━━━━╂   "),
            new PaneCase("mixed double", "foo╞════════╡bar", "   ╟x " + CARET + "     ╢   ", "   ╪════════╫   "),
        };

        for (PaneCase c : cases) {
            TerminalEmulator terminal = screen(16, 6, 1, c.top, c.mid, c.bottom);
            assertEquals(c.name, new TextInputRegion(BORDERED_EDITOR, 0, 2, 4, 11),
                detectActiveTextInputRegion(terminal));
            assertFalse(c.name + " inside top", shouldInterceptMouseTrackedTap(true, terminal, 4, 0));
            assertFalse(c.name + " inside mid", shouldInterceptMouseTrackedTap(true, terminal, 5, 1));
            assertTrue(c.name + " left neighbor", shouldInterceptMouseTrackedTap(true, terminal, 2, 1));
            assertTrue(c.name + " right wall", shouldInterceptMouseTrackedTap(true, terminal, 12, 1));
            assertTrue(c.name + " right neighbor", shouldInterceptMouseTrackedTap(true, terminal, 13, 1));
        }
    }
}
