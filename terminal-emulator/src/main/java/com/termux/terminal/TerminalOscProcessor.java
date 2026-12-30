package com.termux.terminal;

import android.util.Base64;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

import static com.termux.terminal.TerminalEscapeParser.ESC_OSC;
import static com.termux.terminal.TerminalEscapeParser.ESC_OSC__ESC;
import static com.termux.terminal.TerminalEscapeParser.LOG_TAG;

/** Handles operating system commands and retains pending multipart iTerm graphics. */
final class TerminalOscProcessor {
    private final TerminalEmulator terminal;
    private final TerminalEscapeParser parser;
    private final TerminalHyperlinks links;

    TerminalOscProcessor(TerminalEmulator terminal, TerminalEscapeParser parser, TerminalHyperlinks links) {
        this.terminal = terminal;
        this.parser = parser;
        this.links = links;
    }

    /** Existing Fold clipboard allowance, independent of other control strings. */
    private static final int MAX_OSC_52_STRING_LENGTH = 512 * 1024;

    /**
     * Recognition of the Operating System Command being received. The numeric type is known once
     * `type;` has arrived; {@link OscPhase#ITERM_IMAGE} is the large-payload command that takes the byte
     * fast path and does not print CR/LF.
     */
    private enum OscPhase { AWAITING_TYPE, UNKNOWN, TYPED, ITERM_IMAGE }
    private OscPhase mOscPhase = OscPhase.AWAITING_TYPE;
    /** The integer type of a recognized command (`ESC ] type ;`); meaningful only once typed. */
    private int mOscType = -1;

    boolean isItermImageOsc() { return mOscPhase == OscPhase.ITERM_IMAGE; }

    /** The {@link ITermImage} if an iTerm image command is being processed. */
    private ITermImage mITermImage;

    /**
     * Receive {@link TerminalEscapeParser#ESC_OSC}. Check its docs for more info.
     */
    void receive(int b) {
        switch (b) {
            case 7: // Bell.
                doOsc("\007");
                clearOscTypeVariables();
                break;
            case 27: // Escape.
                parser.continueSequence(ESC_OSC__ESC);
                break;
            default:
                if (!parser.collectTerminalControlArgs(b)) return;
                if (b == ';' && mOscPhase == OscPhase.AWAITING_TYPE) {
                    setOscTypeVariables();
                }
                break;
        }
    }

    /**
     * Receive {@link TerminalEscapeParser#ESC_OSC__ESC}. Check its docs for more info.
     */
    void receiveEsc(int b) {
        switch (b) {
            case '\\':
                doOsc("\033\\");
                clearOscTypeVariables();
                break;
            default:
                // The ESC character was not followed by a \, so insert the ESC and
                // the current character in arg buffer.
                if (!parser.collectTerminalControlArgs(27)) {
                    parser.drainDiscardedControlString(b);
                    return;
                }
                if (!parser.collectTerminalControlArgs(b)) return;
                parser.continueSequence(ESC_OSC);
                break;
        }
    }

    /**
     * Set {@link TerminalEscapeParser#ESC_OSC} type variables.
     */
    private void setOscTypeVariables() {
        mOscType = parseOscNumber(parser.controlArgs(), 0, parser.controlArgs().indexOf(";"));
        if (mOscType < 0) {
            mOscPhase = OscPhase.UNKNOWN;
            return;
        }

        mOscPhase = mOscType == 1337 ? OscPhase.ITERM_IMAGE : OscPhase.TYPED;
        if (mOscType == 1337) {
            // imgcat can send the image as multiple small FilePart commands, or as one large File command.
            if (!parser.ensureTerminalControlArgsCapacity(256)) {
                parser.abortControlString(-1);
                return;
            }
            parser.mTerminalControlArgsMaxLength = ITermImage.MAX_ENCODED_IMAGE_SIZE + 150; // Include the File header.
        } else if (mOscType == 52) {
            parser.mTerminalControlArgsMaxLength = MAX_OSC_52_STRING_LENGTH;
        }
    }

    /** Parse an unsigned ASCII decimal OSC parameter, or return -1 if invalid. */
    private static int parseOscNumber(CharSequence input, int start, int end) {
        if (start >= end) return -1;
        int value = 0;
        for (int i = start; i < end; i++) {
            int digit = input.charAt(i) - '0';
            if (digit < 0 || digit > 9 || value > (Integer.MAX_VALUE - digit) / 10) return -1;
            value = value * 10 + digit;
        }
        return value;
    }

    /**
     * Clear {@link TerminalEscapeParser#ESC_OSC} type variables.
     */
    void clearOscTypeVariables() {
        mOscPhase = OscPhase.AWAITING_TYPE;
        mOscType = -1;
    }

    /**
     * Do {@link TerminalEscapeParser#ESC_OSC}. Check its docs for more info.
     *
     * This handles Set Text Parameters commands.
     *
     * The `bellOrStringTerminator` defines whether `OSC` command terminated with a `BEL` or `ST`.
     */
    private void doOsc(String bellOrStringTerminator) {
        int argsLength = parser.controlArgs().length();
        int typeEnd = parser.controlArgs().indexOf(";");
        int value = parseOscNumber(parser.controlArgs(), 0, typeEnd < 0 ? argsLength : typeEnd);
        // Avoid copying the lengthy image payload.
        String textParameter = value < 0 || value == 1337 || typeEnd < 0 ? "" : parser.controlArgs().substring(typeEnd + 1);

        switch (value) {
            case 0: // Change icon name and window title to T.
            case 1: // Change icon name to T.
            case 2: // Change window title to T.
                terminal.setTitle(textParameter);
                break;
            case 4:
                // P s = 4 ; c ; spec → Change Color Number c to the color specified by spec. This can be a name or RGB
                // specification as per XParseColor. Any number of c name pairs may be given. The color numbers correspond
                // to the ANSI colors 0-7, their bright versions 8-15, and if supported, the remainder of the 88-color or
                // 256-color table.
                // If a "?" is given rather than a name or RGB specification, xterm replies with a control sequence of the
                // same form which can be used to set the corresponding color. Because more than one pair of color number
                // and specification can be given in one control sequence, xterm can make more than one reply.
                for (int start = 0; start < textParameter.length(); ) {
                    int separator = textParameter.indexOf(';', start);
                    if (separator < 0) break;
                    int colorIndex = parseOscNumber(textParameter, start, separator);
                    if (colorIndex < 0 || colorIndex >= TextStyle.COLOR_INDEX_FOREGROUND) break;
                    int end = textParameter.indexOf(';', separator + 1);
                    if (end < 0) end = textParameter.length();
                    String colorSpec = textParameter.substring(separator + 1, end);
                    if ("?".equals(colorSpec)) {
                        reportColor("\033]4;" + colorIndex + ";", colorIndex, bellOrStringTerminator);
                    } else if (!colorSpec.isEmpty() && !applyOscColor(colorIndex, colorSpec)) {
                        break;
                    }
                    start = end + 1;
                }
                break;
            case 10: // Set foreground color.
            case 11: // Set background color.
            case 12: // Set cursor color.
                int specialIndex = TextStyle.COLOR_INDEX_FOREGROUND + (value - 10);
                for (int start = 0; specialIndex <= TextStyle.COLOR_INDEX_CURSOR && start < textParameter.length(); specialIndex++) {
                    int end = textParameter.indexOf(';', start);
                    if (end < 0) end = textParameter.length();
                    String colorSpec = textParameter.substring(start, end);
                    if ("?".equals(colorSpec)) {
                        int osc = 10 + (specialIndex - TextStyle.COLOR_INDEX_FOREGROUND);
                        reportColor("\033]" + osc + ";", specialIndex, bellOrStringTerminator);
                    } else if (!colorSpec.isEmpty() && !applyOscColor(specialIndex, colorSpec)) {
                        break;
                    }
                    start = end + 1;
                }
                break;
            case 8: // hyperlink. "8;params;URI" opens one over the cells printed until "8;;" closes it.
                links.open(textParameter);
                break;
            case 52: // Manipulate Selection Data. Skip the optional first selection parameter(s).
                int separator = textParameter.indexOf(';');
                if (separator < 0) break;
                String clipboardData = textParameter.substring(separator + 1);
                // Clipboard queries are unsupported.
                if (clipboardData.trim().equals("?")) break;
                try {
                    byte[] decoded = Base64.decode(clipboardData, Base64.DEFAULT);
                    // A payload ignored by the decoder must not clear the clipboard.
                    if (!clipboardData.isEmpty() && decoded.length == 0) break;
                    terminal.mSession.onCopyTextToClipboard(new String(decoded, StandardCharsets.UTF_8));
                } catch (Exception e) {
                    Logger.logError(terminal.mClient, LOG_TAG, "OSC 52: invalid clipboard payload");
                }
                break;
            case 104:
                // "104;$c" → Reset Color Number $c. It is reset to the color specified by the corresponding X
                // resource. Any number of c parameters may be given. These parameters correspond to the ANSI colors 0-7,
                // their bright versions 8-15, and if supported, the remainder of the 88-color or 256-color table. If no
                // parameters are given, reset all indexed colors without resetting dynamic colors.
                if (textParameter.isEmpty()) {
                    for (int i = 0; i < TextStyle.COLOR_INDEX_FOREGROUND; i++) terminal.mColors.reset(i);
                    terminal.mSession.onColorsChanged();
                } else {
                    int lastIndex = 0;
                    for (int charIndex = 0; ; charIndex++) {
                        boolean endOfInput = charIndex == textParameter.length();
                        if (endOfInput || textParameter.charAt(charIndex) == ';') {
                            try {
                                int colorToReset = Integer.parseInt(textParameter.substring(lastIndex, charIndex));
                                if (colorToReset >= 0 && colorToReset < TextStyle.COLOR_INDEX_FOREGROUND) {
                                    terminal.mColors.reset(colorToReset);
                                    terminal.mSession.onColorsChanged();
                                }
                            } catch (NumberFormatException e) {
                                // Ignore.
                            }
                            if (endOfInput) break;
                            lastIndex = charIndex + 1;
                        }
                    }
                }
                break;
            case 110: // Reset foreground color.
            case 111: // Reset background color.
            case 112: // Reset cursor color.
                terminal.mColors.reset(TextStyle.COLOR_INDEX_FOREGROUND + (value - 110));
                terminal.mSession.onColorsChanged();
                break;
            case 119: // Reset highlight color.
                break;
            case 1337: // iTerm image
                // - https://iterm2.com/documentation-images.html
                // - https://iterm2.com/documentation-escape-codes.html
                if (argsLength <= 5 || typeEnd != 4) {
                    mITermImage = null;
                    break;
                }
                String controlCommandPrefix = parser.controlArgs().substring(5, Math.min(19, argsLength));

                if (controlCommandPrefix.startsWith("File=") ||
                    controlCommandPrefix.startsWith("MultipartFile=") ||
                    controlCommandPrefix.startsWith("FilePart=") ||
                    controlCommandPrefix.equals("FileEnd")) {

                    ITermImage iTermImage = null;
                    boolean oscArgsCleared = false;
                    int index;
                    // `File = [optional arguments] : base-64 encoded file contents ^G`
                    if (controlCommandPrefix.startsWith("File=")) {
                        if (mITermImage != null) {
                            Logger.logWarn(terminal.mClient, LOG_TAG, "A new iTerm 'File' command received while already processing a 'MultipartFile' command");
                            mITermImage = null; // Unset old image.
                        }

                        iTermImage = new ITermImage(terminal.mClient, /* multiPart */ false);
                        if ((index = iTermImage.readArguments(terminal, parser.controlArgs(), /* `1337;File=` */ 10)) < 10 ||
                            !iTermImage.readImage(parser.controlArgs(), index)) {
                            iTermImage = null;
                        } else {
                            // Free image data from memory held in osc command arguments as it is no longer needed.
                            parser.clearTerminalControlArgs();
                            oscArgsCleared = true;
                            if (!iTermImage.decodeImage()) {
                                iTermImage = null;
                            }
                        }
                    }
                    // `MultipartFile = [optional arguments] ^G`
                    else if (controlCommandPrefix.startsWith("MultipartFile=")) {
                        if (mITermImage != null) {
                            Logger.logWarn(terminal.mClient, LOG_TAG, "A new iTerm 'MultipartFile' command received while already processing a 'MultipartFile' command");
                            mITermImage = null; // Unset old image.
                        }

                        iTermImage = new ITermImage(terminal.mClient, /* multiPart */ true);
                        if (iTermImage.readArguments(terminal, parser.controlArgs(), /* `1337;MultipartFile=` */ 19) < 19) {
                            iTermImage = null;
                        } else {
                            mITermImage = iTermImage;
                        }
                    }
                    // `FilePart = base64 encoded file contents ^G`
                    else if (controlCommandPrefix.startsWith("FilePart=")) {
                        if (mITermImage == null) {
                            Logger.logError(terminal.mClient, LOG_TAG, "An iTerm 'FilePart' command received without a 'MultipartFile' command preceding it");
                            break;
                        }

                        if (!mITermImage.readImage(parser.controlArgs(), /* `1337;FilePart=` */ 14)) {
                            mITermImage = null;
                        }
                    }
                    // `FileEnd ^G`
                    else if (controlCommandPrefix.equals("FileEnd")) {
                        if (mITermImage == null) {
                            Logger.logError(terminal.mClient, LOG_TAG, "An iTerm 'FileEnd' command received without a 'MultipartFile' command preceding it");
                            break;
                        }

                        iTermImage = mITermImage;
                        mITermImage = null; // Free global reference so that memory is freed at end function.
                        if (
                            !iTermImage.setMultiPartImageRead() ||
                            !iTermImage.decodeImage()) {
                            iTermImage = null;
                        }
                    }

                    // Free image data from memory held in osc command arguments as it is no longer needed.
                    if (!oscArgsCleared)
                        parser.clearTerminalControlArgs();

                    if (iTermImage != null && iTermImage.isImageDecoded()) {
                        // Display image as inline in Terminal.
                        if (iTermImage.isInline()) {
                            TerminalBuffer target = terminal.beginImagePlacement();
                            boolean imageCanScroll = target.canScrollImage();
                            int imageRight = target.getImageRightMargin();
                            int imageLeft = terminal.getCursorCol() >= terminal.mLeftMargin && terminal.getCursorCol() < terminal.mRightMargin ? terminal.mLeftMargin : 0;
                            int[] cursorDelta;
                            try {
                                cursorDelta = target.addTerminalBitmapForImage(iTermImage.getDecodedImage(),
                                    terminal.getCursorCol(), terminal.getCursorRow(), terminal.getCellWidthPixels(), terminal.getCellHeightPixels(),
                                    iTermImage.getWidth(), iTermImage.getHeight(),
                                    iTermImage.shouldPreserveAspectRatio());
                            } finally {
                                target.endImagePlacement();
                            }

                            int col = cursorDelta[1] + terminal.getCursorCol();
                            if (col < imageRight) {
                                cursorDelta[0] -= 1;
                            } else {
                                col = imageLeft;
                            }
                            terminal.advanceImageRows(cursorDelta[0], imageCanScroll);
                            terminal.setCursorCol(col);
                        }
                        // Saving files in downloads folder is not supported currently.
                        else {}
                    }
                    break;
                } else if (controlCommandPrefix.startsWith("ReportCellSize")) {
                    terminal.mSession.write(String.format(Locale.ENGLISH, "\033]1337;ReportCellSize=%d;%d\007", terminal.getCellHeightPixels(), terminal.getCellWidthPixels()));
                }

                // Free image from memory for any non `MultipartFile=` related commands.
                mITermImage = null;
                break;
            default:
                parser.unknownParameter(value);
                break;
        }

        // Free image from memory if an incomplete `MultipartFile` command was received without a `FileEnd`.
        // The `mITermImage` cannot set to `null` in `clearOscTypeVariables()` as sequential
        // OSC commands will be received for `MultipartFile` commands, and the variable is required
        // to be set until the final `FileEnd` command is received.
        if (mITermImage != null && value != 1337) {
            mITermImage = null;
        }

        parser.clearTerminalControlArgs();
        parser.finishSequence();
    }

    private boolean applyOscColor(int index, String spec) {
        long version = terminal.mColors.getPaletteVersion();
        if (!terminal.mColors.tryParseColor(index, spec)) return false;
        if (terminal.mColors.getPaletteVersion() != version) terminal.mSession.onColorsChanged();
        return true;
    }

    private void reportColor(String prefix, int index, String terminator) {
        int rgb = terminal.mColors.mCurrentColors[index];
        int r = ((rgb >> 16) & 0xff) * 257;
        int g = ((rgb >> 8) & 0xff) * 257;
        int b = (rgb & 0xff) * 257;
        terminal.mSession.write(prefix + String.format(Locale.US, "rgb:%04x/%04x/%04x", r, g, b) + terminator);
    }

    boolean drainOnAbort() {
        return mOscType == 52 || mOscType == 1337;
    }

    void discardImage() {
        mITermImage = null;
    }
}
