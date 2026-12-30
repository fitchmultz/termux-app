package com.termux.terminal;

import static com.termux.terminal.TerminalEmulator.DECSET_BIT_AUTOWRAP;

/** Writes printable VT glyphs and tracks pending wrap and combining state. */
final class TerminalTextWriter {
    private final TerminalEmulator terminal;
    private final TerminalHyperlinks links;

    TerminalTextWriter(TerminalEmulator terminal, TerminalHyperlinks links) {
        this.terminal = terminal;
        this.links = links;
    }

    /**
     * A pending wrap anchors the insertion point after the last printed glyph. Reflow can
     * temporarily give it room to advance; wrap only while still clamped to the glyph.
     */
    boolean mWrapAfterLastGlyph;
    /**
     * True when the last printed spacing glyph clamped at {@code mRightMargin - 1} (whether
     * {@link #DECSET_BIT_AUTOWRAP} is enabled or disabled), so a subsequent combining character
     * targets {@code mCursorCol} rather than {@code mCursorCol - 1}.
     */
    boolean mCursorAtLastPrintedCell;

    private int mLastEmittedCodePoint = -1;
    private int mVariationSelectorWideningCandidateCodePoint = -1;
    private int mVariationSelectorWideningCandidateRow = -1;
    private int mVariationSelectorWideningCandidateColumn = -1;

    /**
     * Send a Unicode code point to the screen.
     *
     * @param codePoint The code point of the character to display
     */
    void emitCodePoint(int codePoint) {
        mLastEmittedCodePoint = codePoint;
        if (terminal.mUseLineDrawingUsesG0 ? terminal.mUseLineDrawingG0 : terminal.mUseLineDrawingG1) {
            // http://www.vt100.net/docs/vt102-ug/table5-15.html.
            switch (codePoint) {
                case '_':
                    codePoint = ' '; // Blank.
                    break;
                case '`':
                    codePoint = '◆'; // Diamond.
                    break;
                case '0':
                    codePoint = '█'; // Solid block;
                    break;
                case 'a':
                    codePoint = '▒'; // Checker board.
                    break;
                case 'b':
                    codePoint = '␉'; // Horizontal tab.
                    break;
                case 'c':
                    codePoint = '␌'; // Form feed.
                    break;
                case 'd':
                    codePoint = '\r'; // Carriage return.
                    break;
                case 'e':
                    codePoint = '␊'; // Linefeed.
                    break;
                case 'f':
                    codePoint = '°'; // Degree.
                    break;
                case 'g':
                    codePoint = '±'; // Plus-minus.
                    break;
                case 'h':
                    codePoint = '\n'; // Newline.
                    break;
                case 'i':
                    codePoint = '␋'; // Vertical tab.
                    break;
                case 'j':
                    codePoint = '┘'; // Lower right corner.
                    break;
                case 'k':
                    codePoint = '┐'; // Upper right corner.
                    break;
                case 'l':
                    codePoint = '┌'; // Upper left corner.
                    break;
                case 'm':
                    codePoint = '└'; // Left left corner.
                    break;
                case 'n':
                    codePoint = '┼'; // Crossing lines.
                    break;
                case 'o':
                    codePoint = '⎺'; // Horizontal line - scan 1.
                    break;
                case 'p':
                    codePoint = '⎻'; // Horizontal line - scan 3.
                    break;
                case 'q':
                    codePoint = '─'; // Horizontal line - scan 5.
                    break;
                case 'r':
                    codePoint = '⎼'; // Horizontal line - scan 7.
                    break;
                case 's':
                    codePoint = '⎽'; // Horizontal line - scan 9.
                    break;
                case 't':
                    codePoint = '├'; // T facing rightwards.
                    break;
                case 'u':
                    codePoint = '┤'; // T facing leftwards.
                    break;
                case 'v':
                    codePoint = '┴'; // T facing upwards.
                    break;
                case 'w':
                    codePoint = '┬'; // T facing downwards.
                    break;
                case 'x':
                    codePoint = '│'; // Vertical line.
                    break;
                case 'y':
                    codePoint = '≤'; // Less than or equal to.
                    break;
                case 'z':
                    codePoint = '≥'; // Greater than or equal to.
                    break;
                case '{':
                    codePoint = 'π'; // Pi.
                    break;
                case '|':
                    codePoint = '≠'; // Not equal to.
                    break;
                case '}':
                    codePoint = '£'; // UK pound.
                    break;
                case '~':
                    codePoint = '·'; // Centered dot.
                    break;
            }
        }

        final boolean autoWrap = terminal.isDecsetInternalBitSet(DECSET_BIT_AUTOWRAP);
        final int displayWidth = WcWidth.width(codePoint);
        final boolean cursorInLastColumn = terminal.mCursorCol == terminal.mRightMargin - 1;

        if (autoWrap) {
            if (cursorInLastColumn && ((mWrapAfterLastGlyph && mCursorAtLastPrintedCell && displayWidth == 1) || displayWidth == 2)) {
                terminal.getScreen().setLineWrap(terminal.mCursorRow);
                terminal.mCursorCol = terminal.mLeftMargin;
                clearWrapAndCombiningState();
                if (terminal.mCursorRow + 1 < terminal.mBottomMargin) {
                    terminal.mCursorRow++;
                } else {
                    terminal.scrollDownOneLine();
                }
            }
        } else if (cursorInLastColumn && displayWidth == 2) {
            // The behaviour when a wide character is output with cursor in the last column when
            // autowrap is disabled is not obvious - it's ignored here.
            return;
        }

        int offsetDueToCombiningChar = ((displayWidth <= 0 && terminal.mCursorCol > 0 && !mCursorAtLastPrintedCell) ? 1 : 0);
        int column = terminal.mCursorCol - offsetDueToCombiningChar;
        if (column < 0) column = 0;

        final boolean wideningWithVariationSelector = codePoint == WcWidth.VARIATION_SELECTOR_16
            && mVariationSelectorWideningCandidateCodePoint != -1
            && mVariationSelectorWideningCandidateRow == terminal.mCursorRow
            && mVariationSelectorWideningCandidateColumn == column
            && column < terminal.mRightMargin - 1
            && terminal.getScreen().canWidenEmojiVariationBase(column, terminal.mCursorRow, mVariationSelectorWideningCandidateCodePoint);
        final int cursorAdvanceWidth = wideningWithVariationSelector ? 1 : displayWidth;

        if (terminal.mInsertMode && cursorAdvanceWidth > 0) {
            // Move character to right one space.
            int destCol = terminal.mCursorCol + cursorAdvanceWidth;
            if (destCol < terminal.mRightMargin)
                terminal.getScreen().blockCopy(terminal.mCursorCol, terminal.mCursorRow, terminal.mRightMargin - destCol, 1, destCol, terminal.mCursorRow);
        }

        terminal.getScreen().setChar(column, terminal.mCursorRow, codePoint, terminal.getStyle(), links.activeId(), wideningWithVariationSelector, displayWidth);

        if (cursorAdvanceWidth > 0) {
            mCursorAtLastPrintedCell = (terminal.mCursorCol == terminal.mRightMargin - cursorAdvanceWidth);
            mWrapAfterLastGlyph = autoWrap && mCursorAtLastPrintedCell;
        }

        terminal.mCursorCol = Math.min(terminal.mCursorCol + cursorAdvanceWidth, terminal.mRightMargin - 1);

        if (displayWidth == 1 && WcWidth.isEmojiVariationSequenceBase(codePoint)) {
            mVariationSelectorWideningCandidateCodePoint = codePoint;
            mVariationSelectorWideningCandidateRow = terminal.mCursorRow;
            mVariationSelectorWideningCandidateColumn = column;
        } else {
            mVariationSelectorWideningCandidateCodePoint = -1;
        }
    }

    int writeAsciiRun(byte[] buffer, int start, int length) {
        if ((mWrapAfterLastGlyph && mCursorAtLastPrintedCell) || terminal.mInsertMode || terminal.mCursorCol < 0 || terminal.mCursorCol >= terminal.mRightMargin
            || (terminal.mUseLineDrawingUsesG0 ? terminal.mUseLineDrawingG0 : terminal.mUseLineDrawingG1)) return start;
        int end = start + 1;
        int limit = start + Math.min(length - start, terminal.mRightMargin - terminal.mCursorCol);
        while (end < limit && buffer[end] >= 32 && buffer[end] < 127) end++;

        TerminalRow row = terminal.getScreen().ensureRowWritable(terminal.getScreen().externalToInternalRow(terminal.mCursorRow));
        row.setAscii(terminal.mCursorCol, buffer, start, end - start, terminal.getStyle(), links.activeId());
        int lastAscii = buffer[end - 1];
        mLastEmittedCodePoint = lastAscii;
        int columnAfterRun = terminal.mCursorCol + end - start;
        if (WcWidth.isEmojiVariationSequenceBase(lastAscii)) {
            mVariationSelectorWideningCandidateCodePoint = lastAscii;
            mVariationSelectorWideningCandidateRow = terminal.mCursorRow;
            mVariationSelectorWideningCandidateColumn = columnAfterRun - 1;
        } else {
            mVariationSelectorWideningCandidateCodePoint = -1;
        }
        mCursorAtLastPrintedCell = columnAfterRun == terminal.mRightMargin;
        mWrapAfterLastGlyph = terminal.isDecsetInternalBitSet(DECSET_BIT_AUTOWRAP) && mCursorAtLastPrintedCell;
        terminal.mCursorCol = Math.min(columnAfterRun, terminal.mRightMargin - 1);
        return end;
    }

    void clearWrapAndCombiningState() {
        mWrapAfterLastGlyph = false;
        mCursorAtLastPrintedCell = false;
        mVariationSelectorWideningCandidateCodePoint = -1;
    }

    void breakCombiningRun() {
        mVariationSelectorWideningCandidateCodePoint = -1;
    }

    void repeatLastCharacter(int count) {
        if (mLastEmittedCodePoint == -1) return;
        for (int i = 0; i < count; i++) emitCodePoint(mLastEmittedCodePoint);
    }

    void reset() {
        clearWrapAndCombiningState();
        mLastEmittedCodePoint = -1;
    }
}
