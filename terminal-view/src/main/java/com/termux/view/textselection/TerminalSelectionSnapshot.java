package com.termux.view.textselection;

import androidx.annotation.Nullable;

import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalRendererState;
import com.termux.terminal.TerminalRow;
import com.termux.terminal.TerminalSession;

import java.util.Arrays;

/** Inclusive screen selection captured on the UI thread before its handles are dismissed. */
public final class TerminalSelectionSnapshot {
    public enum Action { COPY, MORE }

    public final Action action;
    public final TerminalSession session;
    public final int selX1, selY1, selX2, selY2;
    public final int columns, rows, presentedTopRow;
    public final boolean mouseTrackingActive;
    public final String rawFallbackText;
    @Nullable private final CapturedFrameRow[] visibleRows;

    public TerminalSelectionSnapshot(Action action, TerminalSession session, TerminalRendererState state,
                                     int presentedTopRow, boolean mouseTrackingActive,
                                     int selX1, int selY1, int selX2, int selY2) {
        this(action, session, state,
            session != null && session.getEmulator() != null ? session.getEmulator().getScreen() : null,
            presentedTopRow, mouseTrackingActive, selX1, selY1, selX2, selY2);
    }

    TerminalSelectionSnapshot(Action action, TerminalSession session, TerminalRendererState state,
                              @Nullable TerminalBuffer liveScreen,
                              int presentedTopRow, boolean mouseTrackingActive,
                              int selX1, int selY1, int selX2, int selY2) {
        this.action = action;
        this.session = session;
        this.selX1 = selX1;
        this.selY1 = selY1;
        this.selX2 = selX2;
        this.selY2 = selY2;
        this.presentedTopRow = presentedTopRow;
        this.mouseTrackingActive = mouseTrackingActive;
        columns = state.getColumns();
        rows = state.getRows();
        TerminalBuffer screen = state.getScreen();
        rawFallbackText = extractSelectedText(screen, liveScreen, selX1, selY1, selX2, selY2);
        if (mouseTrackingActive && presentedTopRow == 0 && selY1 >= 0 && selY2 < rows) {
            visibleRows = new CapturedFrameRow[rows];
            for (int y = 0; y < rows; y++) {
                TerminalRow row = screen.getRowIfAllocated(screen.externalToInternalRow(y));
                visibleRows[y] = new CapturedFrameRow(row, columns);
            }
        } else {
            visibleRows = null;
        }
    }

    /**
     * Read selected text using presented snapshot rows for non-negative screen rows, while falling
     * back to the live screen buffer for scrollback rows ({@code selY < 0}) omitted from a DEC 2026
     * synchronized-output snapshot.
     */
    static String extractSelectedText(TerminalBuffer presentedScreen, @Nullable TerminalBuffer liveScreen,
                                      int selX1, int selY1, int selX2, int selY2) {
        if (selY1 >= 0 || liveScreen == null || liveScreen == presentedScreen ||
            presentedScreen.getActiveTranscriptRows() > 0 || liveScreen.getActiveTranscriptRows() == 0) {
            return presentedScreen.getSelectedText(selX1, selY1, selX2, selY2);
        }
        if (selY2 < 0) {
            return liveScreen.getSelectedText(selX1, selY1, selX2, selY2);
        }
        String scrollback = liveScreen.getSelectedText(selX1, selY1, Integer.MAX_VALUE, -1);
        String visible = presentedScreen.getSelectedText(0, 0, selX2, selY2);
        return liveScreen.getLineWrap(-1) ? scrollback + visible : scrollback + '\n' + visible;
    }

    public boolean hasVisibleRows() {
        return visibleRows != null;
    }

    public CapturedFrameRow visibleRow(int y) {
        if (visibleRows == null) throw new IllegalStateException("No visible frame captured");
        return visibleRows[y];
    }

    /** Only text and cell offsets escape the borrowed frame. No styles, images or live rows. */
    public static final class CapturedFrameRow {
        private final char[] text;
        private final int spaceUsed;
        @Nullable private final int[] colToChar;
        private final int columns;

        private CapturedFrameRow(@Nullable TerminalRow row, int columns) {
            this.columns = columns;
            spaceUsed = row == null ? columns : row.getSpaceUsed();
            text = row == null ? new char[columns] : Arrays.copyOf(row.mText, spaceUsed);
            if (row == null) Arrays.fill(text, ' ');
            if (row != null && row.hasNonSimpleChars()) {
                colToChar = new int[columns];
                for (int c = 0; c < columns; c++) colToChar[c] = row.findStartOfColumn(c);
            } else {
                colToChar = null;
            }
        }

        private int start(int column) {
            if (column == columns) return spaceUsed;
            return colToChar == null ? column : colToChar[column];
        }

        public boolean isWideTrail(int column) {
            return column > 0 && column < columns && start(column) == start(column - 1);
        }

        /** A single BMP glyph, or zero for a wide, supplementary or combining cell. */
        public char singleCharAt(int column) {
            if (isWideTrail(column)) return 0;
            int from = start(column);
            return start(column + 1) == from + 1 ? text[from] : 0;
        }

        public void appendTo(StringBuilder out, int fromColumn, int toColumn) {
            int from = start(fromColumn);
            out.append(text, from, start(toColumn) - from);
        }
    }
}
