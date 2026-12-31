package com.termux.terminal;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import org.junit.Test;
import static org.junit.Assert.*;

public class TerminalBitmapTest {
    private static KittyImage kitty(String controls) {
        return new KittyImage(new StringBuilder(controls));
    }

    @Test
    public void kittySourceCropHandlesUnsigned32BitValues() {
        KittyImage maxCrop = kitty("a=p,i=1,x=10,y=5,w=4294967295,h=4294967295");
        assertNull(maxCrop.error);
        assertEquals(10L, maxCrop.sourceX);
        assertEquals(5L, maxCrop.sourceY);
        assertEquals(0xffffffffL, maxCrop.sourceWidth);
        assertEquals(0xffffffffL, maxCrop.sourceHeight);

        TerminalBitmap.KittyCrop clamped = TerminalBitmap.computeKittyCrop(100, 50, maxCrop);
        assertNotNull(clamped);
        assertEquals(10, clamped.left());
        assertEquals(5, clamped.top());
        assertEquals(100, clamped.right());
        assertEquals(50, clamped.bottom());

        KittyImage fullMaxCrop = kitty("a=p,i=1,w=4294967295,h=4294967295");
        assertNull(fullMaxCrop.error);
        TerminalBitmap.KittyCrop full = TerminalBitmap.computeKittyCrop(100, 50, fullMaxCrop);
        assertNotNull(full);
        assertTrue(full.isFullSource(100, 50));

        KittyImage hugeOrigin = kitty("a=p,i=1,x=4294967295,y=0,w=10,h=10");
        assertNull(hugeOrigin.error);
        assertEquals(0xffffffffL, hugeOrigin.sourceX);
        assertNull(TerminalBitmap.computeKittyCrop(100, 50, hugeOrigin));

        KittyImage overflow = kitty("a=p,i=1,w=4294967296");
        assertEquals("EINVAL", overflow.error);
    }

    @Test
    public void missingAndF16DecodeConfigsUseEightBytesPerPixel() {
        assertEquals(8, TerminalBitmap.decodedPixelBytes(null));

        BitmapFactory.Options nullConfig = new BitmapFactory.Options();
        nullConfig.outConfig = null;
        assertEquals(8, TerminalBitmap.decodedPixelBytes(nullConfig));

        BitmapFactory.Options f16 = new BitmapFactory.Options();
        f16.outConfig = Bitmap.Config.RGBA_F16;
        assertEquals(8, TerminalBitmap.decodedPixelBytes(f16));

        BitmapFactory.Options argb8888 = new BitmapFactory.Options();
        argb8888.outConfig = Bitmap.Config.ARGB_8888;
        assertEquals(4, TerminalBitmap.decodedPixelBytes(argb8888));

        BitmapFactory.Options rgb565 = new BitmapFactory.Options();
        rgb565.outConfig = Bitmap.Config.RGB_565;
        assertEquals(4, TerminalBitmap.decodedPixelBytes(rgb565));
    }

    @Test
    public void decodeBudgetIncludesF16ConversionPeak() {
        assertEquals(4, TerminalBitmap.decodeBudgetPixelBytes(4));
        assertEquals(12, TerminalBitmap.decodeBudgetPixelBytes(8));

        // 5120 * 3000 * 8 = 122.88 MiB <= 150 MiB, but conversion spikes to 184.32 MiB > 150 MiB.
        assertFalse(TerminalBitmap.isDecodeSizeValid(5120, 3000, 8));
        // 5120 * 2560 * 12 = 157,286,400 == MAX_BITMAP_SIZE (exact fit).
        assertTrue(TerminalBitmap.isDecodeSizeValid(5120, 2560, 8));
        assertFalse(TerminalBitmap.isDecodeSizeValid(5120, 2561, 8));
        // 4 Bpp images have no extra conversion copy budget penalty.
        assertTrue(TerminalBitmap.isDecodeSizeValid(5120, 7680, 4));
        assertFalse(TerminalBitmap.isDecodeSizeValid(5120, 7681, 4));

    }

    @Test
    public void aspectRatioPreservesRoundedClampedDimensions() {
        assertArrayEquals(new long[] {29, 58}, TerminalBitmap.computeAspectRatioSize(100, 200, 29, -1));
        assertArrayEquals(new long[] {29, 58}, TerminalBitmap.computeAspectRatioSize(100, 200, 29, 58));
        assertArrayEquals(new long[] {29, 58}, TerminalBitmap.computeAspectRatioSize(100, 200, 100, 58));
        assertArrayEquals(new long[] {29, 58}, TerminalBitmap.computeAspectRatioSize(100, 200, -1, 58));
        assertArrayEquals(new long[] {58, 29}, TerminalBitmap.computeAspectRatioSize(200, 100, -1, 29));
        assertArrayEquals(new long[] {4, 4}, TerminalBitmap.computeAspectRatioSize(2, 2, 8, 4));
        // Clamp extreme ratios into [1, MAX_BITMAP_DIMENSION].
        assertArrayEquals(new long[] {10, TerminalBitmap.MAX_BITMAP_DIMENSION},
            TerminalBitmap.computeAspectRatioSize(1, 100_000, 10, -1));
        assertArrayEquals(new long[] {10, 1},
            TerminalBitmap.computeAspectRatioSize(100_000, 1, 10, -1));
        // Large headers must not overflow 32-bit multiplication.
        assertArrayEquals(new long[] {29, 58},
            TerminalBitmap.computeAspectRatioSize(1_000_000_000, 2_000_000_000, 29, 58));
    }

    @Test
    public void kittyPlacementRespectsMarginsAndSourceReuse() {
        TerminalBuffer buffer = new TerminalBuffer(null, 10, 20, 6);
        KittyImage normal = kitty("a=p,i=1");
        KittyImage noMove = kitty("a=p,i=1,C=1");

        assertFalse(TerminalBitmap.isKittyPlacementOriginValid(buffer, normal, -1, 0));
        assertFalse(TerminalBitmap.isKittyPlacementOriginValid(buffer, normal, 0, -1));
        assertFalse(TerminalBitmap.isKittyPlacementOriginValid(buffer, normal, 10, 0));
        assertFalse(TerminalBitmap.isKittyPlacementOriginValid(buffer, noMove, 0, 6));
        assertTrue(TerminalBitmap.isKittyPlacementOriginValid(buffer, normal, 0, 6));

        buffer.beginImagePlacement(8, 4, null);
        assertFalse(TerminalBitmap.isKittyPlacementOriginValid(buffer, normal, 8, 0));
        assertFalse(TerminalBitmap.isKittyPlacementOriginValid(buffer, normal, 0, 4));
        assertTrue(TerminalBitmap.isKittyPlacementOriginValid(buffer, normal, 7, 3));
        buffer.endImagePlacement();


        TerminalBitmap.KittyCrop full = new TerminalBitmap.KittyCrop(0, 0, 16, 32);
        TerminalBitmap.KittyCrop cropped = new TerminalBitmap.KittyCrop(1, 0, 16, 32);
        assertTrue(TerminalBitmap.canReuseKittySource(
            Bitmap.Config.ARGB_8888, full, 16, 32, 16, 32, 16, 32));
        assertFalse(TerminalBitmap.canReuseKittySource(
            Bitmap.Config.RGBA_F16, full, 16, 32, 16, 32, 16, 32));
        assertFalse(TerminalBitmap.canReuseKittySource(
            Bitmap.Config.ARGB_8888, cropped, 16, 32, 15, 32, 16, 32));
        assertFalse(TerminalBitmap.canReuseKittySource(
            Bitmap.Config.ARGB_8888, full, 16, 32, 16, 32, 24, 32));
        assertFalse(TerminalBitmap.canReuseKittySource(
            Bitmap.Config.ARGB_8888, full, 16, 32, 16, 24, 16, 32));
    }

    @Test
    public void placementFailureRollsBackWrittenCells() {
        TerminalBuffer buffer = new TerminalBuffer(null, 6, 12, 4);
        long otherBitmapStyle = TextStyle.encodeTerminalBitmap(99, 0, 0);
        buffer.setChar(0, 0, '+', otherBitmapStyle);
        TerminalBuffer snapshot = buffer.snapshotVisibleScreen();

        final int[] scrolls = {0};
        buffer.beginImagePlacement(6, 4, () -> {
            scrolls[0]++;
            buffer.scrollDownOneLine(0, 4, TextStyle.NORMAL);
            if (scrolls[0] == 1) {
                // Disable further scrolling so the second scroll attempt returns false mid-loop.
                buffer.beginImagePlacement(6, 4, null);
            }
        });

        try {
            TerminalBitmap.writePlacementCells(buffer, 7, null, null, 2, 2, 3, 4, 8, 16);
            fail("Expected IllegalStateException when scrollForImage() returns false mid-loop");
        } catch (IllegalStateException expected) {
            // Expected rollback path.
        } finally {
            buffer.endImagePlacement();
        }

        // No cells for failed bitmapNum=7 may survive anywhere in visible screen or transcript.
        for (int i = 0; i < buffer.mLines.length; i++) {
            TerminalRow row = buffer.mLines[i];
            if (row == null) continue;
            boolean hasOther = false;
            for (int col = 0; col < buffer.mColumns; col++) {
                long style = row.getStyle(col);
                if (TextStyle.isTerminalBitmap(style)) {
                    assertNotEquals("Stale cell from failed bitmap 7 at internal row " + i + " col " + col,
                        7, TextStyle.getTerminalBitmapNum(style));
                    hasOther = true;
                }
            }
            assertEquals(hasOther, row.mHasTerminalBitmap);
        }
        // Snapshot row retained its original pre-existing bitmap 99 untouched.
        assertEquals(otherBitmapStyle, snapshot.getStyleAt(0, 0));
    }
}
