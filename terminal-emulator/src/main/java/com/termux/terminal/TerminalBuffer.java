package com.termux.terminal;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import android.graphics.Bitmap;
import android.graphics.Rect;

import android.os.SystemClock;

/**
 * A circular buffer of {@link TerminalRow}:s which keeps notes about what is visible on a logical screen and the scroll
 * history.
 * <p>
 * See {@link #externalToInternalRow(int)} for how to map from logical screen rows to array indices.
 */
public final class TerminalBuffer {

    public static final String LOG_TAG = "TerminalBuffer";



    private TerminalSessionClient mClient;

    TerminalRow[] mLines;
    /** The length of {@link #mLines}. */
    int mTotalRows;
    /** The number of rows and columns visible on the screen. */
    int mScreenRows, mColumns;
    /** The number of rows kept in history. */
    private int mActiveTranscriptRows = 0;
    /** The index in the circular buffer where the visible screen starts. */
    private int mScreenFirstRow = 0;


    /**
     * The {@link TerminalSixel} if a sixel command is being processed, from which the final
     * {@link TerminalBitmap} is created.
     */
    private TerminalSixel mTerminalSixel;

    /**
     * The image placement currently being written, or {@code null} when writing happens outside one.
     * Its margins and its scroll operation belong to the same placement, so they cannot get out of
     * step the way separate fields can.
     */
    private static final class ImagePlacement {
        final int rightMargin, bottomMargin;
        final Runnable scroll;

        ImagePlacement(int rightMargin, int bottomMargin, Runnable scroll) {
            this.rightMargin = rightMargin;
            this.bottomMargin = bottomMargin;
            this.scroll = scroll;
        }
    }
    private ImagePlacement mImagePlacement;


    /** The map for bitmap number to the {@link TerminalBitmap} loaded in the terminal. */
    private final HashMap<Integer, TerminalBitmap> mTerminalBitmaps;

    // Protocol IDs are unsigned32, independent of TextStyle's unsigned16 bitmap slots.
    // Only live buffers own reusable sources; completed frames retain visible TerminalBitmaps.
    private final HashMap<Long, Bitmap> mKittyImages = new HashMap<>();
    private final HashMap<Integer, KittyPlacement> mKittyPlacements = new HashMap<>();

    private static final class KittyPlacement {
        final long imageId, placementId;
        KittyPlacement(long imageId, long placementId) {
            this.imageId = imageId;
            this.placementId = imageId == 0 ? 0 : placementId;
        }
    }

    /** The time since last garbage collection for all the {@link TerminalBitmap} that are loaded in the terminal. */
    private long mTerminalBitmapsLastGC;

    /**
     * The bitmap number start for {@link #mTerminalBitmaps} keys.
     *
     * The bitmap number and coordinates are encoded in the `long` {@link TerminalRow#mStyle} for
     * the `TerminalRow` character of a column by
     * {@link TerminalBitmap#buildOrThrow(TerminalBuffer, int, Bitmap, int, int, int, int)} by
     * getting encoded value from {@link TextStyle#encodeTerminalBitmap(int, int, int)}.
     * The `TerminalRenderer.render()` then checks during rendering terminal output whether a
     * character at a row/coloumn index is a bitmap instead of text by calling
     * `TextStyle.isTerminalBitmap()`.
     */
    public static final int TERMINAL_BITMAP__NUM_START = 0;

    /**
     * The bitmap number end for {@link #mTerminalBitmaps} keys.
     */
    public static final int TERMINAL_BITMAP__NUM_END = 65536;




    public TerminalBuffer(int columns, int totalRows, int screenRows) {
        this(null, columns, totalRows, screenRows);
    }

    /**
     * Create a transcript screen.
     *
     * @param client    the {@link TerminalSessionClient}.
     * @param columns    the width of the screen in characters.
     * @param totalRows  the height of the entire text area, in rows of text.
     * @param screenRows the height of just the screen, not including the transcript that holds lines that have scrolled off
     *                   the top of the screen.
     */
    public TerminalBuffer(TerminalSessionClient client, int columns, int totalRows, int screenRows) {
        this(client, columns, totalRows, screenRows, true);
    }

    private TerminalBuffer(TerminalSessionClient client, int columns, int totalRows, int screenRows,
                           boolean initializeVisibleRows) {
        mClient = client;
        mColumns = columns;
        mTotalRows = Math.max(totalRows, screenRows);
        mScreenRows = screenRows;
        mLines = new TerminalRow[mTotalRows];
        mTerminalBitmaps = new HashMap<>();
        mTerminalBitmapsLastGC = SystemClock.uptimeMillis();
        if (initializeVisibleRows)
            blockSet(0, 0, columns, screenRows, ' ', TextStyle.NORMAL);
    }

    /**
     * Share visible rows and retain only their completed, immutable images. Bitmap pixels are
     * published once, never modified or recycled, so live-buffer eviction cannot alter this frame.
     * Transcript rows and parser-in-progress images are deliberately not retained.
     */
    TerminalBuffer snapshotVisibleScreen() {
        TerminalBuffer snapshot = new TerminalBuffer(mClient, mColumns, mScreenRows, mScreenRows, false);
        for (int row = 0; row < mScreenRows; row++) {
            TerminalRow source = mLines[externalToInternalRow(row)];
            if (source == null) continue;
            source.mShared = true;
            snapshot.mLines[row] = source;
            if (mTerminalBitmaps.isEmpty() || !source.mHasTerminalBitmap) continue;
            for (int col = 0; col < mColumns; col++) {
                long style = source.getStyle(col);
                if (!TextStyle.isTerminalBitmap(style)) continue;
                TerminalBitmap bitmap = getTerminalBitmap(style);
                if (bitmap != null)
                    snapshot.mTerminalBitmaps.put(TextStyle.getTerminalBitmapNum(style), bitmap);
            }
        }
        return snapshot;
    }

    public TerminalSessionClient getClient() {
        return mClient;
    }


    public String getTranscriptText() {
        return getSelectedText(0, -getActiveTranscriptRows(), mColumns, mScreenRows).trim();
    }

    public String getTranscriptTextWithoutJoinedLines() {
        return getSelectedText(0, -getActiveTranscriptRows(), mColumns, mScreenRows, false).trim();
    }

    public String getTranscriptTextWithFullLinesJoined() {
        return getSelectedText(0, -getActiveTranscriptRows(), mColumns, mScreenRows, true, true).trim();
    }

    public String getSelectedText(int selX1, int selY1, int selX2, int selY2) {
        return getSelectedText(selX1, selY1, selX2, selY2, true);
    }

    public String getSelectedText(int selX1, int selY1, int selX2, int selY2, boolean joinBackLines) {
        return getSelectedText(selX1, selY1, selX2, selY2, joinBackLines, false);
    }

    public String getSelectedText(int selX1, int selY1, int selX2, int selY2, boolean joinBackLines, boolean joinFullLines) {
        final StringBuilder builder = new StringBuilder();
        final int columns = mColumns;

        selX1 = Math.max(0, Math.min(columns, selX1));
        selX2 = Math.max(0, Math.min(columns - 1, selX2));
        if (selY1 < -getActiveTranscriptRows()) selY1 = -getActiveTranscriptRows();
        if (selY2 >= mScreenRows) selY2 = mScreenRows - 1;

        for (int row = selY1; row <= selY2; row++) {
            int x1 = (row == selY1) ? selX1 : 0;
            int x2;
            if (row == selY2) {
                x2 = selX2 + 1;
                if (x2 > columns) x2 = columns;
            } else {
                x2 = columns;
            }
            TerminalRow lineObject = mLines[externalToInternalRow(row)];
            if (lineObject == null) {
                if (row < selY2 && row < mScreenRows - 1) builder.append('\n');
                continue;
            }
            int x1Index = lineObject.findStartOfColumn(x1);
            int x2Index = (x2 < mColumns) ? lineObject.findStartOfColumn(x2) : lineObject.getSpaceUsed();
            if (x2 > x1 && x2 < columns && lineObject.isWideTrail(x2)) {
                // Selection ends on the base column of a wide character; include the whole glyph.
                x2Index = lineObject.findStartOfColumn(x2 + 1);
            }
            char[] line = lineObject.mText;
            int lastPrintingCharIndex = -1;
            int i;
            boolean rowLineWrap = getLineWrap(row);
            if (rowLineWrap && x2 == columns) {
                // If the line was wrapped, we shouldn't lose trailing space:
                lastPrintingCharIndex = x2Index - 1;
            } else {
                for (i = x1Index; i < x2Index; ++i) {
                    char c = line[i];
                    if (c != ' ') lastPrintingCharIndex = i;
                }
            }

            int len = lastPrintingCharIndex - x1Index + 1;
            if (lastPrintingCharIndex != -1 && len > 0)
                builder.append(line, x1Index, len);

            boolean lineFillsWidth = lastPrintingCharIndex == x2Index - 1;
            if ((!joinBackLines || !rowLineWrap) && (!joinFullLines || !lineFillsWidth)
                && row < selY2 && row < mScreenRows - 1) builder.append('\n');
        }
        return builder.toString();
    }

    public String getWordAtLocation(int x, int y) {
        if (x < 0 || x >= mColumns || y < -mActiveTranscriptRows || y >= mScreenRows) return "";
        TerminalRow line = mLines[externalToInternalRow(y)];
        if (line == null || line.isSpace(x)) return "";

        // Walk cells to the start, then append contiguous UTF-16 spans in reading order.
        // Wide trails share the base offset; a combining suffix stays with its base cell.
        // As with joinFullLines, a word reaching the right edge can continue even without DECAWM.
        while (true) {
            while (x > 0 && !line.isSpace(x - 1)) x--;
            if (x != 0 || y == -mActiveTranscriptRows) break;
            TerminalRow previous = mLines[externalToInternalRow(y - 1)];
            if (previous == null || previous.isSpace(mColumns - 1)) break;
            line = previous;
            x = mColumns - 1;
            y--;
        }
        StringBuilder word = new StringBuilder();
        while (line != null) {
            int start = line.findStartOfColumn(x);
            while (x < mColumns && !line.isSpace(x)) x++;
            word.append(line.mText, start, line.findStartOfColumn(x) - start);
            if (x != mColumns || y == mScreenRows - 1) break;
            line = mLines[externalToInternalRow(++y)];
            x = 0;
        }
        return word.toString();
    }

    public int getActiveTranscriptRows() {
        return mActiveTranscriptRows;
    }

    public int getActiveRows() {
        return mActiveTranscriptRows + mScreenRows;
    }

    /**
     * Convert a row value from the public external coordinate system to our internal private coordinate system.
     *
     * <pre>
     * - External coordinate system: -mActiveTranscriptRows to mScreenRows-1, with the screen being 0..mScreenRows-1.
     * - Internal coordinate system: the mScreenRows lines starting at mScreenFirstRow comprise the screen, while the
     *   mActiveTranscriptRows lines ending at mScreenFirstRow-1 form the transcript (as a circular buffer).
     *
     * External ↔ Internal:
     *
     * [ ...                            ]     [ ...                                     ]
     * [ -mActiveTranscriptRows         ]     [ mScreenFirstRow - mActiveTranscriptRows ]
     * [ ...                            ]     [ ...                                     ]
     * [ 0 (visible screen starts here) ]  ↔  [ mScreenFirstRow                         ]
     * [ ...                            ]     [ ...                                     ]
     * [ mScreenRows-1                  ]     [ mScreenFirstRow + mScreenRows-1         ]
     * </pre>
     *
     * @param externalRow a row in the external coordinate system.
     * @return The row corresponding to the input argument in the private coordinate system.
     */
    public int externalToInternalRow(int externalRow) {
        if (externalRow < -mActiveTranscriptRows || externalRow > mScreenRows)
            throw new IllegalArgumentException("extRow=" + externalRow + ", mScreenRows=" + mScreenRows + ", mActiveTranscriptRows=" + mActiveTranscriptRows);
        final int internalRow = mScreenFirstRow + externalRow;
        if (internalRow < 0) return internalRow + mTotalRows;
        return internalRow >= mTotalRows ? internalRow - mTotalRows : internalRow;
    }

    public void setLineWrap(int row) {
        ensureRowWritable(externalToInternalRow(row)).setLineWrap(true);
    }

    public boolean getLineWrap(int row) {
        TerminalRow line = mLines[externalToInternalRow(row)];
        return line != null && line.mLineWrap;
    }

    public void clearLineWrap(int row) {
        ensureRowWritable(externalToInternalRow(row)).setLineWrap(false);
    }

    /**
     * Resize the screen, reflowing the active transcript when the column count changes.
     *
     * @param newColumns The number of columns the screen should have.
     * @param newRows    The number of rows the screen should have.
     * @param cursor     An int[2] containing the (column, row) cursor location.
     */
    public void resize(int newColumns, int newRows, int newTotalRows, int[] cursor, long currentStyle, boolean altScreen) {
        newTotalRows = Math.max(newTotalRows, newRows);
        if (newColumns != mColumns) discardTerminalBitmapPlacements();
        if (newColumns == mColumns) {
            // Fast resize where just the rows changed.
            int shiftDownOfTopRow = mScreenRows - newRows;
            if (shiftDownOfTopRow > 0 && shiftDownOfTopRow < mScreenRows) {
                // Shrinking. Check if we can skip blank rows at bottom below cursor.
                for (int i = mScreenRows - 1; i > 0; i--) {
                    if (cursor[1] >= i) break;
                    int r = externalToInternalRow(i);
                    if (mLines[r] != null && !mLines[r].isBlank()) break;
                    if (--shiftDownOfTopRow == 0) break;
                }
            } else if (shiftDownOfTopRow < 0) {
                // Negative shift down = expanding. Only move screen up if there is transcript to show:
                shiftDownOfTopRow = Math.max(shiftDownOfTopRow, -mActiveTranscriptRows);
            }
            int history = altScreen ? 0 : Math.min(newTotalRows - newRows, mActiveTranscriptRows + shiftDownOfTopRow);
            int keptRows = Math.min(newRows, mScreenRows - shiftDownOfTopRow);
            if (newTotalRows != mTotalRows) {
                // Resolve every retained row against the OLD ring, including wrapped image cells.
                TerminalRow[] lines = new TerminalRow[newTotalRows];
                for (int row = -history; row < keptRows; row++)
                    lines[history + row] = mLines[externalToInternalRow(row + shiftDownOfTopRow)];
                mLines = lines;
                mScreenFirstRow = history;
                mTotalRows = newTotalRows;
            } else {
                mScreenFirstRow = externalToInternalRow(shiftDownOfTopRow);
            }
            mActiveTranscriptRows = history;
            cursor[1] -= shiftDownOfTopRow;
            mScreenRows = newRows;
            for (int row = keptRows; row < newRows; row++)
                ensureRowWritable(externalToInternalRow(row)).clear(currentStyle);
        } else {
            // Copy away old state and update new:
            TerminalRow[] oldLines = mLines;
            mLines = new TerminalRow[newTotalRows];
            for (int i = 0; i < newRows; i++)
                mLines[i] = new TerminalRow(newColumns, currentStyle);

            final int oldActiveTranscriptRows = mActiveTranscriptRows;
            final int oldScreenFirstRow = mScreenFirstRow;
            final int oldScreenRows = mScreenRows;
            final int oldColumns = mColumns;
            final int oldTotalRows = mTotalRows;
            mTotalRows = newTotalRows;
            mScreenRows = newRows;
            mActiveTranscriptRows = mScreenFirstRow = 0;
            mColumns = newColumns;

            int newCursorRow = -1;
            int newCursorColumn = -1;
            int oldCursorRow = cursor[1];
            int oldCursorColumn = cursor[0];
            boolean newCursorPlaced = false;

            int currentOutputExternalRow = 0;
            int currentOutputExternalColumn = 0;

            // Reflow whole spans between wrap points, never splitting a wide glyph.
            // Blank lines should be skipped only if at end of transcript (just as is done in the "fast" resize), so we
            // keep track how many blank lines we have skipped if we later on find a non-blank line.
            int skippedBlankLines = 0;
            for (int externalOldRow = -oldActiveTranscriptRows; externalOldRow < oldScreenRows; externalOldRow++) {
                // Do what externalToInternalRow() does but for the old state:
                int internalOldRow = oldScreenFirstRow + externalOldRow;
                internalOldRow = (internalOldRow < 0) ? (oldTotalRows + internalOldRow) : (internalOldRow % oldTotalRows);

                TerminalRow oldLine = oldLines[internalOldRow];
                boolean cursorAtThisRow = externalOldRow == oldCursorRow;
                boolean oldLineWrap = oldLine != null && oldLine.mLineWrap;
                int contentEnd = oldLine == null ? 0 : oldLineWrap ? oldColumns : oldLine.getContentEnd();
                if ((oldLine == null || contentEnd == 0) && !cursorAtThisRow) {
                    skippedBlankLines++;
                    continue;
                }
                if (skippedBlankLines > 0) {
                    // After skipping some blank lines we encounter a non-blank line. Insert the skipped blank lines.
                    for (int i = 0; i < skippedBlankLines; i++) {
                        if (currentOutputExternalRow == mScreenRows - 1) {
                            if (newCursorPlaced) newCursorRow--;
                            scrollDownOneLine(0, mScreenRows, currentStyle);
                        } else {
                            currentOutputExternalRow++;
                        }
                        currentOutputExternalColumn = 0;
                    }
                    skippedBlankLines = 0;
                }

                for (int start = 0; start < contentEnd; ) {
                    int end = Math.min(contentEnd, start + mColumns - currentOutputExternalColumn);
                    if (oldLine.isWideTrail(end)) end--;
                    if (end == start) {
                        if (currentOutputExternalColumn == 0) {
                            TerminalRow output = ensureRowWritable(externalToInternalRow(currentOutputExternalRow));
                            output.setChar(0, TerminalEmulator.UNICODE_REPLACEMENT_CHAR,
                                oldLine.getStyle(start), oldLine.getHyperlink(start));
                            int next = Math.min(contentEnd, start + 2);
                            if (cursorAtThisRow && start <= oldCursorColumn && oldCursorColumn < next) {
                                newCursorColumn = 0;
                                newCursorRow = currentOutputExternalRow;
                                newCursorPlaced = true;
                            }
                            currentOutputExternalColumn = 1;
                            start = next;
                            continue;
                        }
                        setLineWrap(currentOutputExternalRow);
                        if (currentOutputExternalRow == mScreenRows - 1) {
                            if (newCursorPlaced) newCursorRow--;
                            scrollDownOneLine(0, mScreenRows, currentStyle);
                        } else {
                            currentOutputExternalRow++;
                        }
                        currentOutputExternalColumn = 0;
                        continue;
                    }
                    TerminalRow output = ensureRowWritable(externalToInternalRow(currentOutputExternalRow));
                    output.copyForReflow(oldLine, start, end, currentOutputExternalColumn);
                    if (cursorAtThisRow && start <= oldCursorColumn && oldCursorColumn < end) {
                        newCursorColumn = currentOutputExternalColumn + oldCursorColumn - start;
                        newCursorRow = currentOutputExternalRow;
                        newCursorPlaced = true;
                    }
                    currentOutputExternalColumn += end - start;
                    start = end;
                }
                if (cursorAtThisRow && !newCursorPlaced && oldCursorColumn >= 0) {
                    if (currentOutputExternalColumn == mColumns && !oldLineWrap
                        && oldCursorColumn == contentEnd && oldCursorColumn < oldColumns) {
                        // Immediate insertion point after a full row wraps to col 0 on the next row.
                        setLineWrap(currentOutputExternalRow);
                        if (currentOutputExternalRow == mScreenRows - 1) {
                            scrollDownOneLine(0, mScreenRows, currentStyle);
                        } else {
                            currentOutputExternalRow++;
                        }
                        currentOutputExternalColumn = 0;
                        newCursorColumn = 0;
                        newCursorRow = currentOutputExternalRow;
                        newCursorPlaced = true;
                    } else {
                        // Cap unstyled cursor padding to the current output row without wrapping or evicting rows.
                        int paddingOffset = Math.max(0, oldCursorColumn - contentEnd);
                        newCursorColumn = Math.min(mColumns - 1, currentOutputExternalColumn + paddingOffset);
                        newCursorRow = currentOutputExternalRow;
                        newCursorPlaced = true;
                    }
                }
                // Old row has been copied. Check if we need to insert newline if old line was not wrapping:
                if (externalOldRow != (oldScreenRows - 1) && !oldLineWrap) {
                    if (currentOutputExternalRow == mScreenRows - 1) {
                        // Don't evict the cursor just to expose trailing blank rows. Defer this
                        // newline until there is another non-blank row to put below it.
                        if (newCursorRow == 0) {
                            skippedBlankLines++;
                            continue;
                        }
                        if (newCursorPlaced) newCursorRow--;
                        scrollDownOneLine(0, mScreenRows, currentStyle);
                    } else {
                        currentOutputExternalRow++;
                    }
                    currentOutputExternalColumn = 0;
                }
            }

            cursor[0] = newCursorColumn;
            cursor[1] = newCursorRow;
        }

        // Handle cursor scrolling off screen by clamping each axis independently:
        if (cursor[0] < 0) cursor[0] = 0;
        else if (cursor[0] >= mColumns) cursor[0] = mColumns - 1;
        if (cursor[1] < 0) cursor[1] = 0;
        else if (cursor[1] >= mScreenRows) cursor[1] = mScreenRows - 1;
    }

    /**
     * Block copy lines and associated metadata from one location to another in the circular buffer, taking wraparound
     * into account.
     *
     * @param srcInternal The first line to be copied.
     * @param len         The number of lines to be copied.
     */
    private void blockCopyLinesDown(int srcInternal, int len) {
        if (len == 0) return;
        int totalRows = mTotalRows;

        int start = len - 1;
        int overwriteIndex = srcInternal + start + 1;
        if (overwriteIndex >= totalRows) overwriteIndex -= totalRows;
        // Save away line to be overwritten:
        TerminalRow lineToBeOverWritten = mLines[overwriteIndex];
        // Do the copy from bottom to top.
        int dst = overwriteIndex;
        for (int i = start; i >= 0; --i) {
            int src = dst == 0 ? totalRows - 1 : dst - 1;
            mLines[dst] = mLines[src];
            dst = src;
        }
        // Put back overwritten line, now above the block:
        mLines[dst] = lineToBeOverWritten;
    }

    /**
     * Scroll the screen down one line. To scroll the whole screen of a 24 line screen, the arguments would be (0, 24).
     *
     * @param topMargin    First line that is scrolled.
     * @param bottomMargin One line after the last line that is scrolled.
     * @param style        the style for the newly exposed line.
     */
    public void scrollDownOneLine(int topMargin, int bottomMargin, long style) {
        if (topMargin > bottomMargin - 1 || topMargin < 0 || bottomMargin > mScreenRows)
            throw new IllegalArgumentException("topMargin=" + topMargin + ", bottomMargin=" + bottomMargin + ", mScreenRows=" + mScreenRows);

        // Copy the fixed topMargin lines one line down so that they remain on screen in same position:
        blockCopyLinesDown(mScreenFirstRow, topMargin);
        // Copy the fixed mScreenRows-bottomMargin lines one line down so that they remain on screen in same
        // position:
        blockCopyLinesDown(externalToInternalRow(bottomMargin), mScreenRows - bottomMargin);

        // Update the screen location in the ring buffer:
        mScreenFirstRow = (mScreenFirstRow + 1) % mTotalRows;
        // Note that the history has grown if not already full:
        if (mActiveTranscriptRows < mTotalRows - mScreenRows) mActiveTranscriptRows++;

        // Blank the newly revealed line above the bottom margin:
        int blankRow = externalToInternalRow(bottomMargin - 1);
        if (mLines[blankRow] == null) {
            mLines[blankRow] = new TerminalRow(mColumns, style);
        } else {
            boolean hadBitmap = mLines[blankRow].mHasTerminalBitmap;
            ensureRowWritable(blankRow).clear(style);
            // Scan actual remaining references, not adjacent rows of the circular buffer.
            if (hadBitmap) doTerminalBitmapsGC(30000);
        }
    }

    /**
     * Block copy characters from one position in the screen to another. The two positions can overlap. All characters
     * of the source and destination must be within the bounds of the screen, or else an InvalidParameterException will
     * be thrown.
     *
     * @param sx source X coordinate
     * @param sy source Y coordinate
     * @param w  width
     * @param h  height
     * @param dx destination X coordinate
     * @param dy destination Y coordinate
     */
    public void blockCopy(int sx, int sy, int w, int h, int dx, int dy) {
        if (w == 0) return;
        if (sx < 0 || sx + w > mColumns || sy < 0 || sy + h > mScreenRows || dx < 0 || dx + w > mColumns || dy < 0 || dy + h > mScreenRows)
            throw new IllegalArgumentException();
        boolean copyingUp = sy > dy;
        for (int y = 0; y < h; y++) {
            int y2 = copyingUp ? y : (h - (y + 1));
            TerminalRow sourceRow = allocateFullLineIfNecessary(externalToInternalRow(sy + y2));
            ensureRowWritable(externalToInternalRow(dy + y2)).copyInterval(sourceRow, sx, sx + w, dx);
        }
    }

    /**
     * Block set characters. All characters must be within the bounds of the screen, or else and
     * InvalidParemeterException will be thrown. Typically this is called with a "val" argument of 32 to clear a block
     * of characters.
     */
    public void blockSet(int sx, int sy, int w, int h, int val, long style) {
        if (sx < 0 || sx + w > mColumns || sy < 0 || sy + h > mScreenRows) {
            throw new IllegalArgumentException(
                "Illegal arguments! blockSet(" + sx + ", " + sy + ", " + w + ", " + h + ", " + val + ", " + mColumns + ", " + mScreenRows + ")");
        }
        for (int y = 0; y < h; y++) {
            int row = externalToInternalRow(sy + y);
            if (mLines[row] == null && w == mColumns && val == ' ') {
                mLines[row] = new TerminalRow(mColumns, style);
            } else if (w > 0) {
                ensureRowWritable(row).fill(sx, sx + w, val, style);
            }
        }
        if (sx == 0 && sy == 0 && w == mColumns && h == mScreenRows && !mTerminalBitmaps.isEmpty())
            doTerminalBitmapsGC(0);
    }

    public TerminalRow getRowIfAllocated(int internalRow) {
        return mLines[internalRow];
    }

    /** All writes to a published row go through this barrier, including wrap and style changes. */
    TerminalRow ensureRowWritable(int internalRow) {
        TerminalRow row = allocateFullLineIfNecessary(internalRow);
        if (row.mShared) mLines[internalRow] = row = new TerminalRow(row);
        return row;
    }

    public TerminalRow allocateFullLineIfNecessary(int row) {
        return (mLines[row] == null) ? (mLines[row] = new TerminalRow(mColumns, 0)) : mLines[row];
    }

    public void setChar(int column, int row, int codePoint, long style) {
        setChar(column, row, codePoint, style, 0);
    }

    /** as {@link #setChar(int, int, int, long)}, printed under the OSC 8 hyperlink {@code link} (0 for none). */
    public void setChar(int column, int row, int codePoint, long style, int link) {
        setChar(column, row, codePoint, style, link, true);
    }

    public void setChar(int column, int row, int codePoint, long style, int link, boolean allowVariationWidening) {
        setChar(column, row, codePoint, style, link, allowVariationWidening, WcWidth.width(codePoint));
    }

    void setChar(int column, int row, int codePoint, long style, int link, boolean allowVariationWidening, int width) {
        if (row  < 0 || row >= mScreenRows || column < 0 || column >= mColumns)
            throw new IllegalArgumentException("TerminalBuffer.setChar(): row=" + row + ", column=" + column + ", mScreenRows=" + mScreenRows + ", mColumns=" + mColumns);
        row = externalToInternalRow(row);
        ensureRowWritable(row).setChar(column, codePoint, style, link, allowVariationWidening, width);
    }

    boolean canWidenEmojiVariationBase(int column, int row, int expectedBaseCodePoint) {
        if (row < 0 || row >= mScreenRows || column < 0 || column >= mColumns - 1) return false;
        TerminalRow line = mLines[externalToInternalRow(row)];
        return line != null && line.hasWidenableEmojiVariationBaseAt(column, expectedBaseCodePoint);
    }

    public long getStyleAt(int externalRow, int column) {
        return allocateFullLineIfNecessary(externalToInternalRow(externalRow)).getStyle(column);
    }

    /** Support for http://vt100.net/docs/vt510-rm/DECCARA and http://vt100.net/docs/vt510-rm/DECCARA */
    public void setOrClearEffect(int bits, boolean setOrClear, boolean reverse, boolean rectangular, int leftMargin, int rightMargin, int top, int left,
                                 int bottom, int right) {
        for (int y = top; y < bottom; y++) {
            TerminalRow line = ensureRowWritable(externalToInternalRow(y));
            int startOfLine = (rectangular || y == top) ? left : leftMargin;
            int endOfLine = (rectangular || y + 1 == bottom) ? right : rightMargin;
            for (int x = startOfLine; x < endOfLine; x++) {
                long currentStyle = line.getStyle(x);
                if (TextStyle.isTerminalBitmap(currentStyle)) continue;
                int foreColor = TextStyle.decodeForeColor(currentStyle);
                int backColor = TextStyle.decodeBackColor(currentStyle);
                int effect = TextStyle.decodeEffect(currentStyle);
                if (reverse) {
                    // Clear out the bits to reverse and add them back in reversed:
                    effect = (effect & ~bits) | (bits & ~effect);
                } else if (setOrClear) {
                    effect |= bits;
                } else {
                    effect &= ~bits;
                }
                line.setStyle(x, TextStyle.encode(foreColor, backColor, effect));
            }
        }
    }

    public synchronized void clearTranscript() {
        if (mScreenFirstRow < mActiveTranscriptRows) {
            Arrays.fill(mLines, mTotalRows + mScreenFirstRow - mActiveTranscriptRows, mTotalRows, null);
            Arrays.fill(mLines, 0, mScreenFirstRow, null);
        } else {
            Arrays.fill(mLines, mScreenFirstRow - mActiveTranscriptRows, mScreenFirstRow, null);
        }
        mActiveTranscriptRows = 0;
        // Visible images still belong to the screen when only history is cleared.
        doTerminalBitmapsGC(0);
    }



    /**
     * Borrows the image placement for {@code style}, or returns {@code null}.
     * The lookup lock does not transfer ownership or freeze the buffer. Published image pixels
     * may be shared with completed frames and must not be mutated or recycled by callers.
     */
    public synchronized TerminalBitmap getTerminalBitmap(long style) {
        int bitmapNum = TextStyle.getTerminalBitmapNum(style);
        return bitmapNum >= TERMINAL_BITMAP__NUM_START ? mTerminalBitmaps.get(bitmapNum): null;
    }

    /** Package-private for tests. */
    void putTerminalBitmapForTest(int bitmapNum, TerminalBitmap bitmap) {
        mTerminalBitmaps.put(bitmapNum, bitmap);
    }

    public synchronized void clearTerminalBitmaps() {
        discardTerminalBitmapPlacements();
    }

    /** Invalidate geometry-bound placements without turning image slices into reflowed text. */
    public synchronized void discardTerminalBitmapPlacements() {
        for (int i = 0; i < mLines.length; i++) {
            if (mLines[i] == null || !mLines[i].mHasTerminalBitmap) continue;
            TerminalRow row = ensureRowWritable(i);
            for (int col = 0; col < mColumns; col++) {
                if (TextStyle.isTerminalBitmap(row.getStyle(col))) row.setChar(col, ' ', TextStyle.NORMAL);
            }
            row.setHasTerminalBitmap(false);
        }
        mTerminalBitmaps.clear();
        mKittyPlacements.clear();
        mTerminalSixel = null;
    }

    /**
     * Borrows published pixels for {@code style}, or returns {@code null}.
     * Callers must not mutate or recycle them, even after the live placement is removed.
     * Copy only when writable pixels are needed; ordinary drawing uses the shared bitmap.
     */
    public synchronized Bitmap getSixelBitmap(long style) {
        TerminalBitmap terminalBitmap = getTerminalBitmap(style);
        return terminalBitmap != null ? terminalBitmap.mBitmap : null;
    }


    public synchronized Rect getSixelRect(long style) {
        TerminalBitmap terminalBitmap = getTerminalBitmap(style);
        if (terminalBitmap == null) return null;
        Rect rect = new Rect();
        setSixelRect(style, terminalBitmap, 1, rect);
        return rect;
    }

    /** Source pixels for a contiguous run starting at {@code style} in the borrowed placement. */
    public static void setSixelRect(long style, TerminalBitmap terminalBitmap, int columns, Rect rect) {
        int x = TextStyle.getTerminalBitmapX(style);
        int y = TextStyle.getTerminalBitmapY(style);
        rect.set(
            x * terminalBitmap.mCellWidth,
            y * terminalBitmap.mCellHeight,
            (x + columns) * terminalBitmap.mCellWidth,
            (y + 1) * terminalBitmap.mCellHeight);
    }


    public synchronized void sixelStart(int width, int height) {
        mTerminalSixel = TerminalSixel.build(getClient(), width, height);
    }

    public synchronized int sixelEnd(int x, int y, int cellW, int cellH) {
        if (mTerminalSixel == null) return 0;
        doTerminalBitmapsGC(0);

        int bitmapNum = getFreeTerminalBitmapNum();
        if (bitmapNum < TERMINAL_BITMAP__NUM_START) {
            Logger.logError(mClient, LOG_TAG, "Cannot create more than " + TERMINAL_BITMAP__NUM_END + " bitmaps");
            return 0;
        }

        TerminalBitmap terminalBitmap = TerminalBitmap.build(this, bitmapNum, mTerminalSixel, x, y, cellW, cellH);
        mTerminalSixel = null;
        if (terminalBitmap == null || terminalBitmap.getBitmap() == null) {
            return 0;
        }
        mTerminalBitmaps.put(bitmapNum, terminalBitmap);
        return terminalBitmap.mScrollLines;
    }

    /** Clears the {@link #mTerminalSixel} by setting it to `null`. */
    public synchronized void sixelClear() {
        mTerminalSixel = null;
    }

    /**
     * Clears the {@link #mTerminalSixel} by setting it to `null` and logs error.
     * Call this on error if further sixel commands/data should be parsed to prevent them from
     * printing on terminal, but sixel rendering should be ignored.
     */
    public synchronized void sixelIgnore() {
        Logger.logError(mClient, LOG_TAG, "Ignoring sixel rendering");
        mTerminalSixel = null;
    }

    public synchronized boolean sixelReadData(int codePoint, int repeat) {
        //  If an error occurred during processing (like OOM), then remaining sixel command is
        //  completely read, but is ignored.
        if (mTerminalSixel != null) {
            if (!mTerminalSixel.readData(codePoint, repeat)) {
                sixelIgnore();
                return false;
            }
        }
        return true;
    }

    public synchronized boolean sixelResize(int sixelWidth, int sixelHeight) {
        //  If an error occurred during processing (like OOM), then remaining sixel command is
        //  completely read, but is ignored.
        if (mTerminalSixel != null) {
            if (!mTerminalSixel.resize(sixelWidth, sixelHeight)) {
                sixelIgnore();
                return false;
            }
        }
        return true;
    }

    public synchronized void sixelSetColor(int color) {
        if (mTerminalSixel != null)
            mTerminalSixel.setColor(color);
    }

    public synchronized void sixelSetRGBColor(int color, int r, int g, int b) {
        if (mTerminalSixel != null)
            mTerminalSixel.setRGBColor(color, r, g, b);
    }

    public synchronized void sixelSetHLSColor(int color, int h, int l, int s) {
        if (mTerminalSixel != null)
            mTerminalSixel.setHLSColor(color, h, l, s);
    }



    private synchronized int getFreeTerminalBitmapNum() {
        int bitmapNum = TERMINAL_BITMAP__NUM_START;
        while (mTerminalBitmaps.containsKey(bitmapNum)) {
            bitmapNum++;
            if (bitmapNum == TERMINAL_BITMAP__NUM_END) {
                return -1;
            }
        }
        return bitmapNum;
    }


    public synchronized int[] addTerminalBitmapForImage(byte[] image, int x, int y, int cellW, int cellH, int width, int height, boolean shouldPreserveAspectRatio) {
        doTerminalBitmapsGC(0);
        int bitmapNum = getFreeTerminalBitmapNum();
        if (bitmapNum < TERMINAL_BITMAP__NUM_START) {
            Logger.logError(mClient, LOG_TAG, "Cannot create more than " + TERMINAL_BITMAP__NUM_END + " bitmaps");
            return new int[] {0, 0};
        }

        TerminalBitmap terminalBitmap = TerminalBitmap.build(this, bitmapNum, image, x, y,
            cellW, cellH, width, height, shouldPreserveAspectRatio);
        if (terminalBitmap == null || terminalBitmap.getBitmap() == null) {
            return new int[] {0, 0};
        }
        mTerminalBitmaps.put(bitmapNum, terminalBitmap);
        return terminalBitmap.mCursorDelta;
    }


    /**
     * Borrows stored Kitty pixels, or returns {@code null}. Placements and completed frames may
     * retain the same bitmap. Callers must not mutate or recycle it when replacing or deleting an image.
     */
    synchronized Bitmap getKittyImage(long imageId) { return mKittyImages.get(imageId); }

    synchronized void storeKittyImage(long imageId, Bitmap source) {
        if (imageId == 0) return;
        mKittyImages.put(imageId, source);
        // A new successful transmission replaces ALL placements of that ID, not their pixels.
        deleteKittyPlacements(imageId, 0, false, false);
    }

    synchronized int[] addKittyImage(Bitmap source, KittyImage command, int x, int y,
                                    int cellWidth, int cellHeight) {
        Bitmap prepared = TerminalBitmap.prepareKitty(this, source, command, x, y, cellWidth, cellHeight);
        if (prepared == null) return null;
        doTerminalBitmapsGC(0);
        int slot = getFreeTerminalBitmapNum();
        if (slot < 0) return null;
        KittyPlacement placement = new KittyPlacement(command.imageId, command.placementId);
        TerminalBitmap bitmap = TerminalBitmap.buildOrThrow(this, slot, prepared, x, y, cellWidth, cellHeight);
        mTerminalBitmaps.put(slot, bitmap);
        if (placement.imageId != 0 && placement.placementId != 0)
            deleteKittyPlacements(placement.imageId, placement.placementId, false, false);
        mKittyPlacements.put(slot, placement);
        return new int[] {bitmap.getScrollLines(), (prepared.getWidth() + cellWidth - 1) / cellWidth};
    }

    /** Delete named placements, or whole placements intersecting the visible screen for d=a/A. */
    synchronized void deleteKittyPlacements(long imageId, long placementId, boolean visible, boolean free) {
        doTerminalBitmapsGC(0);
        Set<Integer> selected = new HashSet<>();
        Set<Long> sources = new HashSet<>();
        if (visible) {
            for (int row = 0; row < mScreenRows; row++) {
                for (int col = 0; col < mColumns; col++) {
                    long style = getStyleAt(row, col);
                    int slot = TextStyle.getTerminalBitmapNum(style);
                    if (TextStyle.isTerminalBitmap(style) && mKittyPlacements.containsKey(slot)) selected.add(slot);
                }
            }
        } else {
            for (Map.Entry<Integer, KittyPlacement> entry : mKittyPlacements.entrySet()) {
                KittyPlacement placement = entry.getValue();
                if (placement.imageId == imageId && (placementId == 0 || placement.placementId == placementId))
                    selected.add(entry.getKey());
            }
            sources.add(imageId); // Uppercase named delete also frees an upload with no placements.
        }
        for (int slot : selected) sources.add(mKittyPlacements.get(slot).imageId);
        eraseKittyPlacements(selected);
        if (free) {
            for (KittyPlacement placement : mKittyPlacements.values()) sources.remove(placement.imageId);
            for (long id : sources) mKittyImages.remove(id);
        }
    }

    private void eraseKittyPlacements(Set<Integer> selected) {
        if (!selected.isEmpty()) {
            for (int i = 0; i < mLines.length; i++) {
                if (mLines[i] == null || !mLines[i].mHasTerminalBitmap) continue;
                TerminalRow row = ensureRowWritable(i);
                boolean hasBitmap = false;
                for (int col = 0; col < mColumns; col++) {
                    long style = row.getStyle(col);
                    if (!TextStyle.isTerminalBitmap(style)) continue;
                    if (selected.contains(TextStyle.getTerminalBitmapNum(style))) row.setChar(col, ' ', TextStyle.NORMAL);
                    else hasBitmap = true;
                }
                row.setHasTerminalBitmap(hasBitmap);
            }
            for (int slot : selected) {
                mKittyPlacements.remove(slot);
                mTerminalBitmaps.remove(slot); // Never recycle: completed frames may own these pixels.
            }
        }
    }

    synchronized void resetKittyGraphics() {
        eraseKittyPlacements(new HashSet<>(mKittyPlacements.keySet()));
        mKittyImages.clear();
    }

    /** Set one synchronous placement's geometry and its emulator-owned scrolling operation. */
    public synchronized void beginImagePlacement(int right, int bottom, Runnable scroll) {
        mImagePlacement = new ImagePlacement(right, bottom, scroll);
    }

    public synchronized void endImagePlacement() {
        mImagePlacement = null;
    }

    public int getImageRightMargin() {
        ImagePlacement placement = mImagePlacement;
        return placement == null ? mColumns : placement.rightMargin;
    }

    public int getImageBottomMargin() {
        ImagePlacement placement = mImagePlacement;
        return placement == null ? mScreenRows : placement.bottomMargin;
    }

    public boolean canScrollImage() {
        ImagePlacement placement = mImagePlacement;
        return placement == null || placement.scroll != null;
    }

    public synchronized boolean scrollForImage() {
        ImagePlacement placement = mImagePlacement;
        if (placement != null) {
            if (placement.scroll == null) return false;
            placement.scroll.run();
        } else {
            scrollDownOneLine(0, mScreenRows, TextStyle.NORMAL);
        }
        return true;
    }

    public synchronized void doTerminalBitmapsGC(int timeDelta) {
        if (mTerminalBitmaps.isEmpty() || mTerminalBitmapsLastGC + timeDelta > SystemClock.uptimeMillis()) {
            return;
        }

        Set<Integer> bitmapsToKeep = new HashSet<>();

        for (int line = 0; line < mLines.length; line++) {
            if(mLines[line] != null && mLines[line].mHasTerminalBitmap) {
                for (int column = 0; column < mColumns; column++) {
                    long style = mLines[line].getStyle(column);
                    int bitmapNum = TextStyle.getTerminalBitmapNum(style);
                    if (bitmapNum >= TERMINAL_BITMAP__NUM_START) {
                        bitmapsToKeep.add(bitmapNum);
                    }
                }
            }
        }

        Set<Integer> bitmapNums = new HashSet<>(mTerminalBitmaps.keySet());
        for (Integer bitmapNum: bitmapNums) {
            if (!bitmapsToKeep.contains(bitmapNum)) {
                mTerminalBitmaps.remove(bitmapNum);
            }
        }

        mKittyPlacements.keySet().retainAll(mTerminalBitmaps.keySet());
        mTerminalBitmapsLastGC = SystemClock.uptimeMillis();
    }

}
