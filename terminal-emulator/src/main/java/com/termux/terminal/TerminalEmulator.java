package com.termux.terminal;

import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;
import java.util.Stack;

/**
 * Owns the terminal screen, cursor, and session state. Supports VT100 controls and xterm extensions.
 * <p>
 * See also 7-bit Code Table defined at https://vt100.net/docs/vt220-rm/chapter2.html#S2.3.1
 * <p>
 * References:
 * <ul>
 * <li>http://invisible-island.net/xterm/ctlseqs/ctlseqs.html</li>
 * <li>http://en.wikipedia.org/wiki/ANSI_escape_code</li>
 * <li>http://man.he.net/man4/console_codes</li>
 * <li>http://bazaar.launchpad.net/~leonerd/libvterm/trunk/view/head:/src/state.c</li>
 * <li>http://www.columbia.edu/~kermit/k95manual/iso2022.html</li>
 * <li>http://www.vt100.net/docs/vt510-rm/chapter4</li>
 * <li>http://en.wikipedia.org/wiki/ISO/IEC_2022 - for 7-bit and 8-bit GL GR explanation</li>
 * <li>http://bjh21.me.uk/all-escapes/all-escapes.txt - extensive!</li>
 * <li>http://woldlab.caltech.edu/~diane/kde4.10/workingdir/kubuntu/konsole/doc/developer/old-documents/VT100/techref.
 * html - document for konsole - accessible!</li>
 * </ul>
 */
public final class TerminalEmulator implements TerminalRendererState {

    private final KittyKeyboardState mKittyKeyboardMain = new KittyKeyboardState();
    private final KittyKeyboardState mKittyKeyboardAlt = new KittyKeyboardState();

    KittyKeyboardState kittyKeyboardState() {
        return mScreen == mAltBuffer ? mKittyKeyboardAlt : mKittyKeyboardMain;
    }

    /** Whether an enhancement changes key encoding; alternate reporting alone keeps legacy input. */
    public boolean isKittyKeyboardEnabled() {
        return (getKittyKeyboardFlags() & (KeyHandler.KITTY_DISAMBIGUATE | KeyHandler.KITTY_REPORT_EVENTS)) != 0;
    }

    public int getKittyKeyboardFlags() {
        return kittyKeyboardState().getFlags();
    }

    /** Changes whenever the active keyboard mode is updated, including reset and stack operations. */
    public long getKittyKeyboardGeneration() {
        return kittyKeyboardState().getGeneration();
    }

    public static final int MOUSE_LEFT_BUTTON = 0;

    /** Mouse moving while having left mouse button pressed. */
    public static final int MOUSE_LEFT_BUTTON_MOVED = 32;
    public static final int MOUSE_WHEELUP_BUTTON = 64;
    public static final int MOUSE_WHEELDOWN_BUTTON = 65;
    public static final int MOUSE_WHEELLEFT_BUTTON = 66;
    public static final int MOUSE_WHEELRIGHT_BUTTON = 67;

    /** Used for invalid data - http://en.wikipedia.org/wiki/Replacement_character#Replacement_character */
    public static final int UNICODE_REPLACEMENT_CHAR = 0xFFFD;

    /** DECSET 1 - application cursor keys. */
    private static final int DECSET_BIT_APPLICATION_CURSOR_KEYS = 1;
    private static final int DECSET_BIT_REVERSE_VIDEO = 1 << 1;
    /**
     * http://www.vt100.net/docs/vt510-rm/DECOM: "When DECOM is set, the home cursor position is at the upper-left
     * corner of the screen, within the margins. The starting point for line numbers depends on the current top margin
     * setting. The cursor cannot move outside of the margins. When DECOM is reset, the home cursor position is at the
     * upper-left corner of the screen. The starting point for line numbers is independent of the margins. The cursor
     * can move outside of the margins."
     */
    static final int DECSET_BIT_ORIGIN_MODE = 1 << 2;
    /**
     * http://www.vt100.net/docs/vt510-rm/DECAWM: "If the DECAWM function is set, then graphic characters received when
     * the cursor is at the right border of the page appear at the beginning of the next line. Any text on the page
     * scrolls up if the cursor is at the end of the scrolling region. If the DECAWM function is reset, then graphic
     * characters received when the cursor is at the right border of the page replace characters already on the page."
     */
    static final int DECSET_BIT_AUTOWRAP = 1 << 3;
    /** DECSET 25 - if the cursor should be enabled, {@link #isCursorEnabled()}. */
    private static final int DECSET_BIT_CURSOR_ENABLED = 1 << 4;
    static final int DECSET_BIT_APPLICATION_KEYPAD = 1 << 5;
    /** DECSET 1000 - if to report mouse press&release events. */
    private static final int DECSET_BIT_MOUSE_TRACKING_PRESS_RELEASE = 1 << 6;
    /** DECSET 1002 - like 1000, but report moving mouse while pressed. */
    private static final int DECSET_BIT_MOUSE_TRACKING_BUTTON_EVENT = 1 << 7;
    /** DECSET 1004 - NOT implemented. */
    private static final int DECSET_BIT_SEND_FOCUS_EVENTS = 1 << 8;
    /** DECSET 1006 - SGR-like mouse protocol (the modern sane choice). */
    private static final int DECSET_BIT_MOUSE_PROTOCOL_SGR = 1 << 9;
    /** DECSET 2004 - see {@link #paste(String)} */
    private static final int DECSET_BIT_BRACKETED_PASTE_MODE = 1 << 10;
    /** Toggled with DECLRMM - http://www.vt100.net/docs/vt510-rm/DECLRMM */
    static final int DECSET_BIT_LEFTRIGHT_MARGIN_MODE = 1 << 11;
    /** Not really DECSET bit... - http://www.vt100.net/docs/vt510-rm/DECSACE */
    static final int DECSET_BIT_RECTANGULAR_CHANGEATTRIBUTE = 1 << 12;
    /**
     * DECSET 2026 - defer rendering until a synchronized output frame is complete.
     * @see <a href="https://contour-terminal.org/vt-extensions/synchronized-output/">Synchronized output protocol</a>
     */
    private static final int DECSET_BIT_SYNCHRONIZED_OUTPUT = 1 << 13;
    /** DECSET 2031 - report terminal palette changes to the running program. */
    private static final int DECSET_BIT_THEME_UPDATES = 1 << 14;
    /** DECSET 1003 - like 1002, but report all motion events. Touch has no hover, so this behaves as 1002. */
    private static final int DECSET_BIT_MOUSE_TRACKING_ANY_EVENT = 1 << 15;


    private String mTitle;
    private final Stack<String> mTitleStack = new Stack<>();

    /** The cursor position. Between (0,0) and (mRows-1, mColumns-1). */
    int mCursorRow, mCursorCol;

    /** The number of character rows and columns in the terminal screen. */
    public int mRows, mColumns;

    /** Size of a terminal cell in pixels. */
    private int mCellWidthPixels, mCellHeightPixels;

    /** The number of terminal transcript rows that can be scrolled back to. */
    public static final int TERMINAL_TRANSCRIPT_ROWS_MIN = 100;
    public static final int TERMINAL_TRANSCRIPT_ROWS_MAX = 50000;
    public static final int DEFAULT_TERMINAL_TRANSCRIPT_ROWS = 2000;


    /* The supported terminal cursor styles. */

    public static final int TERMINAL_CURSOR_STYLE_BLOCK = 0;
    public static final int TERMINAL_CURSOR_STYLE_UNDERLINE = 1;
    public static final int TERMINAL_CURSOR_STYLE_BAR = 2;
    public static final int DEFAULT_TERMINAL_CURSOR_STYLE = TERMINAL_CURSOR_STYLE_BLOCK;
    public static final Integer[] TERMINAL_CURSOR_STYLES_LIST = new Integer[]{TERMINAL_CURSOR_STYLE_BLOCK, TERMINAL_CURSOR_STYLE_UNDERLINE, TERMINAL_CURSOR_STYLE_BAR};

    /** The terminal cursor styles. */
    int mCursorStyle = DEFAULT_TERMINAL_CURSOR_STYLE;


    /** The normal screen buffer. Stores the characters that appear on the screen of the emulated terminal. */
    private final TerminalBuffer mMainBuffer;
    private final int mTranscriptRows;
    /**
     * The alternate screen buffer, exactly as large as the display and contains no additional saved lines (so that when
     * the alternate screen buffer is active, you cannot scroll back to view saved lines).
     * <p>
     * See http://www.xfree86.org/current/ctlseqs.html#The%20Alternate%20Screen%20Buffer
     */
    final TerminalBuffer mAltBuffer;
    /** The current screen buffer, pointing at either {@link #mMainBuffer} or {@link #mAltBuffer}. */
    private TerminalBuffer mScreen;

    /** The terminal session this emulator is bound to. */
    final TerminalOutput mSession;

    final TerminalSessionClientHandle mClient;

    private final TerminalEscapeParser mEscapeParser;

    private final SavedScreenState mSavedStateMain = new SavedScreenState();
    private final SavedScreenState mSavedStateAlt = new SavedScreenState();

    /** http://www.vt100.net/docs/vt102-ug/table5-15.html */
    boolean mUseLineDrawingG0, mUseLineDrawingG1, mUseLineDrawingUsesG0 = true;

    /**
     * @see TerminalEmulator#mapDecSetBitToInternalBit(int)
     */
    private int mCurrentDecSetFlags, mSavedDecSetFlags;

    /**
     * The open synchronized-output frame, or {@code null} when presentation is live. While a frame
     * is open the renderer sees its frozen snapshot, and cursor and palette callbacks are deferred
     * until {@link #finishSynchronizedOutput()}.
     */
    private SynchronizedOutputFrame mSynchronizedFrame;
    private long mFrameGeneration, mCompletedFrameGeneration;

    /** One deferral state per open frame. */
    private static final class SynchronizedOutputFrame {
        final TerminalScreenSnapshot rendererState;
        boolean cursorStateChanged;
        boolean paletteChanged;

        SynchronizedOutputFrame(TerminalEmulator emulator) {
            rendererState = new TerminalScreenSnapshot(emulator, emulator.mHyperlinks.snapshotUris());
        }
    }

    /** A palette change received inside a frame and deferred until presentation. */
    private boolean mDeferredPaletteChange;

    /**
     * If insert mode (as opposed to replace mode) is active. In insert mode new characters are inserted, pushing
     * existing text to the right. Characters moved past the right margin are lost.
     */
    boolean mInsertMode;

    /** An array of tab stops. mTabStop[i] is true if there is a tab stop set for column i. */
    boolean[] mTabStop;

    /**
     * Top margin of screen for scrolling ranges from 0 to mRows-2. Bottom margin ranges from mTopMargin + 2 to mRows
     * (Defines the first row after the scrolling region). Left/right margin in [0, mColumns].
     */
    int mTopMargin, mBottomMargin, mLeftMargin, mRightMargin;


    /**
     * Whether the view's blinker drives the cursor. Orthogonal to {@link #mCursorBlinkState}: the
     * phase is preserved while blinking is off, so re-enabling resumes the same phase. Cursor
     * enablement itself is the separate {@link #DECSET_BIT_CURSOR_ENABLED} mode.
     */
    private boolean mCursorBlinkingEnabled;

    /** The current phase of the blinker, meaningful only while {@link #mCursorBlinkingEnabled}. */
    private boolean mCursorBlinkState;

    /**
     * Current foreground, background and underline colors. Can either be a color index in [0,259] or a truecolor (24-bit) value.
     * For a 24-bit value the top byte (0xff000000) is set.
     *
     * <p>Note that the underline color is currently parsed but not yet used during rendering.
     *
     * @see TextStyle
     */
    int mForeColor, mBackColor, mUnderlineColor;

    /** Current {@link TextStyle} effect. */
    int mEffect;

    /**
     * The number of scrolled lines since last calling {@link #clearScrollCounter()}. Used for moving selection up along
     * with the scrolling text.
     */
    private int mScrollCounter = 0;

    /** Scroll offset retained when this session's single attached view is replaced or resized. */
    private int mTopRow;

    /** If automatic scrolling of terminal is disabled */
    private boolean mAutoScrollDisabled;

    // OSC 8 hyperlinks. An open gives the link a nonzero id that every cell printed until the close carries
    // (TerminalRow#getHyperlink), and getHyperlinkUri resolves it. Opens sharing an explicit id= and URI share one id,
    // as the OSC 8 convention asks, so a link a program printed in pieces is one link; an open without one is always
    // a new link. The table is bounded: an id is only ever reused once no cell of either buffer holds it, so a cell
    // can never resolve to another link's address, and while every slot is live a new open prints with no link.
    static final int MAX_HYPERLINKS = 1024;
    private final TerminalHyperlinks mHyperlinks;
    private final TerminalTextWriter mTextWriter;

    /** The URI of an OSC 8 hyperlink id a live cell carries, or null. */
    public String getHyperlinkUri(int id) {
        return mHyperlinks.uri(id);
    }

    /** Resolve a hyperlink from the same completed cells the terminal presents. */
    public String getHyperlinkAt(int column, int row) {
        TerminalScreenSnapshot snapshot = mSynchronizedFrame == null ? null : mSynchronizedFrame.rendererState;
        TerminalBuffer screen = snapshot == null ? mScreen : snapshot.getScreen();
        if (column < 0 || column >= screen.mColumns || row < -screen.getActiveTranscriptRows() || row >= screen.mScreenRows)
            return null;
        TerminalRow line = screen.mLines[screen.externalToInternalRow(row)];
        if (line == null) return null;
        int link = line.getHyperlink(column);
        return snapshot == null ? mHyperlinks.uri(link) : snapshot.mHyperlinkUris[link];
    }


    public final TerminalColors mColors = new TerminalColors();

    boolean isDecsetInternalBitSet(int bit) {
        return (mCurrentDecSetFlags & bit) != 0;
    }

    void setDecsetinternalBit(int internalBit, boolean set) {
        if (set) {
            // The mouse modes are mutually exclusive.
            int mouseModes = DECSET_BIT_MOUSE_TRACKING_PRESS_RELEASE | DECSET_BIT_MOUSE_TRACKING_BUTTON_EVENT
                | DECSET_BIT_MOUSE_TRACKING_ANY_EVENT;
            if ((internalBit & mouseModes) != 0) {
                mCurrentDecSetFlags &= ~(mouseModes & ~internalBit);
            }
        }
        if (set) {
            mCurrentDecSetFlags |= internalBit;
        } else {
            mCurrentDecSetFlags &= ~internalBit;
        }
    }

    static int mapDecSetBitToInternalBit(int decsetBit) {
        switch (decsetBit) {
            case 1:
                return DECSET_BIT_APPLICATION_CURSOR_KEYS;
            case 5:
                return DECSET_BIT_REVERSE_VIDEO;
            case 6:
                return DECSET_BIT_ORIGIN_MODE;
            case 7:
                return DECSET_BIT_AUTOWRAP;
            case 25:
                return DECSET_BIT_CURSOR_ENABLED;
            case 66:
                return DECSET_BIT_APPLICATION_KEYPAD;
            case 69:
                return DECSET_BIT_LEFTRIGHT_MARGIN_MODE;
            case 1000:
                return DECSET_BIT_MOUSE_TRACKING_PRESS_RELEASE;
            case 1002:
                return DECSET_BIT_MOUSE_TRACKING_BUTTON_EVENT;
            case 1003:
                return DECSET_BIT_MOUSE_TRACKING_ANY_EVENT;
            case 1004:
                return DECSET_BIT_SEND_FOCUS_EVENTS;
            case 1006:
                return DECSET_BIT_MOUSE_PROTOCOL_SGR;
            case 2004:
                return DECSET_BIT_BRACKETED_PASTE_MODE;
            case 2026:
                return DECSET_BIT_SYNCHRONIZED_OUTPUT;
            case 2031:
                return DECSET_BIT_THEME_UPDATES;
            default:
                return -1;
            // throw new IllegalArgumentException("Unsupported decset: " + decsetBit);
        }
    }

    public TerminalEmulator(TerminalOutput session, int columns, int rows, int cellWidthPixels, int cellHeightPixels, Integer transcriptRows, TerminalSessionClient client) {
        mSession = session;
        mClient = new TerminalSessionClientHandle(client);
        mTranscriptRows = getTerminalTranscriptRows(transcriptRows);
        mScreen = mMainBuffer = new TerminalBuffer(mClient, columns, mTranscriptRows, rows);
        mAltBuffer = new TerminalBuffer(mClient, columns, rows, rows);
        mRows = rows;
        mColumns = columns;
        mCellWidthPixels = Math.max(1, cellWidthPixels);
        mCellHeightPixels = Math.max(1, cellHeightPixels);
        mTabStop = new boolean[mColumns];
        mHyperlinks = new TerminalHyperlinks(mMainBuffer, mAltBuffer);
        mTextWriter = new TerminalTextWriter(this, mHyperlinks);
        mEscapeParser = new TerminalEscapeParser(this, mTextWriter, mHyperlinks);
        reset();
    }

    public void updateTerminalSessionClient(TerminalSessionClient client) {
        mClient.setClient(client);
        setCursorStyle();
        setCursorBlinkState(true);
    }

    @Override
    public TerminalBuffer getScreen() {
        return mScreen;
    }

    @Override
    public int getRows() {
        return mRows;
    }

    @Override
    public int getColumns() {
        return mColumns;
    }

    @Override
    public int[] getPalette() {
        return mColors.mCurrentColors;
    }

    @Override
    public long getPaletteVersion() {
        return mColors.getPaletteVersion();
    }

    /** State a renderer must use; immutable while a synchronized frame is in progress. */
    public TerminalRendererState getRendererState() {
        return mSynchronizedFrame == null ? this : mSynchronizedFrame.rendererState;
    }

    /** Whether DEC private mode 2026 is currently deferring screen presentation. */
    public boolean isSynchronizedOutputActive() {
        return mSynchronizedFrame != null;
    }

    long getOpenFrameGeneration() {
        return mSynchronizedFrame == null ? 0 : mFrameGeneration;
    }

    long getCompletedFrameGeneration() {
        return mCompletedFrameGeneration;
    }

    /** Open a frame; the DECSET bit mirrors the frame for mode reporting. */
    private void beginSynchronizedOutput() {
        if (mSynchronizedFrame != null) return;
        mSynchronizedFrame = new SynchronizedOutputFrame(this);
        mFrameGeneration++;
        setDecsetinternalBit(DECSET_BIT_SYNCHRONIZED_OUTPUT, true);
    }

    /**
     * End an unterminated synchronized output frame, for example after a watchdog timeout.
     * Package-private so {@link TerminalSession} can guarantee that rendering never remains frozen.
     */
    void finishSynchronizedOutput() {
        if (mSynchronizedFrame == null) return;
        final boolean cursorStateChanged = mSynchronizedFrame.cursorStateChanged;
        mDeferredPaletteChange |= mSynchronizedFrame.paletteChanged;
        mCompletedFrameGeneration = mFrameGeneration;
        mSynchronizedFrame = null;
        setDecsetinternalBit(DECSET_BIT_SYNCHRONIZED_OUTPUT, false);
        if (cursorStateChanged && mClient != null) mClient.onTerminalCursorStateChange(isCursorEnabled());
    }

    /**
     * Defer a palette change while a frame is open.
     *
     * @return {@code true} when the change was deferred and must not be delivered yet.
     */
    boolean deferPaletteChange() {
        if (mSynchronizedFrame == null) return false;
        mSynchronizedFrame.paletteChanged = true;
        return true;
    }

    /** @return whether a deferred palette change must now be delivered. */
    boolean takeDeferredPaletteChange() {
        if (!mDeferredPaletteChange) return false;
        mDeferredPaletteChange = false;
        return true;
    }

    public int getCellWidthPixels() { return mCellWidthPixels; }

    public int getCellHeightPixels() { return mCellHeightPixels; }

    public boolean isAlternateBufferActive() {
        return mScreen == mAltBuffer;
    }

    void clearMainTranscript() {
        mMainBuffer.clearTranscript();
    }

    private int getTerminalTranscriptRows(Integer transcriptRows) {
        if (transcriptRows == null || transcriptRows < TERMINAL_TRANSCRIPT_ROWS_MIN || transcriptRows > TERMINAL_TRANSCRIPT_ROWS_MAX)
            return DEFAULT_TERMINAL_TRANSCRIPT_ROWS;
        else
            return transcriptRows;
    }



    /**
     * @param mouseButton one of the MOUSE_* constants of this class.
     */
    public void sendMouseEvent(int mouseButton, int column, int row, boolean pressed) {
        if (column < 1) column = 1;
        if (column > mColumns) column = mColumns;
        if (row < 1) row = 1;
        if (row > mRows) row = mRows;

        if (mouseButton == MOUSE_LEFT_BUTTON_MOVED && !isDecsetInternalBitSet(DECSET_BIT_MOUSE_TRACKING_BUTTON_EVENT)
            && !isDecsetInternalBitSet(DECSET_BIT_MOUSE_TRACKING_ANY_EVENT)) {
            // Do not send tracking.
        } else if (isDecsetInternalBitSet(DECSET_BIT_MOUSE_PROTOCOL_SGR)) {
            mSession.write(String.format(Locale.US, "\033[<%d;%d;%d" + (pressed ? 'M' : 'm'), mouseButton, column, row));
        } else {
            mouseButton = pressed ? mouseButton : 3; // 3 for release of all buttons.
            // Clip to screen, and clip to the limits of 8-bit data.
            boolean out_of_bounds = column > 255 - 32 || row > 255 - 32;
            if (!out_of_bounds) {
                byte[] data = {'\033', '[', 'M', (byte) (32 + mouseButton), (byte) (32 + column), (byte) (32 + row)};
                mSession.write(data, 0, data.length);
            }
        }
    }

    public void resize(int columns, int rows, int cellWidthPixels, int cellHeightPixels) {
        if (columns < 2 || rows < 2) {
            throw new IllegalArgumentException("rows=" + rows + ", columns=" + columns);
        }
        cellWidthPixels = Math.max(1, cellWidthPixels);
        cellHeightPixels = Math.max(1, cellHeightPixels);
        if (mColumns != columns || mCellWidthPixels != cellWidthPixels || mCellHeightPixels != cellHeightPixels) {
            // Cell slices are fixed to their publication geometry, not reflowable text. Keep
            // text/history/cursor semantics while invalidating live image placements on a fold
            // or font change. An in-progress synchronized snapshot keeps its completed pixels.
            mMainBuffer.discardTerminalBitmapPlacements();
            mAltBuffer.discardTerminalBitmapPlacements();
            mEscapeParser.onCellGeometryChanged();
        }
        this.mCellWidthPixels = cellWidthPixels;
        this.mCellHeightPixels = cellHeightPixels;

        if (mRows == rows && mColumns == columns) {
            return;
        }

        if (mRows != rows) {
            mRows = rows;
            mTopMargin = 0;
            mBottomMargin = mRows;
        }
        if (mColumns != columns) {
            int oldColumns = mColumns;
            mColumns = columns;
            boolean[] oldTabStop = mTabStop;
            mTabStop = new boolean[mColumns];
            setDefaultTabStops();
            int toTransfer = Math.min(oldColumns, columns);
            System.arraycopy(oldTabStop, 0, mTabStop, 0, toTransfer);
            mLeftMargin = 0;
            mRightMargin = mColumns;
        }

        resizeScreen();
    }

    private void resizeScreen() {
        boolean reflow = mScreen.mColumns != mColumns;
        int anchor = reflow && mTextWriter.mWrapAfterLastGlyph && !mTextWriter.mCursorAtLastPrintedCell ? mCursorCol - 1 : mCursorCol;
        final int[] cursor = {anchor, mCursorRow};
        int newTotalRows = (mScreen == mAltBuffer) ? mRows : mTranscriptRows;
        mScreen.resize(mColumns, mRows, newTotalRows, cursor, getStyle(), isAlternateBufferActive());
        mCursorCol = cursor[0];
        mCursorRow = cursor[1];
        // A pending wrap points at the last printed cell, including the trail of a wide glyph.
        // If it moved off the right edge, the next character belongs just after that glyph.
        if (reflow && (mTextWriter.mCursorAtLastPrintedCell || mTextWriter.mWrapAfterLastGlyph)) {
            mTextWriter.mCursorAtLastPrintedCell = mCursorCol == mColumns - 1;
            if (mTextWriter.mWrapAfterLastGlyph && !mTextWriter.mCursorAtLastPrintedCell) mCursorCol++;
        }
        mTextWriter.breakCombiningRun();
    }

    @Override
    public int getCursorRow() {
        return mCursorRow;
    }

    @Override
    public int getCursorCol() {
        return mCursorCol;
    }

    /** Get the terminal cursor style. It will be one of {@link #TERMINAL_CURSOR_STYLES_LIST} */
    @Override
    public int getCursorStyle() {
        return mCursorStyle;
    }

    /** Set the terminal cursor style. */
    public void setCursorStyle() {
        Integer cursorStyle = null;

        if (mClient != null)
            cursorStyle = mClient.getTerminalCursorStyle();

        if (cursorStyle == null || !Arrays.asList(TERMINAL_CURSOR_STYLES_LIST).contains(cursorStyle))
            mCursorStyle = DEFAULT_TERMINAL_CURSOR_STYLE;
        else
            mCursorStyle = cursorStyle;
    }

    @Override
    public boolean isReverseVideo() {
        return isDecsetInternalBitSet(DECSET_BIT_REVERSE_VIDEO);
    }



    @Override
    public boolean isCursorEnabled() {
        return isDecsetInternalBitSet(DECSET_BIT_CURSOR_ENABLED);
    }

    @Override
    public boolean shouldCursorBeVisible() {
        if (!isCursorEnabled())
            return false;
        else
            return mCursorBlinkingEnabled ? mCursorBlinkState : true;
    }

    public void setCursorBlinkingEnabled(boolean cursorBlinkingEnabled) {
        this.mCursorBlinkingEnabled = cursorBlinkingEnabled;
    }

    public void setCursorBlinkState(boolean cursorBlinkState) {
        this.mCursorBlinkState = cursorBlinkState;
    }



    public boolean isKeypadApplicationMode() {
        return isDecsetInternalBitSet(DECSET_BIT_APPLICATION_KEYPAD);
    }

    public boolean isCursorKeysApplicationMode() {
        return isDecsetInternalBitSet(DECSET_BIT_APPLICATION_CURSOR_KEYS);
    }

    /** If mouse events are being sent as escape codes to the terminal. */
    public boolean isMouseTrackingActive() {
        return isDecsetInternalBitSet(DECSET_BIT_MOUSE_TRACKING_PRESS_RELEASE) || isDecsetInternalBitSet(DECSET_BIT_MOUSE_TRACKING_BUTTON_EVENT)
            || isDecsetInternalBitSet(DECSET_BIT_MOUSE_TRACKING_ANY_EVENT);
    }

    void setDefaultTabStops() {
        for (int i = 0; i < mColumns; i++)
            mTabStop[i] = (i & 7) == 0 && i != 0;
    }

    /**
     * Accept bytes (typically from the pseudo-teletype) and process them.
     *
     * @param buffer a byte array containing the bytes to be processed
     * @param length the number of bytes in the array to process
     */
    public void append(byte[] buffer, int length) {
        for (int i = 0; i < length; ) {
            if (buffer[i] >= 32 && buffer[i] < 127 && mEscapeParser.isReadyForTextRun()) {
                int end = mTextWriter.writeAsciiRun(buffer, i, length);
                if (end != i) {
                    i = end;
                    continue;
                }
            }
            mEscapeParser.processByte(buffer[i++]);
        }
    }

    int nextTabStop(int numTabs) {
        int rightBound = mCursorCol >= mRightMargin ? mColumns : mRightMargin;
        for (int i = mCursorCol + 1; i < rightBound; i++)
            if (mTabStop[i] && --numTabs == 0) return i;
        return rightBound - 1;
    }

    void saveDecMode(int bit) {
        mSavedDecSetFlags = (mSavedDecSetFlags & ~bit) | (mCurrentDecSetFlags & bit);
    }

    void restoreDecMode(int externalBit, int bit) {
        doDecSetOrReset((mSavedDecSetFlags & bit) != 0, externalBit);
    }

    public void doDecSetOrReset(boolean setting, int externalBit) {
        int internalBit = mapDecSetBitToInternalBit(externalBit);
        if (internalBit != -1) {
            setDecsetinternalBit(internalBit, setting);
        }
        switch (externalBit) {
            case 1: // Application Cursor Keys (DECCKM).
                break;
            case 3: // Set: 132 column mode (. Reset: 80 column mode. ANSI name: DECCOLM.
                // We don't actually set/reset 132 cols, but we do want the side effects
                // (FIXME: Should only do this if the 95 DECSET bit (DECNCSM) is set, and if changing value?):
                // Sets the left, right, top and bottom scrolling margins to their default positions, which is important for
                // the "reset" utility to really reset the terminal:
                mLeftMargin = mTopMargin = 0;
                mBottomMargin = mRows;
                mRightMargin = mColumns;
                // "DECCOLM resets vertical split screen mode (DECLRMM) to unavailable":
                setDecsetinternalBit(DECSET_BIT_LEFTRIGHT_MARGIN_MODE, false);
                // "Erases all data in page memory":
                blockClear(0, 0, mColumns, mRows);
                setCursorRowCol(0, 0);
                break;
            case 4: // DECSCLM-Scrolling Mode. Ignore.
                break;
            case 5: // Reverse video. No action.
                break;
            case 6: // Set: Origin Mode. Reset: Normal Cursor Mode. Ansi name: DECOM.
                setCursorPosition(0, 0);
                break;
            case 7: // Wrap-around bit, not specific action.
            case 8: // Auto-repeat Keys (DECARM). Do not implement.
            case 9: // X10 mouse reporting - outdated. Do not implement.
            case 12: // Control cursor blinking - ignore.
                break;
            case 25: // Hide/show cursor - no action needed, renderer will check with shouldCursorBeVisible().
                if (mSynchronizedFrame != null) {
                    mSynchronizedFrame.cursorStateChanged = true;
                } else if (mClient != null) {
                    mClient.onTerminalCursorStateChange(setting);
                }
                break;
            case 40: // Allow 80 => 132 Mode, ignore.
            case 45: // TODO: Reverse wrap-around. Implement???
            case 66: // Application keypad (DECNKM).
                break;
            case 69: // Left and right margin mode (DECLRMM).
                if (!setting) {
                    mLeftMargin = 0;
                    mRightMargin = mColumns;
                }
                break;
            case 1000:
            case 1001:
            case 1002:
            case 1003:
            case 1004:
            case 1005: // UTF-8 mouse mode, ignore.
            case 1006: // SGR Mouse Mode
            case 1015:
            case 1034: // Interpret "meta" key, sets eighth bit.
                break;
            case 2026: // Synchronized output. Present the completed frame when reset.
                if (setting) beginSynchronizedOutput();
                else finishSynchronizedOutput();
                break;
            case 1048: // Set: Save cursor as in DECSC. Reset: Restore cursor as in DECRC.
                if (setting)
                    saveCursor();
                else
                    restoreCursor();
                break;
            case 47:
            case 1047:
            case 1049: {
                TerminalBuffer newScreen = setting ? mAltBuffer : mMainBuffer;
                if (newScreen != mScreen) {
                    boolean resized = !(newScreen.mColumns == mColumns && newScreen.mScreenRows == mRows);
                    if (externalBit == 1049 && setting) {
                        saveCursor();
                        clearWrapAndCombiningState();
                    } else if (externalBit == 1047 && !setting) {
                        mAltBuffer.blockSet(0, 0, mColumns, mRows, ' ', getStyle());
                    }
                    kittyKeyboardState().invalidateEvents();
                    mScreen = newScreen;
                    mEscapeParser.discardKittyUpload();
                    kittyKeyboardState().invalidateEvents();
                    if (externalBit == 1049 && !setting) {
                        int col = mSavedStateMain.mSavedCursorCol;
                        int row = mSavedStateMain.mSavedCursorRow;
                        restoreCursor();
                        if (resized) {
                            // Restore cursor position _not_ clipped to current screen (let resizeScreen() handle that):
                            mCursorCol = col;
                            mCursorRow = row;
                        }
                    }
                    // Check if buffer size needs to be updated:
                    if (resized) resizeScreen();
                    if (externalBit == 1049 && setting)
                        newScreen.blockSet(0, 0, mColumns, mRows, ' ', getStyle());
                }
                break;
            }
            case 2004:
            case 2031:
                break;
            default:
                mEscapeParser.unknownParameter(externalBit);
                break;
        }
    }

    void doLinefeed() {
        boolean belowScrollingRegion = mCursorRow >= mBottomMargin;
        int newCursorRow = mCursorRow + 1;
        if (belowScrollingRegion) {
            // Move down (but not scroll) as long as we are above the last row.
            if (mCursorRow != mRows - 1) {
                setCursorRow(newCursorRow);
            }
        } else {
            if (newCursorRow == mBottomMargin) {
                scrollDownOneLine();
                newCursorRow = mBottomMargin - 1;
            }
            setCursorRow(newCursorRow);
        }
    }

    private SavedScreenState savedScreenState() {
        return isAlternateBufferActive() ? mSavedStateAlt : mSavedStateMain;
    }

    /** DECSC save cursor - http://www.vt100.net/docs/vt510-rm/DECSC . See {@link #restoreCursor()}. */
    void saveCursor() {
        SavedScreenState state = savedScreenState();
        state.mSavedCursorRow = mCursorRow;
        state.mSavedCursorCol = mCursorCol;
        state.mSavedEffect = mEffect;
        state.mSavedForeColor = mForeColor;
        state.mSavedBackColor = mBackColor;
        state.mSavedDecFlags = mCurrentDecSetFlags;
        state.mUseLineDrawingG0 = mUseLineDrawingG0;
        state.mUseLineDrawingG1 = mUseLineDrawingG1;
        state.mUseLineDrawingUsesG0 = mUseLineDrawingUsesG0;
        state.mWrapAfterLastGlyph = mTextWriter.mWrapAfterLastGlyph;
        state.mCursorAtLastPrintedCell = mTextWriter.mCursorAtLastPrintedCell;
    }

    /** DECRS restore cursor - http://www.vt100.net/docs/vt510-rm/DECRC. See {@link #saveCursor()}. */
    void restoreCursor() {
        SavedScreenState state = savedScreenState();
        setCursorRowCol(state.mSavedCursorRow, state.mSavedCursorCol);
        mEffect = state.mSavedEffect;
        mForeColor = state.mSavedForeColor;
        mBackColor = state.mSavedBackColor;
        int mask = (DECSET_BIT_AUTOWRAP | DECSET_BIT_ORIGIN_MODE);
        mCurrentDecSetFlags = (mCurrentDecSetFlags & ~mask) | (state.mSavedDecFlags & mask);
        mUseLineDrawingG0 = state.mUseLineDrawingG0;
        mUseLineDrawingG1 = state.mUseLineDrawingG1;
        mUseLineDrawingUsesG0 = state.mUseLineDrawingUsesG0;
        mTextWriter.mWrapAfterLastGlyph = state.mWrapAfterLastGlyph;
        mTextWriter.mCursorAtLastPrintedCell = state.mCursorAtLastPrintedCell;
    }

    boolean isCursorInsideMargins() {
        return mCursorCol >= mLeftMargin && mCursorCol < mRightMargin
            && mCursorRow >= mTopMargin && mCursorRow < mBottomMargin;
    }

    void reportCursorPosition(boolean extended) {
        boolean originMode = isDecsetInternalBitSet(DECSET_BIT_ORIGIN_MODE);
        int row = Math.max(1, mCursorRow + 1 - (originMode ? mTopMargin : 0));
        int col = Math.max(1, mCursorCol + 1 - (originMode ? mLeftMargin : 0));
        mSession.write(String.format(Locale.US, extended ? "\033[?%d;%d;1R" : "\033[%d;%dR", row, col));
    }

    void advanceImageRows(int rows, boolean canScroll) {
        if (!canScroll && mCursorRow >= mTopMargin && mCursorRow < mBottomMargin) {
            // Completion outside LR margins must not scroll the unrelated protected rectangle.
            setCursorRow(Math.min(mBottomMargin - 1, mCursorRow + Math.max(0, rows)));
        } else {
            for (int i = 0; i < rows; i++) doLinefeed();
        }
    }

    TerminalBuffer beginImagePlacement() {
        boolean insideColumns = mCursorCol >= mLeftMargin && mCursorCol < mRightMargin;
        boolean insideRows = mCursorRow >= mTopMargin && mCursorRow < mBottomMargin;
        int right = mCursorCol < mLeftMargin ? mLeftMargin : insideColumns ? mRightMargin : mColumns;
        int bottom = mCursorRow < mTopMargin ? mTopMargin : insideRows ? mBottomMargin : mRows;
        // Only the emulator knows whether scrolling moves transcript rows or copies LR-margin
        // cells. Reuse that operation and its accounting; do not count helper scrolls twice.
        mScreen.beginImagePlacement(right, bottom, insideColumns && insideRows ? this::scrollDownOneLine : null);
        return mScreen;
    }

    void reportTheme() {
        int background = mColors.mCurrentColors[TextStyle.COLOR_INDEX_BACKGROUND];
        boolean light = TerminalColors.getPerceivedBrightnessOfColor(background) >= 130;
        mSession.write(light ? "\033[?997;2n" : "\033[?997;1n");
    }

    /** Apply the terminal's configured palette and notify programs that requested updates. */
    public void updateColorScheme(boolean force) {
        if (!mColors.updateDefaultColors(force)) return;
        mSession.onColorsChanged();
        if (isDecsetInternalBitSet(DECSET_BIT_THEME_UPDATES)) reportTheme();
    }

    void blockClear(int sx, int sy, int w) {
        blockClear(sx, sy, w, 1);
    }

    void blockClear(int sx, int sy, int w, int h) {
        mScreen.blockSet(sx, sy, w, h, ' ', getStyle());
    }

    long getStyle() {
        return TextStyle.encode(mForeColor, mBackColor, mEffect);
    }

    /**
     * The row ${n} rows above the cursor for CUU and CPL. As in xterm, the cursor stops at the top margin if it starts
     * at or below it, and at the first row if it starts above it (see https://github.com/termux/termux-app/issues/1340).
     */
    int cursorRowUp(int n) {
        int limit = mCursorRow >= mTopMargin ? mTopMargin : 0;
        return Math.max(limit, mCursorRow - n);
    }

    /**
     * The row ${n} rows below the cursor for CUD and CNL. As in xterm, the cursor stops at the bottom margin if it
     * starts at or above it, and at the last row if it starts below it.
     */
    int cursorRowDown(int n) {
        int limit = mCursorRow < mBottomMargin ? mBottomMargin - 1 : mRows - 1;
        return Math.min(limit, mCursorRow + n);
    }

    /**
     * NOTE: The parameters of this function respect the {@link #DECSET_BIT_ORIGIN_MODE}. Use
     * {@link #setCursorRowCol(int, int)} for absolute pos.
     */
    void setCursorPosition(int x, int y) {
        boolean originMode = isDecsetInternalBitSet(DECSET_BIT_ORIGIN_MODE);
        int effectiveTopMargin = originMode ? mTopMargin : 0;
        int effectiveBottomMargin = originMode ? mBottomMargin : mRows;
        int effectiveLeftMargin = originMode ? mLeftMargin : 0;
        int effectiveRightMargin = originMode ? mRightMargin : mColumns;
        int newRow = Math.max(effectiveTopMargin, Math.min(effectiveTopMargin + y, effectiveBottomMargin - 1));
        int newCol = Math.max(effectiveLeftMargin, Math.min(effectiveLeftMargin + x, effectiveRightMargin - 1));
        setCursorRowCol(newRow, newCol);
    }

    void scrollDownOneLine() {
        long currentStyle = getStyle();
        if (mLeftMargin != 0 || mRightMargin != mColumns) {
            // Horizontal margin: Do not put anything into scroll history, just non-margin part of screen up.
            // The rows of the screen and the transcript do not move, so the scroll counter is left alone.
            mScreen.blockCopy(mLeftMargin, mTopMargin + 1, mRightMargin - mLeftMargin, mBottomMargin - mTopMargin - 1, mLeftMargin, mTopMargin);
            // .. and blank bottom row between margins:
            mScreen.blockSet(mLeftMargin, mBottomMargin - 1, mRightMargin - mLeftMargin, 1, ' ', currentStyle);
        } else {
            mScrollCounter++;
            mScreen.scrollDownOneLine(mTopMargin, mBottomMargin, currentStyle);
        }
    }

    void clearWrapAndCombiningState() {
        mTextWriter.clearWrapAndCombiningState();
    }

    void setCursorRow(int row) {
        mCursorRow = row;
        clearWrapAndCombiningState();
    }

    void setCursorCol(int col) {
        mCursorCol = col;
        clearWrapAndCombiningState();
    }

    /**
     * Set the cursor column, relative to the left margin and limited to the margins if
     * {@link #DECSET_BIT_ORIGIN_MODE} is enabled. The cursor row is not changed.
     */
    void setCursorColRespectingOriginMode(int col) {
        boolean originMode = isDecsetInternalBitSet(DECSET_BIT_ORIGIN_MODE);
        int effectiveLeftMargin = originMode ? mLeftMargin : 0;
        int effectiveRightMargin = originMode ? mRightMargin : mColumns;
        setCursorCol(Math.max(effectiveLeftMargin, Math.min(effectiveLeftMargin + col, effectiveRightMargin - 1)));
    }

    /**
     * Set the cursor row, relative to the top margin and limited to the margins if
     * {@link #DECSET_BIT_ORIGIN_MODE} is enabled. The cursor column is not changed.
     */
    void setCursorRowRespectingOriginMode(int row) {
        boolean originMode = isDecsetInternalBitSet(DECSET_BIT_ORIGIN_MODE);
        int effectiveTopMargin = originMode ? mTopMargin : 0;
        int effectiveBottomMargin = originMode ? mBottomMargin : mRows;
        setCursorRow(Math.max(effectiveTopMargin, Math.min(effectiveTopMargin + row, effectiveBottomMargin - 1)));
    }

    /** TODO: Better name, distinguished from {@link #setCursorPosition(int, int)} by not regarding origin mode. */
    void setCursorRowCol(int row, int col) {
        mCursorRow = Math.max(0, Math.min(row, mRows - 1));
        mCursorCol = Math.max(0, Math.min(col, mColumns - 1));
        clearWrapAndCombiningState();
    }

    public int getScrollCounter() {
        return mScrollCounter;
    }

    public void clearScrollCounter() {
        mScrollCounter = 0;
    }

    public boolean isAutoScrollDisabled() {
        return mAutoScrollDisabled;
    }

    public void toggleAutoScrollDisabled() {
        mAutoScrollDisabled = !mAutoScrollDisabled;
    }

    public int getTopRow() {
        return mTopRow;
    }

    public void setTopRow(int topRow) {
        mTopRow = topRow;
    }


    private void resetCursorAndRendition() {
        setCursorStyle();
        mInsertMode = false;
        mTopMargin = mLeftMargin = 0;
        mBottomMargin = mRows;
        mRightMargin = mColumns;
        mTextWriter.reset();
        mForeColor = TextStyle.COLOR_INDEX_FOREGROUND;
        mBackColor = TextStyle.COLOR_INDEX_BACKGROUND;
        mEffect = 0;
        mUseLineDrawingG0 = mUseLineDrawingG1 = false;
        mUseLineDrawingUsesG0 = true;
        mColors.resetPalette();
        mSession.onColorsChanged();
    }

    /** DECSTR restores terminal defaults without clearing the screen or custom tabs. */
    void softReset() {
        mCurrentDecSetFlags &= ~(DECSET_BIT_ORIGIN_MODE | DECSET_BIT_LEFTRIGHT_MARGIN_MODE
            | DECSET_BIT_APPLICATION_CURSOR_KEYS | DECSET_BIT_APPLICATION_KEYPAD);
        setDecsetinternalBit(DECSET_BIT_AUTOWRAP, true);
        if (!isCursorEnabled()) doDecSetOrReset(true, 25);
        savedScreenState().reset();
        resetCursorAndRendition();
        finishSynchronizedOutput();
    }

    /** Reset terminal state so user can interact with it regardless of present state. */
    public void reset() {
        mKittyKeyboardMain.reset();
        mKittyKeyboardAlt.reset();
        mHyperlinks.close();
        mEscapeParser.resetEscapeState();
        setDefaultTabStops();
        mSynchronizedFrame = null;
        mCompletedFrameGeneration = mFrameGeneration;
        mDeferredPaletteChange = false;
        // Initial wrap-around is not accurate but makes terminal more useful, especially on a small screen:
        mCurrentDecSetFlags = mSavedDecSetFlags = DECSET_BIT_AUTOWRAP | DECSET_BIT_CURSOR_ENABLED;
        mSavedStateMain.reset();
        mSavedStateAlt.reset();
        resetCursorAndRendition();

        mEscapeParser.resetControlStrings();
        mMainBuffer.resetKittyGraphics();
        mAltBuffer.resetKittyGraphics();
        mEscapeParser.clearDcsTypeVariables();
    }

    void hardReset() {
        reset();
        mMainBuffer.clearTranscript();
        blockClear(0, 0, mColumns, mRows);
        mHyperlinks.reclaimAfterScreenReset();
        setCursorPosition(0, 0);
    }

    /** Process one already-decoded Unicode code point. */
    public void processCodePoint(int codePoint) {
        mEscapeParser.processCodePoint(codePoint);
    }

    public void clearDcsTypeVariables() {
        mEscapeParser.clearDcsTypeVariables();
    }

    public void clearApcTypeVariables() {
        mEscapeParser.clearApcTypeVariables();
    }

    public void clearOscTypeVariables() {
        mEscapeParser.clearOscTypeVariables();
    }

    public String getSelectedText(int x1, int y1, int x2, int y2) {
        return mScreen.getSelectedText(x1, y1, x2, y2);
    }

    /** Get the terminal session's title (null if not set). */
    public String getTitle() {
        return mTitle;
    }

    /** Change the terminal session's title. */
    void setTitle(String newTitle) {
        String oldTitle = mTitle;
        mTitle = newTitle;
        if (!Objects.equals(oldTitle, newTitle)) {
            mSession.titleChanged(oldTitle, newTitle);
        }
    }

    void pushTitle() {
        mTitleStack.push(mTitle);
        if (mTitleStack.size() > 20) mTitleStack.remove(0);
    }

    void popTitle() {
        if (!mTitleStack.isEmpty()) setTitle(mTitleStack.pop());
    }

    public boolean isBracketedPasteModeEnabled() {
        return isDecsetInternalBitSet(DECSET_BIT_BRACKETED_PASTE_MODE);
    }

    /** If DECSET 2004 is set, prefix paste with "\033[200~" and suffix with "\033[201~". */
    public void paste(String text) {
        tryPaste(text, null);
    }

    /** Atomically admit a sanitized paste (with optional bracketed framing). */
    public boolean tryPaste(String text) {
        return tryPaste(text, null);
    }

    /** Atomically admit a sanitized paste plus optional trailing sequence (e.g. "\r") in one write. */
    public boolean tryPaste(String text, String suffix) {
        // First: Always remove escape key and C1 control characters [0x80,0x9F]:
        text = text.replaceAll("(\u001B|[\u0080-\u009F])", "");
        // Second: Replace all newlines (\n) or CRLF (\r\n) with carriage returns (\r).
        text = text.replaceAll("\r?\n", "\r");

        // Then: Implement bracketed paste mode if enabled:
        boolean bracketed = isDecsetInternalBitSet(DECSET_BIT_BRACKETED_PASTE_MODE);
        // One admission event: a full input ring must not leave a partial paste frame behind.
        if (bracketed) text = "\033[200~" + text + "\033[201~";
        if (suffix != null) text = text + suffix;
        if (mSession instanceof TerminalSession) {
            return ((TerminalSession) mSession).tryWrite(text);
        }
        mSession.write(text);
        return true;
    }

    /** http://www.vt100.net/docs/vt510-rm/DECSC */
    static final class SavedScreenState {
        /** Saved state of the cursor position, Used to implement the save/restore cursor position escape sequences. */
        int mSavedCursorRow, mSavedCursorCol;
        int mSavedEffect, mSavedForeColor, mSavedBackColor;
        int mSavedDecFlags;
        boolean mUseLineDrawingG0, mUseLineDrawingG1, mUseLineDrawingUsesG0 = true;
        boolean mWrapAfterLastGlyph, mCursorAtLastPrintedCell;

        void reset() {
            mSavedCursorRow = mSavedCursorCol = mSavedEffect = 0;
            mSavedForeColor = TextStyle.COLOR_INDEX_FOREGROUND;
            mSavedBackColor = TextStyle.COLOR_INDEX_BACKGROUND;
            mSavedDecFlags = DECSET_BIT_AUTOWRAP;
            mUseLineDrawingG0 = mUseLineDrawingG1 = false;
            mUseLineDrawingUsesG0 = true;
            mWrapAfterLastGlyph = mCursorAtLastPrintedCell = false;
        }
    }

    @Override
    public String toString() {
        return "TerminalEmulator[size=" + mScreen.mColumns + "x" + mScreen.mScreenRows + ", margins={" + mTopMargin + "," + mRightMargin + "," + mBottomMargin
            + "," + mLeftMargin + "}]";
    }

}
