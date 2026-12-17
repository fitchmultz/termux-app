package com.termux.view;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.HardwareRenderer;
import android.graphics.Paint;
import android.graphics.RenderNode;
import android.graphics.Typeface;

import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalOutput;
import com.termux.terminal.TextStyle;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.util.ReflectionHelpers;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;
import static org.robolectric.util.ReflectionHelpers.ClassParameter.from;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class TerminalRendererTest {
    private static final int WIDTH = 320, HEIGHT = 160;
    private final TerminalRenderer renderer = new TerminalRenderer(18, Typeface.MONOSPACE);
    private final TerminalEmulator terminal = newTerminal();

    static TerminalEmulator newTerminal() {
        return new TerminalEmulator(new TerminalOutput() {
            @Override public void write(byte[] data, int offset, int count) {}
            @Override public void titleChanged(String oldTitle, String newTitle) {}
            @Override public void onCopyTextToClipboard(String text) {}
            @Override public void onPasteTextFromClipboard() {}
            @Override public void onBell() {}
            @Override public void onColorsChanged() {}
        }, 24, 5, 11, 22, 100, null);
    }

    static void append(TerminalEmulator terminal, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        terminal.append(bytes, bytes.length);
    }

    private Bitmap frame(boolean hardware, int top) {
        if (!hardware) {
            Bitmap pixels = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
            drawFrame(new Canvas(pixels), top);
            return pixels;
        }
        RenderNode root = new RenderNode("Frame");
        root.setPosition(0, 0, WIDTH, HEIGHT);
        drawFrame(root.beginRecording(), top);
        root.endRecording();
        // Robolectric implements this platform screenshot helper via HardwareRenderer + ImageReader.
        return ReflectionHelpers.callStaticMethod(HardwareRenderer.class, "createHardwareBitmap",
            from(RenderNode.class, root), from(int.class, WIDTH), from(int.class, HEIGHT));
    }

    private void drawFrame(Canvas canvas, int top) {
        canvas.drawColor(0xff101020);
        renderer.render(terminal, canvas, top, 1, 2, 2, 5);
    }

    @Test public void inverseTextOnReverseVideoHasContrastingPixelsOnBothCanvases() {
        append(terminal, "\033[?5h\033[7mM \033[0m");
        int foreground = terminal.getPalette()[TextStyle.COLOR_INDEX_FOREGROUND];
        int background = terminal.getPalette()[TextStyle.COLOR_INDEX_BACKGROUND];
        for (boolean hardware : new boolean[]{false, true}) {
            Bitmap pixels = frame(hardware, 0).copy(Bitmap.Config.ARGB_8888, false);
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

    @Test public void directAndRecordedRowsAgreeThroughEditsScrollAndSynchronizedFrames() {
        append(terminal, "│─╭╰ ●✓\r\n\033[1;3;44mHello\033[0m 界e\u0301❤️\r\n"
            + "\033[4m   \033[9m   \033[0m\r\nabc\r\nend");
        assertFalse(terminal.getScreen().getRowIfAllocated(0).hasNonSimpleChars());
        assertTrue(terminal.getScreen().getRowIfAllocated(1).hasNonSimpleChars());
        Bitmap direct = frame(false, 0);
        assertTrue(direct.sameAs(frame(true, 0)));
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

    @Test public void scrollingRepositionsTheSameUnclippedNodesAndRecyclesOnlyTheDepartingRow() {
        class Nodes extends Canvas {
            final List<RenderNode> rows = new ArrayList<>();
            @Override public boolean isHardwareAccelerated() { return true; }
            @Override public void drawRenderNode(RenderNode node) { rows.add(node); }
        }
        append(terminal, "one\r\ntwo\r\nthree\r\nfour\r\nfive");
        Nodes first = new Nodes(), second = new Nodes();
        renderer.render(terminal, first, 0, -1, -1, -1, -1);
        assertEquals(5, first.rows.size());
        RenderNode two = first.rows.get(1);
        float oldTop = two.getTranslationY();
        assertFalse(two.getClipToBounds());
        // Mark the display list itself: reusing just the RenderNode object but recording
        // the row again on scroll would silently erase the marker.
        Paint marker = new Paint();
        marker.setColor(0xff12ab34);
        two.beginRecording().drawRect(0, 0, 4, 4, marker);
        two.endRecording();
        append(terminal, "\r\nsix");
        renderer.render(terminal, second, 0, -1, -1, -1, -1);
        assertSame(two, second.rows.get(0));
        assertEquals(oldTop - renderer.getFontLineSpacing(), two.getTranslationY(), 0);
        assertSame(first.rows.get(0), second.rows.get(4));
        assertEquals(marker.getColor(), frame(true, 0).getPixel(1, (int) two.getTranslationY() + 1));
        two.discardDisplayList();
        assertTrue(frame(false, 0).sameAs(frame(true, 0)));
    }

    @Test public void mergedBackgroundPreservesItalicOverhangIntoTheNextBoldRun() {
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

    @Test public void adjacentBackgroundsMergeAndOnlyDecoratedOrCursorSpacesDraw() {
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
}
