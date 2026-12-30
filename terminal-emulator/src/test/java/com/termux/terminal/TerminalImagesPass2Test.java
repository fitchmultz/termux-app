package com.termux.terminal;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import org.junit.Test;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Random;

import static org.junit.Assert.*;

/** Falsifiable unit tests for R20-1..R20-16 inline graphics improvements. */
public class TerminalImagesPass2Test {
    private final TerminalTestCase.MockTerminalOutput output = new TerminalTestCase.MockTerminalOutput();
    private final TerminalEmulator terminal = new TerminalEmulator(output, 29, 6, 8, 16, 100, null);

    private static KittyImage kitty(String controls) {
        return new KittyImage(new StringBuilder(controls));
    }

    private static void read(KittyImage image, String data) {
        data.chars().forEach(image::read);
    }

    private static Object field(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private void append(String value) {
        byte[] bytes = value.getBytes(StandardCharsets.US_ASCII);
        terminal.append(bytes, bytes.length);
    }

    // R20-1: Split raw-upload size overflow (EINVAL) from cache-limit overflow (ENOSPC).
    @Test
    public void r20_1_rawOverflowFailsEinvalWhileCacheLimitOverflowFailsEnospc() throws Exception {
        KittyImage rawRgba = kitty("f=32,s=1,v=1");
        rawRgba.start();
        read(rawRgba, Base64.getEncoder().encodeToString(new byte[5]));
        assertEquals("EINVAL", rawRgba.error);
        assertNull(rawRgba.finish());

        KittyImage rawRgb = kitty("f=24,s=1,v=1");
        rawRgb.start();
        read(rawRgb, Base64.getEncoder().encodeToString(new byte[4]));
        assertEquals("EINVAL", rawRgb.error);
        assertNull(rawRgb.finish());

        KittyImage pngAtLimit = kitty("f=100");
        pngAtLimit.start();
        setField(pngAtLimit, "length", TerminalBitmap.MAX_IMAGE_DATA_SIZE);
        read(pngAtLimit, "AA==");
        assertEquals("ENOSPC", pngAtLimit.error);
        assertNull(pngAtLimit.finish());
    }

    // R20-2: Skip ASCII whitespace (' ', '\t', '\r', '\n') in Kitty base64 payloads.
    @Test
    public void r20_2_kittyBase64SkipsAsciiWhitespaceAndRejectsNonWhitespaceGarbage() {
        KittyImage image = kitty("f=32,s=1,v=1");
        image.start();
        read(image, " \t\r\nAB\tEi \r\nMw =\n= \t\r\n");
        assertNull(image.error);
        assertArrayEquals(new byte[] {0, 17, 34, 51}, image.finish());

        KittyImage afterPad = kitty("f=32,s=1,v=1");
        afterPad.start();
        read(afterPad, "ABEiMw= A");
        assertEquals("EBADDATA", afterPad.error);

        KittyImage formFeed = kitty("f=32,s=1,v=1");
        formFeed.start();
        read(formFeed, "AB\fEiMw==");
        assertEquals("EBADDATA", formFeed.error);

        KittyImage placementPayload = kitty("a=p,i=1");
        placementPayload.start();
        placementPayload.read(' ');
        assertEquals("EINVAL", placementPayload.error);
    }

    // R20-3: Parse s/v as uint32 in header and enforce <= MAX_BITMAP_DIMENSION in start() only for raw uploads.
    @Test
    public void r20_3_kittySvValidatedOnlyForRawUploadsInStart() {
        KittyImage pngLarge = kitty("f=100,s=40000,v=4294967295");
        assertNull(pngLarge.error);
        assertEquals(40000L, pngLarge.pixelWidth);
        assertEquals(0xffffffffL, pngLarge.pixelHeight);
        pngLarge.start();
        assertNull(pngLarge.error);

        KittyImage placementLarge = kitty("a=p,i=1,s=40000,v=40000");
        assertNull(placementLarge.error);
        placementLarge.start();
        assertNull(placementLarge.error);

        KittyImage deleteLarge = kitty("a=d,d=a,s=4294967295,v=4294967295");
        assertNull(deleteLarge.error);
        deleteLarge.start();
        assertNull(deleteLarge.error);

        KittyImage rawLarge = kitty("f=32,s=40000,v=1");
        assertNull(rawLarge.error);
        rawLarge.start();
        assertEquals("EINVAL", rawLarge.error);

        KittyImage queryRawLarge = kitty("a=q,f=24,s=1,v=40000");
        assertNull(queryRawLarge.error);
        queryRawLarge.start();
        assertEquals("EINVAL", queryRawLarge.error);

        KittyImage overflowUint32 = kitty("f=100,s=4294967296,v=1");
        assertEquals("EINVAL", overflowUint32.error);
    }

    // R20-4: Store x/y/w/h as unsigned 32-bit longs and clamp cleanly in prepareKitty/computeKittyCrop.
    @Test
    public void r20_4_kittySourceCropHandlesUnsigned32BitValuesCleanly() {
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

    // R20-5: Bounded chunked growth for f=100 PNG uploads avoids doubling spikes past chunk size.
    @Test
    @SuppressWarnings("unchecked")
    public void r20_5_kittyPngUsesBoundedChunkedGrowthAndReleasesChunks() throws Exception {
        int payloadSize = KittyImage.MAX_PNG_CHUNK_SIZE + (1024 * 1024) + 13;
        byte[] payload = new byte[payloadSize];
        new Random(42).nextBytes(payload);
        String encoded = Base64.getEncoder().encodeToString(payload);

        KittyImage png = kitty("f=100");
        png.start();
        for (int i = 0; i < encoded.length(); i++) {
            png.read(encoded.charAt(i));
        }
        assertNull(png.error);

        List<byte[]> chunks = (List<byte[]>) field(png, "chunks");
        byte[] current = (byte[]) field(png, "data");
        assertNotNull(chunks);
        assertEquals(1, chunks.size());
        assertEquals(KittyImage.MAX_PNG_CHUNK_SIZE, chunks.get(0).length);
        assertEquals(KittyImage.MAX_PNG_CHUNK_SIZE, current.length);

        byte[] finished = png.finish();
        assertArrayEquals(payload, finished);
        assertNull(field(png, "chunks"));
        assertNull(field(png, "data"));

        KittyImage failed = kitty("f=100");
        failed.start();
        for (int i = 0; i < encoded.length(); i++) {
            failed.read(encoded.charAt(i));
        }
        assertNotNull(field(failed, "chunks"));
        failed.fail("EINVAL");
        assertNull(field(failed, "chunks"));
        assertNull(field(failed, "data"));
    }

    // R20-6: Reject non-zero trailing base64 pad bits (RFC 4648 §3.5) while allowing valid unpadded icat tails.
    @Test
    public void r20_6_kittyRejectsNonZeroTrailingPadBitsAndAcceptsCanonicalUnpaddedTails() {
        KittyImage unpadded2 = kitty("f=100");
        unpadded2.start();
        read(unpadded2, "AQ"); // 0x01, 4 trailing zero bits
        assertArrayEquals(new byte[] {1}, unpadded2.finish());

        KittyImage unpadded3 = kitty("f=100");
        unpadded3.start();
        read(unpadded3, "AQI"); // 0x01, 0x02, 2 trailing zero bits
        assertArrayEquals(new byte[] {1, 2}, unpadded3.finish());

        for (String badTail : new String[] {"AB==", "AB", "AP==", "AQJ=", "AQJ", "AQK=", "AQL="}) {
            KittyImage rejected = kitty("f=100");
            rejected.start();
            read(rejected, badTail);
            assertNull(badTail, rejected.finish());
            assertEquals(badTail, "EBADDATA", rejected.error);
        }
    }

    // R20-7: Unknown extension keys on continuation chunks do not clear continuation or drop mKittyPending.
    @Test
    public void r20_7_unknownExtensionKeysKeepContinuationState() {
        KittyImage contExt = kitty("m=0,Z=1");
        assertTrue(contExt.continuation);
        assertNull(contExt.error);

        KittyImage contExtQuiet = kitty("m=1,Z=custom,q=2");
        assertTrue(contExtQuiet.continuation);
        assertTrue(contExtQuiet.more);
        assertEquals(2, contExtQuiet.quiet);
        assertNull(contExtQuiet.error);

        assertFalse(kitty("m=0,i=5").continuation);
        assertFalse(kitty("m=0,s=1").continuation);
        assertFalse(kitty("Z=1").continuation);

        // End-to-end check: pending transfer i=77 survives continuation chunk containing Z=1.
        append("\033_Gi=77,s=1,v=1,m=1;AA\033\\");
        append("\033_Gm=0,Z=1;AAAA\033\\");
        String reply = output.getOutputAndClear();
        assertTrue("Expected pending image id i=77 to remain attached, got: " + reply,
            reply.contains("i=77;"));
        assertFalse("Continuation chunk must not fail as missing-dimension EINVAL: " + reply,
            reply.contains("EINVAL"));
    }

    // R20-8: Treat outConfig == null or RGBA_F16 as 8 bytes/pixel.
    @Test
    public void r20_8_decodedPixelBytesTreatsNullAndRgbaF16AsEightBytesPerPixel() {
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

    // R20-9: Conversion peak budget enforces width * height * (pixelBytes + 4) <= MAX_BITMAP_SIZE when pixelBytes != 4.
    @Test
    public void r20_9_decodeConversionPeakBudgetBoundsF16ToArgb8888Spike() {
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

        assertNull(TerminalBitmap.convertToArgb8888(null));
    }

    // R20-10: Exact long cross-multiplication + Math.round prevents 1 px truncation loss.
    @Test
    public void r20_10_aspectRatioPinsLimitingAxisWithoutIeee754Truncation() {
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

    // R20-11: prepareKitty entry guards and zero-copy reuse condition.
    @Test
    public void r20_11_prepareKittyEntryGuardsAndZeroCopyReuse() {
        TerminalBuffer buffer = new TerminalBuffer(null, 10, 20, 6);
        KittyImage normal = kitty("a=p,i=1");
        KittyImage noMove = kitty("a=p,i=1,C=1");

        assertFalse(TerminalBitmap.isKittyPlacementOriginValid(null, normal, 0, 0));
        assertFalse(TerminalBitmap.isKittyPlacementOriginValid(buffer, null, 0, 0));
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

        assertNull(TerminalBitmap.prepareKitty(null, null, normal, 0, 0, 8, 16));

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

    // R20-12: Roll back partially written cells for bitmapNum when scrollForImage() fails mid-loop.
    @Test
    public void r20_12_buildOrThrowRollsBackWrittenCellsWhenScrollFailsMidLoop() {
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

    // R20-13: mColorMap[16..255] initialized to opaque black (0xFF000000), never transparent.
    @Test
    public void r20_13_sixelUndefinedColorRegistersAreOpaqueBlack() {
        TerminalSixel sixel = new TerminalSixel(null, null);
        int[] map = sixel.getColorMap();
        for (int i = 0; i < 16; i++) {
            assertEquals(TerminalSixel.SIXEL__INITIAL_COLOR_MAP[i], map[i]);
        }
        for (int i = 16; i < map.length; i++) {
            assertEquals("Register #" + i + " must be opaque black", 0xFF000000, map[i]);
        }
        sixel.setColor(16);
        assertEquals(0xFF000000, sixel.getColor());
        sixel.setColor(255);
        assertEquals(0xFF000000, sixel.getColor());
    }

    // R20-14: repeat == 0 is a valid no-op after bitmap/codePoint checks; negative/huge repeats fail.
    @Test
    public void r20_14_sixelRepeatZeroIsValidNoOpAfterChecks() {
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

    // R20-15: RGB percentage rounding, DEC HLS color conversion, opaque background & aspect ratio state.
    @Test
    public void r20_15_sixelRgbRoundingHlsAndBackgroundAspectState() {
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

        // Optional opaque background and pixel aspect ratio state.
        assertFalse(sixel.isOpaqueBackground());
        assertEquals(0, sixel.getBackgroundColor());
        assertEquals(1, sixel.getPixelAspectRatioNumerator());
        assertEquals(1, sixel.getPixelAspectRatioDenominator());

        TerminalSixel opaque = new TerminalSixel(null, null, true, 0x00112233);
        assertTrue(opaque.isOpaqueBackground());
        assertEquals(0xFF112233, opaque.getBackgroundColor());
        opaque.setPixelAspectRatio(2, 1);
        assertEquals(2, opaque.getPixelAspectRatioNumerator());
        assertEquals(1, opaque.getPixelAspectRatioDenominator());
        opaque.setPixelAspectRatio(0, 1);
        opaque.setPixelAspectRatio(2, -1);
        assertEquals(2, opaque.getPixelAspectRatioNumerator());
        assertEquals(1, opaque.getPixelAspectRatioDenominator());
    }

    // R20-16: ITermImage fails fast on non-whitespace base64 after '=' and caps buffer at 112.5 MiB.
    @Test
    public void r20_16_itermFailsFastOnDataAfterPaddingAndCapsDecodedBufferAt112_5MiB() throws Exception {
        ITermImage multi = new ITermImage(null, true);
        assertTrue(multi.readArguments(terminal, new StringBuilder("inline=1"), 0) >= 0);
        assertTrue(multi.readImage(new StringBuilder("AQI="), 0));
        assertNotNull(field(multi, "mImageData"));

        assertFalse(multi.readImage(new StringBuilder(" \nA"), 0));
        assertEquals(ITermImage.ImageState.FAILED, multi.getCurrentState());
        assertNull(field(multi, "mImageData"));
        assertNull(multi.getDecodedImage());

        // Trailing whitespace after '=' remains valid.
        ITermImage trailingSpace = new ITermImage(null, false);
        StringBuilder validArgs = new StringBuilder("inline=1:AQI= \r\n");
        int sep = trailingSpace.readArguments(terminal, validArgs, 0);
        assertTrue(trailingSpace.readImage(validArgs, sep));
        assertTrue(trailingSpace.decodeImage());
        assertArrayEquals(new byte[] {1, 2}, trailingSpace.getDecodedImage());

        // Buffer growth is capped at (MAX_ENCODED_IMAGE_SIZE / 4L) * 3L = 112.5 MiB (117,964,800 bytes).
        assertEquals(117_964_800, ITermImage.MAX_DECODED_IMAGE_SIZE);
        assertEquals(4096, ITermImage.nextDecodedBufferCapacity(0));
        assertEquals(ITermImage.MAX_DECODED_IMAGE_SIZE,
            ITermImage.nextDecodedBufferCapacity(64 * 1024 * 1024));
        assertEquals(ITermImage.MAX_DECODED_IMAGE_SIZE,
            ITermImage.nextDecodedBufferCapacity(ITermImage.MAX_DECODED_IMAGE_SIZE - 1));

        ITermImage atCap = new ITermImage(null, true);
        assertTrue(atCap.readArguments(terminal, new StringBuilder("inline=1"), 0) >= 0);
        assertTrue(atCap.readImage(new StringBuilder("AAAA"), 0));
        setField(atCap, "mImageLength", ITermImage.MAX_DECODED_IMAGE_SIZE);
        assertFalse(atCap.readImage(new StringBuilder("AA=="), 0));
        assertEquals(ITermImage.ImageState.FAILED, atCap.getCurrentState());
        assertNull(field(atCap, "mImageData"));
    }
}
