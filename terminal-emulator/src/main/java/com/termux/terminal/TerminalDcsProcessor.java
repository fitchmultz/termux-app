package com.termux.terminal;

import java.util.Locale;

import static com.termux.terminal.TerminalEscapeParser.LOG_ESCAPE_SEQUENCES;
import static com.termux.terminal.TerminalEscapeParser.LOG_TAG;
import static com.termux.terminal.TerminalEscapeParser.DiscardControlString;

/** Handles device control strings, including termcap queries and streamed sixel graphics. */
final class TerminalDcsProcessor {
    private final TerminalEmulator terminal;
    private final TerminalEscapeParser parser;

    TerminalDcsProcessor(TerminalEmulator terminal, TerminalEscapeParser parser) {
        this.terminal = terminal;
        this.parser = parser;
    }

    /** Whether an `ESC` inside a DCS is waiting for the `\` that completes the string terminator. */
    private boolean mDcsEscapePending = false;


    /**
     * Interpretation of the current DCS string: still deciding whether it is a sixel, streaming a
     * sixel payload, or another DCS command. The sixel phase is the fast path.
     */
    private enum DcsPhase { DETECTING, SIXEL, OTHER }
    private DcsPhase mDcsPhase = DcsPhase.DETECTING;

    boolean isSixelDcs() { return mDcsPhase == DcsPhase.SIXEL; }

    /** The command part number in case a long sixel command was broken into parts for processing. */
    private int mSixelCommandPartNum;

    /**
     * The capacity to set for {@link TerminalEscapeParser#controlArgs()} used to store sixel commands before processing.
     *
     * See also {@link TerminalEscapeParser#ensureTerminalControlArgsCapacity(int)}.
     */
    private Integer mSixelArgsCapacity;

    /**
     * The initial capacity for sixel args stored in {@link TerminalEscapeParser#controlArgs()}.
     */
    private static final int SIXEL_ARGS__INITIAL_CAPACITY = 256;

    /**
     * Do {@link TerminalEscapeParser#ESC_DCS}. Check its docs for more info.
     */
    void receive(int b) {
        if (mDcsEscapePending && b != '\\') {
            mDcsEscapePending = false;
            if (!parser.collectTerminalControlArgs(27)) {
                // Overflow started the sixel drain at ESC; b has already followed it.
                parser.drainDiscardedControlString(b);
                return;
            }
            if (mDcsPhase == DcsPhase.DETECTING) mDcsPhase = DcsPhase.OTHER;
        }
        if (
            // End of DCS if string terminator ST `ESC \` received.
            (mDcsEscapePending && b == '\\') ||
            // If sixel continuation after sixel start and a
            // Color Introducer `#`, Graphics Repeat Introducer `!` or Raster Attributes `"`
            // command is received, then process any previous commands, or if end of input
            // with a ST received.
            // If `b` is a Color Introducer `#`, Graphics Repeat Introducer `!` or Raster Attributes `"`
            // command, then it is added to buffer in code below and more input is waited for as
            // further arguments need to be received for its command before it can be processed,
            // which is not until the next command is received.
            // We wait till at least `mTerminalControlArgsMaxLength / 2` commands string has
            // been received. The divide by 2 is done since if near the max length, a new command
            // starts and it does not end before the max length, then `Terminal control args overflow
            // error would occur.
            // If the first command has been fully received, then we run it immediately in case
            // it is the Raster Attributes command containing the "rough" horizontal and vertical
            // size of image, which is used to set the capacity of the `mTerminalControlArgs` buffer
            // and also resize the bitmap, so that memory allocations are avoided if possible.
            // `mTerminalControlArgs.length() > 1` is done so that loop does not engage on first
            // character after `q` and only after first command has been fully received.
            (isSixelDcs() && ((b == '#' || b == '!' || b == '"') &&
                ((parser.controlArgs().length() >= (parser.mTerminalControlArgsMaxLength / 2)) || (parser.controlArgs().length() > 1 && mSixelCommandPartNum == 1))))
        ) {
                String dcs = parser.controlArgs().toString();

                // A recognized sixel header owns every payload chunk, even after the args
                // buffer was flushed and its next chunk happens to start with a request prefix.
                // Request Selection or Setting (DECRQSS) `DCS $ q P t ST`.
                // - https://vt100.net/docs/vt510-rm/DECRQSS.html
                if (!isSixelDcs() && dcs.startsWith("$q")) {
                    if (dcs.equals("$q\"p")) {
                        // DECSCL, conformance level, http://www.vt100.net/docs/vt510-rm/DECSCL:
                        String csiString = "64;1\"p";
                        terminal.mSession.write("\033P1$r" + csiString + "\033\\");
                    } else {
                        parser.finishSequenceAndLogError("Unrecognized DECRQSS string: '" + dcs + "'");
                    }
                } else if (!isSixelDcs() && dcs.startsWith("+q")) {
                    // Request Termcap/Terminfo String. The string following the "q" is a list of names encoded in
                    // hexadecimal (2 digits per character) separated by ; which correspond to termcap or terminfo key
                    // names.
                    // Two special features are also recognized, which are not key names: Co for termcap colors (or colors
                    // for terminfo colors), and TN for termcap name (or name for terminfo name).
                    // xterm responds with DCS 1 + r P t ST for valid requests, adding to P t an = , and the value of the
                    // corresponding string that xterm would send, or DCS 0 + r P t ST for invalid requests. The strings are
                    // encoded in hexadecimal (2 digits per character).
                    // Example:
                    // :kr=\EOC: ks=\E[?1h\E=: ku=\EOA: le=^H:mb=\E[5m:md=\E[1m:\
                    // where
                    // kd=down-arrow key
                    // kl=left-arrow key
                    // kr=right-arrow key
                    // ku=up-arrow key
                    // #2=key_shome, "shifted home"
                    // #4=key_sleft, "shift arrow left"
                    // %i=key_sright, "shift arrow right"
                    // *7=key_send, "shifted end"
                    // k1=F1 function key

                    // Example: Request for ku is "ESC P + q 6 b 7 5 ESC \", where 6b7d=ku in hexadecimal.
                    // Xterm response in normal cursor mode:
                    // "<27> P 1 + r 6 b 7 5 = 1 B 5 B 4 1" where 0x1B 0x5B 0x41 = 27 91 65 = ESC [ A
                    // Xterm response in application cursor mode:
                    // "<27> P 1 + r 6 b 7 5 = 1 B 5 B 4 1" where 0x1B 0x4F 0x41 = 27 91 65 = ESC 0 A

                    // #4 is "shift arrow left":
                    // *** Device Control (DCS) for '#4'- 'ESC P + q 23 34 ESC \'
                    // Response: <27> P 1 + r 2 3 3 4 = 1 B 5 B 3 1 3 B 3 2 4 4 <27> \
                    // where 0x1B 0x5B 0x31 0x3B 0x32 0x44 = ESC [ 1 ; 2 D
                    // which we find in: TermKeyListener.java: KEY_MAP.put(KEYMOD_SHIFT | KEYCODE_DPAD_LEFT, "\033[1;2D");

                    // See http://h30097.www3.hp.com/docs/base_doc/DOCUMENTATION/V40G_HTML/MAN/MAN4/0178____.HTM for what to
                    // respond, as well as http://www.freebsd.org/cgi/man.cgi?query=termcap&sektion=5#CAPABILITIES for
                    // the meaning of e.g. "ku", "kd", "kr", "kl"

                    for (String part : dcs.substring(2).split(";")) {
                        if (part.length() % 2 == 0) {
                            StringBuilder transBuffer = new StringBuilder();
                            char c;
                            for (int i = 0; i < part.length(); i += 2) {
                                try {
                                    c = (char) Long.decode("0x" + part.charAt(i) + "" + part.charAt(i + 1)).longValue();
                                } catch (NumberFormatException e) {
                                    Logger.logStackTraceWithMessage(terminal.mClient, LOG_TAG, "Invalid device termcap/terminfo encoded name \"" + part + "\"", e);
                                    continue;
                                }
                                transBuffer.append(c);
                            }

                            String trans = transBuffer.toString();
                            String responseValue;
                            switch (trans) {
                                case "Co":
                                case "colors":
                                    responseValue = "256"; // Number of colors.
                                    break;
                                case "TN":
                                case "name":
                                    responseValue = "xterm";
                                    break;
                                default:
                                    responseValue = KeyHandler.getCodeFromTermcap(trans, terminal.isCursorKeysApplicationMode(),
                                        terminal.isKeypadApplicationMode());
                                    break;
                            }
                            if (responseValue == null) {
                                switch (trans) {
                                    case "%1": // Help key - ignore
                                    case "&8": // Undo key - ignore.
                                        break;
                                    default:
                                        Logger.logWarn(terminal.mClient, LOG_TAG, "Unhandled termcap/terminfo name: '" + trans + "'");
                                }
                                // Respond with invalid request:
                                terminal.mSession.write("\033P0+r" + part + "\033\\");
                            } else {
                                StringBuilder hexEncoded = new StringBuilder();
                                for (int j = 0; j < responseValue.length(); j++) {
                                    hexEncoded.append(String.format("%02X", (int) responseValue.charAt(j)));
                                }
                                terminal.mSession.write("\033P1+r" + part + "=" + hexEncoded + "\033\\");
                            }
                        } else {
                            Logger.logError(terminal.mClient, LOG_TAG, "Invalid device termcap/terminfo name of odd length: " + part);
                        }
                    }
                }
                // If `s..s` or `ST` received from Sixel Device Control String `DCS q s..s ST` or `DCS P1; P2; P3; q s..s ST` command.
                else if (isSixelDcs()) {
                    mSixelCommandPartNum++;

                    boolean isValidDcs = processSixelDcs(dcs);

                    if (!isValidDcs) {
                        parser.clearTerminalControlArgs();
                        terminal.getScreen().sixelIgnore();
                        if (!(mDcsEscapePending && b == '\\')) {
                            parser.beginDiscardControlString(DiscardControlString.DCS, b == 27);
                        }
                        clearDcsTypeVariables();
                        parser.finishSequence();
                        return;
                    }

                    if (mDcsEscapePending && b == '\\') {
                        TerminalBuffer target = terminal.beginImagePlacement();
                        boolean imageCanScroll = target.canScrollImage();
                        int n;
                        try {
                            n = target.sixelEnd(terminal.getCursorCol(), terminal.getCursorRow(), terminal.getCellWidthPixels(), terminal.getCellHeightPixels());
                        } finally {
                            target.endImagePlacement();
                        }
                        terminal.advanceImageRows(n, imageCanScroll);

                        // Clear DCS args buffer and variables and finish sequence.
                    } else {
                        mDcsEscapePending = false;

                        parser.controlArgs().setLength(0);

                        // Increase capacity to expected capacity if `Raster Attributes` command
                        // was sent with image width and height, or to default
                        // `SIXEL_ARGS__INITIAL_CAPACITY` set by `startIfSixelDcs()`.
                        if (mSixelArgsCapacity != null) {
                            if (!parser.ensureTerminalControlArgsCapacity(mSixelArgsCapacity)) {
                                parser.abortControlString(-1);
                                return;
                            }
                        }

                        // If `b` is a Color Introducer `#`, Graphics Repeat Introducer `!` or Raster Attributes `"`
                        // command, then add to buffer and wait for more input as further arguments
                        // need to be received for its command before it can be processed, which is
                        // not until the next command is received.
                        if (!parser.collectTerminalControlArgs(b)) return;

                        return;
                    }
                } else {
                    if (LOG_ESCAPE_SEQUENCES)
                        Logger.logError(terminal.mClient, LOG_TAG, "Unrecognized device control string: " + dcs);
                }

                // Clear DCS args buffer and variables and finish sequence.
                parser.clearTerminalControlArgs();
                clearDcsTypeVariables();
                parser.finishSequence();
        } else {
                mDcsEscapePending = false;

                if (!parser.collectTerminalControlArgs(b)) return;

                // A data character completes any preceding color/repeat/raster arguments. Flush
                // here too, so a wide uncompressed image needs no artificial subcommand breaks.
                if (isSixelDcs() && parser.controlArgs().length() >= parser.mTerminalControlArgsMaxLength / 2
                    && ((b >= '?' && b <= '~') || b == '$' || b == '-')) {
                    if (!processSixelDcs(parser.controlArgs().toString())) {
                        terminal.getScreen().sixelIgnore();
                        parser.beginDiscardControlString(DiscardControlString.DCS, false);
                        parser.clearTerminalControlArgs();
                        clearDcsTypeVariables();
                        parser.finishSequence();
                    } else {
                        parser.controlArgs().setLength(0);
                    }
                }

                if (mDcsPhase == DcsPhase.DETECTING) {
                    // Check if `DCS q` or `DCS P1; P2; P3; q` received from Sixel
                    // Device Control String `DCS q s..s ST` or `DCS P1; P2; P3; q s..s ST` command.
                    // If received, then wait for more input after `q`.
                    if (b == 'q') {
                        startIfSixelDcs();
                    } else if (b == ';' || (b >= '0' && b <= '9')) {
                        // Ignore.
                    } else {
                        mDcsPhase = DcsPhase.OTHER;
                    }
                }
        }
    }

    void clearDcsTypeVariables() {
        mDcsEscapePending = false;
        mDcsPhase = DcsPhase.DETECTING;
        mSixelCommandPartNum = 0;
        mSixelArgsCapacity = null;
        terminal.getScreen().sixelClear();
    }



    private void startIfSixelDcs() {
        int[] sixelDcsSetupArgs = getSixelDcsSetupArgs(parser.controlArgs().toString(), 0);
        if (sixelDcsSetupArgs != null) {
            mDcsPhase = DcsPhase.SIXEL;
            mSixelCommandPartNum = 1;

            // Do not actually increase capacity yet, as it will be increased by `doDcs()` after
            // first command has been received, which is checked to see if its a `Raster Attributes`
            // command with image width and height to calculate expected capacity.
            mSixelArgsCapacity = SIXEL_ARGS__INITIAL_CAPACITY;

            // The `P1; P2; P3;` arguements in `sixelDcsSetupArgs` are ignored as they are not supported currently (if ever).
            terminal.getScreen().sixelStart(100, 100);
            parser.clearTerminalControlArgs();
        }
    }

    private int[] getSixelDcsSetupArgs(String dcs, int index) {
        int[] args = {/* `P1=0`/`2:1` */ 0, /* `P2=0` */ 0, /* `P3=0` */ 0};

        if (dcs.charAt(index) == 'q') return args;

        char ch;

        int arg = 0; boolean incArg = false;
        while (index < dcs.length()) {
            ch = dcs.charAt(index);
            if (ch >= '0' && ch <= '9') {
                if (incArg) { arg++; incArg = false; }
                args[arg] = args[arg] > (Integer.MAX_VALUE - (ch - '0')) / 10
                            ? -1 : args[arg] * 10 + ch - '0';
                if (args[arg] < 0) { // Overflow.
                    break;
                }
                index++;
            } else if (ch == ';') {
                index++;

                if (arg == 2) {
                    if (index < dcs.length()) {
                        if (dcs.charAt(index) == 'q') {
                            return args;
                        } else {
                            // Must be some other command, so no need to check again.
                            mDcsPhase = DcsPhase.OTHER;
                        }
                    }
                    break;
                }

                incArg = true;
            } else if (ch == 'q') {
                // If optional parameters `P1`, `P2` or `P3` are not all passed, or
                // a parameter did not end with a `;`, but is followed by `q`.
                return args;
            } else {
                break;
            }
        }

        return null;
    }

    private boolean processSixelDcs(String dcs) {
        int index = 0;

        char ch;
        int repeat = 1;
        int color;
        boolean isValidDcs = true;

        // Diagnostics report positions/parameters, never the private image payload.
        while (index < dcs.length()) {
            ch = dcs.charAt(index);

            if (
                // Sixel data characters in the range of `?` (0x3F) to `~` (0x7E).
                // - https://vt100.net/docs/vt3xx-gp/chapter14.html#S14.2.1
                (ch >= '?' && ch <= '~')
                // Graphics Carriage Return `$`.
                // - https://vt100.net/docs/vt3xx-gp/chapter14.html#S14.3.4
                || ch == '$'
                // Graphics New Line `-`.
                // - https://vt100.net/docs/vt3xx-gp/chapter14.html#S14.3.5
                || ch == '-'
            ) {
                terminal.getScreen().sixelReadData(ch, repeat);
                index++;
                repeat = 1;
            }
            // Color Introducer `#`
            // - https://vt100.net/docs/vt3xx-gp/chapter14.html#S14.3.3
            else if (ch == '#') {
                index++; // Consume '#'.

                color = 0;
                while (index < dcs.length()) {
                    ch = dcs.charAt(index);
                    if (ch >= '0' && ch <= '9') {
                        color = color > (Integer.MAX_VALUE - (ch - '0')) / 10
                            ? -1 : color * 10 + ch - '0';
                        if (color < 0) { // Overflow.
                            Logger.logError(terminal.mClient, LOG_TAG, "The sixel color command Pc value overflow at index " + index + " of sixel input");
                            isValidDcs = false;
                            break;
                        }
                        index++;
                    } else {
                        break;
                    }
                }

                if (color > 255) {
                    Logger.logError(terminal.mClient, LOG_TAG, "The sixel color command Pc value " + color + " is not between 0-255 at index " + index + " of sixel input");
                    isValidDcs = false;
                    break;
                }

                if (!isValidDcs) {
                    break;
                }

                // Basic Colors `# Pc`
                // - https://vt100.net/docs/vt3xx-gp/chapter14.html#S14.3.3.1
                if (index == dcs.length() || dcs.charAt(index) != ';') {
                    terminal.getScreen().sixelSetColor(color);
                }
                // HLS or RGB Colors `# Pc; Pu; Px; Py; Pz`
                // - https://vt100.net/docs/vt3xx-gp/chapter14.html#S14.3.3.2
                else if (dcs.charAt(index) == ';') {
                    index++; // Consume ';'.

                    int[] args = {0, 0, 0, 0};
                    int arg = 0; boolean incArg = false;
                    while (index < dcs.length()) {
                        ch = dcs.charAt(index);
                        if (ch >= '0' && ch <= '9') {
                            if (incArg) { arg++; incArg = false; }
                            args[arg] = args[arg] > (Integer.MAX_VALUE - (ch - '0')) / 10
                            ? -1 : args[arg] * 10 + ch - '0';
                            if (args[arg] < 0) { // Overflow.
                                String argName = "";
                                switch (arg) { case 0: argName = "Pu"; break; case 1: argName = "pX"; break; case 2: argName = "pY"; break; case 3: argName = "pZ"; break; }
                                Logger.logError(terminal.mClient, LOG_TAG, "The sixel non-basic color command " + argName + " value overflow at index " + index + " of sixel input");
                                isValidDcs = false;
                                break;
                            }
                        } else if (ch == ';') {
                            if (arg == 3) { // Pz must not end with a ';'.
                                Logger.logError(terminal.mClient, LOG_TAG, "The sixel non-basic color command Pz value " + args[3] + " must not end with a semicolon ';' at index " + index + " of sixel input");
                                isValidDcs = false;
                                break;
                            }

                            incArg = true;
                        } else {
                            break;
                        }
                        index++;
                    }

                    if (!isValidDcs) {
                        break;
                    }

                    for (int i = 0; i < args.length; i++) {
                        if (i == 0) { // Pu must equal 1 or 2.
                            if ((args[i] != 1 && args[i] != 2)) {
                                Logger.logError(terminal.mClient, LOG_TAG, "The sixel non-basic color command Pu value " + args[i] + " is not 1 or 2 at index " + index + " of sixel input");
                                isValidDcs = false;
                                break;
                            }
                        } else {
                            int limit = 100;
                            if (args[0] == 1 && i == 1) limit = 360;
                            if (args[i] < 0 || args[i] > limit) {
                                String argName = "";
                                switch (i) { case 1: argName = "pX"; break; case 2: argName = "pY"; break; case 3: argName = "pZ"; break; }
                                Logger.logError(terminal.mClient, LOG_TAG, "The sixel non-basic color command " + argName + " value " + args[i] + " is not between 0-" + limit + " at index " + index + " of sixel input");
                                isValidDcs = false;
                                break;
                            }
                        }
                    }

                    if (isValidDcs && arg == 3) { // If complete spec is received and is valid.
                        if (args[0] == 2) {
                            terminal.getScreen().sixelSetRGBColor(color, args[1], args[2], args[3]);
                        } else if (args[0] == 1) {
                            terminal.getScreen().sixelSetHLSColor(color, args[1], args[2], args[3]);
                        }
                    } else {
                        if (isValidDcs)
                            Logger.logError(terminal.mClient, LOG_TAG, "The sixel non-basic color command expected 4 arguments at index " + index + " of sixel input");
                        isValidDcs = false;
                        break;
                    }
                }
            }
            // Graphics Repeat Introducer `! Pn character`.
            // - https://vt100.net/docs/vt3xx-gp/chapter14.html#S14.3.1
            else if (ch == '!') {
                index++; // Consume '!'.

                repeat = 0;
                while (index < dcs.length()) {
                    ch = dcs.charAt(index);
                    if (ch >= '0' && ch <= '9') {
                        repeat = repeat > (Integer.MAX_VALUE - (ch - '0')) / 10
                            ? -1 : repeat * 10 + ch - '0';
                        if (repeat < 0) { // Overflow.
                            Logger.logError(terminal.mClient, LOG_TAG, "The sixel repeat command Pn value overflow at index " + index + " of sixel input");
                            isValidDcs = false;
                            break;
                        }
                        index++;
                    } else {
                        break;
                    }
                }

                if (repeat > TerminalSixel.SIXEL__MAX_REPEAT) {
                    Logger.logError(terminal.mClient, LOG_TAG, "The sixel repeat command Pn value " + repeat + " is greater than max repeat value " +
                        TerminalSixel.SIXEL__MAX_REPEAT + " at index " + index + " of sixel input");
                    terminal.getScreen().sixelIgnore();
                    break;
                }

                if (!isValidDcs) {
                    break;
                }
            }
            // Raster Attributes `" Pan; Pad; Ph; Pv`
            // - https://vt100.net/docs/vt3xx-gp/chapter14.html#S14.3.2
            else if (ch == '"') {
                index++; // Consume '"'.

                int[] args = {0, 0, 0, 0};
                int arg = 0; boolean incArg = false;
                while (index < dcs.length()) {
                    ch = dcs.charAt(index);
                    if (ch >= '0' && ch <= '9') {
                        if (incArg) { arg++; incArg = false; }
                        args[arg] = args[arg] > (Integer.MAX_VALUE - (ch - '0')) / 10
                            ? -1 : args[arg] * 10 + ch - '0';
                        if (args[arg] < 0) { // Overflow.
                            String argName = "";
                            switch (arg) { case 0: argName = "Pan"; break; case 1: argName = "Pad"; break; case 2: argName = "pH"; break; case 3: argName = "pV"; break; }
                            Logger.logError(terminal.mClient, LOG_TAG, "The sixel raster command " + argName + " value overflow at index " + index + " of sixel input");
                            isValidDcs = false;
                            break;
                        }
                    } else if (ch == ';') {
                        if (arg == 3) { // Pv must not end with a ';'.
                            Logger.logError(terminal.mClient, LOG_TAG, "The sixel raster command Pv value " + args[3] + " must not end with a semicolon ';' at index " + index + " of sixel input");
                            isValidDcs = false;
                            break;
                        }
                        incArg = true;
                    } else {
                        break;
                    }
                    index++;
                }

                if (isValidDcs && arg == 3) { // If complete spec is received and is valid.
                    // Raster pixel aspect ratio is not supported currently.
                    // Raster "rough" horizontal and vertical size of image may be sent at start of
                    // sixel data string, like done by `img2sixel`, so increase sixel commands args
                    // buffer capacity (`mTerminalControlArgs`) and resize sixel bitmap in
                    // `TerminalSixel` at start, instead of having to keep resizing buffer/bitmap
                    // as more sixel data is received, which has a performance hit due to
                    // memory reallocations and copying.
                    int sixelWidth = args[2]; // `Ph`
                    int sixelHeight = args[3]; // `Pv`
                    if (TerminalBitmap.isBitmapSizeValid(sixelWidth, sixelHeight)) {
                        // 2% extra for sixel commands/parameters in addition to image data.
                        int sixelArgsExpectedLength = (int) ((long) sixelWidth * sixelHeight * 1.02);
                        // If sixel commands are too long, they are divided into parts, and if a
                        // new command starts near `mTerminalControlArgsMaxLength / 2`, it could
                        // contain image data for 1 pixel line of image width, so add that.
                        int sixelArgsPartsExpectedLength = (int) ((((double) parser.mTerminalControlArgsMaxLength / 2) + sixelWidth) * 1.02);
                        int sixelArgsExpectedCapacity = Math.min(sixelArgsPartsExpectedLength, sixelArgsExpectedLength);
                        if (sixelArgsExpectedCapacity > SIXEL_ARGS__INITIAL_CAPACITY) {
                            mSixelArgsCapacity = sixelArgsExpectedCapacity;
                        }

                    }
                    if (sixelWidth > 0 && sixelHeight > 0) terminal.getScreen().sixelResize(sixelWidth, sixelHeight);
                } else {
                    if (isValidDcs)
                        Logger.logError(terminal.mClient, LOG_TAG, "The sixel raster command expected 4 arguments at index " + index + " of sixel input");
                    isValidDcs = false;
                    break;
                }
            }
            else if (ch == ' ' || ch == '\t' || ch == '\n' || ch == '\f' || ch == '\r') {
                index++;
            } else {
                // Invalid character.
                Logger.logError(terminal.mClient, LOG_TAG, "Invalid character '" + ch + "' (" + (byte) ch + ") at index " + index + " of sixel input");
                isValidDcs = false;
                break;
            }
        }

        return isValidDcs;
    }

    boolean hasPendingEscape() {
        return mDcsEscapePending;
    }

    void receiveEscape() {
        // Only the most recent ESC can start ST; a preceding one is payload.
        if (mDcsEscapePending && !parser.collectTerminalControlArgs(27)) return;
        mDcsEscapePending = true;
    }
}
