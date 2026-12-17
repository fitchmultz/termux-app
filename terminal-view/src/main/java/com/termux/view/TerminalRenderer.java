package com.termux.view;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;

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

    private final float[] asciiMeasures = new float[127];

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

        StringBuilder sb = new StringBuilder(" ");
        for (int i = 0; i < asciiMeasures.length; i++) {
            sb.setCharAt(0, (char) i);
            asciiMeasures[i] = mTextPaint.measureText(sb, 0, 1);
        }
    }

    /** Render the terminal to a canvas with at a specified row scroll, and an optional rectangular selection. */
    public final void render(TerminalEmulator mEmulator, Canvas canvas, int topRow,
                             int selectionY1, int selectionY2, int selectionX1, int selectionX2) {
        final TerminalRendererState rendererState = mEmulator.getRendererState();
        final boolean reverseVideo = rendererState.isReverseVideo();
        final int columns = rendererState.getColumns();
        final int cursorCol = rendererState.getCursorCol();
        final int cursorRow = rendererState.getCursorRow();
        final boolean cursorVisible = rendererState.shouldCursorBeVisible();
        final TerminalBuffer screen = rendererState.getScreen();
        final int[] palette = rendererState.getPalette();
        final int cursorShape = rendererState.getCursorStyle();
        // A synchronized snapshot intentionally contains no transcript rows. Clamp a temporarily
        // scrolled view to the bounded completed visible screen instead of touching live state.
        topRow = Math.max(topRow, -screen.getActiveTranscriptRows());
        final int endRow = topRow + rendererState.getRows();

        if (reverseVideo)
            canvas.drawColor(palette[TextStyle.COLOR_INDEX_FOREGROUND], PorterDuff.Mode.SRC);

        float heightOffset = mFontLineSpacingAndAscent;
        for (int row = topRow; row < endRow; row++) {
            heightOffset += mFontLineSpacing;

            final int cursorX = (row == cursorRow && cursorVisible) ? cursorCol : -1;
            int selx1 = -1, selx2 = -1;
            if (row >= selectionY1 && row <= selectionY2) {
                if (row == selectionY1) selx1 = selectionX1;
                selx2 = (row == selectionY2) ? selectionX2 : columns;
            }

            TerminalRow lineObject = screen.allocateFullLineIfNecessary(screen.externalToInternalRow(row));
            final char[] line = lineObject.mText;
            final int charsUsedInLine = lineObject.getSpaceUsed();

            long lastRunStyle = 0;
            boolean lastRunInsideCursor = false;
            boolean lastRunInsideSelection = false;
            int lastRunStartColumn = -1;
            int lastRunStartIndex = 0;
            boolean lastRunFontWidthMismatch = false;
            int currentCharIndex = 0;
            float measuredWidthForRun = 0.f;

            for (int column = 0; column < columns; ) {
                final long style = lineObject.getStyle(column);
                if (TextStyle.isTerminalBitmap(style)) {
                    // Flush text before an image, then start a fresh text run after it. A bitmap
                    // has no text style and must never be decoded as indexed terminal colors.
                    if (lastRunStartColumn >= 0 && column > lastRunStartColumn) {
                        drawTextRun(canvas, line, palette, heightOffset, lastRunStartColumn,
                            column - lastRunStartColumn, lastRunStartIndex,
                            currentCharIndex - lastRunStartIndex, measuredWidthForRun,
                            lastRunInsideCursor ? palette[TextStyle.COLOR_INDEX_CURSOR] : 0,
                            cursorShape, lastRunStyle, reverseVideo || lastRunInsideSelection ||
                                (lastRunInsideCursor && cursorShape == TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK));
                    }
                    final int startColumn = column;
                    final int bitmapNum = TextStyle.getTerminalBitmapNum(style);
                    final int bitmapY = TextStyle.getTerminalBitmapY(style);
                    final int bitmapX = TextStyle.getTerminalBitmapX(style);
                    while (++column < columns) {
                        long next = lineObject.getStyle(column);
                        if (TextStyle.getTerminalBitmapNum(next) != bitmapNum ||
                            TextStyle.getTerminalBitmapY(next) != bitmapY ||
                            TextStyle.getTerminalBitmapX(next) != bitmapX + column - startColumn) break;
                    }

                    // Borrow from the presentation screen: the live placement may already be gone.
                    TerminalBitmap placement = screen.getTerminalBitmap(style);
                    Bitmap bitmap = placement == null ? null : placement.getBitmap();
                    if (bitmap != null && !bitmap.isRecycled()) {
                        TerminalBuffer.setSixelRect(style, placement, column - startColumn, mBitmapSrc);
                        mBitmapDest.set(startColumn * mFontWidth, heightOffset - mFontLineSpacing,
                            column * mFontWidth, heightOffset);
                        canvas.drawBitmap(bitmap, mBitmapSrc, mBitmapDest, null);
                    }
                    drawBitmapOverlays(canvas, palette, startColumn, column, heightOffset,
                        selx1, selx2, cursorX, cursorShape);
                    // TerminalBitmap stores exactly one '+' placeholder per image cell.
                    currentCharIndex += column - startColumn;
                    measuredWidthForRun = 0.f;
                    lastRunStartColumn = -1;
                    lastRunStartIndex = currentCharIndex;
                    lastRunFontWidthMismatch = false;
                    continue;
                }
                final char charAtIndex = line[currentCharIndex];
                final boolean charIsHighsurrogate = Character.isHighSurrogate(charAtIndex);
                final int charsForCodePoint = charIsHighsurrogate ? 2 : 1;
                final int codePoint = charIsHighsurrogate ? Character.toCodePoint(charAtIndex, line[currentCharIndex + 1]) : charAtIndex;
                final int codePointWcWidth = WcWidth.width(line, currentCharIndex, charsUsedInLine);
                final boolean insideCursor = (cursorX == column || (codePointWcWidth == 2 && cursorX == column + 1));
                final boolean insideSelection = column >= selx1 && column <= selx2;

                final int charsForMeasurement = (codePointWcWidth == 2 && WcWidth.width(codePoint) == 1)
                    ? charsForCodePoint + 1 : charsForCodePoint;

                // Check if the measured text width for this code point is not the same as that expected by wcwidth().
                // This could happen for some fonts which are not truly monospace, or for more exotic characters such as
                // smileys which android font renders as wide.
                // If this is detected, we draw this code point scaled to match what wcwidth() expects.
                final float measuredCodePointWidth = (codePoint < asciiMeasures.length && charsForMeasurement == charsForCodePoint)
                    ? asciiMeasures[codePoint] : mTextPaint.measureText(line, currentCharIndex, charsForMeasurement);
                final boolean fontWidthMismatch = Math.abs(measuredCodePointWidth / mFontWidth - codePointWcWidth) > 0.01;

                if (lastRunStartColumn < 0 || style != lastRunStyle || insideCursor != lastRunInsideCursor || insideSelection != lastRunInsideSelection || fontWidthMismatch || lastRunFontWidthMismatch) {
                    if (lastRunStartColumn < 0 || column == lastRunStartColumn) {
                        // Skip first column as there is nothing to draw, just record the current style.
                    } else {
                        final int columnWidthSinceLastRun = column - lastRunStartColumn;
                        final int charsSinceLastRun = currentCharIndex - lastRunStartIndex;
                        int cursorColor = lastRunInsideCursor ? palette[TextStyle.COLOR_INDEX_CURSOR] : 0;
                        boolean invertCursorTextColor = false;
                        if (lastRunInsideCursor && cursorShape == TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK) {
                            invertCursorTextColor = true;
                        }
                        drawTextRun(canvas, line, palette, heightOffset, lastRunStartColumn, columnWidthSinceLastRun,
                            lastRunStartIndex, charsSinceLastRun, measuredWidthForRun,
                            cursorColor, cursorShape, lastRunStyle, reverseVideo || invertCursorTextColor || lastRunInsideSelection);
                    }
                    measuredWidthForRun = 0.f;
                    lastRunStyle = style;
                    lastRunInsideCursor = insideCursor;
                    lastRunInsideSelection = insideSelection;
                    lastRunStartColumn = column;
                    lastRunStartIndex = currentCharIndex;
                    lastRunFontWidthMismatch = fontWidthMismatch;
                }
                measuredWidthForRun += measuredCodePointWidth;
                column += codePointWcWidth;
                currentCharIndex += charsForCodePoint;
                while (currentCharIndex < charsUsedInLine && WcWidth.width(line, currentCharIndex, charsUsedInLine) <= 0) {
                    // Eat combining chars so that they are treated as part of the last non-combining code point,
                    // instead of e.g. being considered inside the cursor in the next run.
                    currentCharIndex += Character.isHighSurrogate(line[currentCharIndex]) ? 2 : 1;
                }
            }

            final int columnWidthSinceLastRun = columns - lastRunStartColumn;
            final int charsSinceLastRun = currentCharIndex - lastRunStartIndex;
            int cursorColor = lastRunInsideCursor ? palette[TextStyle.COLOR_INDEX_CURSOR] : 0;
            boolean invertCursorTextColor = false;
            if (lastRunInsideCursor && cursorShape == TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK) {
                invertCursorTextColor = true;
            }
            if (lastRunStartColumn >= 0)
                drawTextRun(canvas, line, palette, heightOffset, lastRunStartColumn, columnWidthSinceLastRun, lastRunStartIndex, charsSinceLastRun,
                    measuredWidthForRun, cursorColor, cursorShape, lastRunStyle, reverseVideo || invertCursorTextColor || lastRunInsideSelection);
        }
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

    private void drawTextRun(Canvas canvas, char[] text, int[] palette, float y, int startColumn, int runWidthColumns,
                             int startCharIndex, int runWidthChars, float mes, int cursor, int cursorStyle,
                             long textStyle, boolean reverseVideo) {
        int foreColor = TextStyle.decodeForeColor(textStyle);
        final int effect = TextStyle.decodeEffect(textStyle);
        int backColor = TextStyle.decodeBackColor(textStyle);
        final boolean bold = (effect & (TextStyle.CHARACTER_ATTRIBUTE_BOLD | TextStyle.CHARACTER_ATTRIBUTE_BLINK)) != 0;
        final boolean underline = (effect & TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE) != 0;
        final boolean italic = (effect & TextStyle.CHARACTER_ATTRIBUTE_ITALIC) != 0;
        final boolean strikeThrough = (effect & TextStyle.CHARACTER_ATTRIBUTE_STRIKETHROUGH) != 0;
        final boolean dim = (effect & TextStyle.CHARACTER_ATTRIBUTE_DIM) != 0;

        if ((foreColor & 0xff000000) != 0xff000000) {
            // Let bold have bright colors if applicable (one of the first 8):
            if (bold && foreColor >= 0 && foreColor < 8) foreColor += 8;
            foreColor = palette[foreColor];
        }

        if ((backColor & 0xff000000) != 0xff000000) {
            backColor = palette[backColor];
        }

        // Reverse video here if _one and only one_ of the reverse flags are set:
        final boolean reverseVideoHere = reverseVideo ^ (effect & (TextStyle.CHARACTER_ATTRIBUTE_INVERSE)) != 0;
        if (reverseVideoHere) {
            int tmp = foreColor;
            foreColor = backColor;
            backColor = tmp;
        }

        float left = startColumn * mFontWidth;
        float right = left + runWidthColumns * mFontWidth;

        mes = mes / mFontWidth;
        boolean savedMatrix = false;
        if (Math.abs(mes - runWidthColumns) > 0.01) {
            canvas.save();
            canvas.scale(runWidthColumns / mes, 1.f);
            left *= mes / runWidthColumns;
            right *= mes / runWidthColumns;
            savedMatrix = true;
        }

        if (backColor != palette[TextStyle.COLOR_INDEX_BACKGROUND]) {
            // Only draw non-default background.
            mTextPaint.setColor(backColor);
            canvas.drawRect(left, y - mFontLineSpacingAndAscent + mFontAscent, right, y, mTextPaint);
        }

        if (cursor != 0) {
            mTextPaint.setColor(cursor);
            float cursorHeight = mFontLineSpacingAndAscent - mFontAscent;
            if (cursorStyle == TerminalEmulator.TERMINAL_CURSOR_STYLE_UNDERLINE) cursorHeight /= 4.;
            else if (cursorStyle == TerminalEmulator.TERMINAL_CURSOR_STYLE_BAR) right -= ((right - left) * 3) / 4.;
            canvas.drawRect(left, y - cursorHeight, right, y, mTextPaint);
        }

        if ((effect & TextStyle.CHARACTER_ATTRIBUTE_INVISIBLE) == 0) {
            if (dim) {
                int red = (0xFF & (foreColor >> 16));
                int green = (0xFF & (foreColor >> 8));
                int blue = (0xFF & foreColor);
                // Dim color handling used by libvte which in turn took it from xterm
                // (https://bug735245.bugzilla-attachments.gnome.org/attachment.cgi?id=284267):
                red = red * 2 / 3;
                green = green * 2 / 3;
                blue = blue * 2 / 3;
                foreColor = 0xFF000000 + (red << 16) + (green << 8) + blue;
            }

            mTextPaint.setFakeBoldText(bold);
            mTextPaint.setUnderlineText(underline);
            mTextPaint.setTextSkewX(italic ? -0.35f : 0.f);
            mTextPaint.setStrikeThruText(strikeThrough);
            mTextPaint.setColor(foreColor);

            // The text alignment is the default Paint.Align.LEFT.
            canvas.drawTextRun(text, startCharIndex, runWidthChars, startCharIndex, runWidthChars, left, y - mFontLineSpacingAndAscent, false, mTextPaint);
        }

        if (savedMatrix) canvas.restore();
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
        // Bitmap cells encode image IDs/coordinates, not text colors or effects. Use the
        // normal text style for those cells, resolved against this presentation frame's palette.
        // Keep ordinary cursor-cell styling and mark all composing text with underline.
        final long cellStyle = rendererState.getScreen().getStyleAt(cursorRow, cursorCol);
        final long style = (TextStyle.isTerminalBitmap(cellStyle) ? TextStyle.NORMAL : cellStyle)
            | TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE;
        final int effect = TextStyle.decodeEffect(style);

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
        final float left = cursorCol * mFontWidth;
        final float mes = mTextPaint.measureText(text, start, len);

        // drawTextRun() only draws a background when it is non-default, so for the common
        // default-background case we must mask the block cursor / existing cell content under the
        // preview ourselves. Use the resolved on-screen background, mirroring drawTextRun().
        int backColor = TextStyle.decodeBackColor(style);
        if ((backColor & 0xff000000) != 0xff000000) backColor = palette[backColor];
        int foreColor = TextStyle.decodeForeColor(style);
        if ((foreColor & 0xff000000) != 0xff000000) {
            if ((effect & (TextStyle.CHARACTER_ATTRIBUTE_BOLD | TextStyle.CHARACTER_ATTRIBUTE_BLINK)) != 0
                    && foreColor >= 0 && foreColor < 8) foreColor += 8;
            foreColor = palette[foreColor];
        }
        boolean reverseVideoHere = reverseVideo ^ ((effect & TextStyle.CHARACTER_ATTRIBUTE_INVERSE) != 0);
        int visualBack = reverseVideoHere ? foreColor : backColor;
        mTextPaint.setColor(visualBack);
        mTextPaint.setStyle(Paint.Style.FILL);
        canvas.drawRect(left, heightOffset - mFontLineSpacing, left + runWidthColumns * mFontWidth, heightOffset, mTextPaint);

        // Draw the composing text like a normal run (same font/scaling/colors/underline), but
        // without the cursor block (cursor == 0).
        drawTextRun(canvas, text, palette, heightOffset, cursorCol, runWidthColumns, start, len, mes,
            0, 0, style, reverseVideo);

        // Draw the IME pre-edit cursor as a thin vertical bar at the composing offset, so
        // in-composition cursor movement (the IME's Selection within the composing span) is
        // visible, like GNOME-terminal.
        if (cursorOffsetInChars >= 0 && cursorOffsetInChars <= len) {
            int colsBefore = 0;
            for (int i = 0; i < cursorOffsetInChars; ) {
                char c = text[start + i];
                int chars = (Character.isHighSurrogate(c) && i + 1 < len && Character.isLowSurrogate(text[start + i + 1])) ? 2 : 1;
                int w = WcWidth.width(text, start + i, end);
                if (w < 0) w = 0;
                colsBefore += w;
                i += chars;
            }
            float cursorX = left + colsBefore * mFontWidth;
            float barW = Math.max(2.0f, mFontWidth * 0.12f);
            mTextPaint.setColor(reverseVideoHere ? backColor : foreColor);
            mTextPaint.setStyle(Paint.Style.FILL);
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
