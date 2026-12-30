package com.termux.terminal;

/** Immutable visible screen and palette retained during synchronized output. */
final class TerminalScreenSnapshot implements TerminalRendererState {
    private final int mRows;
    private final int mColumns;
    private final int mCursorRow;
    private final int mCursorCol;
    private final int mCursorStyle;
    private final boolean mReverseVideo;
    private final boolean mCursorEnabled;
    private final boolean mCursorVisible;
    private final TerminalBuffer mScreen;
    private final int[] mPalette;
    private final long mPaletteVersion;
    final String[] mHyperlinkUris;

    TerminalScreenSnapshot(TerminalEmulator emulator, String[] hyperlinkUris) {
        mRows = emulator.getRows();
        mColumns = emulator.getColumns();
        mCursorRow = emulator.getCursorRow();
        mCursorCol = emulator.getCursorCol();
        mCursorStyle = emulator.getCursorStyle();
        mReverseVideo = emulator.isReverseVideo();
        mCursorEnabled = emulator.isCursorEnabled();
        mCursorVisible = emulator.shouldCursorBeVisible();
        mScreen = emulator.getScreen().snapshotVisibleScreen();
        mPalette = emulator.mColors.snapshotPalette();
        mPaletteVersion = emulator.getPaletteVersion();
        mHyperlinkUris = hyperlinkUris;
    }

    @Override
    public int getRows() { return mRows; }

    @Override
    public int getColumns() { return mColumns; }

    @Override
    public int getCursorRow() { return mCursorRow; }

    @Override
    public int getCursorCol() { return mCursorCol; }

    @Override
    public int getCursorStyle() { return mCursorStyle; }

    @Override
    public boolean isReverseVideo() { return mReverseVideo; }

    @Override
    public boolean isCursorEnabled() { return mCursorEnabled; }

    @Override
    public boolean shouldCursorBeVisible() { return mCursorVisible; }

    @Override
    public TerminalBuffer getScreen() { return mScreen; }

    @Override
    public int[] getPalette() { return mPalette; }

    @Override
    public long getPaletteVersion() { return mPaletteVersion; }
}
