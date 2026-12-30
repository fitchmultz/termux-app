package com.termux.terminal;

import java.util.Locale;

import static com.termux.terminal.TerminalEmulator.DECSET_BIT_ORIGIN_MODE;
import static com.termux.terminal.TerminalEmulator.DECSET_BIT_RECTANGULAR_CHANGEATTRIBUTE;
import static com.termux.terminal.TerminalEscapeParser.LOG_TAG;

/** Handles DEC private CSI commands and rectangular screen operations. */
final class TerminalDecCsiProcessor {
    private final TerminalEmulator terminal;
    private final TerminalEscapeParser parser;
    private final TerminalCsiProcessor csi;

    TerminalDecCsiProcessor(TerminalEmulator terminal, TerminalEscapeParser parser, TerminalCsiProcessor csi) {
        this.terminal = terminal;
        this.parser = parser;
        this.csi = csi;
    }

    void processRectangularCommand(int b) {
        boolean originMode = terminal.isDecsetInternalBitSet(DECSET_BIT_ORIGIN_MODE);
        int effectiveTopMargin = originMode ? terminal.mTopMargin : 0;
        int effectiveBottomMargin = originMode ? terminal.mBottomMargin : terminal.mRows;
        int effectiveLeftMargin = originMode ? terminal.mLeftMargin : 0;
        int effectiveRightMargin = originMode ? terminal.mRightMargin : terminal.mColumns;
        switch (b) {
            case 'v': // ${CSI}${SRC_TOP}${SRC_LEFT}${SRC_BOTTOM}${SRC_RIGHT}${SRC_PAGE}${DST_TOP}${DST_LEFT}${DST_PAGE}$v"
                // Copy rectangular area (DECCRA - http://vt100.net/docs/vt510-rm/DECCRA):
                // "If Pbs is greater than Pts, or Pls is greater than Prs, the terminal ignores DECCRA.
                // The coordinates of the rectangular area are affected by the setting of origin mode (DECOM).
                // DECCRA is not affected by the page margins.
                // The copied text takes on the line attributes of the destination area.
                // If the value of Pt, Pl, Pb, or Pr exceeds the width or height of the active page, then the value
                // is treated as the width or height of that page.
                // If the destination area is partially off the page, then DECCRA clips the off-page data.
                // DECCRA does not change the active cursor position."
                int topSource = Math.min(csi.getArg(0, 1, true) - 1 + effectiveTopMargin, terminal.mRows);
                int leftSource = Math.min(csi.getArg(1, 1, true) - 1 + effectiveLeftMargin, terminal.mColumns);
                // Inclusive, so do not subtract one:
                int bottomSource = Math.min(Math.max(csi.getArg(2, terminal.mRows, true) + effectiveTopMargin, topSource), terminal.mRows);
                int rightSource = Math.min(Math.max(csi.getArg(3, terminal.mColumns, true) + effectiveLeftMargin, leftSource), terminal.mColumns);
                // int sourcePage = getArg(4, 1, true);
                int destinationTop = Math.min(csi.getArg(5, 1, true) - 1 + effectiveTopMargin, terminal.mRows);
                int destinationLeft = Math.min(csi.getArg(6, 1, true) - 1 + effectiveLeftMargin, terminal.mColumns);
                // int destinationPage = getArg(7, 1, true);
                int heightToCopy = Math.min(terminal.mRows - destinationTop, bottomSource - topSource);
                int widthToCopy = Math.min(terminal.mColumns - destinationLeft, rightSource - leftSource);
                terminal.getScreen().blockCopy(leftSource, topSource, widthToCopy, heightToCopy, destinationLeft, destinationTop);
                break;
            case '{': // ${CSI}${TOP}${LEFT}${BOTTOM}${RIGHT}${"
                // Selective erase rectangular area (DECSERA - http://www.vt100.net/docs/vt510-rm/DECSERA).
            case 'x': // ${CSI}${CHAR};${TOP}${LEFT}${BOTTOM}${RIGHT}$x"
                // Fill rectangular area (DECFRA - http://www.vt100.net/docs/vt510-rm/DECFRA).
            case 'z': // ${CSI}$${TOP}${LEFT}${BOTTOM}${RIGHT}$z"
                // Erase rectangular area (DECERA - http://www.vt100.net/docs/vt510-rm/DECERA).
                boolean erase = b != 'x';
                boolean selective = b == '{';
                // Only DECSERA keeps visual attributes, DECERA does not:
                boolean keepVisualAttributes = erase && selective;
                int argIndex = 0;
                int fillChar = erase ? ' ' : csi.getArg(argIndex++, -1, true);
                // "Pch can be any value from 32 to 126 or from 160 to 255. If Pch is not in this range, then the
                // terminal ignores the DECFRA command":
                if ((fillChar >= 32 && fillChar <= 126) || (fillChar >= 160 && fillChar <= 255)) {
                    // "If the value of Pt, Pl, Pb, or Pr exceeds the width or height of the active page, the value
                    // is treated as the width or height of that page."
                    int top = Math.min(csi.getArg(argIndex++, 1, true) + effectiveTopMargin, effectiveBottomMargin + 1);
                    int left = Math.min(csi.getArg(argIndex++, 1, true) + effectiveLeftMargin, effectiveRightMargin + 1);
                    int bottom = Math.min(csi.getArg(argIndex++, terminal.mRows, true) + effectiveTopMargin, effectiveBottomMargin);
                    int right = Math.min(csi.getArg(argIndex, terminal.mColumns, true) + effectiveLeftMargin, effectiveRightMargin);
                    long style = terminal.getStyle();
                    for (int row = top - 1; row < bottom; row++)
                        for (int col = left - 1; col < right; col++)
                            if (!selective || (TextStyle.decodeEffect(terminal.getScreen().getStyleAt(row, col)) & TextStyle.CHARACTER_ATTRIBUTE_PROTECTED) == 0)
                                terminal.getScreen().setChar(col, row, fillChar, keepVisualAttributes ? terminal.getScreen().getStyleAt(row, col) : style);
                }
                break;
            case 'r': // "${CSI}${TOP}${LEFT}${BOTTOM}${RIGHT}${ATTRIBUTES}$r"
                // Change attributes in rectangular area (DECCARA - http://vt100.net/docs/vt510-rm/DECCARA).
            case 't': // "${CSI}${TOP}${LEFT}${BOTTOM}${RIGHT}${ATTRIBUTES}$t"
                // Reverse attributes in rectangular area (DECRARA - http://www.vt100.net/docs/vt510-rm/DECRARA).
                boolean reverse = b == 't';
                // FIXME: "coordinates of the rectangular area are affected by the setting of origin mode (DECOM)".
                int top = Math.min(csi.getArg(0, 1, true) - 1 + effectiveTopMargin, effectiveBottomMargin);
                int left = Math.min(csi.getArg(1, 1, true) - 1 + effectiveLeftMargin, effectiveRightMargin);
                int bottom = Math.min(csi.getArg(2, terminal.mRows, true) + effectiveTopMargin, effectiveBottomMargin);
                int right = Math.min(csi.getArg(3, terminal.mColumns, true) + effectiveLeftMargin, effectiveRightMargin);
                if (csi.lastParameterIndex() >= 4) {
                    for (int i = 4; i <= csi.lastParameterIndex(); i++) {
                        int bits = 0;
                        boolean setOrClear = true; // True if setting, false if clearing.
                        switch (csi.getArg(i, 0, false)) {
                            case 0: // Attributes off (no bold, no underline, no blink, positive image).
                                bits = (TextStyle.CHARACTER_ATTRIBUTE_BOLD | TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE | TextStyle.CHARACTER_ATTRIBUTE_BLINK
                                    | TextStyle.CHARACTER_ATTRIBUTE_INVERSE);
                                if (!reverse) setOrClear = false;
                                break;
                            case 1: // Bold.
                                bits = TextStyle.CHARACTER_ATTRIBUTE_BOLD;
                                break;
                            case 4: // Underline.
                                bits = TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE;
                                break;
                            case 5: // Blink.
                                bits = TextStyle.CHARACTER_ATTRIBUTE_BLINK;
                                break;
                            case 7: // Negative image.
                                bits = TextStyle.CHARACTER_ATTRIBUTE_INVERSE;
                                break;
                            case 22: // No bold.
                                bits = TextStyle.CHARACTER_ATTRIBUTE_BOLD;
                                setOrClear = false;
                                break;
                            case 24: // No underline.
                                bits = TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE;
                                setOrClear = false;
                                break;
                            case 25: // No blink.
                                bits = TextStyle.CHARACTER_ATTRIBUTE_BLINK;
                                setOrClear = false;
                                break;
                            case 27: // Positive image.
                                bits = TextStyle.CHARACTER_ATTRIBUTE_INVERSE;
                                setOrClear = false;
                                break;
                        }
                        if (reverse && !setOrClear) {
                            // Reverse attributes in rectangular area ignores non-(1,4,5,7) bits.
                        } else {
                            terminal.getScreen().setOrClearEffect(bits, setOrClear, reverse, terminal.isDecsetInternalBitSet(DECSET_BIT_RECTANGULAR_CHANGEATTRIBUTE),
                                effectiveLeftMargin, effectiveRightMargin, top, left, bottom, right);
                        }
                    }
                } else {
                    // Do nothing.
                }
                break;
            default:
                csi.rejectCsiByte(b);
        }
    }

    /** Process byte while in the CSI ? escape state. */
    void processPrivateCommand(int b) {
        switch (b) {
            case 'u':
                if (csi.lastParameterIndex() == 0 && csi.getArg(0, -1, false) == -1)
                    terminal.mSession.write("\033[?" + terminal.kittyKeyboardState().getFlags() + "u");
                break;
            case 'J': // Selective erase in display (DECSED) - http://www.vt100.net/docs/vt510-rm/DECSED.
            case 'K': // Selective erase in line (DECSEL) - http://vt100.net/docs/vt510-rm/DECSEL.
                terminal.clearWrapAndCombiningState();
                boolean justRow = (b == 'K');
                int erase = csi.getArg0(0);
                if (erase > 2) {
                    parser.unknownSequence(b);
                    break;
                }
                int startRow = justRow || erase == 0 ? terminal.getCursorRow() : 0;
                int endRow = justRow || erase == 1 ? terminal.getCursorRow() + 1 : terminal.mRows;
                long style = terminal.getStyle();
                for (int row = startRow; row < endRow; row++) {
                    int startCol = row == terminal.getCursorRow() && erase == 0 ? terminal.getCursorCol() : 0;
                    int endCol = row == terminal.getCursorRow() && erase == 1 ? terminal.getCursorCol() + 1 : terminal.mColumns;
                    for (int col = startCol; col < endCol; col++) {
                        if ((TextStyle.decodeEffect(terminal.getScreen().getStyleAt(row, col)) & TextStyle.CHARACTER_ATTRIBUTE_PROTECTED) == 0)
                            terminal.getScreen().setChar(col, row, ' ', style);
                    }
                }
                break;
            case 'h':
            case 'l':
                for (int i = 0; i <= csi.lastParameterIndex(); i++)
                    terminal.doDecSetOrReset(b == 'h', csi.getArg(i, -1, false));
                break;
            case 'n': // Device Status Report (DSR, DEC-specific).
                switch (csi.getArg0(-1)) {
                    case 6:
                        // Extended Cursor Position (DECXCPR - http://www.vt100.net/docs/vt510-rm/DECXCPR). Page=1.
                        terminal.reportCursorPosition(true);
                        break;
                    case 996:
                        terminal.reportTheme();
                        break;
                    default:
                        parser.finishSequence();
                        return;
                }
                break;
            case 'r':
            case 's':
                for (int i = 0; i <= csi.lastParameterIndex(); i++) {
                    int externalBit = csi.getArg(i, -1, false);
                    int internalBit = TerminalEmulator.mapDecSetBitToInternalBit(externalBit);
                    if (internalBit == -1) {
                        Logger.logWarn(terminal.mClient, LOG_TAG, "Ignoring request to save/recall decset bit=" + externalBit);
                    } else {
                        if (b == 's') {
                            terminal.saveDecMode(internalBit);
                        } else {
                            terminal.restoreDecMode(externalBit, internalBit);
                        }
                    }
                }
                break;
            default:
                csi.parseArg(b);
        }
    }

    void reportPrivateMode(int b) {
        if (b == 'p') {
            // Request DEC private mode (DECRQM).
            int mode = csi.getArg0(0);
            int value;
            if (mode == 47 || mode == 1047 || mode == 1049) {
                value = terminal.isAlternateBufferActive() ? 1 : 2;
            } else {
                int internalBit = TerminalEmulator.mapDecSetBitToInternalBit(mode);
                if (internalBit != -1) {
                    value = terminal.isDecsetInternalBitSet(internalBit) ? 1 : 2; // 1=set, 2=reset.
                } else {
                    Logger.logError(terminal.mClient, LOG_TAG, "Got DECRQM for unrecognized private DEC mode=" + mode);
                    value = 0; // 0=not recognized, 3=permanently set, 4=permanently reset
                }
            }
            terminal.mSession.write(String.format(Locale.US, "\033[?%d;%d$y", mode, value));
        } else {
            csi.rejectCsiByte(b);
        }
    }

    void setCharacterProtection(int b) {
        if (b == 'q') {
            // http://www.vt100.net/docs/vt510-rm/DECSCA
            int arg = csi.getArg0(0);
            if (arg == 0 || arg == 2) {
                // DECSED and DECSEL can erase characters.
                terminal.mEffect &= ~TextStyle.CHARACTER_ATTRIBUTE_PROTECTED;
            } else if (arg == 1) {
                // DECSED and DECSEL cannot erase characters.
                terminal.mEffect |= TextStyle.CHARACTER_ATTRIBUTE_PROTECTED;
            } else {
                parser.unknownSequence(b);
            }
        } else {
            csi.rejectCsiByte(b);
        }
    }

    void editColumns(int b) {
        if (b != '}' && b != '~') {
            csi.rejectCsiByte(b);
            return;
        }
        if (terminal.isCursorInsideMargins()) {
            // DECIC / DECDC: Shift only the part of the scrolling rectangle at or right of the cursor.
            int rows = terminal.mBottomMargin - terminal.mTopMargin;
            int columnsAfterCursor = terminal.mRightMargin - terminal.getCursorCol();
            int count = Math.min(csi.getArg0(1), columnsAfterCursor);
            int columnsToMove = columnsAfterCursor - count;
            if (b == '}') {
                terminal.getScreen().blockCopy(terminal.getCursorCol(), terminal.mTopMargin, columnsToMove, rows, terminal.getCursorCol() + count, terminal.mTopMargin);
                terminal.blockClear(terminal.getCursorCol(), terminal.mTopMargin, count, rows);
            } else {
                terminal.getScreen().blockCopy(terminal.getCursorCol() + count, terminal.mTopMargin, columnsToMove, rows, terminal.getCursorCol(), terminal.mTopMargin);
                terminal.blockClear(terminal.mRightMargin - count, terminal.mTopMargin, count, rows);
            }
        }
    }
}
