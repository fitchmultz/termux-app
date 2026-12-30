package com.termux.view;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.HardwareRenderer;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.RenderNode;
import android.graphics.Typeface;
import android.os.Looper;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.ViewConfiguration;

import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TextStyle;
import com.termux.view.TerminalTextInputDetector.TextInputRegion;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.util.ReflectionHelpers;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static com.termux.view.TerminalRendererTest.append;
import static com.termux.view.TerminalRendererTest.newTerminal;
import static com.termux.view.TerminalTextInputDetector.RegionKind.BORDERED_EDITOR;
import static com.termux.view.TerminalTextInputDetector.RegionKind.BOXED_INPUT;import static com.termux.view.TerminalTextInputDetector.RegionKind.EMBEDDED_PROMPT;
import static com.termux.view.TerminalTextInputDetector.detectActiveTextInputRegion;
import static com.termux.view.TerminalTextInputDetector.isReplyActionTap;
import static com.termux.view.TerminalTextInputDetector.shouldInterceptMouseTrackedTap;
import static org.junit.Assert.*;
import static org.robolectric.util.ReflectionHelpers.ClassParameter.from;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class TerminalRendererAndGestureHardeningTest {
    private static final int WIDTH = 320, HEIGHT = 160;
    private static final String CARET = "\033[?25l\033[7m \033[0m";
    private static final String RULE = "─".repeat(16);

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

    private static Bitmap renderHardware(TerminalRenderer renderer, TerminalEmulator terminal,
                                         int top, int selY1, int selY2, int selX1, int selX2) {
        RenderNode root = new RenderNode("Frame");
        root.setPosition(0, 0, WIDTH, HEIGHT);
        Canvas recording = root.beginRecording();
        recording.drawColor(0xff101020);
        renderer.render(terminal, recording, top, selY1, selY2, selX1, selX2);
        root.endRecording();
        Bitmap hardware = ReflectionHelpers.callStaticMethod(HardwareRenderer.class, "createHardwareBitmap",
            from(RenderNode.class, root), from(int.class, WIDTH), from(int.class, HEIGHT));
        return hardware.copy(Bitmap.Config.ARGB_8888, false);
    }

    private static Bitmap renderSoftware(TerminalRenderer renderer, TerminalEmulator terminal,
                                         int top, int selY1, int selY2, int selX1, int selX2) {
        Bitmap pixels = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(pixels);
        canvas.drawColor(0xff101020);
        renderer.render(terminal, canvas, top, selY1, selY2, selX1, selX2);
        return pixels;
    }

    private static void stampMarker(RenderNode node, int color) {
        Paint marker = new Paint();
        marker.setColor(color);
        Canvas c = node.beginRecording();
        c.drawRect(0, 0, 6, 6, marker);
        node.endRecording();
    }

    private static TerminalEmulator screen(int cols, int col, int row, String... lines) {
        TerminalEmulator terminal = newTerminal();
        terminal.resize(cols, lines.length, 11, 22);
        append(terminal, String.join("\r\n", lines) + "\033[" + (row + 1) + ";" + (col + 1) + "H");
        return terminal;
    }

    private static MotionEvent singlePointer(long down, long time, int action, float x, float y) {
        return MotionEvent.obtain(down, time, action, x, y, 0);
    }

    private static MotionEvent twoPointers(long down, long time, int action,
                                           float x0, float y0, float x1, float y1) {
        MotionEvent.PointerProperties p0 = new MotionEvent.PointerProperties();
        p0.id = 0;
        p0.toolType = MotionEvent.TOOL_TYPE_FINGER;
        MotionEvent.PointerProperties p1 = new MotionEvent.PointerProperties();
        p1.id = 1;
        p1.toolType = MotionEvent.TOOL_TYPE_FINGER;
        MotionEvent.PointerCoords c0 = new MotionEvent.PointerCoords();
        c0.x = x0;
        c0.y = y0;
        MotionEvent.PointerCoords c1 = new MotionEvent.PointerCoords();
        c1.x = x1;
        c1.y = y1;
        return MotionEvent.obtain(down, time, action, 2,
            new MotionEvent.PointerProperties[]{p0, p1},
            new MotionEvent.PointerCoords[]{c0, c1},
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
    }

    // S13-1: RowCache must survive DEC 2026 synchronized-frame screen wrapper switches.
    @Test
    public void synchronizedFrameKeepsUnchangedRowRenderNodesAlive() {
        TerminalRenderer renderer = new TerminalRenderer(18, Typeface.MONOSPACE);
        TerminalEmulator terminal = newTerminal();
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

        // Discard our synthetic marker and verify full frame agrees with software rendering.
        rowOne.discardDisplayList();
        assertTrue(renderSoftware(renderer, terminal, 0, -1, -1, -1, -1)
            .sameAs(renderHardware(renderer, terminal, 0, -1, -1, -1, -1)));
    }

    // S13-2: Selected cells must remain visible under reverse video (\033[?5h).
    @Test
    public void selectionRemainsContrastingUnderReverseVideo() {
        TerminalRenderer renderer = new TerminalRenderer(18, Typeface.MONOSPACE);
        TerminalEmulator terminal = newTerminal();
        append(terminal, "\033[?25l\033[?5hhello world");
        int fg = terminal.getPalette()[TextStyle.COLOR_INDEX_FOREGROUND];
        int bg = terminal.getPalette()[TextStyle.COLOR_INDEX_BACKGROUND];
        assertNotEquals(fg, bg);

        Bitmap sw = renderSoftware(renderer, terminal, 0, 0, 0, 0, 4);
        Bitmap hw = renderHardware(renderer, terminal, 0, 0, 0, 0, 4);
        assertTrue("Software and hardware rendering must agree under reverse video selection", sw.sameAs(hw));

        int top = renderer.mFontLineSpacingAndAscent;
        int selectedSampleX = (int) (0.5f * renderer.mFontWidth);
        int unselectedSampleX = (int) (7.5f * renderer.mFontWidth);
        // Unselected cell (space or blank area of row 0) uses reverse-video fill (fg).
        assertEquals(fg, sw.getPixel((int) (5.5f * renderer.mFontWidth), top + 2));
        // Selected cells must flip back to bg so selection is visibly distinct from unselected cells.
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
        assertNotEquals(sw.getPixel(selectedSampleX, top + 1), sw.getPixel(unselectedSampleX, top + 1));
    }

    // S13-3: Composing preview on a wide glyph must anchor to lead cell and mask full wide cell.
    @Test
    public void composingPreviewOnWideGlyphAnchorsToLeadAndMasksFullWideCell() {
        TerminalRenderer renderer = new TerminalRenderer(18, Typeface.MONOSPACE);
        TerminalEmulator terminal = newTerminal();
        int leadBg = 0xff401060;
        int staleTrailBg = 0xffff0000;
        int cursorColor = 0xff00ff88;
        append(terminal, "\033]12;#00ff88\007");
        // Seed columns 0..5 with stale red background, then write wide glyph at columns 2..3 with purple bg.
        append(terminal, "\033[48;2;255;0;0m      \033[1;3H\033[38;2;0;255;0;48;2;64;16;96m界\033[0m");

        // Case 1: cursor on trailing cell (col 3) of wide glyph.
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

        // Case 2: cursor on lead cell (col 2) of wide glyph with 1-column composing preview.
        append(terminal, "\033[1;3H");
        assertEquals(2, terminal.getCursorCol());

        Bitmap leadFrame = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
        Canvas leadCanvas = new Canvas(leadFrame);
        leadCanvas.drawColor(0xff101020);
        renderer.render(terminal, leadCanvas, 0, -1, -1, -1, -1, true);
        renderer.renderComposingText(terminal.getRendererState(), leadCanvas, 0, narrowPreview, 0, 1, -1);

        for (int y = top; y < top + renderer.mFontLineSpacing; y++) {
            for (int x = (int) Math.ceil(3 * renderer.mFontWidth); x < col3End; x++) {
                int px = leadFrame.getPixel(x, y);
                assertEquals("Trailing half of wide glyph must be masked cleanly", leadBg, px);
            }
        }
    }

    // S13-4: Multi-pointer pinch-to-zoom must not fire scroll, fling, long-press, or tap.
    @Test
    public void multiPointerPinchSuppressesScrollFlingLongPressAndTap() {
        ActivityController<Activity> controller = Robolectric.buildActivity(Activity.class).setup();
        try {
            int[] counts = new int[6]; // down, scroll, fling, scale, up, tap
            boolean[] longPressed = new boolean[1];
            GestureAndScaleRecognizer recognizer = new GestureAndScaleRecognizer(controller.get(),
                new GestureAndScaleRecognizer.Listener() {
                    @Override public boolean onSingleTapUp(MotionEvent e) { counts[5]++; return true; }
                    @Override public boolean onScroll(MotionEvent e2, float dx, float dy) { counts[1]++; return true; }
                    @Override public boolean onFling(MotionEvent e, float vx, float vy) { counts[2]++; return true; }
                    @Override public boolean onScale(float fx, float fy, float scale) { counts[3]++; return true; }
                    @Override public boolean onDown(float x, float y) { counts[0]++; return false; }
                    @Override public boolean onUp(MotionEvent e) { counts[4]++; return false; }
                    @Override public void onLongPress(MotionEvent e) { longPressed[0] = true; }
                });

            long down = SystemClock.uptimeMillis();
            MotionEvent e0 = singlePointer(down, down, MotionEvent.ACTION_DOWN, 100f, 100f);
            recognizer.onTouchEvent(e0);
            e0.recycle();

            MotionEvent e1 = twoPointers(down, down + 10, MotionEvent.ACTION_POINTER_DOWN | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                100f, 100f, 100f, 260f);
            recognizer.onTouchEvent(e1);
            e1.recycle();

            // Pinch apart while translating downward quickly enough to trigger scroll + fling if unsuppressed.
            for (int step = 1; step <= 6; step++) {
                float dy = step * 30f;
                float spread = step * 25f;
                MotionEvent move = twoPointers(down, down + 10 + step * 10L, MotionEvent.ACTION_MOVE,
                    100f, 100f + dy - spread, 100f, 260f + dy + spread);
                recognizer.onTouchEvent(move);
                move.recycle();
            }

            MotionEvent pUp = twoPointers(down, down + 80, MotionEvent.ACTION_POINTER_UP | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                100f, 130f, 100f, 590f);
            recognizer.onTouchEvent(pUp);
            pUp.recycle();

            // Remaining single finger drags slightly before lifting.
            MotionEvent tailMove = singlePointer(down, down + 90, MotionEvent.ACTION_MOVE, 100f, 190f);
            recognizer.onTouchEvent(tailMove);
            tailMove.recycle();

            MotionEvent up = singlePointer(down, down + 100, MotionEvent.ACTION_UP, 100f, 190f);
            recognizer.onTouchEvent(up);
            up.recycle();

            Shadows.shadowOf(Looper.getMainLooper()).idleFor(
                Duration.ofMillis(ViewConfiguration.getLongPressTimeout() + 100L));

            assertTrue("Pinch gesture must still deliver onScale callbacks", counts[3] > 0);
            assertEquals("Pinch gesture must not trigger onScroll", 0, counts[1]);
            assertEquals("Pinch gesture must not trigger onFling", 0, counts[2]);
            assertEquals("Pinch gesture must not trigger onUp", 0, counts[4]);
            assertEquals("Pinch gesture must not trigger onSingleTapUp", 0, counts[5]);
            assertFalse("Pinch gesture must cancel pending long press", longPressed[0]);

            // Subsequent single-finger tap must work normally once pointers lifted.
            long tapDown = SystemClock.uptimeMillis();
            MotionEvent td = singlePointer(tapDown, tapDown, MotionEvent.ACTION_DOWN, 50f, 50f);
            MotionEvent tu = singlePointer(tapDown, tapDown + 15, MotionEvent.ACTION_UP, 50f, 50f);
            recognizer.onTouchEvent(td);
            recognizer.onTouchEvent(tu);
            td.recycle();
            tu.recycle();
            assertEquals("Single-finger tap after pinch must still work", 1, counts[5]);
        } finally {
            controller.close();
        }
    }

    // S13-5: Scale gesture completion must invoke Listener.onScaleEnd().
    @Test
    public void scaleGestureEndInvokesListenerOnScaleEnd() {
        ActivityController<Activity> controller = Robolectric.buildActivity(Activity.class).setup();
        try {
            int[] scaleCounts = new int[2]; // onScale, onScaleEnd
            GestureAndScaleRecognizer recognizer = new GestureAndScaleRecognizer(controller.get(),
                new GestureAndScaleRecognizer.Listener() {
                    @Override public boolean onSingleTapUp(MotionEvent e) { return true; }
                    @Override public boolean onScroll(MotionEvent e2, float dx, float dy) { return true; }
                    @Override public boolean onFling(MotionEvent e, float vx, float vy) { return true; }
                    @Override public boolean onScale(float fx, float fy, float scale) { scaleCounts[0]++; return true; }
                    @Override public void onScaleEnd() { scaleCounts[1]++; }
                    @Override public boolean onDown(float x, float y) { return false; }
                    @Override public boolean onUp(MotionEvent e) { return false; }
                    @Override public void onLongPress(MotionEvent e) {}
                });

            long down = SystemClock.uptimeMillis();
            MotionEvent e0 = singlePointer(down, down, MotionEvent.ACTION_DOWN, 100f, 100f);
            recognizer.onTouchEvent(e0);
            e0.recycle();

            MotionEvent e1 = twoPointers(down, down + 10,
                MotionEvent.ACTION_POINTER_DOWN | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                100f, 100f, 100f, 260f);
            recognizer.onTouchEvent(e1);
            e1.recycle();

            for (int step = 1; step <= 6; step++) {
                float spread = step * 30f;
                MotionEvent move = twoPointers(down, down + 10 + step * 10L, MotionEvent.ACTION_MOVE,
                    100f, 100f - spread, 100f, 260f + spread);
                recognizer.onTouchEvent(move);
                move.recycle();
            }

            assertEquals("onScaleEnd must not fire before pinch ends", 0, scaleCounts[1]);

            MotionEvent pUp = twoPointers(down, down + 80,
                MotionEvent.ACTION_POINTER_UP | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                100f, 100f - 180f, 100f, 260f + 180f);
            recognizer.onTouchEvent(pUp);
            pUp.recycle();

            MotionEvent up = singlePointer(down, down + 90, MotionEvent.ACTION_UP, 100f, 100f - 180f);
            recognizer.onTouchEvent(up);
            up.recycle();

            assertTrue("Pinch gesture must have triggered onScale", scaleCounts[0] > 0);
            assertEquals("Completing pinch gesture must invoke onScaleEnd once", 1, scaleCounts[1]);
        } finally {
            controller.close();
        }
    }

    // S13-6: Adjacent background changes must not erase italic glyph overhang.
    @Test
    public void adjacentBackgroundChangePreservesItalicGlyphOverhang() {
        TerminalRenderer renderer = new TerminalRenderer(18, Typeface.MONOSPACE);
        TerminalEmulator terminal = newTerminal();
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

    // S13-7: Pi Reply action detection must require exact trimmed "Reply" text.
    @Test
    public void replyActionRequiresExactTrimmedReplyLabel() {
        String wideRule = "─".repeat(20);
        TerminalEmulator valid = screen(20, 0, 3, "  Reply  ", "Reply", wideRule, CARET, wideRule);
        TextInputRegion validRegion = detectActiveTextInputRegion(valid);
        assertEquals(new TextInputRegion(BORDERED_EDITOR, 2, 4, 0, 19), validRegion);
        assertTrue(isReplyActionTap(valid, validRegion, 2, 0));
        assertTrue(isReplyActionTap(valid, validRegion, 2, 1));

        TerminalEmulator transcript = screen(20, 0, 3, "Reply sent", "Waiting for Reply", wideRule, CARET, wideRule);
        TextInputRegion transcriptRegion = detectActiveTextInputRegion(transcript);
        assertEquals(new TextInputRegion(BORDERED_EDITOR, 2, 4, 0, 19), transcriptRegion);
        assertFalse("Transcript line 'Reply sent' must not match Reply action",
            isReplyActionTap(transcript, transcriptRegion, 2, 0));
        assertFalse("Transcript line 'Waiting for Reply' must not match Reply action",
            isReplyActionTap(transcript, transcriptRegion, 2, 1));
    }

    // S13-8: Heavy box corners must be recognized identically to light/rounded/double boxes.
    @Test
    public void heavyBorderedBoxIsRecognizedAsBoxedInput() {
        TerminalEmulator terminal = screen(16, 9, 2,
            RULE,
            "  ┏━━━━━━━━━━┓",
            "  ┃ query" + CARET + "   ┃",
            "  ┗━━━━━━━━━━┛",
            RULE);
        assertEquals(new TextInputRegion(BOXED_INPUT, 2, 2, 3, 12), detectActiveTextInputRegion(terminal));
        assertFalse(shouldInterceptMouseTrackedTap(true, terminal, 8, 2));
        assertTrue(shouldInterceptMouseTrackedTap(true, terminal, 2, 2));
        assertTrue(shouldInterceptMouseTrackedTap(true, terminal, 7, 1));
        assertTrue(shouldInterceptMouseTrackedTap(true, terminal, 7, 3));
    }

    // S13-9: Heavy and double tmux pane junctions must scope bordered editors to their pane.
    @Test
    public void heavyAndDoubleTmuxDividersScopeEditorToItsPane() {
        TerminalEmulator heavy = screen(16, 6, 1,
            "foo┣━━━━━━━━┫bar",
            "   ┃x " + CARET + "     ┃   ",
            "   ┣━━━━━━━━┫   ");
        assertEquals(new TextInputRegion(BORDERED_EDITOR, 0, 2, 4, 11), detectActiveTextInputRegion(heavy));
        assertFalse(shouldInterceptMouseTrackedTap(true, heavy, 5, 1));
        assertTrue(shouldInterceptMouseTrackedTap(true, heavy, 2, 1));
        assertTrue(shouldInterceptMouseTrackedTap(true, heavy, 13, 1));

        TerminalEmulator dbl = screen(16, 6, 1,
            "foo╠════════╣bar",
            "   ║x " + CARET + "     ║   ",
            "   ╠════════╣   ");
        assertEquals(new TextInputRegion(BORDERED_EDITOR, 0, 2, 4, 11), detectActiveTextInputRegion(dbl));
        assertFalse(shouldInterceptMouseTrackedTap(true, dbl, 5, 1));
        assertTrue(shouldInterceptMouseTrackedTap(true, dbl, 2, 1));
        assertTrue(shouldInterceptMouseTrackedTap(true, dbl, 13, 1));
    }

    // S13-10: IME pre-edit cursor bar must use measured prefix advance * textScale.
    @Test
    public void composingPreeditCursorBarMatchesScaledPrefixAdvance() {
        // Use SANS_SERIF so 'i' and 'W' have drastically different glyph advances.
        TerminalRenderer renderer = new TerminalRenderer(24, Typeface.SANS_SERIF);
        TerminalEmulator terminal = newTerminal();
        append(terminal, "\033[1;3H");

        String composing = "iiiW";
        char[] chars = composing.toCharArray();
        int cursorOffset = 3; // Between "iii" and "W".

        Paint measure = new Paint();
        measure.setTypeface(Typeface.SANS_SERIF);
        measure.setAntiAlias(true);
        measure.setTextSize(24);
        float totalAdvance = measure.measureText(chars, 0, chars.length);
        float prefixAdvance = measure.getRunAdvance(chars, 0, chars.length, 0, chars.length, false, cursorOffset);
        float expectedScale = (4f * renderer.mFontWidth) / totalAdvance;
        float left = 2 * renderer.mFontWidth;
        float expectedCursorX = left + prefixAdvance * expectedScale;
        float naiveCursorX = left + 3f * renderer.mFontWidth;
        assertTrue("Test setup requires measured scaled prefix to diverge from naive WcWidth column count",
            Math.abs(expectedCursorX - naiveCursorX) > 2.0f);

        List<RectF> rects = new ArrayList<>();
        Canvas spy = new Canvas(Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)) {
            @Override
            public void drawRect(float l, float t, float r, float b, Paint p) {
                rects.add(new RectF(l, t, r, b));
                super.drawRect(l, t, r, b, p);
            }
        };
        renderer.renderComposingText(terminal.getRendererState(), spy, 0, chars, 0, chars.length, cursorOffset);
        assertEquals("Expected mask rect and pre-edit cursor bar rect", 2, rects.size());
        RectF cursorBar = rects.get(1);
        assertEquals("Pre-edit cursor bar X must match scaled prefix advance",
            expectedCursorX, cursorBar.left, 0.25f);
    }

    // R21-12: Mixed light/heavy/double box-drawing junction characters bound tmux panes.
    @Test
    public void mixedWeightBoxDrawingJunctionsScopeBorderedEditorToItsPane() {
        TerminalEmulator mixedHeavy = screen(16, 6, 1,
            "foo┝━━━━━━━━┥bar",
            "   │x " + CARET + "     │   ",
            "   ┿━━━━━━━━╂   ");
        assertEquals(new TextInputRegion(BORDERED_EDITOR, 0, 2, 4, 11), detectActiveTextInputRegion(mixedHeavy));
        assertFalse(shouldInterceptMouseTrackedTap(true, mixedHeavy, 5, 1));
        assertTrue(shouldInterceptMouseTrackedTap(true, mixedHeavy, 2, 1));
        assertTrue(shouldInterceptMouseTrackedTap(true, mixedHeavy, 13, 1));

        TerminalEmulator mixedDouble = screen(16, 6, 1,
            "foo╞════════╡bar",
            "   ╟x " + CARET + "     ╢   ",
            "   ╪════════╫   ");
        assertEquals(new TextInputRegion(BORDERED_EDITOR, 0, 2, 4, 11), detectActiveTextInputRegion(mixedDouble));
        assertFalse(shouldInterceptMouseTrackedTap(true, mixedDouble, 5, 1));
        assertTrue(shouldInterceptMouseTrackedTap(true, mixedDouble, 2, 1));
        assertTrue(shouldInterceptMouseTrackedTap(true, mixedDouble, 13, 1));
    }

    // R21-13: Embedded prompt recognizes 2..4-space indented action rows and framed-dialog immediate actions
    // while keeping Markdown blockquotes in bordered editors classified as BORDERED_EDITOR.
    @Test
    public void embeddedPromptRecognizesIndentedAndImmediateActionRowsWhilePreservingMarkdownBlockquotes() {
        TerminalEmulator indented = screen(16, 2, 1, RULE, "> " + CARET, "", "  → model", RULE);
        assertEquals(new TextInputRegion(EMBEDDED_PROMPT, 1, 1, 0, 15), detectActiveTextInputRegion(indented));

        TerminalEmulator indentedSecondRow = screen(16, 2, 1, RULE, "> " + CARET, "", "  other", "    › pick", RULE);
        assertEquals(new TextInputRegion(EMBEDDED_PROMPT, 1, 1, 0, 15), detectActiveTextInputRegion(indentedSecondRow));

        TerminalEmulator framedImmediateAllow = screen(16, 2, 4, RULE, "", "Allow tool?", "", "> " + CARET,
            "  → Allow", "    Deny", RULE);
        assertEquals(new TextInputRegion(EMBEDDED_PROMPT, 4, 4, 0, 15), detectActiveTextInputRegion(framedImmediateAllow));

        TerminalEmulator framedImmediateYes = screen(16, 2, 4, RULE, "", "Confirm", "", "> " + CARET,
            "  › Yes", RULE);
        assertEquals(new TextInputRegion(EMBEDDED_PROMPT, 4, 4, 0, 15), detectActiveTextInputRegion(framedImmediateYes));

        // Markdown blockquote inside a bordered editor followed immediately by an arrow-prefixed line stays BORDERED_EDITOR.
        TerminalEmulator blockquoteArrow = screen(16, 2, 1, RULE, "> " + CARET, "  → item", RULE);
        assertEquals(new TextInputRegion(BORDERED_EDITOR, 0, 3, 0, 15), detectActiveTextInputRegion(blockquoteArrow));

        TerminalEmulator paddedBlockquoteArrow = screen(16, 2, 2, RULE, "", "> " + CARET, "  → item", RULE);
        assertEquals(new TextInputRegion(BORDERED_EDITOR, 0, 4, 0, 15), detectActiveTextInputRegion(paddedBlockquoteArrow));

        TerminalEmulator blockquoteImmediate = screen(16, 2, 1, RULE, "> " + CARET, "  continuation", "  - item", "→text", RULE);
        assertEquals(new TextInputRegion(BORDERED_EDITOR, 0, 5, 0, 15), detectActiveTextInputRegion(blockquoteImmediate));

        TerminalEmulator overIndented = screen(16, 2, 1, RULE, "> " + CARET, "", "     → deep", RULE);
        assertEquals(new TextInputRegion(BORDERED_EDITOR, 0, 4, 0, 15), detectActiveTextInputRegion(overIndented));
    }

    // R21-14: Composing pre-edit cursor bar applies 2/3 RGB dimming when CHARACTER_ATTRIBUTE_DIM is set.
    @Test
    public void composingPreeditCursorBarAppliesDimColorWhenCellIsDim() {
        TerminalRenderer renderer = new TerminalRenderer(18, Typeface.MONOSPACE);
        TerminalEmulator terminal = newTerminal();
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

        // Without DIM, pre-edit cursor bar uses the full undimmed foreground.
        rectColors.clear();
        append(terminal, "\033[0;38;2;240;180;120m \033[1;1H");
        renderer.renderComposingText(terminal.getRendererState(), spy, 0, chars, 0, chars.length, 1);
        assertEquals(2, rectColors.size());
        assertEquals(0xfff0b478, (int) rectColors.get(1));
    }

    // S13-11: DECSCUSR cursor style change must not invalidate non-cursor rows.
    @Test
    public void cursorStyleChangeOnlyReRecordsTheCursorRow() {
        TerminalRenderer renderer = new TerminalRenderer(18, Typeface.MONOSPACE);
        TerminalEmulator terminal = newTerminal();
        append(terminal, "one\r\ntwo\r\nthree\r\nfour\r\nfive\033[5;1H\033[2 q");

        HardwareCapture first = new HardwareCapture();
        renderer.render(terminal, first, 0, -1, -1, -1, -1);
        assertEquals(5, first.rows.size());

        int markerColor = 0xff33bb55;
        for (RenderNode node : first.rows) {
            stampMarker(node, markerColor);
        }

        // Change cursor style from block to bar on row 4 without modifying any row content.
        append(terminal, "\033[6 q");
        Bitmap pixels = renderHardware(renderer, terminal, 0, -1, -1, -1, -1);

        // Non-cursor rows (0..3) must NOT have been re-recorded; their markers must remain.
        for (int i = 0; i < 4; i++) {
            int y = (int) first.rows.get(i).getTranslationY() + 2;
            assertEquals("Non-cursor row " + i + " must not be re-recorded on DECSCUSR change",
                markerColor, pixels.getPixel(2, y));
        }
        // Cursor row (4) MUST have been re-recorded (marker overwritten).
        int cursorRowY = (int) first.rows.get(4).getTranslationY() + 2;
        assertNotEquals("Cursor row must be re-recorded on DECSCUSR change",
            markerColor, pixels.getPixel(2, cursorRowY));
    }
}
