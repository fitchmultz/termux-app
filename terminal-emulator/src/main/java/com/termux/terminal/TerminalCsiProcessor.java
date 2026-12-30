package com.termux.terminal;

import java.util.Arrays;
import java.util.Locale;

import static com.termux.terminal.TerminalEmulator.DECSET_BIT_LEFTRIGHT_MARGIN_MODE;
import static com.termux.terminal.TerminalEmulator.DECSET_BIT_ORIGIN_MODE;
import static com.termux.terminal.TerminalEmulator.DECSET_BIT_RECTANGULAR_CHANGEATTRIBUTE;
import static com.termux.terminal.TerminalEmulator.TERMINAL_CURSOR_STYLE_BAR;
import static com.termux.terminal.TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK;
import static com.termux.terminal.TerminalEmulator.TERMINAL_CURSOR_STYLE_UNDERLINE;
import static com.termux.terminal.TerminalEscapeParser.LOG_ESCAPE_SEQUENCES;
import static com.termux.terminal.TerminalEscapeParser.LOG_TAG;

/** Interprets CSI parameters and dispatches screen, rendition, and mode commands. */
final class TerminalCsiProcessor {
    private final TerminalEmulator terminal;
    private final TerminalEscapeParser parser;
    private final TerminalTextWriter text;
    private final TerminalDecCsiProcessor dec;

    TerminalCsiProcessor(TerminalEmulator terminal, TerminalEscapeParser parser, TerminalTextWriter text) {
        this.terminal = terminal;
        this.parser = parser;
        this.text = text;
        dec = new TerminalDecCsiProcessor(terminal, parser, this);
    }

    private static final int ESC_CSI_KITTY_KEYBOARD = 24;
    private int mKittyKeyboardCommand;

    /** Escape processing: "ESC [" or CSI (Control Sequence Introducer). */
    static final int ESC_CSI = 6;
    /** Escape processing: ESC [ ? */
    private static final int ESC_CSI_QUESTIONMARK = 7;
    /** Escape processing: ESC [ $ */
    private static final int ESC_CSI_DOLLAR = 8;

    /** Escape processing: ESC [ > */
    private static final int ESC_CSI_BIGGERTHAN = 12;

    /** Escape processing: CSI > */
    private static final int ESC_CSI_QUESTIONMARK_ARG_DOLLAR = 14;
    /** Escape processing: CSI $ARGS ' ' */
    private static final int ESC_CSI_ARGS_SPACE = 15;
    /** Escape processing: CSI $ARGS '*' */
    private static final int ESC_CSI_ARGS_ASTERIX = 16;
    /** Escape processing: CSI " */
    private static final int ESC_CSI_DOUBLE_QUOTE = 17;
    /** Escape processing: CSI ' */
    private static final int ESC_CSI_SINGLE_QUOTE = 18;
    /** Escape processing: CSI ! */
    private static final int ESC_CSI_EXCLAMATION = 19;

    /** Escape processing: ESC [ <parameter bytes> */
    private static final int ESC_CSI_UNSUPPORTED_PARAMETER_BYTE = 22;
    /** Escape processing: ESC [ <parameter bytes> <intermediate bytes> */
    private static final int ESC_CSI_UNSUPPORTED_INTERMEDIATE_BYTE = 23;

    /** The number of parameter arguments including colon separated sub-parameters. */
    private static final int MAX_ESCAPE_PARAMETERS = 32;

    /** Keeps track of the current argument of the current escape sequence. Ranges from 0 to MAX_ESCAPE_PARAMETERS-1. */
    private int mArgIndex;
    /** Holds the arguments of the current escape sequence. */
    private final int[] mArgs = new int[MAX_ESCAPE_PARAMETERS];
    /** Holds the bit flags which arguments are sub parameters (after a colon) - bit N is set if <code>mArgs[N]</code> is a sub parameter. */
    private int mArgsSubParamsBitSet = 0;

    void begin() {
        mArgIndex = 0;
        Arrays.fill(mArgs, -1);
        mArgsSubParamsBitSet = 0;
    }

    void resetParameterIndex() {
        mArgIndex = 0;
    }

    void process(int state, int b) {
        switch (state) {
            case ESC_CSI:
                doCsi(b);
                break;
            case ESC_CSI_UNSUPPORTED_PARAMETER_BYTE:
            case ESC_CSI_UNSUPPORTED_INTERMEDIATE_BYTE:
                doCsiUnsupportedParameterOrIntermediateByte(b);
                break;
            case ESC_CSI_EXCLAMATION:
                if (b == 'p') { // Soft terminal reset (DECSTR, http://vt100.net/docs/vt510-rm/DECSTR).
                    terminal.softReset();
                } else {
                    rejectCsiByte(b);
                }
                break;
            case ESC_CSI_QUESTIONMARK:
                if (b == '$') parser.continueSequence(ESC_CSI_QUESTIONMARK_ARG_DOLLAR);
                else dec.processPrivateCommand(b);
                break;
            case ESC_CSI_BIGGERTHAN:
                doCsiBiggerThan(b);
                break;
            case ESC_CSI_KITTY_KEYBOARD:
                if (b == 'u') {
                    // Reject subparameters and excess parameters rather than changing modes.
                    if (mArgsSubParamsBitSet == 0 && mArgIndex <= (mKittyKeyboardCommand == '=' ? 1 : 0)) {
                        if (mKittyKeyboardCommand == '<')
                            terminal.kittyKeyboardState().pop(getArg0(1));
                        else
                            terminal.kittyKeyboardState().set(getArg0(0), getArg1(1));
                    }
                } else if ((b >= '0' && b <= '9') || b == ';' || b == ':') {
                    parseArg(b);
                } else {
                    rejectCsiByte(b);
                }
                break;
            case ESC_CSI_DOLLAR:
                dec.processRectangularCommand(b);
                break;
            case ESC_CSI_DOUBLE_QUOTE:
                dec.setCharacterProtection(b);
                break;
            case ESC_CSI_SINGLE_QUOTE:
                dec.editColumns(b);
                break;
            case ESC_CSI_QUESTIONMARK_ARG_DOLLAR:
                dec.reportPrivateMode(b);
                break;
            case ESC_CSI_ARGS_SPACE:
                int arg = getArg0(0);
                switch (b) {
                    case 'q': // "${CSI}${STYLE} q" - set cursor style (http://www.vt100.net/docs/vt510-rm/DECSCUSR).
                        switch (arg) {
                            case 0: // Blinking block.
                            case 1: // Blinking block.
                            case 2: // Steady block.
                                terminal.mCursorStyle = TERMINAL_CURSOR_STYLE_BLOCK;
                                break;
                            case 3: // Blinking underline.
                            case 4: // Steady underline.
                                terminal.mCursorStyle = TERMINAL_CURSOR_STYLE_UNDERLINE;
                                break;
                            case 5: // Blinking bar (xterm addition).
                            case 6: // Steady bar (xterm addition).
                                terminal.mCursorStyle = TERMINAL_CURSOR_STYLE_BAR;
                                break;
                        }
                        break;
                    case 't':
                    case 'u':
                        // Set margin-bell volume - ignore.
                        break;
                    default:
                        rejectCsiByte(b);
                }
                break;
            case ESC_CSI_ARGS_ASTERIX:
                int attributeChangeExtent = getArg0(0);
                if (b == 'x' && (attributeChangeExtent >= 0 && attributeChangeExtent <= 2)) {
                    // Select attribute change extent (DECSACE - http://www.vt100.net/docs/vt510-rm/DECSACE).
                    terminal.setDecsetinternalBit(DECSET_BIT_RECTANGULAR_CHANGEATTRIBUTE, attributeChangeExtent == 2);
                } else {
                    rejectCsiByte(b);
                }
                break;
            default:
                parser.unknownSequence(b);
                break;
        }
    }

    /** Reject an unsupported CSI byte without printing the rest of the sequence. */
    void rejectCsiByte(int b) {
        if (b >= 0x20 && b <= 0x2F) {
            parser.continueSequence(ESC_CSI_UNSUPPORTED_INTERMEDIATE_BYTE);
        } else if (b >= 0x30 && b <= 0x3F) {
            parser.continueSequence(ESC_CSI_UNSUPPORTED_PARAMETER_BYTE);
        } else {
            parser.unknownSequence(b);
        }
    }

    /**
     * Process byte while in the {@link #ESC_CSI_UNSUPPORTED_PARAMETER_BYTE} or
     * {@link #ESC_CSI_UNSUPPORTED_INTERMEDIATE_BYTE} escape state.
     *
     * Parse unsupported parameter, intermediate and final bytes but ignore them.
     *
     * > For Control Sequence Introducer, ... the ESC [ is followed by
     * > - any number (including none) of "parameter bytes" in the range 0x30–0x3F (ASCII 0–9:;<=>?),
     * > - then by any number of "intermediate bytes" in the range 0x20–0x2F (ASCII space and !"#$%&'()*+,-./),
     * > - then finally by a single "final byte" in the range 0x40–0x7E (ASCII @A–Z[\]^_`a–z{|}~).
     *
     * - https://en.wikipedia.org/wiki/ANSI_escape_code#Control_Sequence_Introducer_commands
     * - https://invisible-island.net/xterm/ecma-48-parameter-format.html#section5.4
     */
    private void doCsiUnsupportedParameterOrIntermediateByte(int b) {
        if (b >= 0x30 && b <= 0x3F) {
            // Stay in the drain even for malformed parameter bytes after an intermediate.
            parser.continueSequence(parser.escapeState());
        } else if (b >= 0x20 && b <= 0x2F) {
            // Optional intermediate byte `!"#$%&'()*+,-./` after parameter or intermediate byte.
            parser.continueSequence(ESC_CSI_UNSUPPORTED_INTERMEDIATE_BYTE);
        } else if (b >= 0x40 && b <= 0x7E) {
            // Final byte `@A–Z[\]^_`a–z{|}~` after parameter or intermediate byte.
            // Calling `unknownSequence()` would log an error with only a final byte, so ignore it for now.
            parser.finishSequence();
        } else {
            parser.unknownSequence(b);
        }
    }

    private void doCsiBiggerThan(int b) {
        switch (b) {
            case 'u':
                if (mArgIndex == 0 && mArgsSubParamsBitSet == 0)
                    terminal.kittyKeyboardState().push(getArg0(0));
                break;
            case 'c': // "${CSI}>c" or "${CSI}>c". Secondary Device Attributes (DA2).
                // Originally this was used for the terminal to respond with "identification code, firmware version level,
                // and hardware options" (http://vt100.net/docs/vt510-rm/DA2), with the first "41" meaning the VT420
                // terminal type. This is not used anymore, but the second version level field has been changed by xterm
                // to mean it's release number ("patch numbers" listed at http://invisible-island.net/xterm/xterm.log.html),
                // and some applications use it as a feature check:
                // * tmux used to have a "xterm won't reach version 500 for a while so set that as the upper limit" check,
                // and then check "xterm_version > 270" if rectangular area operations such as DECCRA could be used.
                // * vim checks xterm version number >140 for "Request termcap/terminfo string" functionality >276 for SGR
                // mouse report.
                // The third number is a keyboard identifier not used nowadays.
                terminal.mSession.write("\033[>41;320;0c");
                break;
            case 'm':
                // https://bugs.launchpad.net/gnome-terminal/+bug/96676/comments/25
                // Depending on the first number parameter, this can set one of the xterm resources
                // modifyKeyboard, modifyCursorKeys, modifyFunctionKeys and modifyOtherKeys.
                // http://invisible-island.net/xterm/manpage/xterm.html#RESOURCES

                // * modifyKeyboard (parameter=1):
                // Normally xterm makes a special case regarding modifiers (shift, control, etc.) to handle special keyboard
                // layouts (legacy and vt220). This is done to provide compatible keyboards for DEC VT220 and related
                // terminals that implement user-defined keys (UDK).
                // The bits of the resource value selectively enable modification of the given category when these keyboards
                // are selected. The default is "0":
                // (0) The legacy/vt220 keyboards interpret only the Control-modifier when constructing numbered
                // function-keys. Other special keys are not modified.
                // (1) allows modification of the numeric keypad
                // (2) allows modification of the editing keypad
                // (4) allows modification of function-keys, overrides use of Shift-modifier for UDK.
                // (8) allows modification of other special keys

                // * modifyCursorKeys (parameter=2):
                // Tells how to handle the special case where Control-, Shift-, Alt- or Meta-modifiers are used to add a
                // parameter to the escape sequence returned by a cursor-key. The default is "2".
                // - Set it to -1 to disable it.
                // - Set it to 0 to use the old/obsolete behavior.
                // - Set it to 1 to prefix modified sequences with CSI.
                // - Set it to 2 to force the modifier to be the second parameter if it would otherwise be the first.
                // - Set it to 3 to mark the sequence with a ">" to hint that it is private.

                // * modifyFunctionKeys (parameter=3):
                // Tells how to handle the special case where Control-, Shift-, Alt- or Meta-modifiers are used to add a
                // parameter to the escape sequence returned by a (numbered) function-
                // key. The default is "2". The resource values are similar to modifyCursorKeys:
                // Set it to -1 to permit the user to use shift- and control-modifiers to construct function-key strings
                // using the normal encoding scheme.
                // - Set it to 0 to use the old/obsolete behavior.
                // - Set it to 1 to prefix modified sequences with CSI.
                // - Set it to 2 to force the modifier to be the second parameter if it would otherwise be the first.
                // - Set it to 3 to mark the sequence with a ">" to hint that it is private.
                // If modifyFunctionKeys is zero, xterm uses Control- and Shift-modifiers to allow the user to construct
                // numbered function-keys beyond the set provided by the keyboard:
                // (Control) adds the value given by the ctrlFKeys resource.
                // (Shift) adds twice the value given by the ctrlFKeys resource.
                // (Control/Shift) adds three times the value given by the ctrlFKeys resource.
                //
                // As a special case, legacy (when oldFunctionKeys is true) or vt220 (when sunKeyboard is true)
                // keyboards interpret only the Control-modifier when constructing numbered function-keys.
                // This is done to provide compatible keyboards for DEC VT220 and related terminals that
                // implement user-defined keys (UDK).

                // * modifyOtherKeys (parameter=4):
                // Like modifyCursorKeys, tells xterm to construct an escape sequence for other keys (such as "2") when
                // modified by Control-, Alt- or Meta-modifiers. This feature does not apply to function keys and
                // well-defined keys such as ESC or the control keys. The default is "0".
                // (0) disables this feature.
                // (1) enables this feature for keys except for those with well-known behavior, e.g., Tab, Backarrow and
                // some special control character cases, e.g., Control-Space to make a NUL.
                // (2) enables this feature for keys including the exceptions listed.
                Logger.logError(terminal.mClient, LOG_TAG, "(ignored) CSI > MODIFY RESOURCE: " + getArg0(-1) + " to " + getArg1(-1));
                break;
            default:
                parseArg(b);
                break;
        }
    }

    /** Following a CSI - Control Sequence Introducer, "\033[". {@link #ESC_CSI}. */
    private void doCsi(int b) {
        switch (b) {
            case '!':
                parser.continueSequence(ESC_CSI_EXCLAMATION);
                break;
            case '"':
                parser.continueSequence(ESC_CSI_DOUBLE_QUOTE);
                break;
            case '\'':
                parser.continueSequence(ESC_CSI_SINGLE_QUOTE);
                break;
            case '$':
                parser.continueSequence(ESC_CSI_DOLLAR);
                break;
            case '*':
                parser.continueSequence(ESC_CSI_ARGS_ASTERIX);
                break;
            case '@': {
                // "CSI{n}@" - Insert ${n} space characters (ICH) - http://www.vt100.net/docs/vt510-rm/ICH.
                if (!terminal.isCursorInsideMargins()) break;
                terminal.clearWrapAndCombiningState();
                int columnsAfterCursor = terminal.mRightMargin - terminal.getCursorCol();
                int spacesToInsert = Math.min(getArg0(1), columnsAfterCursor);
                int charsToMove = columnsAfterCursor - spacesToInsert;
                terminal.getScreen().blockCopy(terminal.getCursorCol(), terminal.getCursorRow(), charsToMove, 1, terminal.getCursorCol() + spacesToInsert, terminal.getCursorRow());
                terminal.blockClear(terminal.getCursorCol(), terminal.getCursorRow(), spacesToInsert);
            }
            break;
            case 'A': // "CSI${n}A" - Cursor up (CUU) ${n} rows.
                terminal.setCursorRow(terminal.cursorRowUp(getArg0(1)));
                break;
            case 'B': // "CSI${n}B" - Cursor down (CUD) ${n} rows.
                terminal.setCursorRow(terminal.cursorRowDown(getArg0(1)));
                break;
            case 'C': // "CSI${n}C" - Cursor forward (CUF).
            case 'a': // "CSI${n}a" - Horizontal position relative (HPR). From ISO-6428/ECMA-48.
                terminal.setCursorCol(Math.min(terminal.mRightMargin - 1, terminal.getCursorCol() + getArg0(1)));
                break;
            case 'D': // "CSI${n}D" - Cursor backward (CUB) ${n} columns.
                terminal.setCursorCol(Math.max(terminal.mLeftMargin, terminal.getCursorCol() - getArg0(1)));
                break;
            case 'E': // "CSI{n}E - Cursor Next Line (CNL). From ISO-6428/ECMA-48.
                terminal.setCursorRowCol(terminal.cursorRowDown(getArg0(1)), terminal.isDecsetInternalBitSet(DECSET_BIT_ORIGIN_MODE) ? terminal.mLeftMargin : 0);
                break;
            case 'F': // "CSI{n}F - Cursor Previous Line (CPL). From ISO-6428/ECMA-48.
                terminal.setCursorRowCol(terminal.cursorRowUp(getArg0(1)), terminal.isDecsetInternalBitSet(DECSET_BIT_ORIGIN_MODE) ? terminal.mLeftMargin : 0);
                break;
            case 'G': // "CSI${n}G" - Cursor horizontal absolute (CHA) to column ${n}.
            case '`': // Horizontal Position Absolute (HPA).
                terminal.setCursorColRespectingOriginMode(getArg0(1) - 1);
                break;
            case 'H': // "${CSI}${ROW};${COLUMN}H" - Cursor position (CUP).
            case 'f': // "${CSI}${ROW};${COLUMN}f" - Horizontal and Vertical Position (HVP).
                terminal.setCursorPosition(getArg1(1) - 1, getArg0(1) - 1);
                break;
            case 'I': // Cursor Horizontal Forward Tabulation (CHT). Move the active position n tabs forward.
                terminal.setCursorCol(terminal.nextTabStop(getArg0(1)));
                break;
            case 'J': // "${CSI}${0,1,2,3}J" - Erase in Display (ED)
                // ED ignores the scrolling margins.
                switch (getArg0(0)) {
                    case 0: // Erase from the active position to the end of the screen, inclusive (default).
                        terminal.blockClear(terminal.getCursorCol(), terminal.getCursorRow(), terminal.mColumns - terminal.getCursorCol());
                        terminal.blockClear(0, terminal.getCursorRow() + 1, terminal.mColumns, terminal.mRows - (terminal.getCursorRow() + 1));
                        break;
                    case 1: // Erase from start of the screen to the active position, inclusive.
                        terminal.blockClear(0, 0, terminal.mColumns, terminal.getCursorRow());
                        terminal.blockClear(0, terminal.getCursorRow(), terminal.getCursorCol() + 1);
                        break;
                    case 2: // Erase all of the display - all lines are erased, changed to single-width, and the cursor does not
                        // move..
                        terminal.blockClear(0, 0, terminal.mColumns, terminal.mRows);
                        break;
                    case 3: // Delete all lines saved in the scrollback buffer (xterm etc)
                        terminal.clearMainTranscript();
                        break;
                    default:
                        parser.unknownSequence(b);
                        return;
                }
                terminal.clearWrapAndCombiningState();
                break;
            case 'K': // "CSI{n}K" - Erase in line (EL).
                switch (getArg0(0)) {
                    case 0: // Erase from the cursor to the end of the line, inclusive (default)
                        terminal.blockClear(terminal.getCursorCol(), terminal.getCursorRow(), terminal.mColumns - terminal.getCursorCol());
                        break;
                    case 1: // Erase from the start of the screen to the cursor, inclusive.
                        terminal.blockClear(0, terminal.getCursorRow(), terminal.getCursorCol() + 1);
                        break;
                    case 2: // Erase all of the line.
                        terminal.blockClear(0, terminal.getCursorRow(), terminal.mColumns);
                        break;
                    default:
                        parser.unknownSequence(b);
                        return;
                }
                terminal.clearWrapAndCombiningState();
                break;
            case 'L': // "${CSI}{N}L" - insert ${N} lines (IL).
            {
                if (!terminal.isCursorInsideMargins()) break;
                terminal.clearWrapAndCombiningState();
                int linesAfterCursor = terminal.mBottomMargin - terminal.getCursorRow();
                int linesToInsert = Math.min(getArg0(1), linesAfterCursor);
                int linesToMove = linesAfterCursor - linesToInsert;
                int width = terminal.mRightMargin - terminal.mLeftMargin;
                terminal.getScreen().blockCopy(terminal.mLeftMargin, terminal.getCursorRow(), width, linesToMove, terminal.mLeftMargin, terminal.getCursorRow() + linesToInsert);
                terminal.blockClear(terminal.mLeftMargin, terminal.getCursorRow(), width, linesToInsert);
            }
            break;
            case 'M': // "${CSI}${N}M" - delete N lines (DL).
            {
                if (!terminal.isCursorInsideMargins()) break;
                terminal.clearWrapAndCombiningState();
                int linesAfterCursor = terminal.mBottomMargin - terminal.getCursorRow();
                int linesToDelete = Math.min(getArg0(1), linesAfterCursor);
                int linesToMove = linesAfterCursor - linesToDelete;
                int width = terminal.mRightMargin - terminal.mLeftMargin;
                terminal.getScreen().blockCopy(terminal.mLeftMargin, terminal.getCursorRow() + linesToDelete, width, linesToMove, terminal.mLeftMargin, terminal.getCursorRow());
                terminal.blockClear(terminal.mLeftMargin, terminal.getCursorRow() + linesToMove, width, linesToDelete);
            }
            break;
            case 'P': // "${CSI}{N}P" - delete ${N} characters (DCH).
            {
                // http://www.vt100.net/docs/vt510-rm/DCH: "If ${N} is greater than the number of characters between the
                // cursor and the right margin, then DCH only deletes the remaining characters.
                // As characters are deleted, the remaining characters between the cursor and right margin move to the left.
                // Character attributes move with the characters. The terminal adds blank spaces with no visual character
                // attributes at the right margin. DCH has no effect outside the scrolling margins."
                if (!terminal.isCursorInsideMargins()) break;
                terminal.clearWrapAndCombiningState();
                int cellsAfterCursor = terminal.mRightMargin - terminal.getCursorCol();
                int cellsToDelete = Math.min(getArg0(1), cellsAfterCursor);
                int cellsToMove = cellsAfterCursor - cellsToDelete;
                terminal.getScreen().blockCopy(terminal.getCursorCol() + cellsToDelete, terminal.getCursorRow(), cellsToMove, 1, terminal.getCursorCol(), terminal.getCursorRow());
                terminal.blockClear(terminal.getCursorCol() + cellsToMove, terminal.getCursorRow(), cellsToDelete);
            }
            break;
            case 'S': { // "${CSI}${N}S" - scroll up ${N} lines (default = 1) (SU).
                // Like SD below, scroll at most the height of the scroll region: once every line in it
                // has been scrolled out, scrolling further only pushes blank lines into the transcript
                // and evicts real history. This matches xterm and tmux.
                final int linesToScroll = Math.min(getArg0(1), terminal.mBottomMargin - terminal.mTopMargin);
                for (int i = 0; i < linesToScroll; i++)
                    terminal.scrollDownOneLine();
                break;
            }
            case 'T':
                if (mArgIndex == 0) {
                    // "${CSI}${N}T" - Scroll down N lines (default = 1) (SD).
                    // http://vt100.net/docs/vt510-rm/SD: "N is the number of lines to move the user window up in page
                    // memory. N new lines appear at the top of the display. N old lines disappear at the bottom of the
                    // display. You cannot pan past the top margin of the current page".
                    final int linesToScrollArg = getArg0(1);
                    final int linesBetweenTopAndBottomMargins = terminal.mBottomMargin - terminal.mTopMargin;
                    final int linesToScroll = Math.min(linesBetweenTopAndBottomMargins, linesToScrollArg);
                    terminal.getScreen().blockCopy(terminal.mLeftMargin, terminal.mTopMargin, terminal.mRightMargin - terminal.mLeftMargin, linesBetweenTopAndBottomMargins - linesToScroll, terminal.mLeftMargin, terminal.mTopMargin + linesToScroll);
                    terminal.blockClear(terminal.mLeftMargin, terminal.mTopMargin, terminal.mRightMargin - terminal.mLeftMargin, linesToScroll);
                } else {
                    // "${CSI}${func};${startx};${starty};${firstrow};${lastrow}T" - initiate highlight mouse tracking.
                    parser.unimplementedSequence(b);
                }
                break;
            case 'X': // "${CSI}${N}X" - Erase ${N:=1} character(s) (ECH). FIXME: Clears character attributes?
                terminal.clearWrapAndCombiningState();
                terminal.getScreen().blockSet(terminal.getCursorCol(), terminal.getCursorRow(), Math.min(getArg0(1), terminal.mColumns - terminal.getCursorCol()), 1, ' ', terminal.getStyle());
                break;
            case 'Z': // Cursor Backward Tabulation (CBT). Move the active position n tabs backward.
                int numberOfTabs = getArg0(1);
                int newCol = terminal.mLeftMargin;
                for (int i = terminal.getCursorCol() - 1; i >= 0; i--)
                    if (terminal.mTabStop[i]) {
                        if (--numberOfTabs == 0) {
                            newCol = Math.max(i, terminal.mLeftMargin);
                            break;
                        }
                    }
                if (newCol != terminal.getCursorCol()) terminal.setCursorCol(newCol);
                break;
            case '?': // Esc [ ? -- start of a private parameter byte
                if (mArgIndex == 0 && mArgs[0] == -1) parser.continueSequence(ESC_CSI_QUESTIONMARK);
                else rejectCsiByte(b);
                break;
            case '>': // "Esc [ >" -- start of a private parameter byte
                if (mArgIndex == 0 && mArgs[0] == -1) parser.continueSequence(ESC_CSI_BIGGERTHAN);
                else rejectCsiByte(b);
                break;
            case '<': // "Esc [ <" -- start of a private parameter byte
            case '=': // "Esc [ =" -- start of a private parameter byte
                if (mArgIndex == 0 && mArgs[0] == -1) {
                    mKittyKeyboardCommand = b;
                    parser.continueSequence(ESC_CSI_KITTY_KEYBOARD);
                } else {
                    rejectCsiByte(b);
                }
                break;
            case 'b': // Repeat the preceding graphic character Ps times (REP).
                text.repeatLastCharacter(getArg0(1));
                break;
            case 'c': // Primary Device Attributes (http://www.vt100.net/docs/vt510-rm/DA1) if argument is missing or zero.
                // The important part that may still be used by some (tmux stores this value but does not currently use it)
                // is the first response parameter identifying the terminal service class, where we send 64 for "vt420".
                // This is followed by a list of attributes which is probably unused by applications. Send like xterm.
                if (getArg0(0) == 0) terminal.mSession.write("\033[?64;1;2;4;6;9;15;18;21;22c");
                break;
            case 'd': // ESC [ Pn d - Vert Position Absolute
                terminal.setCursorRowRespectingOriginMode(getArg0(1) - 1);
                break;
            case 'e': // Vertical Position Relative (VPR). From ISO-6429 (ECMA-48).
                terminal.setCursorRowRespectingOriginMode(terminal.getCursorRow() - (terminal.isDecsetInternalBitSet(DECSET_BIT_ORIGIN_MODE) ? terminal.mTopMargin : 0) + getArg0(1));
                break;
            // case 'f': "${CSI}${ROW};${COLUMN}f" - Horizontal and Vertical Position (HVP). Grouped with case 'H'.
            case 'g': // Clear tab stop
                switch (getArg0(0)) {
                    case 0:
                        terminal.mTabStop[terminal.getCursorCol()] = false;
                        break;
                    case 3:
                        for (int i = 0; i < terminal.mColumns; i++) {
                            terminal.mTabStop[i] = false;
                        }
                        break;
                    default:
                        // Specified to have no effect.
                        break;
                }
                break;
            case 'h': // Set Mode
                doSetMode(true);
                break;
            case 'l': // Reset Mode
                doSetMode(false);
                break;
            case 'm': // Esc [ Pn m - character attributes. (can have up to 16 numerical arguments)
                selectGraphicRendition();
                break;
            case 'n': // Esc [ Pn n - ECMA-48 Status Report Commands
                // sendDeviceAttributes()
                switch (getArg0(0)) {
                    case 5: // Device status report (DSR):
                        // Answer is ESC [ 0 n (Terminal OK).
                        byte[] dsr = {(byte) 27, (byte) '[', (byte) '0', (byte) 'n'};
                        terminal.mSession.write(dsr, 0, dsr.length);
                        break;
                    case 6: // Cursor position report (CPR):
                        terminal.reportCursorPosition(false);
                        break;
                    default:
                        break;
                }
                break;
            case 'r': // "CSI${top};${bottom}r" - set top and bottom Margins (DECSTBM).
            {
                // https://vt100.net/docs/vt510-rm/DECSTBM.html
                // The top margin defaults to 1, the bottom margin defaults to mRows.
                // The escape sequence numbers top 1..23, but we number top 0..22.
                // The escape sequence numbers bottom 2..24, and so do we (because we use a zero based numbering
                // scheme, but we store the first line below the bottom-most scrolling line.
                // As a result, we adjust the top line by -1, but we leave the bottom line alone.
                int top = getArg0(1);
                int bottom = Math.min(getArg1(terminal.mRows), terminal.mRows);
                if (top < 1 || top >= bottom) break;
                terminal.mTopMargin = top - 1;
                terminal.mBottomMargin = bottom;

                // DECSTBM moves the cursor to column 1, line 1 of the page respecting origin mode.
                terminal.setCursorPosition(0, 0);
            }
            break;
            case 's':
                if (terminal.isDecsetInternalBitSet(DECSET_BIT_LEFTRIGHT_MARGIN_MODE)) {
                    // Set left and right margins (DECSLRM - http://www.vt100.net/docs/vt510-rm/DECSLRM).
                    int left = getArg0(1) - 1;
                    int right = Math.min(getArg1(terminal.mColumns), terminal.mColumns);
                    if (right - left < 2) break;
                    terminal.mLeftMargin = left;
                    terminal.mRightMargin = right;
                    // DECSLRM moves the cursor to column 1, line 1 of the page.
                    terminal.setCursorPosition(0, 0);
                } else {
                    // Save cursor (ANSI.SYS), available only when DECLRMM is disabled.
                    terminal.saveCursor();
                }
                break;
            case 't': // Window manipulation (from dtterm, as well as extensions)
                switch (getArg0(0)) {
                    case 11: // Report xterm window state. If the xterm window is open (non-iconified), it returns CSI 1 t .
                        terminal.mSession.write("\033[1t");
                        break;
                    case 13: // Report xterm window position. Result is CSI 3 ; x ; y t
                        terminal.mSession.write("\033[3;0;0t");
                        break;
                    case 14: // Report xterm window in pixels. Result is CSI 4 ; height ; width t
                        terminal.mSession.write(String.format(Locale.US, "\033[4;%d;%dt", terminal.mRows * terminal.getCellHeightPixels(), terminal.mColumns * terminal.getCellWidthPixels()));
                        break;
                    case 16: // Report xterm character cell size in pixels. Result is CSI 6 ; height ; width t
                        terminal.mSession.write(String.format(Locale.US, "\033[6;%d;%dt", terminal.getCellHeightPixels(), terminal.getCellWidthPixels()));
                        break;
                    case 18: // Report the size of the text area in characters. Result is CSI 8 ; height ; width t
                        terminal.mSession.write(String.format(Locale.US, "\033[8;%d;%dt", terminal.mRows, terminal.mColumns));
                        break;
                    case 19: // Report the size of the screen in characters. Result is CSI 9 ; height ; width t
                        // We report the same size as the view, since it's the view really isn't resizable from the shell.
                        terminal.mSession.write(String.format(Locale.US, "\033[9;%d;%dt", terminal.mRows, terminal.mColumns));
                        break;
                    case 20: // Report xterm windows icon label. Result is OSC L label ST. Disabled due to security concerns:
                        terminal.mSession.write("\033]LIconLabel\033\\");
                        break;
                    case 21: // Report xterm windows title. Result is OSC l label ST. Disabled due to security concerns:
                        terminal.mSession.write("\033]l\033\\");
                        break;
                    case 22:
                        // 22;0 -> Save xterm icon and window title on stack.
                        // 22;1 -> Save xterm icon title on stack.
                        // 22;2 -> Save xterm window title on stack.
                        terminal.pushTitle();
                        break;
                    case 23: // Like 22 above but restore from stack.
                        terminal.popTitle();
                        break;
                    default:
                        // Ignore window manipulation.
                        break;
                }
                break;
            case 'u': // Restore cursor (ANSI.SYS).
                terminal.restoreCursor();
                break;
            case ' ':
                parser.continueSequence(ESC_CSI_ARGS_SPACE);
                break;
            default:
                parseArg(b);
                break;
        }
    }

    /** Select Graphic Rendition (SGR) - see http://en.wikipedia.org/wiki/ANSI_escape_code#graphics. */
    private void selectGraphicRendition() {
        if (mArgIndex >= mArgs.length) mArgIndex = mArgs.length - 1;
        for (int i = 0; i <= mArgIndex; i++) {
            // Skip leading sub parameters:
            if ((mArgsSubParamsBitSet & (1 << i)) != 0) {
                continue;
            }

            int code = getArg(i, 0, false);
            if (code < 0) {
                if (mArgIndex > 0) {
                    continue;
                } else {
                    code = 0;
                }
            }
            if (code == 0) { // reset
                terminal.mForeColor = TextStyle.COLOR_INDEX_FOREGROUND;
                terminal.mBackColor = TextStyle.COLOR_INDEX_BACKGROUND;
                terminal.mEffect = 0;
            } else if (code == 1) {
                terminal.mEffect |= TextStyle.CHARACTER_ATTRIBUTE_BOLD;
            } else if (code == 2) {
                terminal.mEffect |= TextStyle.CHARACTER_ATTRIBUTE_DIM;
            } else if (code == 3) {
                terminal.mEffect |= TextStyle.CHARACTER_ATTRIBUTE_ITALIC;
            } else if (code == 4) {
                if (i + 1 <= mArgIndex && ((mArgsSubParamsBitSet & (1 << (i + 1))) != 0)) {
                    // Sub parameter, see https://sw.kovidgoyal.net/kitty/underlines/
                    i++;
                    if (mArgs[i] == 0) {
                        // No underline.
                        terminal.mEffect &= ~TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE;
                    } else {
                        // Different variations of underlines: https://sw.kovidgoyal.net/kitty/underlines/
                        terminal.mEffect |= TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE;
                    }
                } else {
                    terminal.mEffect |= TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE;
                }
            } else if (code == 5) {
                terminal.mEffect |= TextStyle.CHARACTER_ATTRIBUTE_BLINK;
            } else if (code == 7) {
                terminal.mEffect |= TextStyle.CHARACTER_ATTRIBUTE_INVERSE;
            } else if (code == 8) {
                terminal.mEffect |= TextStyle.CHARACTER_ATTRIBUTE_INVISIBLE;
            } else if (code == 9) {
                terminal.mEffect |= TextStyle.CHARACTER_ATTRIBUTE_STRIKETHROUGH;
            } else if (code == 10) {
                // Exit alt charset (TERM=linux) - ignore.
            } else if (code == 11) {
                // Enter alt charset (TERM=linux) - ignore.
            } else if (code == 22) { // Normal color or intensity, neither bright, bold nor faint.
                terminal.mEffect &= ~(TextStyle.CHARACTER_ATTRIBUTE_BOLD | TextStyle.CHARACTER_ATTRIBUTE_DIM);
            } else if (code == 23) { // not italic, but rarely used as such; clears standout with TERM=screen
                terminal.mEffect &= ~TextStyle.CHARACTER_ATTRIBUTE_ITALIC;
            } else if (code == 24) { // underline: none
                terminal.mEffect &= ~TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE;
            } else if (code == 25) { // blink: none
                terminal.mEffect &= ~TextStyle.CHARACTER_ATTRIBUTE_BLINK;
            } else if (code == 27) { // image: positive
                terminal.mEffect &= ~TextStyle.CHARACTER_ATTRIBUTE_INVERSE;
            } else if (code == 28) {
                terminal.mEffect &= ~TextStyle.CHARACTER_ATTRIBUTE_INVISIBLE;
            } else if (code == 29) {
                terminal.mEffect &= ~TextStyle.CHARACTER_ATTRIBUTE_STRIKETHROUGH;
            } else if (code >= 30 && code <= 37) {
                terminal.mForeColor = code - 30;
            } else if (code == 38 || code == 48 || code == 58) {
                // Extended set foreground(38)/background(48)/underline(58) color.
                // This is followed by either "2;$R;$G;$B" to set a 24-bit color or
                // "5;$INDEX" to set an indexed color.
                if (i + 2 > mArgIndex) break;
                int firstArg = mArgs[i + 1];
                if (firstArg == 2) {
                    if (i + 4 > mArgIndex) {
                        Logger.logWarn(terminal.mClient, LOG_TAG, "Too few CSI" + code + ";2 RGB arguments");
                        break;
                    } else {
                        int red = getArg(i + 2, 0, false);
                        int green = getArg(i + 3, 0, false);
                        int blue = getArg(i + 4, 0, false);

                        if (red < 0 || green < 0 || blue < 0 || red > 255 || green > 255 || blue > 255) {
                            parser.finishSequenceAndLogError("Invalid RGB: " + red + "," + green + "," + blue);
                        } else {
                            int argbColor = 0xff_00_00_00 | (red << 16) | (green << 8) | blue;
                            switch (code) {
                                case 38: terminal.mForeColor = argbColor; break;
                                case 48: terminal.mBackColor = argbColor; break;
                                case 58: terminal.mUnderlineColor = argbColor; break;
                            }
                        }
                        i += 4; // "2;P_r;P_g;P_r"
                    }
                } else if (firstArg == 5) {
                    int color = getArg(i + 2, 0, false);
                    i += 2; // "5;P_s"
                    if (color >= 0 && color < TextStyle.COLOR_INDEX_FOREGROUND) {
                        switch (code) {
                            case 38: terminal.mForeColor = color; break;
                            case 48: terminal.mBackColor = color; break;
                            case 58: terminal.mUnderlineColor = color; break;
                        }
                    } else {
                        if (LOG_ESCAPE_SEQUENCES) Logger.logWarn(terminal.mClient, LOG_TAG, "Invalid color index: " + color);
                    }
                } else {
                    parser.finishSequenceAndLogError("Invalid ISO-8613-3 SGR first argument: " + firstArg);
                    break;
                }
            } else if (code == 39) { // Set default foreground color.
                terminal.mForeColor = TextStyle.COLOR_INDEX_FOREGROUND;
            } else if (code >= 40 && code <= 47) { // Set background color.
                terminal.mBackColor = code - 40;
            } else if (code == 49) { // Set default background color.
                terminal.mBackColor = TextStyle.COLOR_INDEX_BACKGROUND;
            } else if (code == 59) { // Set default underline color.
                terminal.mUnderlineColor = TextStyle.COLOR_INDEX_FOREGROUND;
            } else if (code >= 90 && code <= 97) { // Bright foreground colors (aixterm codes).
                terminal.mForeColor = code - 90 + 8;
            } else if (code >= 100 && code <= 107) { // Bright background color (aixterm codes).
                terminal.mBackColor = code - 100 + 8;
            } else {
                if (LOG_ESCAPE_SEQUENCES)
                    Logger.logWarn(terminal.mClient, LOG_TAG, String.format(Locale.US, "SGR unknown code %d", code));
            }
        }
    }

    /** "CSI P_m h" for set or "CSI P_m l" for reset ANSI mode. */
    private void doSetMode(boolean newValue) {
        int modeBit = getArg0(0);
        switch (modeBit) {
            case 4: // Set="Insert Mode". Reset="Replace Mode". (IRM).
                terminal.mInsertMode = newValue;
                break;
            case 20: // Normal Linefeed (LNM).
                parser.unknownParameter(modeBit);
                // http://www.vt100.net/docs/vt510-rm/LNM
                break;
            case 34:
                // Normal cursor visibility - when using TERM=screen, see
                // http://www.gnu.org/software/screen/manual/html_node/Control-Sequences.html
                break;
            default:
                parser.unknownParameter(modeBit);
                break;
        }
    }

    /**
     * Process the next ASCII character of a parameter.
     *
     * <p>You must use the ; character to separate parameters and : to separate sub-parameters.
     *
     * <p>Parameter characters modify the action or interpretation of the sequence. Originally
     * you can use up to 16 parameters per sequence, but following at least xterm and alacritty
     * we use a common space for parameters and sub-parameters, allowing 32 in total.
     *
     * <p>All parameters are unsigned, positive decimal integers, with the most significant
     * digit sent first. Any parameter greater than 9999 (decimal) is set to 9999
     * (decimal). If you do not specify a value, a 0 value is assumed. A 0 value
     * or omitted parameter indicates a default value for the sequence. For most
     * sequences, the default value is 1.
     *
     * <p>References:
     * <a href="https://vt100.net/docs/vt510-rm/chapter4.html#S4.3.3">VT510 Video Terminal Programmer Information: Control Sequences</a>
     * <a href="https://github.com/alacritty/vte/issues/22">alacritty/vte: Implement colon separated CSI parameters</a>
     * */
    void parseArg(int b) {
        if (b >= '0' && b <= '9') {
            if (mArgIndex < mArgs.length) {
                int oldValue = mArgs[mArgIndex];
                int thisDigit = b - '0';
                int value;
                if (oldValue >= 0) {
                    value = oldValue * 10 + thisDigit;
                } else {
                    value = thisDigit;
                }
                if (value > 9999)
                    value = 9999;
                mArgs[mArgIndex] = value;
            }
            parser.continueSequence(parser.escapeState());
        } else if (b == ';' || b == ':') {
            if (mArgIndex + 1 < mArgs.length) {
                mArgIndex++;
                if (b == ':') {
                    mArgsSubParamsBitSet |= 1 << mArgIndex;
                }
            } else {
                logError("Too many parameters when in state: " + parser.escapeState());
            }
            parser.continueSequence(parser.escapeState());
        } else {
            rejectCsiByte(b);
        }
    }

    int getArg0(int defaultValue) {
        return getArg(0, defaultValue, true);
    }

    int lastParameterIndex() {
        return mArgIndex;
    }

    private int getArg1(int defaultValue) {
        return getArg(1, defaultValue, true);
    }

    int getArg(int index, int defaultValue, boolean treatZeroAsDefault) {
        int result = mArgs[index];
        if (result < 0 || (result == 0 && treatZeroAsDefault)) {
            result = defaultValue;
        }
        return result;
    }

    void logError(String errorType) {
        if (LOG_ESCAPE_SEQUENCES) {
            StringBuilder buf = new StringBuilder();
            buf.append(errorType);
            buf.append(", escapeState=");
            buf.append(parser.escapeState());
            boolean firstArg = true;
            if (mArgIndex >= mArgs.length) mArgIndex = mArgs.length - 1;
            for (int i = 0; i <= mArgIndex; i++) {
                int value = mArgs[i];
                if (value >= 0) {
                    if (firstArg) {
                        firstArg = false;
                        buf.append(", args={");
                    } else {
                        buf.append(',');
                    }
                    buf.append(value);
                }
            }
            if (!firstArg) buf.append('}');
            parser.finishSequenceAndLogError(buf.toString());
        }
    }
}
