package com.termux.view;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.HardwareRenderer;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.RenderNode;
import android.graphics.Typeface;

import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TextStyle;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.util.ReflectionHelpers;

import java.util.ArrayList;
import java.util.List;

import static com.termux.view.TerminalViewTestSupport.append;
import static com.termux.view.TerminalViewTestSupport.newTerminal;
import static org.junit.Assert.*;
import static org.robolectric.util.ReflectionHelpers.ClassParameter.from;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class TerminalRendererTest {
    private static final int WIDTH = 320, HEIGHT = 160;
    private final TerminalRenderer renderer = new TerminalRenderer(18, Typeface.MONOSPACE);
    private final TerminalEmulator terminal = newTerminal();

    private static final class HardwareCapture extends Canvas {
        final List<RenderNode> rows = new ArrayList<>();

        @Override
        public boolean isHardwareAccelerated() {
            return true;
        }

        @Override
        public void drawRenderNode(RenderNode node) {
            rows.add(node);
        }
    }

    private static Bitmap renderSoftware(TerminalRenderer renderer, TerminalEmulator terminal,
                                         int top, int selY1, int selY2, int selX1, int selX2) {
        Bitmap pixels = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(pixels);
        canvas.drawColor(0xff101020);
        renderer.render(terminal, canvas, top, selY1, selY2, selX1, selX2);
        return pixels;
    }

    private static Bitmap renderHardware(TerminalRenderer renderer, TerminalEmulator terminal,
                                         int top, int selY1, int selY2, int selX1, int selX2) {
        RenderNode root = new RenderNode("Frame");
        root.setPosition(0, 0, WIDTH, HEIGHT);
        Canvas recording = root.beginRecording();
        recording.drawColor(0xff101020);
        renderer.render(terminal, recording, top, selY1, selY2, selX1, selX2);
        root.endRecording();
        // Robolectric implements this platform screenshot helper via HardwareRenderer + ImageReader.
        Bitmap hardware = ReflectionHelpers.callStaticMethod(HardwareRenderer.class, "createHardwareBitmap",
            from(RenderNode.class, root), from(int.class, WIDTH), from(int.class, HEIGHT));
        return hardware.copy(Bitmap.Config.ARGB_8888, false);
    }

    private static void stampMarker(RenderNode node, int color) {
        Paint marker = new Paint();
        marker.setColor(color);
        Canvas c = node.beginRecording();
        c.drawRect(0, 0, 6, 6, marker);
        node.endRecording();
    }

    private Bitmap frame(boolean hardware, int top) {
        return hardware
            ? renderHardware(renderer, terminal, top, 1, 2, 2, 5)
            : renderSoftware(renderer, terminal, top, 1, 2, 2, 5);
    }

    @Test
    public void inverseTextOnReverseVideoHasContrastingPixelsOnBothCanvases() {
        append(terminal, "\033[?5h\033[7mM \033[0m");
        int foreground = terminal.getPalette()[TextStyle.COLOR_INDEX_FOREGROUND];
        int background = terminal.getPalette()[TextStyle.COLOR_INDEX_BACKGROUND];
        for (boolean hardware : new boolean[]{false, true}) {
            Bitmap pixels = frame(hardware, 0);
            int top = renderer.mFontLineSpacingAndAscent;
            assertEquals(foreground, pixels.getPixel(100, top + 2));
            assertEquals(background, pixels.getPixel((int) (1.5f * renderer.mFontWidth), top + 2));
            boolean ink = false;
            for (int y = top; y < top + renderer.mFontLineSpacing; y++)
                for (int x = 0; x < (int) renderer.mFontWidth; x++)
                    ink |= pixels.getPixel(x, y) != background;
            assertTrue(ink);
        }
    }

    @Test
    public void selectionRemainsContrastingUnderReverseVideo() {
        append(terminal, "\033[?25l\033[?5hhello world");
        int fg = terminal.getPalette()[TextStyle.COLOR_INDEX_FOREGROUND];
        int bg = terminal.getPalette()[TextStyle.COLOR_INDEX_BACKGROUND];
        assertNotEquals(fg, bg);

        Bitmap sw = renderSoftware(renderer, terminal, 0, 0, 0, 0, 4);
        Bitmap hw = renderHardware(renderer, terminal, 0, 0, 0, 0, 4);
        assertTrue("Software and hardware rendering must agree under reverse video selection", sw.sameAs(hw));

        int top = renderer.mFontLineSpacingAndAscent;
        assertEquals(fg, sw.getPixel((int) (5.5f * renderer.mFontWidth), top + 2));
        int selectedBgCount = 0;
        int selectedFgCount = 0;
        for (int y = top; y < top + renderer.mFontLineSpacing; y++) {
            for (int x = 0; x < (int) renderer.mFontWidth; x++) {
                int px = sw.getPixel(x, y);
                if (px == bg) selectedBgCount++;
                else if (px == fg) selectedFgCount++;
            }
        }
        assertTrue("Selected cell under reverse video must have background-colored backdrop", selectedBgCount > 0);
        assertTrue("Selected glyph under reverse video must have contrasting ink", selectedFgCount > 0);
        assertNotEquals(sw.getPixel((int) (0.5f * renderer.mFontWidth), top + 1),
            sw.getPixel((int) (7.5f * renderer.mFontWidth), top + 1));
    }

    @Test
    public void directAndRecordedRowsAgreeThroughEditsScrollAndSynchronizedFrames() {
        append(terminal, "│─╭╰ ●✓\r\n\033[1;3;44mHello\033[0m 界e\u0301❤️\r\n"
            + "\033[4m   \033[9m   \033[0m\r\nabc\r\nend");
        assertFalse(terminal.getScreen().getRowIfAllocated(0).hasNonSimpleChars());
        assertTrue(terminal.getScreen().getRowIfAllocated(1).hasNonSimpleChars());
        Bitmap direct = frame(false, 0);
        assertTrue(direct.sameAs(frame(true, 0)));
        append(terminal, "\033[1;1Hedit\033[2;4H");
        Bitmap edited = frame(true, 0);
        assertFalse(direct.sameAs(edited));
        assertTrue(edited.sameAs(frame(false, 0)));
        append(terminal, "\033]10;#33ff88\007\033[?5h\033[5;1H\r\nlast");
        assertTrue(frame(false, -1).sameAs(frame(true, -1)));
        append(terminal, "\033[?2026h");
        Bitmap frozen = frame(true, 0);
        append(terminal, "\033[2Jpending");
        assertTrue(frozen.sameAs(frame(true, 0)));
        append(terminal, "\033[?2026l");
        assertFalse(frozen.sameAs(frame(true, 0)));
        assertTrue(frame(false, 0).sameAs(frame(true, 0)));
    }

    @Test
    public void scrollingRepositionsTheSameUnclippedNodesAndRecyclesOnlyTheDepartingRow() {
        append(terminal, "one\r\ntwo\r\nthree\r\nfour\r\nfive");
        HardwareCapture first = new HardwareCapture(), second = new HardwareCapture();
        renderer.render(terminal, first, 0, -1, -1, -1, -1);
        assertEquals(5, first.rows.size());
        RenderNode two = first.rows.get(1);
        float oldTop = two.getTranslationY();
        assertFalse(two.getClipToBounds());
        // Mark the display list itself: reusing just the RenderNode object while re-recording
        // the row on scroll would silently erase the marker.
        int markerColor = 0xff12ab34;
        stampMarker(two, markerColor);
        append(terminal, "\r\nsix");
        renderer.render(terminal, second, 0, -1, -1, -1, -1);
        assertSame(two, second.rows.get(0));
        assertEquals(oldTop - renderer.getFontLineSpacing(), two.getTranslationY(), 0);
        assertSame(first.rows.get(0), second.rows.get(4));
        assertEquals(markerColor,
            renderHardware(renderer, terminal, 0, -1, -1, -1, -1).getPixel(1, (int) two.getTranslationY() + 1));
        two.discardDisplayList();
        assertTrue(renderSoftware(renderer, terminal, 0, -1, -1, -1, -1)
            .sameAs(renderHardware(renderer, terminal, 0, -1, -1, -1, -1)));
    }

    @Test
    public void synchronizedFrameKeepsUnchangedRowRenderNodesAlive() {
        append(terminal, "one\r\ntwo\r\nthree\r\nfour\r\nfive");
        HardwareCapture initial = new HardwareCapture();
        renderer.render(terminal, initial, 0, -1, -1, -1, -1);
        assertEquals(5, initial.rows.size());

        RenderNode rowOne = initial.rows.get(1);
        int markerColor = 0xff22cc44;
        stampMarker(rowOne, markerColor);

        // Enter DEC 2026 synchronized output and mutate only row 0 in the live buffer.
        append(terminal, "\033[?2026h\033[1;1HEDIT");
        assertTrue(terminal.isSynchronizedOutputActive());
        assertNotSame(terminal.getScreen(), terminal.getRendererState().getScreen());

        HardwareCapture duringSync = new HardwareCapture();
        renderer.render(terminal, duringSync, 0, -1, -1, -1, -1);
        assertSame("Unchanged row must keep its RenderNode across snapshot wrapper switch",
            rowOne, duringSync.rows.get(1));
        Bitmap duringPixels = renderHardware(renderer, terminal, 0, -1, -1, -1, -1);
        assertEquals("Display list must not have been re-recorded on sync enter",
            markerColor, duringPixels.getPixel(2, (int) rowOne.getTranslationY() + 2));

        // Exit DEC 2026: live screen wrapper returns, row 0 changed, row 1 is untouched.
        append(terminal, "\033[?2026l");
        HardwareCapture afterSync = new HardwareCapture();
        renderer.render(terminal, afterSync, 0, -1, -1, -1, -1);
        assertSame("Unchanged row must keep its RenderNode across sync exit",
            rowOne, afterSync.rows.get(1));
        Bitmap afterPixels = renderHardware(renderer, terminal, 0, -1, -1, -1, -1);
        assertEquals("Display list must still remain intact on unchanged row after sync exit",
            markerColor, afterPixels.getPixel(2, (int) rowOne.getTranslationY() + 2));

        rowOne.discardDisplayList();
        assertTrue(renderSoftware(renderer, terminal, 0, -1, -1, -1, -1)
            .sameAs(renderHardware(renderer, terminal, 0, -1, -1, -1, -1)));
    }

    @Test
    public void cursorStyleChangeOnlyReRecordsTheCursorRow() {
        append(terminal, "one\r\ntwo\r\nthree\r\nfour\r\nfive\033[5;1H\033[2 q");
        HardwareCapture first = new HardwareCapture();
        renderer.render(terminal, first, 0, -1, -1, -1, -1);
        assertEquals(5, first.rows.size());

        int markerColor = 0xff33bb55;
        for (RenderNode node : first.rows) {
            stampMarker(node, markerColor);
        }

        append(terminal, "\033[6 q");
        Bitmap pixels = renderHardware(renderer, terminal, 0, -1, -1, -1, -1);
        for (int i = 0; i < 4; i++) {
            int y = (int) first.rows.get(i).getTranslationY() + 2;
            assertEquals("Non-cursor row " + i + " must not be re-recorded on DECSCUSR change",
                markerColor, pixels.getPixel(2, y));
        }
        int cursorRowY = (int) first.rows.get(4).getTranslationY() + 2;
        assertNotEquals("Cursor row must be re-recorded on DECSCUSR change",
            markerColor, pixels.getPixel(2, cursorRowY));
    }

    @Test
    public void mergedBackgroundPreservesItalicOverhangIntoTheNextBoldRun() {
        append(terminal, "\033[?25l\033[48;2;16;32;48;38;2;255;255;255;3mW\033[23;1m.");
        Bitmap actual = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
        class CountingCanvas extends Canvas {
            int backgrounds;
            CountingCanvas() { super(actual); }
            @Override public void drawRect(float l, float t, float r, float b, Paint p) {
                backgrounds++;
                super.drawRect(l, t, r, b, p);
            }
        }
        CountingCanvas canvas = new CountingCanvas();
        renderer.render(terminal, canvas, 0, -1, -1, -1, -1);
        assertEquals(1, canvas.backgrounds);

        // Independent reference: paint the whole span first, then draw both glyphs unclipped.
        Bitmap expected = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
        Canvas reference = new Canvas(expected);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setTypeface(Typeface.MONOSPACE);
        paint.setTextSize(renderer.mTextSize);
        float cell = renderer.mFontWidth;
        int top = renderer.mFontLineSpacingAndAscent, baseline = renderer.mFontLineSpacing;
        int background = 0xff102030;
        paint.setColor(background);
        reference.drawRect(0, top, 2 * cell, top + baseline, paint);
        paint.setColor(0xffffffff);
        paint.setTextSkewX(-0.35f);
        reference.drawText("W", 0, baseline, paint);
        boolean overhang = false;
        for (int y = top; y < baseline; y++)
            overhang |= expected.getPixel((int) Math.ceil(cell), y) != background;
        assertTrue("The italic glyph must cross the cell boundary", overhang);
        paint.setTextSkewX(0);
        paint.setFakeBoldText(true);
        reference.drawText(".", cell, baseline, paint);
        assertTrue(expected.sameAs(actual));
        assertTrue(frame(false, 0).sameAs(frame(true, 0)));
    }

    @Test
    public void adjacentBackgroundChangePreservesItalicGlyphOverhang() {
        int leftBg = 0xff102030;
        int rightBg = 0xff50141e;
        append(terminal, "\033[?25l\033[48;2;16;32;48;38;2;255;255;255;3mW\033[23;48;2;80;20;30m ");

        Bitmap actual = renderSoftware(renderer, terminal, 0, -1, -1, -1, -1);
        Bitmap hw = renderHardware(renderer, terminal, 0, -1, -1, -1, -1);
        assertTrue("Software and hardware rendering must agree", actual.sameAs(hw));

        int top = renderer.mFontLineSpacingAndAscent;
        int col1Start = (int) Math.ceil(renderer.mFontWidth);
        int col1End = (int) Math.floor(2 * renderer.mFontWidth);
        boolean sawOverhang = false;
        boolean sawRightBg = false;
        for (int y = top; y < top + renderer.mFontLineSpacing; y++) {
            for (int x = col1Start; x < col1End; x++) {
                int px = actual.getPixel(x, y);
                if (px == rightBg) sawRightBg = true;
                else if (px != leftBg) sawOverhang = true;
            }
        }
        assertTrue("Second cell must still paint its distinct background", sawRightBg);
        assertTrue("Italic overhang into adjacent cell with different background must survive", sawOverhang);
    }

    @Test
    public void adjacentBackgroundsMergeAndOnlyDecoratedOrCursorSpacesDraw() {
        class Runs extends Canvas {
            int rectangles;
            final List<String> text = new ArrayList<>();
            @Override public void drawRect(float l, float t, float r, float b, Paint p) { rectangles++; }
            @Override public void drawTextRun(char[] chars, int index, int count, int contextStart,
                                              int contextCount, float x, float y, boolean rtl, Paint p) {
                text.add(new String(chars, index, count));
            }
        }
        append(terminal, "\033[4 q\033[44m  \033[31mA\033[32mB\033[4m  \033[24;9m   \033[0m");
        Runs canvas = new Runs();
        renderer.render(terminal, canvas, 0, -1, -1, -1, -1);
        assertEquals(List.of("A", "B", "  ", "   ", " "), canvas.text);
        assertEquals(2, canvas.rectangles); // One background and the cursor.
    }

    @Test
    public void composingPreviewOnWideGlyphAnchorsToLeadAndMasksFullWideCell() {
        int leadBg = 0xff401060;
        int staleTrailBg = 0xffff0000;
        int cursorColor = 0xff00ff88;
        append(terminal, "\033]12;#00ff88\007");
        append(terminal, "\033[48;2;255;0;0m      \033[1;3H\033[38;2;0;255;0;48;2;64;16;96m界\033[0m");

        // Cursor on trailing cell (col 3) of wide glyph.
        append(terminal, "\033[1;4H");
        assertEquals(3, terminal.getCursorCol());

        Bitmap trailFrame = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
        Canvas trailCanvas = new Canvas(trailFrame);
        trailCanvas.drawColor(0xff101020);
        renderer.render(terminal, trailCanvas, 0, -1, -1, -1, -1, true);
        char[] narrowPreview = "a".toCharArray();
        renderer.renderComposingText(terminal.getRendererState(), trailCanvas, 0, narrowPreview, 0, 1, 1);

        int top = renderer.mFontLineSpacingAndAscent;
        int col2Start = (int) Math.ceil(2 * renderer.mFontWidth);
        int col3End = (int) Math.floor(4 * renderer.mFontWidth);
        boolean sawLeadBgInCol2 = false;
        boolean sawLeadBgInCol3 = false;
        for (int y = top; y < top + renderer.mFontLineSpacing; y++) {
            for (int x = col2Start; x < col3End; x++) {
                int px = trailFrame.getPixel(x, y);
                assertNotEquals("Trail cell stale style must not leak into preview", staleTrailBg, px);
                assertNotEquals("Underlying 2-column block cursor must be fully masked", cursorColor, px);
                if (px == leadBg) {
                    if (x < (int) (3 * renderer.mFontWidth)) sawLeadBgInCol2 = true;
                    else sawLeadBgInCol3 = true;
                }
            }
        }
        assertTrue("Lead column (col 2) must be masked with lead cell background", sawLeadBgInCol2);
        assertTrue("Trail column (col 3) must be masked with lead cell background", sawLeadBgInCol3);

        // Cursor on lead cell (col 2) of wide glyph with 1-column composing preview.
        append(terminal, "\033[1;3H");
        assertEquals(2, terminal.getCursorCol());

        Bitmap leadFrame = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
        Canvas leadCanvas = new Canvas(leadFrame);
        leadCanvas.drawColor(0xff101020);
        renderer.render(terminal, leadCanvas, 0, -1, -1, -1, -1, true);
        renderer.renderComposingText(terminal.getRendererState(), leadCanvas, 0, narrowPreview, 0, 1, -1);

        for (int y = top; y < top + renderer.mFontLineSpacing; y++) {
            for (int x = (int) Math.ceil(3 * renderer.mFontWidth); x < col3End; x++) {
                assertEquals("Trailing half of wide glyph must be masked cleanly", leadBg, leadFrame.getPixel(x, y));
            }
        }
    }

    @Test
    public void composingPreeditCursorBarMatchesScaledPrefixAdvance() {
        // Use SANS_SERIF so 'i' and 'W' have drastically different glyph advances.
        TerminalRenderer proportional = new TerminalRenderer(24, Typeface.SANS_SERIF);
        append(terminal, "\033[1;3H");

        char[] chars = "iiiW".toCharArray();
        int cursorOffset = 3; // Between "iii" and "W".

        Paint measure = new Paint();
        measure.setTypeface(Typeface.SANS_SERIF);
        measure.setAntiAlias(true);
        measure.setTextSize(24);
        float totalAdvance = measure.measureText(chars, 0, chars.length);
        float prefixAdvance = measure.getRunAdvance(chars, 0, chars.length, 0, chars.length, false, cursorOffset);
        float expectedScale = (4f * proportional.mFontWidth) / totalAdvance;
        float left = 2 * proportional.mFontWidth;
        float expectedCursorX = left + prefixAdvance * expectedScale;
        float naiveCursorX = left + 3f * proportional.mFontWidth;
        assertTrue("Test setup requires measured scaled prefix to diverge from naive column count",
            Math.abs(expectedCursorX - naiveCursorX) > 2.0f);

        List<RectF> rects = new ArrayList<>();
        Canvas spy = new Canvas(Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)) {
            @Override
            public void drawRect(float l, float t, float r, float b, Paint p) {
                rects.add(new RectF(l, t, r, b));
                super.drawRect(l, t, r, b, p);
            }
        };
        proportional.renderComposingText(terminal.getRendererState(), spy, 0, chars, 0, chars.length, cursorOffset);
        assertEquals("Expected mask rect and pre-edit cursor bar rect", 2, rects.size());
        assertEquals("Pre-edit cursor bar X must match scaled prefix advance",
            expectedCursorX, rects.get(1).left, 0.25f);
    }

    @Test
    public void composingPreeditCursorBarAppliesDimColorWhenCellIsDim() {
        // Truecolor RGB(240, 180, 120) with SGR 2 (DIM) -> dimmed RGB(160, 120, 80) = 0xffa07850.
        append(terminal, "\033[38;2;240;180;120;2m \033[1;1H");
        char[] chars = "ab".toCharArray();

        List<Integer> rectColors = new ArrayList<>();
        Canvas spy = new Canvas(Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)) {
            @Override
            public void drawRect(float l, float t, float r, float b, Paint p) {
                rectColors.add(p.getColor());
                super.drawRect(l, t, r, b, p);
            }
        };
        renderer.renderComposingText(terminal.getRendererState(), spy, 0, chars, 0, chars.length, 1);
        assertEquals("Expected background mask and pre-edit cursor bar", 2, rectColors.size());
        assertEquals("Pre-edit cursor bar must use dimmed RGB foreground", 0xffa07850, (int) rectColors.get(1));

        rectColors.clear();
        append(terminal, "\033[0;38;2;240;180;120m \033[1;1H");
        renderer.renderComposingText(terminal.getRendererState(), spy, 0, chars, 0, chars.length, 1);
        assertEquals(2, rectColors.size());
        assertEquals(0xfff0b478, (int) rectColors.get(1));
    }
}
