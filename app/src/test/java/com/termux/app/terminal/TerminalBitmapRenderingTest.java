package com.termux.app.terminal;

import android.app.Application;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;

import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalOutput;
import com.termux.terminal.TextStyle;
import com.termux.view.TerminalRenderer;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application.class)
public class TerminalBitmapRenderingTest {
    private static final int BLUE = 0xff184080;
    private static final int SELECTION = 0x60ffcc00;
    private static final int CURSOR = 0x6000ff88;
    private final TerminalRenderer renderer = new TerminalRenderer(16, Typeface.MONOSPACE);
    private final int width = (int) renderer.getFontWidth();
    private final int height = renderer.getFontLineSpacing();
    private final TerminalEmulator terminal = new TerminalEmulator(new TerminalOutput() {
        @Override public void write(byte[] data, int offset, int count) {}
        @Override public void titleChanged(String oldTitle, String newTitle) {}
        @Override public void onCopyTextToClipboard(String text) {}
        @Override public void onPasteTextFromClipboard() {}
        @Override public void onBell() {}
        @Override public void onColorsChanged() {}
    }, 16, 5, width, height, 100, null);
    private final TerminalBuffer screen = terminal.getScreen();
    private int top;
    private int draws;

    @Before public void setUp() {
        Paint paint = new Paint();
        paint.setTypeface(Typeface.MONOSPACE);
        paint.setTextSize(16);
        top = 2 * height + (int) Math.ceil(paint.ascent()); // Row 1, below the renderer's top padding.
        append("\033[?25l\033[2;9H\033]10;#ffcc00\007\033]12;#00ff88\007");
    }

    private void append(String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        terminal.append(bytes, bytes.length);
    }

    private void image(int columns, int rows, int color) {
        Bitmap bitmap = Bitmap.createBitmap(columns * width, rows * height, Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(color);
        if (color == 0) {
            for (int y = 0; y < bitmap.getHeight(); y++)
                for (int x = 0; x < bitmap.getWidth(); x++)
                    bitmap.setPixel(x, y, 0xff000000 | (x << 16) | y);
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes));
        screen.addTerminalBitmapForImage(bytes.toByteArray(), 2, 1, width, height, -1, -1, false);
        assertTrue(TextStyle.isTerminalBitmap(screen.getStyleAt(1, 2)));
    }

    private Bitmap render() { return render(-1, -1); }

    private Bitmap render(int start, int end) {
        Bitmap frame = Bitmap.createBitmap(16 * width, 6 * height, Bitmap.Config.ARGB_8888);
        draws = 0;
        Canvas canvas = new Canvas(frame) {
            @Override public void drawBitmap(Bitmap bitmap, Rect src, RectF dst, Paint paint) {
                draws++;
                super.drawBitmap(bitmap, src, dst, paint);
            }
        };
        renderer.render(terminal, canvas, 0, 1, 1, start, end);
        return frame;
    }

    /** Reference rendering: draw every image cell independently over the text-only frame. */
    private void assertImageRuns(Bitmap expected, int count) {
        Canvas canvas = new Canvas(expected);
        for (int row = 1; row <= 3; row++) {
            for (int col = 2; col < 14; col++) {
                long style = screen.getStyleAt(row, col);
                if (!TextStyle.isTerminalBitmap(style)) continue;
                int x = col * width, y = top + (row - 1) * height;
                canvas.drawBitmap(screen.getSixelBitmap(style), screen.getSixelRect(style),
                    new RectF(x, y, x + width, y + height), null);
            }
        }
        assertTrue("Pixels must match per-cell rendering", expected.sameAs(render()));
        assertEquals(count, draws);
    }

    @Test public void drawsTwelveByThreeImageOncePerRow() {
        Bitmap blank = render();
        image(12, 3, 0);
        assertImageRuns(blank, 3);
    }

    @Test public void textSplitsARowAndWideEmojiSurviveOnBothSides() {
        String link = "\033[2;9H\033]8;;https://example.org\007X\033]8;;\007";
        append("\033[2;1H\u2764\ufe0f\033[2;15H\ud83d\ude80" + link);
        Bitmap text = render();
        image(12, 3, 0);
        append(link);
        assertImageRuns(text, 4);
        assertEquals("https://example.org", terminal.getHyperlinkAt(8, 1));
    }

    @Test public void adjacentImagesAndDiscontinuousSourceCoordinatesSplitRuns() {
        Bitmap blank = render();
        image(12, 3, 0);
        image(4, 1, BLUE); // Different image, but the next cell still has the expected X and Y.
        screen.blockCopy(2, 2, 2, 1, 6, 2); // Same source row, jump back to X=0.
        screen.blockCopy(6, 2, 2, 1, 2, 3); // Same X sequence, different source row.
        assertImageRuns(blank, 2 + 3 + 2);
    }

    @Test public void synchronizedFrameKeepsTheCompletedBitmap() {
        image(12, 3, BLUE);
        Bitmap completed = render();
        append("\033[?2026h\033[2J");
        image(12, 3, 0xffff0000);
        assertTrue(completed.sameAs(render()));
        assertEquals(3, draws);
        append("\033[?2026l");
        assertEquals(0xffff0000, render().getPixel(3 * width, top));
    }

    private void tint(Bitmap frame, int color, int left, int y, int right, int bottom) {
        Paint paint = new Paint();
        paint.setColor(color);
        new Canvas(frame).drawRect(left, y, right, bottom, paint);
    }

    @Test public void selectionTintsOnlyTwoMiddleCellsAndHiddenCursorAddsNothing() {
        image(12, 1, BLUE);
        Bitmap expected = render();
        assertEquals(BLUE, expected.getPixel(8 * width, top));
        tint(expected, SELECTION, 7 * width, top, 9 * width, top + height);
        assertTrue(expected.sameAs(render(7, 8)));
        assertEquals(1, draws);
    }

    @Test public void cursorShapesCoverOnlyTheirPartOfTheImage() {
        image(12, 1, BLUE);
        Bitmap hidden = render();
        for (int shape : new int[]{2, 4, 6}) {
            append("\033[?25h\033[" + shape + " q");
            Bitmap expected = hidden.copy(Bitmap.Config.ARGB_8888, true);
            // At 16px the underline and bar both use the two-pixel minimum.
            tint(expected, CURSOR, 8 * width, shape == 4 ? top + height - 2 : top,
                shape == 6 ? 8 * width + 2 : 9 * width, top + height);
            assertTrue("DECSCUSR " + shape, expected.sameAs(render()));
        }
        append("\033[?25l");
        assertTrue(hidden.sameAs(render()));
    }

    @Test public void selectedBarCursorBecomesABlockAboveTheSelection() {
        image(12, 1, BLUE);
        Bitmap expected = render();
        tint(expected, SELECTION, 7 * width, top, 9 * width, top + height);
        tint(expected, CURSOR, 8 * width, top, 9 * width, top + height);
        append("\033[?25h\033[6 q");
        assertTrue(expected.sameAs(render(7, 8)));
    }

    @Test public void missingBitmapStillShowsSelectionAndCursor() {
        screen.setChar(7, 1, '+', TextStyle.encodeTerminalBitmap(0xffff, 0, 0));
        screen.setChar(8, 1, '+', TextStyle.encodeTerminalBitmap(0xffff, 1, 0));
        Bitmap expected = render();
        assertEquals(0, draws);
        tint(expected, SELECTION, 7 * width, top, 8 * width, top + height);
        tint(expected, CURSOR, 8 * width, top, 9 * width, top + height);
        append("\033[?25h");
        assertTrue(expected.sameAs(render(7, 7)));
    }

    @Test public void synchronizedOverlaysUseCompletedCursorAndPalette() {
        image(12, 1, BLUE);
        Bitmap expected = render();
        tint(expected, SELECTION, 7 * width, top, 8 * width, top + height);
        tint(expected, CURSOR, 8 * width, top, 9 * width, top + height);
        append("\033[?25h\033[?2026h\033[2;4H\033[6 q\033]10;#112233\007\033]12;#abcdef\007");
        assertEquals(3, terminal.getCursorCol());
        assertTrue(expected.sameAs(render(7, 7)));
        append("\033[?2026l");
        assertFalse(expected.sameAs(render(7, 7)));
    }
}
