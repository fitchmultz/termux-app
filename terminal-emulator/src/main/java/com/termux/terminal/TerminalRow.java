package com.termux.terminal;

import java.util.Arrays;

/**
 * A row in a terminal, composed of a fixed number of cells.
 * <p>
 * The text in the row is stored in a char[] array, {@link #mText}, for quick access during rendering.
 */
public final class TerminalRow {

    private static final float SPARE_CAPACITY_FACTOR = 1.5f;

    /**
     * Max combining characters that can exist in a column, that are separate from the base character
     * itself. Any additional combining characters will be ignored and not added to the column.
     *
     * There does not seem to be limit in unicode standard for max number of combination characters
     * that can be combined but such characters are primarily under 10.
     *
     * "Section 3.6 Combination" of unicode standard contains combining characters info.
     * - https://www.unicode.org/versions/Unicode15.0.0/ch03.pdf
     * - https://en.wikipedia.org/wiki/Combining_character#Unicode_ranges
     * - https://stackoverflow.com/questions/71237212/what-is-the-maximum-number-of-unicode-combined-characters-that-may-be-needed-to
     *
     * UAX15-D3 Stream-Safe Text Format limits to max 30 combining characters.
     * > The value of 30 is chosen to be significantly beyond what is required for any linguistic or technical usage.
     * > While it would have been feasible to chose a smaller number, this value provides a very wide margin,
     * > yet is well within the buffer size limits of practical implementations.
     * - https://unicode.org/reports/tr15/#Stream_Safe_Text_Format
     * - https://stackoverflow.com/a/11983435/14686958
     *
     * We choose the value 15 because it should be enough for terminal based applications and keep
     * the memory usage low for a terminal row, won't affect performance or cause terminal to
     * lag or hang, and will keep malicious applications from causing harm. The value can be
     * increased if ever needed for legitimate applications.
     */
    private static final int MAX_COMBINING_CHARACTERS_PER_COLUMN = 15;

    /** The number of columns in this terminal row. */
    private final int mColumns;
    /** The text filling this terminal row. */
    public char[] mText;
    /** The number of java chars used in {@link #mText}. */
    private int mSpaceUsed;
    /** If this row has been line wrapped due to text output at the end of line. */
    boolean mLineWrap;
    /** The style bits of each cell in the row. See {@link TextStyle}. */
    final long[] mStyle;
    /** Only complex rows need an index. Both columns of a wide glyph point at its first char. */
    private int[] mColToChar;
    /** Count glyphs (not UTF-16 units) so removing the last complex glyph restores the fast path. */
    private int mComplexGlyphs;
    private long mVersion;
    boolean mShared;
    /** Conservative: the row may contain an image slice. */
    public boolean mHasTerminalBitmap;

    /** OSC 8 ids travel with the cells, including both halves of a wide character. */
    int[] mLinks;

    public TerminalRow(int columns, long style) {
        mColumns = columns;
        mText = new char[(int) (SPARE_CAPACITY_FACTOR * columns)];
        mStyle = new long[columns];
        clear(style);
    }

    /** Detach a live row from its completed frame before the first write. */
    TerminalRow(TerminalRow source) {
        mColumns = source.mColumns;
        mText = source.mText.clone();
        mSpaceUsed = source.mSpaceUsed;
        mLineWrap = source.mLineWrap;
        mHasTerminalBitmap = source.mHasTerminalBitmap;
        mStyle = source.mStyle.clone();
        mColToChar = source.mColToChar == null ? null : source.mColToChar.clone();
        mComplexGlyphs = source.mComplexGlyphs;
        mLinks = source.mLinks == null ? null : source.mLinks.clone();
        mVersion = source.mVersion;
    }

    public long getVersion() {
        return mVersion;
    }

    public boolean hasNonSimpleChars() {
        return mComplexGlyphs != 0;
    }

    public int getSpaceUsed() {
        return mSpaceUsed;
    }

    public int findStartOfColumn(int column) {
        return mColToChar == null ? column : mColToChar[column];
    }

    public boolean isSpace(int column) {
        int start = findStartOfColumn(column);
        return mText[start] == ' ' && findStartOfColumn(column + 1) == start + 1;
    }

    boolean isWideTrail(int column) {
        return mColToChar != null && column > 0 && mColToChar[column] == mColToChar[column - 1];
    }

    void setLineWrap(boolean wrap) {
        mLineWrap = wrap;
        mVersion++;
    }

    void setStyle(int column, long style) {
        mStyle[column] = style;
        mHasTerminalBitmap |= TextStyle.isTerminalBitmap(style);
        mVersion++;
    }

    void setHasTerminalBitmap(boolean hasBitmap) {
        mHasTerminalBitmap = hasBitmap;
        mVersion++;
    }

    public void clear(long style) {
        Arrays.fill(mText, 0, mColumns, ' ');
        Arrays.fill(mStyle, style);
        mSpaceUsed = mColumns;
        mLineWrap = false;
        mColToChar = null;
        mComplexGlyphs = 0;
        mLinks = null;
        mHasTerminalBitmap = TextStyle.isTerminalBitmap(style);
        mVersion++;
    }

    /** Count indexed glyphs in a range bounded by whole cells. No code point decoding. */
    private int complexGlyphs(int start, int end) {
        int count = 0;
        for (int col = start; col < end; col++) {
            int units = mColToChar[col + 1] - mColToChar[col];
            if (units != 1) count++;
            if (units == 0) col++; // Wide: skip the second cell, even if the glyph uses one char.
        }
        return count;
    }

    /**
     * Open a gap for a replacement spanning [start, end). Blank any severed halves outside
     * the interval. Only the suffix moves, once, even when both edges intersect wide glyphs.
     * The caller writes the new text and (for complex glyphs) its interior column offsets.
     */
    private int replaceRange(int start, int end, int units, int complex, long firstStyle, long lastStyle) {
        if (mColToChar == null) {
            if (complex == 0) return start;
            mColToChar = new int[mColumns + 1];
            for (int col = 0; col <= mColumns; col++) mColToChar[col] = col;
        }
        int left = isWideTrail(start) ? 1 : 0;
        int right = isWideTrail(end) ? 1 : 0;
        int from = start - left;
        int to = end + right;
        int offset = mColToChar[from] + left;
        int oldEnd = mColToChar[to];
        int newEnd = offset + units + right;
        int delta = newEnd - oldEnd;
        int removed = complexGlyphs(from, to);
        if (removed == 0 && complex == 0) return offset;
        mComplexGlyphs += complex - removed;

        if (delta != 0) {
            char[] old = mText;
            if (mSpaceUsed + delta > old.length) {
                mText = new char[Math.max(mSpaceUsed + delta, old.length + mColumns)];
                // Keep the base glyph as well: a combining mark appends to it.
                System.arraycopy(old, 0, mText, 0, oldEnd);
            }
            System.arraycopy(old, oldEnd, mText, newEnd, mSpaceUsed - oldEnd);
            mSpaceUsed += delta;
            for (int col = to; col <= mColumns; col++) mColToChar[col] += delta;
        }
        if (left != 0) {
            mText[offset - 1] = ' ';
            mStyle[from] = wideCharCleanupStyle(from, firstStyle);
            setHyperlink(from, 0);
        }
        if (right != 0) {
            mText[newEnd - 1] = ' ';
            mStyle[end] = wideCharTrailingStyle(end, lastStyle);
            setHyperlink(end, 0);
            mColToChar[end] = newEnd - 1;
        }
        if (mComplexGlyphs == 0) {
            mColToChar = null;
        } else if (complex == 0) {
            for (int col = start; col < end; col++) mColToChar[col] = offset + col - start;
        } else {
            mColToChar[start] = offset;
        }
        return offset;
    }

    /** Copy the half-open interval; arraycopy handles both directions of in-row overlap. */
    public void copyInterval(TerminalRow line, int start, int end, int dest) {
        mVersion++;
        if (line.isWideTrail(end)) end--; // Exclude a wide glyph cut off at the right edge.
        int length = end - start;
        if (length <= 0) return;
        mHasTerminalBitmap |= line.mHasTerminalBitmap;
        if (!line.hasNonSimpleChars() && !hasNonSimpleChars()) {
            System.arraycopy(line.mText, start, mText, dest, length);
            System.arraycopy(line.mStyle, start, mStyle, dest, length);
        } else {
            if (line == this) {
                // Moving the suffix can change source offsets. Stage only this complex interval.
                TerminalRow slice = new TerminalRow(length, TextStyle.NORMAL);
                slice.copyInterval(line, start, end, 0);
                copyInterval(slice, 0, length, dest);
                return;
            }
            boolean clipped = line.isWideTrail(start);
            int first = line.findStartOfColumn(start);
            if (clipped) {
                // Copy the orphaned second cell as a space, retaining any combining marks.
                first += Character.charCount(Character.codePointAt(line.mText, first, line.mSpaceUsed)) - 1;
            }
            int units = line.findStartOfColumn(end) - first;
            int complex = 0;
            if (line.hasNonSimpleChars()) {
                complex = line.complexGlyphs(clipped ? start + 1 : start, end);
                if (clipped && line.findStartOfColumn(start + 1) - first > 1) complex++;
            }
            long firstStyle = line.mStyle[start];
            long lastStyle = line.mStyle[line.isWideTrail(end - 1) ? end - 2 : end - 1];
            if (complex == 0) {
                System.arraycopy(line.mStyle, start, mStyle, dest, length);
            } else {
                for (int i = 0; i < length; i++) {
                    int col = dest + i;
                    if (i > 0 && line.isWideTrail(start + i)) {
                        // As in setChar, a wide glyph keeps its destination's trailing attributes.
                        long style = line.mStyle[start + i - 1];
                        mStyle[col] = isWideTrail(col + 1)
                            ? wideCharCleanupStyle(col, style) : wideCharTrailingStyle(col, style);
                    } else {
                        mStyle[col] = line.mStyle[start + i];
                    }
                }
            }
            int offset = replaceRange(dest, dest + length, units, complex, firstStyle, lastStyle);
            System.arraycopy(line.mText, first, mText, offset, units);
            if (clipped) mText[offset] = ' ';
            if (complex != 0) {
                for (int i = 1; i < length; i++) mColToChar[dest + i] = offset + line.mColToChar[start + i] - first;
            }
        }
        if (line.mLinks != null) {
            if (mLinks == null) mLinks = new int[mColumns];
            System.arraycopy(line.mLinks, start, mLinks, dest, length);
        } else if (mLinks != null) {
            Arrays.fill(mLinks, dest, dest + length, 0);
        }
    }

    /** Reflow copies whole clusters, including marks on the cursor cell. */
    void copyForReflow(TerminalRow source, int start, int end, int dest) {
        copyInterval(source, start, end, dest);
        for (int col = start; col < end; col++) {
            int index = source.findStartOfColumn(col);
            char first = source.mText[index];
            boolean surrogate = Character.isSurrogate(first);
            if (!source.hasNonSimpleChars() && !surrogate) continue;
            int target = dest + col - start;
            int point = Character.codePointAt(source.mText, index, source.mSpaceUsed);
            if (surrogate && point == first) {
                setChar(target, TerminalEmulator.UNICODE_REPLACEMENT_CHAR, source.mStyle[col], source.getHyperlink(col));
                continue;
            }
            boolean wide = source.isWideTrail(col + 1);
            int after = index + Character.charCount(point);
            boolean selector = wide && after < source.mSpaceUsed && source.mText[after] == WcWidth.VARIATION_SELECTOR_16
                && WcWidth.width(point) == 1;
            if (selector) after++;
            // A subsequent mark is emitted on the trailing cell with the base's style.
            if (wide && after < source.findStartOfColumn(col + 2)) setStyle(target + 1, source.mStyle[col]);
            if (wide) col++;
        }
    }

    void fill(int start, int end, int value, long style) {
        int width = WcWidth.width(value);
        if (value == ' ' && start == 0 && end == mColumns) {
            clear(style);
        } else if (Character.isBmpCodePoint(value) && width == 1) {
            int offset = replaceRange(start, end, end - start, 0, style, style);
            Arrays.fill(mText, offset, offset + end - start, (char) value);
            fillAttributes(start, end, style, 0);
            if (value == ' ' && end == mColumns) mLineWrap = false;
        } else if (width == 2) {
            int col = start;
            while (col + 1 < end) {
                setChar(col, value, style, 0, true, 2);
                setStyle(col + 1, style);
                col += 2;
            }
            if (col < end) setChar(col, ' ', style, 0, true, 1);
        } else {
            for (int col = start; col < end; col++) setChar(col, value, style, 0, true, width);
        }
    }

    void setAscii(int column, byte[] text, int offset, int length, long style) {
        setAscii(column, text, offset, length, style, 0);
    }

    void setAscii(int column, byte[] text, int offset, int length, long style, int link) {
        if (length == 0) return;
        int index = replaceRange(column, column + length, length, 0, style, style);
        for (int i = 0; i < length; i++) mText[index + i] = (char) text[offset + i];
        fillAttributes(column, column + length, style, link);
    }

    private void fillAttributes(int start, int end, long style, int link) {
        Arrays.fill(mStyle, start, end, style);
        if (link != 0 && mLinks == null) mLinks = new int[mColumns];
        if (mLinks != null) Arrays.fill(mLinks, start, end, link);
        mHasTerminalBitmap |= TextStyle.isTerminalBitmap(style);
        mVersion++;
    }

    public void setChar(int column, int codePoint, long style) {
        setChar(column, codePoint, style, 0);
    }

    /** Write a cell carrying an OSC 8 hyperlink id (0 for none). */
    public void setChar(int column, int codePoint, long style, int link) {
        setChar(column, codePoint, style, link, true);
    }

    boolean hasWidenableEmojiVariationBaseAt(int column, int expected) {
        if (column < 0 || column >= mColumns || isWideTrail(column) || isWideTrail(column + 1)) return false;
        int start = findStartOfColumn(column);
        int base = Character.codePointAt(mText, start, mSpaceUsed);
        return (expected < 0 || expected == base)
            && findStartOfColumn(column + 1) - start == Character.charCount(base)
            && WcWidth.isEmojiVariationSequenceBase(base);
    }

    /** Combining marks attach to the existing glyph; only an immediate VS16 may widen it. */
    public void setChar(int column, int codePoint, long style, int link, boolean allowVariationWidening) {
        setChar(column, codePoint, style, link, allowVariationWidening, WcWidth.width(codePoint));
    }

    /** Package-private overload when the caller already computed {@code WcWidth.width(codePoint)}. */
    void setChar(int column, int codePoint, long style, int link, boolean allowVariationWidening, int width) {
        if (column < 0 || column >= mColumns)
            throw new IllegalArgumentException("TerminalRow.setChar(): column=" + column + ", codePoint=" + codePoint);

        int units = Character.charCount(codePoint);
        if (width == 1 && units == 1 && !hasNonSimpleChars()) {
            mText[column] = (char) codePoint;
            setStyle(column, style);
            setHyperlink(column, link);
            return;
        }
        int target = column;
        boolean combining = width == 0;
        int prefix = 0;
        if (combining) {
            if (isWideTrail(column)) column--;
            width = isWideTrail(column + 1) ? 2 : 1;
            int start = findStartOfColumn(column);
            prefix = findStartOfColumn(column + width) - start;
            if (prefix > MAX_COMBINING_CHARACTERS_PER_COLUMN &&
                Character.codePointCount(mText, start, prefix) > MAX_COMBINING_CHARACTERS_PER_COLUMN) {
                setStyle(target, style);
                return;
            }
            if (codePoint == WcWidth.VARIATION_SELECTOR_16 && hasWidenableEmojiVariationBaseAt(column, -1)) {
                if (!allowVariationWidening || column + 1 == mColumns) return;
                width = 2;
            }
            units += prefix;
            link = getHyperlink(column);
        } else if (column + width > mColumns) {
            throw new IllegalArgumentException("Cannot put wide character in last column");
        }

        int offset = findStartOfColumn(column);
        boolean sameShape = !isWideTrail(column) && (width == 2) == isWideTrail(column + 1)
            && findStartOfColumn(column + width) - offset == units;
        if (width == 2 && (!combining || !isWideTrail(column + 1))) {
            mStyle[column + 1] = isWideTrail(column + 2)
                ? wideCharCleanupStyle(column + 1, style) : wideCharTrailingStyle(column + 1, style);
        }
        if (!sameShape) {
            int complex = width == 1 && units == 1 ? 0 : 1;
            offset = replaceRange(column, column + width, units, complex, style, style);
            if (width == 2) mColToChar[column + 1] = offset;
        }
        Character.toChars(codePoint, mText, offset + prefix);
        setStyle(target, style);
        setHyperlink(column, link);
        if (width == 2) setHyperlink(column + 1, link);
    }

    private void setHyperlink(int column, int link) {
        if (mLinks == null) {
            if (link == 0) return;
            mLinks = new int[mColumns];
        }
        mLinks[column] = link;
    }

    /** The OSC 8 hyperlink id of the cell at {@code column}, or 0. */
    public int getHyperlink(int column) {
        return mLinks == null ? 0 : mLinks[column];
    }

    /** Bitmap coordinates are not text attributes for incidental wide-character blanks. */
    private long wideCharCleanupStyle(int column, long replacementStyle) {
        if (!TextStyle.isTerminalBitmap(replacementStyle)) return replacementStyle;
        // Keep existing text colors/effects (including outside image margins). A stale image
        // payload has no text style to preserve, and clearing its bitmap bit is not a decode.
        long oldStyle = mStyle[column];
        return TextStyle.isTerminalBitmap(oldStyle) ? TextStyle.NORMAL : oldStyle;
    }

    /** Keep valid text attributes, but never retain an obsolete image beneath a covered/blank cell. */
    private long wideCharTrailingStyle(int column, long replacementStyle) {
        long oldStyle = mStyle[column];
        if (!TextStyle.isTerminalBitmap(oldStyle)) return oldStyle;
        return TextStyle.isTerminalBitmap(replacementStyle) ? TextStyle.NORMAL : replacementStyle;
    }

    /** Height-only shrink may discard empty background rows, but never a link or image. */
    boolean isBlank() {
        for (int col = 0; col < mColumns; col++)
            if (!isSpace(col) || getHyperlink(col) != 0 || TextStyle.isTerminalBitmap(mStyle[col])) return false;
        return true;
    }

    /** Exclusive end, trimming only unstyled, unlinked, single-space cells (never wide trails). */
    int getContentEnd() {
        int end = mColumns;
        while (end > 0) {
            int col = end - 1;
            if (mStyle[col] != TextStyle.NORMAL || getHyperlink(col) != 0 || !isSpace(col)) break;
            end--;
        }
        return end;
    }

    public final long getStyle(int column) {
        return mStyle[column];
    }

}
