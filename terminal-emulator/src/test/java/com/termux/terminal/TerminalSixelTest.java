package com.termux.terminal;

public class TerminalSixelTest extends TerminalTestCase {
    private static final String DCS = "\033P";
    private static final String ST = "\033\\";

    public void testGrowthRetainsReserveWithinTheRasterBudget() {
        TerminalSixel.RasterSize wide = TerminalSixel.growRaster(4096, 4096, 4097, 4096);
        assertTrue(wide.width() > 4097 && wide.width() <= 5120);
        assertEquals(4096, wide.height());
        TerminalSixel.RasterSize tall = TerminalSixel.growRaster(wide.width(), wide.height(), 4097, 4102);
        assertTrue(tall.height() > 4102 && tall.height() <= 5120);
        assertTrue(tall.width() > 4097 && tall.width() < wide.width());
        assertTrue(TerminalBitmap.isBitmapSizeValid(tall.width(), tall.height()));

        // Paint progressively wider sixel bands. Losing all reserve on the other axis
        // would trigger repeated reallocations as each axis goes a little over capacity.
        int reallocations = 0;
        TerminalSixel.RasterSize capacity = new TerminalSixel.RasterSize(4096, 4096);
        for (int i = 1; i <= 256; i++) {
            int width = 4096 + i, previousHeight = 4096 + (i - 1) * TerminalSixel.SIXEL__LINE_LEN;
            if (width > capacity.width()) {
                capacity = TerminalSixel.growRaster(capacity.width(), capacity.height(), width, previousHeight);
                reallocations++;
            }
            int height = previousHeight + TerminalSixel.SIXEL__LINE_LEN;
            if (height > capacity.height()) {
                capacity = TerminalSixel.growRaster(capacity.width(), capacity.height(), width, height);
                reallocations++;
            }
            assertTrue(capacity.width() >= width && capacity.height() >= height);
        }
        assertTrue("Progressive growth needed " + reallocations + " reallocations", reallocations <= 4);
    }

    public void testUndefinedColorRegistersAreOpaqueBlack() {
        TerminalSixel sixel = new TerminalSixel(null, null);
        int[] map = sixel.getColorMap();
        for (int i = 16; i < map.length; i++) {
            assertEquals("Register #" + i + " must be opaque black", 0xFF000000, map[i]);
        }
        sixel.setColor(16);
        assertEquals(0xFF000000, sixel.getColor());
        sixel.setColor(255);
        assertEquals(0xFF000000, sixel.getColor());
    }

    public void testZeroRepeatValidatesDataWithoutGrowingTheRaster() {
        TerminalSixel sixel = new TerminalSixel(null, null);
        // Bitmap check still rejects null bitmap before repeat == 0 no-op.
        assertFalse(sixel.readData('~', 0));

        assertTrue(sixel.readDataChecked('?', 0));
        assertTrue(sixel.readDataChecked('~', 0));
        assertTrue(sixel.readDataChecked('$', 0));
        assertTrue(sixel.readDataChecked('-', 0));
        assertEquals(0, sixel.getCurX());
        assertEquals(0, sixel.getCurY());
        assertEquals(0, sixel.getWidth());
        assertEquals(0, sixel.getHeight());

        // Invalid codePoints still fail even with repeat == 0.
        assertFalse(sixel.readDataChecked('!', 0));
        assertFalse(sixel.readDataChecked(0x7f, 0));

        // Out-of-bounds repeats still fail.
        assertFalse(sixel.readDataChecked('~', -1));
        assertFalse(sixel.readDataChecked('~', TerminalSixel.SIXEL__MAX_REPEAT + 1));
    }

    public void testRgbAndDecHlsPaletteValues() {
        TerminalSixel sixel = new TerminalSixel(null, null);
        sixel.setRGBColor(1, 50, 50, 50);
        assertEquals(0xFF808080, sixel.getColor()); // (50*255+50)/100 = 128, not 127
        sixel.setRGBColor(2, 1, 10, 99);
        assertEquals(0xFF031AFC, sixel.getColor()); // 3, 26, 252
        sixel.setRGBColor(3, 0, 100, 20);
        assertEquals(0xFF00FF33, sixel.getColor());

        // DEC HLS hue wheel: 0°=blue, 60°=magenta, 120°=red, 180°=yellow, 240°=green, 300°=cyan.
        sixel.setHLSColor(10, 0, 50, 100);
        assertEquals(0xFF0000FF, sixel.getColor());
        sixel.setHLSColor(11, 60, 50, 100);
        assertEquals(0xFFFF00FF, sixel.getColor());
        sixel.setHLSColor(12, 120, 50, 100);
        assertEquals(0xFFFF0000, sixel.getColor());
        sixel.setHLSColor(13, 180, 50, 100);
        assertEquals(0xFFFFFF00, sixel.getColor());
        sixel.setHLSColor(14, 240, 50, 100);
        assertEquals(0xFF00FF00, sixel.getColor());
        sixel.setHLSColor(15, 300, 50, 100);
        assertEquals(0xFF00FFFF, sixel.getColor());
        sixel.setHLSColor(16, 360, 50, 100);
        assertEquals(0xFF0000FF, sixel.getColor());
        sixel.setHLSColor(17, 120, 0, 100);
        assertEquals(0xFF000000, sixel.getColor());
        sixel.setHLSColor(18, 120, 100, 100);
        assertEquals(0xFFFFFFFF, sixel.getColor());
        sixel.setHLSColor(19, 120, 50, 0);
        assertEquals(0xFF808080, sixel.getColor());
        sixel.setHLSColor(20, 120, 25, 100);
        assertEquals(0xFF800000, sixel.getColor());
        sixel.setHLSColor(21, 120, 75, 100);
        assertEquals(0xFFFF8080, sixel.getColor());

        int before = sixel.getColor();
        sixel.setHLSColor(21, -1, 50, 100);
        sixel.setHLSColor(21, 361, 50, 100);
        sixel.setHLSColor(21, 120, 101, 100);
        sixel.setHLSColor(21, 120, 50, 101);
        sixel.setHLSColor(256, 120, 50, 100);
        assertEquals(before, sixel.getColor());
    }

    public void testSixelOverflowDoesNotTreatANonadjacentBackslashAsSt() {
        withTerminalSized(12, 2).enterString(DCS + "q" + "0".repeat(8192) + "\033");
        enterString("X\\INJECTED" + ST + "OK").assertLinesAre("OK          ", "            ");
    }

    public void testOversizedRasterDoesNotLeakPayloadOrPublishAnImage() {
        withTerminalSized(8, 3).enterString(DCS + "q\"1;1;1000000;1#1" + ST + "OK");
        assertLinesAre("OK      ", "        ", "        ");
        assertFalse(TextStyle.isTerminalBitmap(getStyleAt(0, 0)));
    }
}
