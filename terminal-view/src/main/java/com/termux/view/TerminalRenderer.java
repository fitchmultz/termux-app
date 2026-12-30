package com.termux.view;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.RenderNode;
import android.graphics.Typeface;
import android.os.Build;

import java.util.IdentityHashMap;

import com.termux.terminal.TerminalBitmap;
import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalRow;
import com.termux.terminal.TerminalRendererState;
import com.termux.terminal.TextStyle;
import com.termux.terminal.WcWidth;

/**
 * Renderer of a {@link TerminalEmulator} into a {@link Canvas}.
 * <p/>
 * Saves font metrics, so needs to be recreated each time the typeface or font size changes.
 */
public final class TerminalRenderer {

    final int mTextSize;
    final Typeface mTypeface;
    private final Paint mTextPaint = new Paint();
    private final Rect mBitmapSrc = new Rect();
    private final RectF mBitmapDest = new RectF();
    private final Paint mBitmapOverlay = new Paint();
    private final float mBitmapUnderlineHeight;
    private final float mBitmapBarWidth;

    /** The width of a single mono spaced character obtained by {@link Paint#measureText(String)} on a single 'X'. */
    final float mFontWidth;
    /** The {@link Paint#getFontSpacing()}. See http://www.fampennings.nl/maarten/android/08numgrid/font.png */
    final int mFontLineSpacing;
    /** The {@link Paint#ascent()}. See http://www.fampennings.nl/maarten/android/08numgrid/font.png */
    private final int mFontAscent;
    /** The {@link #mFontLineSpacing} + {@link #mFontAscent}. */
    final int mFontLineSpacingAndAscent;

    private final float[] mAsciiMeasures = new float[128];
    private final boolean[] mAsciiExactWidth = new boolean[128];
    private static final int GLYPH_CACHE_SIZE = 512;
    private final int[] mGlyphKeys = new int[GLYPH_CACHE_SIZE];
    private final float[] mGlyphAdvances = new float[GLYPH_CACHE_SIZE];

    // Only these helpers change the text paint after construction. Keep the mirror across
    // recordings: saving/restoring a Canvas doesn't save or restore the Paint.
    private int mColor = mTextPaint.getColor();
    private int mFontStyle;
    private boolean mUnderline, mStrikeThrough;
    private TextRun[] mRuns = new TextRun[0];
    private final TextRun mPreview = new TextRun();
    private RowCache mCache;

    public TerminalRenderer(int textSize, Typeface typeface) {
        mTextSize = textSize;
        mTypeface = typeface;

        mTextPaint.setTypeface(typeface);
        mTextPaint.setAntiAlias(true);
        mTextPaint.setTextSize(textSize);

        mFontLineSpacing = (int) Math.ceil(mTextPaint.getFontSpacing());
        mFontAscent = (int) Math.ceil(mTextPaint.ascent());
        mFontLineSpacingAndAscent = mFontLineSpacing + mFontAscent;
        mFontWidth = mTextPaint.measureText("X");
        mBitmapUnderlineHeight = Math.max(2.f, mFontLineSpacing / 12.f);
        mBitmapBarWidth = Math.max(2.f, mFontWidth / 12.f);

        char[] ch = new char[1];
        for (int i = 0; i < mAsciiMeasures.length; i++) {
            ch[0] = (char) i;
            mAsciiMeasures[i] = mTextPaint.measureText(ch, 0, 1);
            mAsciiExactWidth[i] = !widthMismatch(mAsciiMeasures[i], 1);
        }
    }

    private static final class RowNode {
        final RenderNode node = new RenderNode("Terminal row");
        TerminalRow row;
        long frame, version, paletteVersion;
        int selectionStart, selectionEnd, cursor, cursorStyle, top;
        boolean reverse, preedit, images;

        RowNode(int width, int height) {
            node.setPosition(0, 0, width, height);
            node.setClipToBounds(false);
        }
    }

    /** Pool by row identity, not viewport index: a scroll only changes translations. */
    private static final class RowCache {
        final TerminalEmulator emulator;
        final int columns;
        final RowNode[] pool;
        final TerminalRow[] visibleRows;
        final RowNode[] visibleNodes;
        final IdentityHashMap<TerminalRow, RowNode> nodes;
        long frame;
        int nextFree;

        RowCache(TerminalEmulator emulator, int columns, int rows) {
            this.emulator = emulator;
            this.columns = columns;
            pool = new RowNode[rows];
            visibleRows = new TerminalRow[rows];
            visibleNodes = new RowNode[rows];
            nodes = new IdentityHashMap<>(rows);
        }

        void beginFrame(TerminalBuffer screen, int top) {
            frame++;
            nextFree = 0;
            // Resolve visible rows and reserve surviving nodes in a single lookup pass.
            for (int i = 0; i < pool.length; i++) {
                TerminalRow row = screen.getRowIfAllocated(screen.externalToInternalRow(top + i));
                visibleRows[i] = row;
                RowNode cached = row == null ? null : nodes.get(row);
                visibleNodes[i] = cached;
                if (cached != null) cached.frame = frame;
            }
        }

        RowNode acquireAt(int viewportIndex, TerminalRow row, int width, int height) {
            RowNode cached = visibleNodes[viewportIndex];
            visibleNodes[viewportIndex] = null;
            if (cached != null) return cached;
            while (pool[nextFree] != null && pool[nextFree].frame == frame) nextFree++;
            cached = pool[nextFree];
            if (cached == null) pool[nextFree] = cached = new RowNode(width, height);
            else nodes.remove(cached.row);
            nextFree++;
            cached.frame = frame;
            nodes.put(row, cached);
            return cached;
        }
    }

    void clearRowCache() {
        mCache = null;
    }

    /** Render the terminal with an optional selection. */
    public void render(TerminalEmulator emulator, Canvas canvas, int topRow,
                       int selectionY1, int selectionY2, int selectionX1, int selectionX2) {
        render(emulator, canvas, topRow, selectionY1, selectionY2, selectionX1, selectionX2, false);
    }

    void render(TerminalEmulator emulator, Canvas canvas, int topRow, int selectionY1, int selectionY2,
                int selectionX1, int selectionX2, boolean preedit) {
        TerminalRendererState state = emulator.getRendererState();
        boolean reverse = state.isReverseVideo();
        int columns = state.getColumns(), rows = state.getRows();
        int cursorCol = state.shouldCursorBeVisible() ? state.getCursorCol() : -1;
        int cursorRow = state.getCursorRow(), cursorStyle = state.getCursorStyle();
        TerminalBuffer screen = state.getScreen();
        int[] palette = state.getPalette();
        long paletteVersion = state.getPaletteVersion();
        // Completed synchronized frames intentionally contain no transcript.
        topRow = Math.max(topRow, -screen.getActiveTranscriptRows());
        if (reverse) canvas.drawColor(palette[TextStyle.COLOR_INDEX_FOREGROUND], PorterDuff.Mode.SRC);

        if (mCache != null && (mCache.emulator != emulator ||
            mCache.columns != columns || mCache.pool.length != rows)) clearRowCache();
        boolean hardware = canvas.isHardwareAccelerated() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q;
        if (hardware) {
            if (mCache == null) mCache = new RowCache(emulator, columns, rows);
            mCache.beginFrame(screen, topRow);
        }

        for (int i = 0; i < rows; i++) {
            int row = topRow + i;
            int top = mFontLineSpacingAndAscent + i * mFontLineSpacing;
            int cursor = row == cursorRow ? cursorCol : -1;
            int rowCursorStyle = cursor >= 0 ? cursorStyle : 0;
            boolean hasPreedit = preedit && row == cursorRow;
            int start = -1, end = -1;
            if (row >= selectionY1 && row <= selectionY2) {
                if (row == selectionY1) start = selectionX1;
                end = row == selectionY2 ? selectionX2 : columns;
            }
            TerminalRow line;
            if (hardware) {
                line = mCache.visibleRows[i];
                mCache.visibleRows[i] = null;
            } else {
                line = screen.getRowIfAllocated(screen.externalToInternalRow(row));
            }
            if (line == null) {
                // No text to record. The view (or reverse-video fill) supplies the background.
                if (end >= 0) {
                    setColor(palette[reverse ? TextStyle.COLOR_INDEX_BACKGROUND : TextStyle.COLOR_INDEX_FOREGROUND]);
                    canvas.drawRect(Math.max(0, start) * mFontWidth, top,
                        Math.min(columns, end + 1) * mFontWidth, top + mFontLineSpacing, mTextPaint);
                }
                if (cursor >= 0) drawCursor(canvas, top + mFontLineSpacing, cursor * mFontWidth,
                    (cursor + 1) * mFontWidth, palette[TextStyle.COLOR_INDEX_CURSOR], cursorStyle);
                continue;
            }
            if (!hardware) {
                drawRow(canvas, line, screen, columns, palette, top + mFontLineSpacing,
                    start, end, cursor, rowCursorStyle, reverse);
                continue;
            }

            RowNode cached = mCache.acquireAt(i, line, (int) Math.ceil(columns * mFontWidth), mFontLineSpacing);
            RenderNode node = cached.node;
            if (cached.row != line || cached.version != line.getVersion() ||
                cached.selectionStart != start || cached.selectionEnd != end ||
                cached.cursor != cursor || cached.cursorStyle != rowCursorStyle ||
                cached.reverse != reverse || cached.paletteVersion != paletteVersion ||
                cached.preedit != hasPreedit || cached.images != line.mHasTerminalBitmap ||
                !node.hasDisplayList()) {
                Canvas recording = node.beginRecording();
                try {
                    drawRow(recording, line, screen, columns, palette, mFontLineSpacing,
                        start, end, cursor, rowCursorStyle, reverse);
                } finally {
                    node.endRecording();
                }
                cached.row = line;
                cached.version = line.getVersion();
                cached.selectionStart = start;
                cached.selectionEnd = end;
                cached.cursor = cursor;
                cached.cursorStyle = rowCursorStyle;
                cached.reverse = reverse;
                cached.paletteVersion = paletteVersion;
                cached.preedit = hasPreedit;
                cached.images = line.mHasTerminalBitmap;
            }
            if (cached.top != top) {
                node.setTranslationY(top);
                cached.top = top;
            }
            canvas.drawRenderNode(node);
        }
    }

    /** Scratch space reused across all rows. Adjacent runs may share one background. */
    private static final class TextRun {
        int column, endColumn, index, endIndex, cursor, foreground, background, effect;
        float advance;
        boolean spaces;

        void start(int column, int index, long style, int[] palette, int cursor, boolean reverse) {
            this.column = column;
            this.index = index;
            this.cursor = cursor;
            advance = 0;
            spaces = true;
            effect = TextStyle.decodeEffect(style);
            int fore = TextStyle.decodeForeColor(style);
            int back = TextStyle.decodeBackColor(style);
            if ((fore & 0xff000000) != 0xff000000) {
                if (isBold(effect) && fore < 8) fore += 8;
                fore = palette[fore];
            }
            if ((back & 0xff000000) != 0xff000000) back = palette[back];
            boolean invert = reverse ^ ((effect & TextStyle.CHARACTER_ATTRIBUTE_INVERSE) != 0);
            foreground = invert ? back : fore;
            background = invert ? fore : back;
        }
    }

    private void drawRow(Canvas canvas, TerminalRow row, TerminalBuffer screen, int columns, int[] palette,
                         int bottom, int selStart, int selEnd, int cursor, int cursorStyle, boolean reverse) {
        if (mRuns.length < columns) mRuns = new TextRun[columns];
        int baseColor = palette[reverse ? TextStyle.COLOR_INDEX_FOREGROUND : TextStyle.COLOR_INDEX_BACKGROUND];
        char[] text = row.mText;
        boolean simple = !row.hasNonSimpleChars();
        int count = 0, index = 0;
        TextRun run = null;
        long previousStyle = 0;
        boolean previousSelected = false, previousCursor = false, previousMismatch = false;

        for (int column = 0; column < columns; ) {
            long style = row.getStyle(column);
            if (TextStyle.isTerminalBitmap(style)) {
                drawRuns(canvas, text, count, bottom, baseColor, cursorStyle);
                count = 0;
                run = null;
                int end = drawImage(canvas, row, screen, columns, palette, bottom, column, style,
                    selStart, selEnd, cursor, cursorStyle);
                index += end - column; // One '+' placeholder per image cell.
                column = end;
                continue;
            }

            int codePoint, width, next;
            boolean cluster = false;
            if (simple) {
                codePoint = text[column];
                width = 1;
                next = column + 1;
            } else {
                // Both columns of a wide glyph share a start index. The next distinct
                // index includes every combining mark, even on a variation sequence.
                next = row.findStartOfColumn(column + 1);
                width = next == index ? 2 : 1;
                if (width == 2) next = row.findStartOfColumn(column + 2);
                codePoint = Character.codePointAt(text, index, next);
                cluster = next - index > Character.charCount(codePoint);
            }

            float advance;
            boolean mismatch;
            if (codePoint < 128 && !cluster) {
                advance = mAsciiMeasures[codePoint];
                mismatch = !mAsciiExactWidth[codePoint];
            } else {
                advance = measureGlyph(text, index, next - index, codePoint, cluster, TextStyle.decodeEffect(style));
                mismatch = widthMismatch(advance, width);
            }
            boolean atCursor = cursor == column || (width == 2 && cursor == column + 1);
            boolean selected = column >= selStart && column <= selEnd;
            if (run == null || style != previousStyle || atCursor != previousCursor ||
                    selected != previousSelected || mismatch || previousMismatch) {
                run = mRuns[count];
                if (run == null) mRuns[count] = run = new TextRun();
                count++;
                boolean blockCursor = atCursor && cursorStyle == TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK;
                run.start(column, index, style, palette, atCursor ? palette[TextStyle.COLOR_INDEX_CURSOR] : 0,
                    blockCursor || (reverse ^ selected));
                previousStyle = style;
                previousCursor = atCursor;
                previousSelected = selected;
                previousMismatch = mismatch;
            }
            if (codePoint != ' ' || cluster) run.spaces = false;
            run.advance += advance;
            column += width;
            index = next;
            run.endColumn = column;
            run.endIndex = index;
        }
        drawRuns(canvas, text, count, bottom, baseColor, cursorStyle);
    }

    private boolean widthMismatch(float advance, int columns) {
        return Math.abs(advance / mFontWidth - columns) > 0.01;
    }

    private float measureGlyph(char[] text, int index, int length, int codePoint, boolean cluster, int effect) {
        int style = fontStyle(effect);
        if (cluster) {
            setFontStyle(style);
            return mTextPaint.measureText(text, index, length);
        }
        // A full key comparison keeps collisions harmless; low bits distinguish font styles.
        int key = (codePoint << 2) | style;
        int slot = (key * 0x9e3779b9) >>> (32 - Integer.numberOfTrailingZeros(GLYPH_CACHE_SIZE));
        if (mGlyphKeys[slot] != key) {
            setFontStyle(style);
            mGlyphAdvances[slot] = mTextPaint.measureText(text, index, length);
            mGlyphKeys[slot] = key;
        }
        return mGlyphAdvances[slot];
    }

    private int drawImage(Canvas canvas, TerminalRow row, TerminalBuffer screen, int columns, int[] palette,
                          int bottom, int start, long style, int selStart, int selEnd, int cursor, int cursorStyle) {
        int bitmapNum = TextStyle.getTerminalBitmapNum(style);
        int bitmapY = TextStyle.getTerminalBitmapY(style);
        int bitmapX = TextStyle.getTerminalBitmapX(style);
        int end = start + 1;
        while (end < columns) {
            long next = row.getStyle(end);
            if (TextStyle.getTerminalBitmapNum(next) != bitmapNum ||
                TextStyle.getTerminalBitmapY(next) != bitmapY ||
                TextStyle.getTerminalBitmapX(next) != bitmapX + end - start) break;
            end++;
        }

        // Borrow from the presentation screen: the live placement may already be gone.
        TerminalBitmap placement = screen.getTerminalBitmap(style);
        Bitmap bitmap = placement == null ? null : placement.getBitmap();
        if (bitmap != null && !bitmap.isRecycled()) {
            TerminalBuffer.setSixelRect(style, placement, end - start, mBitmapSrc);
            mBitmapDest.set(start * mFontWidth, bottom - mFontLineSpacing, end * mFontWidth, bottom);
            canvas.drawBitmap(bitmap, mBitmapSrc, mBitmapDest, null);
        }
        drawBitmapOverlays(canvas, palette, start, end, bottom, selStart, selEnd, cursor, cursorStyle);
        return end;
    }

    /** Selection and cursor belong to the cells, even when their image is unavailable. */
    private void drawBitmapOverlays(Canvas canvas, int[] palette, int start, int end, float bottom,
                                    int selx1, int selx2, int cursorX, int cursorShape) {
        float top = bottom - mFontLineSpacing;
        int selectedStart = Math.max(start, selx1);
        int selectedEnd = Math.min(end, selx2 + 1);
        if (selectedStart < selectedEnd) {
            mBitmapOverlay.setColor(palette[TextStyle.COLOR_INDEX_FOREGROUND]);
            mBitmapOverlay.setAlpha(0x60);
            canvas.drawRect(selectedStart * mFontWidth, top, selectedEnd * mFontWidth, bottom, mBitmapOverlay);
        }

        if (cursorX < start || cursorX >= end) return;
        float left = cursorX * mFontWidth;
        float right = (cursorX + 1) * mFontWidth;
        // A cursor inside the selection is always a full block over the selection tint.
        if (cursorX < selectedStart || cursorX >= selectedEnd) {
            if (cursorShape == TerminalEmulator.TERMINAL_CURSOR_STYLE_UNDERLINE)
                top = bottom - mBitmapUnderlineHeight;
            else if (cursorShape == TerminalEmulator.TERMINAL_CURSOR_STYLE_BAR)
                right = left + mBitmapBarWidth;
        }
        mBitmapOverlay.setColor(palette[TextStyle.COLOR_INDEX_CURSOR]);
        mBitmapOverlay.setAlpha(0x60);
        canvas.drawRect(left, top, right, bottom, mBitmapOverlay);
    }

    private void drawRuns(Canvas canvas, char[] text, int count, int bottom, int baseColor, int cursorStyle) {
        for (int i = 0; i < count; ) {
            TextRun run = mRuns[i];
            int end = i + 1;
            while (end < count && mRuns[end].background == run.background) end++;
            if (run.background != baseColor) {
                setColor(run.background);
                canvas.drawRect(run.column * mFontWidth, bottom - mFontLineSpacing,
                    mRuns[end - 1].endColumn * mFontWidth, bottom, mTextPaint);
            }
            i = end;
        }
        for (int i = 0; i < count; i++) {
            drawTextRun(canvas, text, mRuns[i], bottom, cursorStyle);
        }
    }

    private static boolean isBold(int effect) {
        return (effect & (TextStyle.CHARACTER_ATTRIBUTE_BOLD | TextStyle.CHARACTER_ATTRIBUTE_BLINK)) != 0;
    }

    private static int fontStyle(int effect) {
        return (isBold(effect) ? Typeface.BOLD : 0) |
            ((effect & TextStyle.CHARACTER_ATTRIBUTE_ITALIC) != 0 ? Typeface.ITALIC : 0);
    }

    private void setFontStyle(int style) {
        int changes = style ^ mFontStyle;
        if ((changes & Typeface.BOLD) != 0) mTextPaint.setFakeBoldText((style & Typeface.BOLD) != 0);
        if ((changes & Typeface.ITALIC) != 0) mTextPaint.setTextSkewX((style & Typeface.ITALIC) != 0 ? -0.35f : 0.f);
        mFontStyle = style;
    }

    private void setColor(int color) {
        if (color != mColor) {
            mTextPaint.setColor(color);
            mColor = color;
        }
    }

    private void drawCursor(Canvas canvas, float bottom, float left, float right, int color, int style) {
        setColor(color);
        float height = mFontLineSpacing;
        if (style == TerminalEmulator.TERMINAL_CURSOR_STYLE_UNDERLINE) height /= 4.f;
        else if (style == TerminalEmulator.TERMINAL_CURSOR_STYLE_BAR) right -= (right - left) * 0.75f;
        canvas.drawRect(left, bottom - height, right, bottom, mTextPaint);
    }

    private static int dimColor(int color) {
        int red = ((color >> 16) & 0xff) * 2 / 3;
        int green = ((color >> 8) & 0xff) * 2 / 3;
        int blue = (color & 0xff) * 2 / 3;
        return 0xff000000 | (red << 16) | (green << 8) | blue;
    }

    private static int effectiveForeground(TextRun run) {
        return (run.effect & TextStyle.CHARACTER_ATTRIBUTE_DIM) != 0 ? dimColor(run.foreground) : run.foreground;
    }

    private void drawTextRun(Canvas canvas, char[] text, TextRun run, float bottom, int cursorStyle) {
        int effect = run.effect;
        boolean underline = (effect & TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE) != 0;
        boolean strike = (effect & TextStyle.CHARACTER_ATTRIBUTE_STRIKETHROUGH) != 0;
        float left = run.column * mFontWidth;
        if (run.cursor != 0)
            drawCursor(canvas, bottom, left, run.endColumn * mFontWidth, run.cursor, cursorStyle);
        if ((effect & TextStyle.CHARACTER_ATTRIBUTE_INVISIBLE) != 0 ||
            (run.spaces && !underline && !strike && run.cursor == 0)) return;

        setFontStyle(fontStyle(effect));
        if (underline != mUnderline) {
            mTextPaint.setUnderlineText(underline);
            mUnderline = underline;
        }
        if (strike != mStrikeThrough) {
            mTextPaint.setStrikeThruText(strike);
            mStrikeThrough = strike;
        }
        setColor(effectiveForeground(run));

        // Scale fallback glyphs to their grid width, without changing the cell backgrounds.
        int columns = run.endColumn - run.column;
        boolean scale = run.advance > 0 && widthMismatch(run.advance, columns);
        if (scale) {
            float measuredColumns = run.advance / mFontWidth;
            canvas.save();
            canvas.scale(columns / measuredColumns, 1.f);
            left *= measuredColumns / columns;
        }
        int length = run.endIndex - run.index;
        canvas.drawTextRun(text, run.index, length, run.index, length, left,
            bottom - mFontLineSpacingAndAscent, false, mTextPaint);
        if (scale) canvas.restore();
    }

    /**
     * Draw the in-progress IME composing text (e.g. partially composed CJK) as a preview at the
     * terminal cursor, on top of the already rendered terminal. It uses the same {@link #mTextPaint}
     * and {@link #drawTextRun} code path as normal rendering so the font family, fallback, width
     * scaling and text style (bold/italic/colors/dim) match the on-screen text exactly.
     *
     * @param text  char array holding the composing text
     * @param start start index into {@code text}
     * @param len   number of chars to draw
     * @param cursorOffsetInChars  char offset within {@code text} of the IME pre-edit cursor,
     *                              or -1 if none / not inside the composition
     */
    public void renderComposingText(TerminalRendererState rendererState, Canvas canvas, int topRow,
                                    char[] text, int start, int len, int cursorOffsetInChars) {
        if (rendererState == null || len <= 0) return;
        // Match render(): a synchronized snapshot exposes only completed visible rows.
        topRow = Math.max(topRow, -rendererState.getScreen().getActiveTranscriptRows());
        final int cursorRow = rendererState.getCursorRow();
        final int cursorCol = rendererState.getCursorCol();
        final int visibleRow = cursorRow - topRow;
        if (visibleRow < 0 || visibleRow >= rendererState.getRows()) return;

        final int[] palette = rendererState.getPalette();
        final boolean reverseVideo = rendererState.isReverseVideo();
        final int columns = rendererState.getColumns();
        // Bitmap cells encode image IDs/coordinates, not text colors or effects. Use the
        // normal text style for those cells, resolved against this presentation frame's palette.
        // Keep ordinary cursor-cell styling and mark all composing text with underline.
        TerminalBuffer screen = rendererState.getScreen();
        TerminalRow row = screen.getRowIfAllocated(screen.externalToInternalRow(cursorRow));
        int previewCol = cursorCol;
        int cellColumns = 1;
        if (row != null && row.hasNonSimpleChars()) {
            int startIndex = row.findStartOfColumn(previewCol);
            if (previewCol > 0 && row.findStartOfColumn(previewCol - 1) == startIndex) {
                previewCol--;
                cellColumns = 2;
            } else if (previewCol + 1 < columns && row.findStartOfColumn(previewCol + 1) == startIndex) {
                cellColumns = 2;
            }
        }
        final long cellStyle = row == null ? TextStyle.NORMAL : row.getStyle(previewCol);
        final long style = (TextStyle.isTerminalBitmap(cellStyle) ? TextStyle.NORMAL : cellStyle)
            | TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE;

        // Number of grid columns the composing text occupies, used for the same width-mismatch
        // scaling applied to normal text in drawTextRun().
        int runWidthColumns = 0;
        final int end = start + len;
        for (int i = 0; i < len; ) {
            char c = text[start + i];
            int chars = (Character.isHighSurrogate(c) && i + 1 < len && Character.isLowSurrogate(text[start + i + 1])) ? 2 : 1;
            int w = WcWidth.width(text, start + i, end);
            if (w < 0) w = 0;
            runWidthColumns += w;
            i += chars;
        }
        if (runWidthColumns <= 0) runWidthColumns = 1;

        final float heightOffset = mFontLineSpacingAndAscent + (visibleRow + 1) * mFontLineSpacing;
        final float left = previewCol * mFontWidth;
        mPreview.start(previewCol, start, style, palette, 0, reverseVideo);
        mPreview.endIndex = end;
        mPreview.endColumn = previewCol + runWidthColumns;
        setFontStyle(fontStyle(mPreview.effect));
        mPreview.advance = mTextPaint.measureText(text, start, len);

        // Mask the previous cells and block cursor even for the default background.
        final int maskColumns = Math.max(runWidthColumns, cellColumns);
        setColor(mPreview.background);
        canvas.drawRect(left, heightOffset - mFontLineSpacing, left + maskColumns * mFontWidth, heightOffset, mTextPaint);
        drawTextRun(canvas, text, mPreview, heightOffset, 0);

        // Draw the IME pre-edit cursor as a thin vertical bar at the composing offset, so
        // in-composition cursor movement (the IME's Selection within the composing span) is
        // visible, like GNOME-terminal.
        if (cursorOffsetInChars >= 0 && cursorOffsetInChars <= len) {
            float textScale = (mPreview.advance > 0 && widthMismatch(mPreview.advance, runWidthColumns))
                ? runWidthColumns / (mPreview.advance / mFontWidth) : 1.f;
            float prefixAdvance = cursorOffsetInChars == 0 ? 0.f
                : cursorOffsetInChars == len ? mPreview.advance
                : mTextPaint.getRunAdvance(text, start, end, start, end, false, start + cursorOffsetInChars);
            float cursorX = left + prefixAdvance * textScale;
            float barW = Math.max(2.0f, mFontWidth * 0.12f);
            setColor(effectiveForeground(mPreview));
            canvas.drawRect(cursorX, heightOffset - mFontLineSpacing, cursorX + barW, heightOffset, mTextPaint);
        }
    }

    public float getFontWidth() {
        return mFontWidth;
    }

    public int getFontLineSpacing() {
        return mFontLineSpacing;
    }
}
