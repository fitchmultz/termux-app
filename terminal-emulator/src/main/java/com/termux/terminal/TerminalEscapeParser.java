package com.termux.terminal;

import static com.termux.terminal.TerminalEmulator.DECSET_BIT_APPLICATION_KEYPAD;
import static com.termux.terminal.TerminalEmulator.DECSET_BIT_ORIGIN_MODE;
import static com.termux.terminal.TerminalEmulator.UNICODE_REPLACEMENT_CHAR;

/** Decodes the PTY byte stream and routes VT control sequences to their protocol handlers. */
final class TerminalEscapeParser {
    private final TerminalEmulator terminal;
    private final TerminalTextWriter text;
    private final TerminalCsiProcessor mCsi;
    private final TerminalDcsProcessor mDcs;
    private final TerminalOscProcessor mOsc;
    private final TerminalApcProcessor mApc;
    private final Utf8Decoder mUtf8Decoder = new Utf8Decoder();

    TerminalEscapeParser(TerminalEmulator terminal, TerminalTextWriter text, TerminalHyperlinks links) {
        this.terminal = terminal;
        this.text = text;
        mCsi = new TerminalCsiProcessor(terminal, this, text);
        mDcs = new TerminalDcsProcessor(terminal, this);
        mOsc = new TerminalOscProcessor(terminal, this, links);
        mApc = new TerminalApcProcessor(terminal, this);
    }

    /** Log unknown or unimplemented escape sequences received from the shell process. */
    static final boolean LOG_ESCAPE_SEQUENCES = false;


    /*
     * Escape sequences starting with an ESC character.
     *
     * - https://vt100.net/docs/vt220-rm/chapter2.html#S2.5.1
     * - https://invisible-island.net/xterm/ctlseqs/ctlseqs.html#h3-Controls-beginning-with-ESC
     * - https://invisible-island.net/xterm/ctlseqs/ctlseqs.html#h3-C1-lparen-8-Bit-rparen-Control-Characters
     * - https://en.wikipedia.org/wiki/C0_and_C1_control_codes
     */

    /** Escape processing: Not currently in an escape sequence. */
    private static final int ESC_NONE = 0;
    /** Escape processing: Have seen an ESC character - proceed to {@link #doEsc(int)} */
    private static final int ESC = 1;
    /** Escape processing: Have seen ESC POUND */
    private static final int ESC_POUND = 2;
    /** Escape processing: Have seen ESC and a character-set-select ( char */
    private static final int ESC_SELECT_LEFT_PAREN = 3;
    /** Escape processing: Have seen ESC and a character-set-select ) char */
    private static final int ESC_SELECT_RIGHT_PAREN = 4;

    /** Escape processing: ESC % */
    private static final int ESC_PERCENT = 9;
    static final int ESC_OSC = 10;
    static final int ESC_OSC__ESC = 11;
    static final int ESC_DCS = 13;
    static final int ESC_APC = 20;
    static final int ESC_APC__ESC = 21;
    static final String LOG_TAG = "TerminalEmulator";

    /**
     * An ignored or rejected control string whose remaining bytes are drained through its terminator and never
     * printed. The escaped flag remembers an ESC, so the following {@code '\\'} completes the ST.
     */
    enum DiscardControlString { NONE, OSC, DCS, APC, SOS_OR_PM }
    private DiscardControlString mDiscardControlString = DiscardControlString.NONE;
    private boolean mDiscardControlStringEscape;



    /**
     * True if the current escape sequence should continue, false if the current escape sequence should be terminated.
     * Used when parsing a single character.
     */
    private boolean mContinueSequence;

    /** The current state of the escape sequence state machine. One of the ESC_* constants. */
    private int mEscapeState;


    /**
     * The initial capacity for {@link #mTerminalControlArgs}.
     */
    private static final int TERMINAL_CONTROL_ARGS__INITIAL_CAPACITY = 16;

    /**
     * The default max length for {@link #mTerminalControlArgs}.
     * Needs to be large enough to contain reasonable OSC 52 pastes, sixel and iterm images data.
     */
    static final int TERMINAL_CONTROL_ARGS__DEFAULT_MAX_LENGTH = 8192;
    int mTerminalControlArgsMaxLength = TERMINAL_CONTROL_ARGS__DEFAULT_MAX_LENGTH;

    /** The terminal control arguments string buffer, like for OSC, DCS, APC commands. */
    private StringBuilder mTerminalControlArgs = new StringBuilder(TERMINAL_CONTROL_ARGS__INITIAL_CAPACITY);

    /**
     * Incremental UTF-8 decoder for PTY bytes. It is idle, or collecting exactly one 2-4 byte
     * sequence; bytes are never accepted partially. Invalid input is reported, not guessed.
     */
    private static final class Utf8Decoder {
        /** The byte was stored; a later byte completes the sequence. */
        static final int NEED_MORE = -1;
        /** The byte does not continue the held sequence; the caller reports it and retries the byte. */
        static final int REPROCESS = -2;

        private final byte[] mBytes = new byte[4];
        private int mLength;
        private int mExpectedLength;

        boolean isIdle() { return mExpectedLength == 0; }

        int feed(byte b) {
            if (mExpectedLength == 0) {
                if ((b & 0b10000000) == 0) return b; // 7-bit ASCII
                else if ((b & 0b11100000) == 0b11000000) mExpectedLength = 2; // 110xxxxx
                else if ((b & 0b11110000) == 0b11100000) mExpectedLength = 3; // 1110xxxx
                else if ((b & 0b11111000) == 0b11110000) mExpectedLength = 4; // 11110xxx
                else return UNICODE_REPLACEMENT_CHAR; // Not a valid sequence start.
                mBytes[mLength++] = b;
                return NEED_MORE;
            }

            if ((b & 0b11000000) != 0b10000000) { // 10xxxxxx is the only continuation byte.
                reset();
                return REPROCESS;
            }

            mBytes[mLength++] = b;
            if (mLength < mExpectedLength) return NEED_MORE;

            byte firstByteMask = (byte) (mLength == 2 ? 0b00011111 : (mLength == 3 ? 0b00001111 : 0b00000111));
            int codePoint = mBytes[0] & firstByteMask;
            for (int i = 1; i < mLength; i++) codePoint = (codePoint << 6) | (mBytes[i] & 0b00111111);
            int minimumCodePoint = mLength == 2 ? 0x80 : mLength == 3 ? 0x800 : 0x10000;
            if (codePoint < minimumCodePoint || codePoint > Character.MAX_CODE_POINT
                || (codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE)) {
                codePoint = UNICODE_REPLACEMENT_CHAR;
            }
            reset();
            return codePoint;
        }

        void reset() { mLength = mExpectedLength = 0; }
    }

    void processByte(byte byteToProcess) {
        if (byteToProcess >= 0 && mUtf8Decoder.isIdle()) {
            processCodePoint(byteToProcess);
            return;
        }
        final int decoded = mUtf8Decoder.feed(byteToProcess);
        if (decoded == Utf8Decoder.NEED_MORE) return;
        if (decoded == Utf8Decoder.REPROCESS) {
            // Replace the truncated sequence, then retry this byte unchanged. The Unicode Standard
            // 6.2, Table 3-7: successor bytes that form a valid sequence are not consumed as part of
            // the ill-formed one.
            processCodePoint(UNICODE_REPLACEMENT_CHAR);
            processByte(byteToProcess);
            return;
        }

        int codePoint = decoded;
        if (codePoint >= 0x80 && codePoint <= 0x9F) {
            // A C1 control decoded from UTF-8 is ignored. They are not used nowadays and increase
            // the risk of messing up the terminal state on binary input. XTerm does not allow them
            // in utf-8: "It is not possible to use a C1 control obtained from decoding the UTF-8
            // text" - http://invisible-island.net/xterm/ctlseqs/ctlseqs.html
            return;
        }
        if (Character.getType(codePoint) == Character.UNASSIGNED) {
            codePoint = UNICODE_REPLACEMENT_CHAR;
        }
        if (isGround() && codePoint >= 0xA0) {
            text.emitCodePoint(codePoint);
            return;
        }
        processCodePoint(codePoint);
    }

    /** Start draining an ignored control string or the remainder of a rejected one. */
    void beginDiscardControlString(DiscardControlString kind, boolean afterEscape) {
        mDiscardControlString = kind;
        mDiscardControlStringEscape = afterEscape;
    }

    private void clearDiscardControlString() {
        mDiscardControlString = DiscardControlString.NONE;
        mDiscardControlStringEscape = false;
    }

    /**
     * Consume a code point while an ignored or rejected control string is being drained.
     *
     * @return {@code true} when the code point belonged to the drain and must not be interpreted.
     */
    boolean drainDiscardedControlString(int b) {
        if (mDiscardControlString == DiscardControlString.NONE) return false;
        if (b == 24 || b == 26 || (mDiscardControlString == DiscardControlString.OSC && b == 7)
            || (mDiscardControlStringEscape && b == '\\')) {
            clearDiscardControlString();
        } else {
            mDiscardControlStringEscape = b == 27;
        }
        return true;
    }

    void processCodePoint(int b) {
        if (!isGround() || b < 32 || b == 127) {
            text.breakCombiningRun();
        }
        if (drainDiscardedControlString(b)) return;
        // Cancellation must take precedence over image fast paths and release partial payloads.
        if ((b == 24 || b == 26) && (mEscapeState == ESC_DCS || mEscapeState == ESC_OSC
            || mEscapeState == ESC_OSC__ESC || mEscapeState == ESC_APC || mEscapeState == ESC_APC__ESC)) {
            clearTerminalControlArgs();
            clearOscTypeVariables();
            clearDcsTypeVariables();
            mOsc.discardImage();
            clearApcTypeVariables();
            mApc.discardUpload();
            finishSequence();
            return;
        }
        if (mEscapeState == ESC_OSC && mOsc.isItermImageOsc()) {
            mContinueSequence = false;
            mOsc.receive(b);
            if (!mContinueSequence) mEscapeState = ESC_NONE;
            return;
        }

        if (mEscapeState == ESC_DCS && (b == 27 || mDcs.hasPendingEscape() || mDcs.isSixelDcs())) {
            if (b == 27) {
                mDcs.receiveEscape();
                return;
            }
            mContinueSequence = false;
            mDcs.receive(b);
            if (!mContinueSequence) mEscapeState = ESC_NONE;
            return;
        }

        // The Application Program-Control (APC) string might be arbitrary non-printable characters, so handle that early.
        if (mEscapeState == ESC_APC) {
            mContinueSequence = false;
            mApc.receive(b);
            if (!mContinueSequence) mEscapeState = ESC_NONE;
            return;
        } else if (mEscapeState == ESC_APC__ESC) {
            mContinueSequence = false;
            mApc.receiveEsc(b);
            if (!mContinueSequence) mEscapeState = ESC_NONE;
            return;
        }

        switch (b) {
            case 0: // Null character (NUL, ^@). Do nothing.
                break;
            case 7: // Bell (BEL, ^G, \a). If in an OSC sequence, BEL may terminate a string; otherwise signal bell.
                if (mEscapeState == ESC_OSC)
                    mOsc.receive(b);
                else
                    terminal.mSession.onBell();
                break;
            case 8: // Backspace (BS, ^H).
                if (terminal.mLeftMargin == terminal.getCursorCol()) {
                    // Jump to previous line if it was auto-wrapped.
                    int previousRow = terminal.getCursorRow() - 1;
                    if (previousRow >= 0 && terminal.getScreen().getLineWrap(previousRow)) {
                        terminal.getScreen().clearLineWrap(previousRow);
                        terminal.setCursorRowCol(previousRow, terminal.mRightMargin - 1);
                    }
                } else {
                    terminal.setCursorCol(Math.max(0, terminal.getCursorCol() - 1));
                }
                break;
            case 9: // Horizontal tab (HT, \t) - move to next tab stop, but not past edge of screen
                // XXX: Should perhaps use color if writing to new cells. Try with
                //       printf "\033[41m\tXX\033[0m\n"
                // The OSX Terminal.app colors the spaces from the tab red, but xterm does not.
                // Note that Terminal.app only colors on new cells, in e.g.
                //       printf "\033[41m\t\r\033[42m\tXX\033[0m\n"
                // the first cells are created with a red background, but when tabbing over
                // them again with a green background they are not overwritten.
                int targetColumn = terminal.nextTabStop(1);
                if (targetColumn != terminal.getCursorCol()) terminal.setCursorCol(targetColumn);
                break;
            case 10: // Line feed (LF, \n).
            case 11: // Vertical tab (VT, \v).
            case 12: // Form feed (FF, \f).
                // Ignore CR/LF inside DCS by default (including sixel) or OSC if requested (like for iTerm).
                if (!
                    (mEscapeState == ESC_DCS ||
                    ((mEscapeState == ESC_OSC || mEscapeState == ESC_OSC__ESC) && mOsc.isItermImageOsc()))) {
                    terminal.doLinefeed();
                }
                break;
            case 13: // Carriage return (CR, \r).
                if (!
                    (mEscapeState == ESC_DCS ||
                    ((mEscapeState == ESC_OSC || mEscapeState == ESC_OSC__ESC) && mOsc.isItermImageOsc()))) {
                    terminal.setCursorCol(terminal.getCursorCol() < terminal.mLeftMargin && !terminal.isDecsetInternalBitSet(DECSET_BIT_ORIGIN_MODE)
                        ? 0 : terminal.mLeftMargin);
                }
                break;
            case 14: // Shift Out (Ctrl-N, SO) → Switch to Alternate Character Set. This invokes the G1 character set.
                terminal.mUseLineDrawingUsesG0 = false;
                break;
            case 15: // Shift In (Ctrl-O, SI) → Switch to Standard Character Set. This invokes the G0 character set.
                terminal.mUseLineDrawingUsesG0 = true;
                break;
            case 24: // CAN.
            case 26: // SUB.
                // Cancel any escape sequence in progress. Nothing is printed, as in xterm.
                if (mEscapeState != ESC_NONE) {
                    mEscapeState = ESC_NONE;
                }
                break;
            case 27: // ESC
                // Starts an escape sequence unless we're parsing a string
                if (mEscapeState != ESC_OSC) {
                    startEscapeSequence();
                } else {
                    mOsc.receive(b);
                }
                break;
            default:
                mContinueSequence = false;
                switch (mEscapeState) {
                    case ESC_NONE:
                        // DEL (127) is not a graphic character and is ignored, as in xterm.
                        if (b >= 32 && b != 127) text.emitCodePoint(b);
                        break;
                    case ESC:
                        doEsc(b);
                        break;
                    case ESC_POUND:
                        doEscPound(b);
                        break;
                    case ESC_SELECT_LEFT_PAREN: // Designate G0 Character Set (ISO 2022, VT100).
                        terminal.mUseLineDrawingG0 = (b == '0');
                        break;
                    case ESC_SELECT_RIGHT_PAREN: // Designate G1 Character Set (ISO 2022, VT100).
                        terminal.mUseLineDrawingG1 = (b == '0');
                        break;
                    case ESC_PERCENT:
                        break;
                    case ESC_OSC:
                        mOsc.receive(b);
                        break;
                    case ESC_OSC__ESC:
                        mOsc.receiveEsc(b);
                        break;
                    case ESC_DCS:
                        mDcs.receive(b);
                        break;
                    default:
                        mCsi.process(mEscapeState, b);
                        break;
                }
                if (!mContinueSequence) mEscapeState = ESC_NONE;
                break;
        }
    }

    void continueSequence(int state) {
        mEscapeState = state;
        mContinueSequence = true;
    }

    private void doEscPound(int b) {
        switch (b) {
            case '8': // Esc # 8 - DEC screen alignment test - fill screen with E's.
                terminal.getScreen().blockSet(0, 0, terminal.mColumns, terminal.mRows, 'E', terminal.getStyle());
                break;
            default:
                unknownSequence(b);
                break;
        }
    }

    /** Encountering a character in the {@link #ESC} state. */
    private void doEsc(int b) {
        switch (b) {
            case '#':
                continueSequence(ESC_POUND);
                break;
            case '(':
                continueSequence(ESC_SELECT_LEFT_PAREN);
                break;
            case ')':
                continueSequence(ESC_SELECT_RIGHT_PAREN);
                break;
            case '6': // Back index (http://www.vt100.net/docs/vt510-rm/DECBI). Move left, insert blank column if start.
                if (terminal.getCursorCol() > terminal.mLeftMargin) {
                    terminal.setCursorCol(terminal.getCursorCol() - 1);
                } else {
                    int rows = terminal.mBottomMargin - terminal.mTopMargin;
                    terminal.getScreen().blockCopy(terminal.mLeftMargin, terminal.mTopMargin, terminal.mRightMargin - terminal.mLeftMargin - 1, rows, terminal.mLeftMargin + 1, terminal.mTopMargin);
                    terminal.getScreen().blockSet(terminal.mLeftMargin, terminal.mTopMargin, 1, rows, ' ', TextStyle.encode(terminal.mForeColor, terminal.mBackColor, 0));
                }
                break;
            case '7': // DECSC save cursor - http://www.vt100.net/docs/vt510-rm/DECSC
                terminal.saveCursor();
                break;
            case '8': // DECRC restore cursor - http://www.vt100.net/docs/vt510-rm/DECRC
                terminal.restoreCursor();
                break;
            case '9': // Forward Index (http://www.vt100.net/docs/vt510-rm/DECFI). Move right, insert blank column if end.
                if (terminal.getCursorCol() < terminal.mRightMargin - 1) {
                    terminal.setCursorCol(terminal.getCursorCol() + 1);
                } else {
                    int rows = terminal.mBottomMargin - terminal.mTopMargin;
                    terminal.getScreen().blockCopy(terminal.mLeftMargin + 1, terminal.mTopMargin, terminal.mRightMargin - terminal.mLeftMargin - 1, rows, terminal.mLeftMargin, terminal.mTopMargin);
                    terminal.getScreen().blockSet(terminal.mRightMargin - 1, terminal.mTopMargin, 1, rows, ' ', TextStyle.encode(terminal.mForeColor, terminal.mBackColor, 0));
                }
                break;
            case 'c': // RIS - Reset to Initial State (http://vt100.net/docs/vt510-rm/RIS).
                terminal.hardReset();
                break;
            case 'D': // INDEX
                terminal.doLinefeed();
                break;
            case 'E': // Next line (http://www.vt100.net/docs/vt510-rm/NEL).
                terminal.setCursorCol(terminal.isDecsetInternalBitSet(DECSET_BIT_ORIGIN_MODE) ? terminal.mLeftMargin : 0);
                terminal.doLinefeed();
                break;
            case 'F': // Cursor to lower-left corner of screen
                terminal.setCursorRowCol(terminal.mBottomMargin - 1, terminal.isDecsetInternalBitSet(DECSET_BIT_ORIGIN_MODE) ? terminal.mLeftMargin : 0);
                break;
            case 'H': // Tab set
                terminal.mTabStop[terminal.getCursorCol()] = true;
                break;
            case 'M': // "${ESC}M" - reverse index (RI).
                // http://www.vt100.net/docs/vt100-ug/chapter3.html: "Move the active position to the same horizontal
                // position on the preceding line. If the active position is at the top margin, a scroll down is performed".
                // Above the top margin it is a plain cursor up, which stops at the top of the screen (as in xterm).
                if (terminal.getCursorRow() == terminal.mTopMargin) {
                    terminal.clearWrapAndCombiningState();
                    terminal.getScreen().blockCopy(terminal.mLeftMargin, terminal.mTopMargin, terminal.mRightMargin - terminal.mLeftMargin, terminal.mBottomMargin - (terminal.mTopMargin + 1), terminal.mLeftMargin, terminal.mTopMargin + 1);
                    terminal.blockClear(terminal.mLeftMargin, terminal.mTopMargin, terminal.mRightMargin - terminal.mLeftMargin);
                } else if (terminal.getCursorRow() > 0) {
                    terminal.setCursorRow(terminal.getCursorRow() - 1);
                }
                break;
            case 'N': // SS2, ignore.
            case '0': // SS3, ignore.
                break;
            case 'P': // Device control string
                clearTerminalControlArgs();
                clearDcsTypeVariables();
                continueSequence(ESC_DCS);
                break;
            case '[':
                continueSequence(TerminalCsiProcessor.ESC_CSI);
                break;
            case 'X': // SOS - Start of String.
            case '^': // PM - Privacy Message.
                beginDiscardControlString(DiscardControlString.SOS_OR_PM, false);
                break;
            case '=': // DECKPAM
                terminal.setDecsetinternalBit(DECSET_BIT_APPLICATION_KEYPAD, true);
                break;
            case ']': // OSC
                clearTerminalControlArgs();
                clearOscTypeVariables();
                continueSequence(ESC_OSC);
                break;
            case '>': // DECKPNM
                terminal.setDecsetinternalBit(DECSET_BIT_APPLICATION_KEYPAD, false);
                break;
            case '_': // APC - Application Program Command.
                clearTerminalControlArgs();
                clearApcTypeVariables();
                continueSequence(ESC_APC);
                break;
            default:
                unknownSequence(b);
                break;
        }
    }

    /** Collect code point in {@link #mTerminalControlArgs}. */
    boolean collectTerminalControlArgs(int b) {
        int maxLength = mTerminalControlArgsMaxLength;
        if (mTerminalControlArgs.length() + Character.charCount(b) <= maxLength) {
            try {
                int needed = mTerminalControlArgs.length() + Character.charCount(b);
                if (needed > mTerminalControlArgs.capacity() && !ensureTerminalControlArgsCapacity(needed)) {
                    abortControlString(b);
                    return false;
                }
                mTerminalControlArgs.appendCodePoint(b);
                continueSequence(mEscapeState);
                return true;
            } catch (RuntimeException | OutOfMemoryError t) {
                Logger.logError(terminal.mClient, LOG_TAG, "Terminal control args allocation failed at length " + mTerminalControlArgs.length());
            }
        } else {
            Logger.logError(terminal.mClient, LOG_TAG, "Terminal control args input will" +
                " overflow max args length " + maxLength + " at length " + mTerminalControlArgs.length());
        }

        abortControlString(b);
        return false;
    }

    void abortControlString(int b) {
        if (mDcs.isSixelDcs()) {
            beginDiscardControlString(DiscardControlString.DCS, b == 27);
        } else if ((mEscapeState == ESC_OSC || mEscapeState == ESC_OSC__ESC)
            && mOsc.drainOnAbort()) {
            beginDiscardControlString(DiscardControlString.OSC, b == 27);
        }
        clearTerminalControlArgs();
        clearOscTypeVariables();
        clearDcsTypeVariables();
        mOsc.discardImage();
        finishSequence();
    }

    /** Clear {@link #mTerminalControlArgs}. */
    void clearTerminalControlArgs() {
        mTerminalControlArgsMaxLength = TERMINAL_CONTROL_ARGS__DEFAULT_MAX_LENGTH;

        if (mTerminalControlArgs.capacity() <= TERMINAL_CONTROL_ARGS__INITIAL_CAPACITY) {
            // Mark existing buffer as empty and reuse old array already allocated in
            // `StringBuffer` for future commands if required.
            mTerminalControlArgs.setLength(0);
        } else {
            // `setLength()` will only update internal length marker and not reduce internal array
            // capacity, and to deallocate extra memory `trimToSize()` needs to be called, which
            // creates another smaller array.
            // So just allocate a new object with an array with required initial capacity directly
            // instead of setting length to 0, then trimming to create a smaller array, then
            // increasing capacity again by creating a new array with required initial capacity by
            // calling `ensureCapacity()`.
            mTerminalControlArgs = new StringBuilder(TERMINAL_CONTROL_ARGS__INITIAL_CAPACITY);
        }
    }

    /**
     * Ensure enough capacity for {@link #mTerminalControlArgs} to prevent repeated reallocation of
     * memory and copying as more data is received and appended, like with `append(char)`.
     *
     * The default capacity for {@link #mTerminalControlArgs} is defined by
     * {@link #TERMINAL_CONTROL_ARGS__INITIAL_CAPACITY}.
     *
     * By default, if `StringBuilder` reaches capacity, it sets new capacity to `(oldCapacity * 2) + 2`.
     * So if initial capacity is `16`, and data to be received is 1024 bytes, then 6 reallocations
     * will be done, so command processors should
     * - https://cs.android.com/android/platform/superproject/+/android-16.0.0_r1:libcore/ojluni/src/main/java/java/lang/AbstractStringBuilder.java;l=758
     * - https://cs.android.com/android/platform/superproject/+/android-16.0.0_r1:libcore/ojluni/src/main/java/java/lang/AbstractStringBuilder.java;l=183
     * - https://cs.android.com/android/platform/superproject/+/android-16.0.0_r1:libcore/ojluni/src/main/java/java/lang/AbstractStringBuilder.java;l=210
     *
     * See also {@link StringBuilder#ensureCapacity(int)}.
     *
     * @param capacity The new capacity.
     */
    boolean ensureTerminalControlArgsCapacity(int capacity) {
        try {
            mTerminalControlArgs.ensureCapacity(capacity);
            return true;
        } catch (RuntimeException | OutOfMemoryError failure) {
            return false;
        }
    }

    void unimplementedSequence(int b) {
        mCsi.logError("Unimplemented sequence char '" + (char) b + "' (U+" + String.format("%04x", b) + ")");
        finishSequence();
    }

    void unknownSequence(int b) {
        mCsi.logError("Unknown sequence char '" + (char) b + "' (numeric value=" + b + ")");
        finishSequence();
    }

    void unknownParameter(int parameter) {
        mCsi.logError("Unknown parameter: " + parameter);
        finishSequence();
    }


    void finishSequenceAndLogError(String error) {
        if (LOG_ESCAPE_SEQUENCES) Logger.logWarn(terminal.mClient, LOG_TAG, error);
        finishSequence();
    }

    void finishSequence() {
        mEscapeState = ESC_NONE;
    }

    private boolean isGround() {
        return mEscapeState == ESC_NONE && mDiscardControlString == DiscardControlString.NONE;
    }

    boolean isReadyForTextRun() {
        return isGround() && mUtf8Decoder.isIdle();
    }

    private void startEscapeSequence() {
        mEscapeState = ESC;
        mCsi.begin();
    }

    void resetEscapeState() {
        mCsi.resetParameterIndex();
        mContinueSequence = false;
        mEscapeState = ESC_NONE;
    }

    void resetControlStrings() {
        mUtf8Decoder.reset();
        clearTerminalControlArgs();
        clearOscTypeVariables();
        mOsc.discardImage();
        clearApcTypeVariables();
        mApc.discardUpload();
        clearDiscardControlString();
    }

    void onCellGeometryChanged() {
        if (mDcs.isSixelDcs()) {
            beginDiscardControlString(DiscardControlString.DCS, mDcs.hasPendingEscape());
            clearTerminalControlArgs();
            clearDcsTypeVariables();
            finishSequence();
        }
        mOsc.discardImage();
        if (mEscapeState == ESC_APC || mEscapeState == ESC_APC__ESC) {
            beginDiscardControlString(DiscardControlString.APC, mEscapeState == ESC_APC__ESC);
            finishSequence();
            // The args buffer also belongs to OSC/DCS; abort only the active APC here.
            clearApcTypeVariables();
        }
        mApc.discardUpload();
    }

    void clearDcsTypeVariables() {
        mDcs.clearDcsTypeVariables();
    }

    void clearApcTypeVariables() {
        mApc.clearApcTypeVariables();
    }

    void clearOscTypeVariables() {
        mOsc.clearOscTypeVariables();
    }

    void discardKittyUpload() {
        mApc.discardUpload();
    }

    int escapeState() {
        return mEscapeState;
    }

    StringBuilder controlArgs() {
        return mTerminalControlArgs;
    }
}
