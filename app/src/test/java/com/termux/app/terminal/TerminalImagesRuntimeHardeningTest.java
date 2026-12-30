package com.termux.app.terminal;

import android.app.Application;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;

import com.termux.terminal.TerminalBitmap;
import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalSixel;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowNativeBitmap;
import org.robolectric.shadows.ShadowNativeBitmapFactory;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;
import org.robolectric.util.reflector.Direct;
import org.robolectric.util.reflector.ForType;
import org.robolectric.util.reflector.Static;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;
import java.util.zip.DeflaterOutputStream;

import static org.junit.Assert.*;
import static org.robolectric.util.reflector.Reflector.reflector;

@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application.class, shadows = {
    TerminalImagesRuntimeHardeningTest.ObserveBitmap.class, TerminalImagesRuntimeHardeningTest.ObserveFactory.class
})
public class TerminalImagesRuntimeHardeningTest {
    // Count the calls into Android's bitmap APIs while still executing their native graphics paths.
    @Implements(value = Bitmap.class, callNativeMethodsByDefault = true)
    public static class ObserveBitmap extends ShadowNativeBitmap {
        static int writes;
        static Bitmap lastCrop;
        @RealObject Bitmap bitmap;

        @Implementation
        protected void setPixels(int[] colors, int offset, int stride, int x, int y, int width, int height) {
            writes++;
            reflector(BitmapCalls.class, bitmap).setPixels(colors, offset, stride, x, y, width, height);
        }

        @Implementation
        protected static Bitmap createBitmap(Bitmap source, int x, int y, int width, int height) {
            lastCrop = reflector(BitmapCalls.class).createBitmap(source, x, y, width, height);
            return lastCrop;
        }
    }

    @ForType(Bitmap.class)
    interface BitmapCalls {
        @Direct void setPixels(int[] colors, int offset, int stride, int x, int y, int width, int height);
        @Direct @Static Bitmap createBitmap(Bitmap source, int x, int y, int width, int height);
    }

    @Implements(value = BitmapFactory.class, callNativeMethodsByDefault = true)
    public static class ObserveFactory extends ShadowNativeBitmapFactory {
        static int boundsCalls, decodeCalls, lastSample;
        static Bitmap lastDecoded;

        @Implementation
        protected static Bitmap decodeByteArray(byte[] data, int offset, int length, BitmapFactory.Options options) {
            Bitmap bitmap = reflector(FactoryCalls.class).decodeByteArray(data, offset, length, options);
            if (options != null && options.inJustDecodeBounds) {
                boundsCalls++;
            } else {
                decodeCalls++;
                lastSample = options == null ? 1 : options.inSampleSize;
                lastDecoded = bitmap;
            }
            return bitmap;
        }
    }

    @ForType(BitmapFactory.class)
    interface FactoryCalls {
        @Static @Direct Bitmap decodeByteArray(byte[] data, int offset, int length, BitmapFactory.Options options);
    }

    @Before public void resetCounters() {
        ObserveBitmap.writes = 0;
        ObserveBitmap.lastCrop = null;
        ObserveFactory.boundsCalls = 0;
        ObserveFactory.decodeCalls = 0;
        ObserveFactory.lastSample = 0;
        ObserveFactory.lastDecoded = null;
    }

    private static TerminalBuffer screen(int columns, int rows) {
        return new TerminalBuffer(null, columns, rows + 10, rows);
    }

    private static Class<?> terminalClass(String simpleName) throws ClassNotFoundException {
        return Class.forName("com.termux.terminal." + simpleName);
    }

    private static Bitmap decodeKitty(String controls, byte[] data) throws Exception {
        Class<?> commandType = terminalClass("KittyImage");
        return decodeKitty(commandType, ReflectionHelpers.callConstructor(commandType,
            ClassParameter.from(StringBuilder.class, new StringBuilder(controls))), data);
    }

    private static <T> Bitmap decodeKitty(Class<T> type, Object command, byte[] data) {
        return ReflectionHelpers.callStaticMethod(TerminalBitmap.class, "decodeKitty",
            ClassParameter.from(type, type.cast(command)), ClassParameter.from(byte[].class, data));
    }

    private static void pngChunk(DataOutputStream png, String name, byte[] bytes) throws IOException {
        byte[] type = name.getBytes(StandardCharsets.US_ASCII);
        CRC32 crc = new CRC32();
        crc.update(type);
        crc.update(bytes);
        png.writeInt(bytes.length);
        png.write(type);
        png.write(bytes);
        png.writeInt((int) crc.getValue());
    }

    private static byte[] png16(int width, int height) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream png = new DataOutputStream(bytes)) {
            png.writeLong(0x89504e470d0a1a0aL);
            pngChunk(png, "IHDR", ByteBuffer.allocate(13).putInt(width).putInt(height)
                .put(new byte[] {16, 6, 0, 0, 0}).array());
            ByteArrayOutputStream compressed = new ByteArrayOutputStream();
            byte[] row = new byte[1 + width * 8];
            byte[] redGreen = {-1, -1, 0, 0, 0, 0, -1, -1, 0, 0, -1, -1, 0, 0, -1, -1};
            System.arraycopy(redGreen, 0, row, 1, redGreen.length);
            try (DeflaterOutputStream pixels = new DeflaterOutputStream(compressed)) {
                for (int y = 0; y < height; y++) pixels.write(row);
            }
            pngChunk(png, "IDAT", compressed.toByteArray());
            pngChunk(png, "IEND", new byte[0]);
        }
        return bytes.toByteArray();
    }

    @Test public void nativeHighPrecisionPngIsConvertedBeforePlacementAndKittyCaching() throws Exception {
        byte[] image = png16(2, 1);
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(image, 0, image.length, bounds);
        assertEquals(Bitmap.Config.RGBA_F16, bounds.outConfig);

        TerminalBitmap placed = TerminalBitmap.build(screen(2, 2), 0, image, 0, 0, 1, 1, -1, -1, true);
        assertNotNull(placed);
        assertEquals(Bitmap.Config.ARGB_8888, placed.getBitmap().getConfig());
        assertEquals(Color.RED, placed.getBitmap().getPixel(0, 0));
        assertEquals(Color.GREEN, placed.getBitmap().getPixel(1, 0));
        assertNotSame(ObserveFactory.lastDecoded, placed.getBitmap());
        assertTrue(ObserveFactory.lastDecoded.isRecycled());

        Bitmap cached = decodeKitty("f=100", image);
        assertNotNull(cached);
        assertEquals(Bitmap.Config.ARGB_8888, cached.getConfig());
        assertEquals(Color.RED, cached.getPixel(0, 0));
        assertEquals(Color.GREEN, cached.getPixel(1, 0));
        assertNotSame(ObserveFactory.lastDecoded, cached);
        assertTrue(ObserveFactory.lastDecoded.isRecycled());
    }

    @Test public void floatPngOverTheDecodeBudgetIsSampledForItermButNotOpenedAtFullSizeForKitty() throws Exception {
        int width = 5120, height = TerminalBitmap.MAX_BITMAP_SIZE / width / 8 + 1;
        byte[] image = png16(width, height);
        assertNull(decodeKitty("f=100", image));
        assertEquals(1, ObserveFactory.boundsCalls);
        assertEquals(0, ObserveFactory.decodeCalls);

        TerminalBuffer screen = screen(2, 2);
        screen.beginImagePlacement(2, 2, null);
        TerminalBitmap placed = TerminalBitmap.build(screen, 0, image, 0, 0, 1, 1, -1, -1, true);
        assertNotNull(placed);
        assertEquals(2, placed.getBitmap().getWidth());
        assertEquals(2, placed.getBitmap().getHeight());
        assertEquals(2, ObserveFactory.lastSample);
        assertEquals(1, ObserveFactory.decodeCalls);
        assertTrue(ObserveFactory.lastDecoded.isRecycled());
    }

    @Test public void scalingRecyclesTheNativeDecodeButRetainsThePublishedBitmap() {
        Bitmap source = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888);
        source.eraseColor(Color.BLUE);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        assertTrue(source.compress(Bitmap.CompressFormat.PNG, 100, bytes));
        source.recycle();

        TerminalBitmap placed = TerminalBitmap.build(screen(4, 4), 0, bytes.toByteArray(),
            0, 0, 1, 1, 4, 4, false);
        assertNotNull(placed);
        assertEquals(Color.BLUE, placed.getBitmap().getPixel(3, 3));
        assertTrue(ObserveFactory.lastDecoded.isRecycled());
        assertFalse(placed.getBitmap().isRecycled());
    }

    private static <T> Bitmap prepareKittyCrop(Class<T> type, Bitmap source) {
        T command = ReflectionHelpers.callConstructor(type,
            ClassParameter.from(StringBuilder.class, new StringBuilder("x=1,w=1,h=1,C=1")));
        return ReflectionHelpers.callStaticMethod(TerminalBitmap.class, "prepareKitty",
            ClassParameter.from(TerminalBuffer.class, screen(2, 2)), ClassParameter.from(Bitmap.class, source),
            ClassParameter.from(type, command), ClassParameter.from(int.class, 0),
            ClassParameter.from(int.class, 0), ClassParameter.from(int.class, 1), ClassParameter.from(int.class, 1));
    }

    @Test public void kittyRecyclesTheIsolatedCropWithoutRecyclingItsCachedSource() throws Exception {
        Bitmap source = Bitmap.createBitmap(new int[] {Color.RED, Color.GREEN}, 2, 1, Bitmap.Config.ARGB_8888);
        Bitmap prepared = prepareKittyCrop(terminalClass("KittyImage"), source);
        assertNotNull(prepared);
        assertNotSame(source, ObserveBitmap.lastCrop);
        assertTrue(ObserveBitmap.lastCrop.isRecycled());
        assertEquals(Color.RED, source.getPixel(0, 0));
        assertEquals(Color.GREEN, prepared.getPixel(0, 0));
    }

    @Test public void sixelGrowthRecyclesOldStorageAndKeepsPublishedPixels() {
        TerminalSixel sixel = TerminalSixel.build(null, 64, 6);
        Bitmap initial = sixel.getBitmap();
        sixel.setRGBColor(1, 100, 0, 0);
        assertTrue(sixel.readData('~', 65));
        Bitmap grown = sixel.getBitmap();
        assertEquals(128, grown.getWidth());
        assertTrue(initial.isRecycled());
        assertTrue(sixel.resize(160, 12));
        assertTrue(grown.isRecycled());
        Bitmap finalRaster = sixel.getBitmap();
        TerminalBitmap image = TerminalBitmap.build(screen(20, 2), 0, sixel, 0, 0, 8, 6);
        assertNotNull(image);
        assertSame(finalRaster, image.getBitmap());
        assertFalse(sixel.readData('~', 96));
        assertFalse(finalRaster.isRecycled());
        assertEquals(Color.RED, finalRaster.getPixel(64, 5));
        assertEquals(Color.TRANSPARENT, finalRaster.getPixel(65, 5));
    }

    @Test public void sixelFlushesOneWritePerBandAndPreservesOverprintAcrossReadsAndResize() {
        TerminalSixel sixel = TerminalSixel.build(null, 30, 12);
        sixel.setRGBColor(1, 100, 0, 0);
        for (int i = 0; i < 30; i++) assertTrue(sixel.readData('T', 1)); // 0b010101
        assertEquals(0, ObserveBitmap.writes);
        Bitmap image = sixel.getBitmap();
        assertEquals(1, ObserveBitmap.writes);
        assertEquals(Color.RED, image.getPixel(29, 4));
        assertEquals(Color.TRANSPARENT, image.getPixel(29, 5));

        assertTrue(sixel.readData('$', 1));
        sixel.setRGBColor(2, 0, 100, 0);
        assertTrue(sixel.readData('@', 5));
        assertTrue(sixel.resize(35, 12));
        assertEquals(2, ObserveBitmap.writes);
        assertTrue(sixel.readData('@', 3));
        assertTrue(sixel.readData('-', 1));
        assertEquals(3, ObserveBitmap.writes);
        assertTrue(sixel.readData('~', 5));
        image = sixel.getBitmap();
        assertEquals(4, ObserveBitmap.writes);
        assertEquals(Color.GREEN, image.getPixel(7, 0));
        assertEquals(Color.RED, image.getPixel(8, 0));
        assertEquals(Color.RED, image.getPixel(7, 2));
        assertEquals(Color.GREEN, image.getPixel(4, 11));
        assertEquals(Color.TRANSPARENT, image.getPixel(5, 11));
        assertEquals(Color.TRANSPARENT, image.getPixel(34, 0));
        assertSame(image, sixel.getBitmap());
        assertEquals(4, ObserveBitmap.writes);
    }

    private static int color(int x, int y) {
        return switch ((x + y) & 3) {
            case 0 -> Color.rgb(x & 255, y & 255, 113);
            case 1 -> 0x800000ff;
            case 2 -> Color.GREEN;
            default -> 0x0000ff00;
        };
    }

    private static void putRgb(ByteBuffer data, int color, boolean alpha) {
        data.put((byte) (color >>> 16)).put((byte) (color >>> 8)).put((byte) color);
        if (alpha) data.put((byte) (color >>> 24));
    }

    private static byte[] tiff(int width, int height, int shortPadding) {
        int size = width * height * 4, directory = 8 + size, tags = 12;
        int bits = directory + 2 + tags * 12 + 4;
        ByteBuffer data = ByteBuffer.allocate(bits + 8).order(ByteOrder.LITTLE_ENDIAN);
        data.putInt(0x002a4949).putInt(directory);
        for (int y = 0; y < height; y++)
            for (int x = 0; x < width; x++) putRgb(data, color(x, y), true);
        data.putShort((short) tags);
        int[][] fields = {{256, 4, 1, width}, {257, 4, 1, height}, {258, 3, 4, bits}, {259, 3, 1, 1},
            {262, 3, 1, 2}, {273, 4, 1, 8}, {274, 3, 1, 1}, {277, 3, 1, 4},
            {278, 4, 1, height}, {279, 4, 1, size}, {284, 3, 1, 1}, {338, 3, 1, 2}};
        for (int[] field : fields) {
            data.putShort((short) field[0]).putShort((short) field[1]).putInt(field[2]);
            if (field[1] == 3 && field[2] == 1) data.putShort((short) field[3]).putShort((short) shortPadding);
            else data.putInt(field[3]);
        }
        data.putInt(0).putLong(0x0008000800080008L);
        return data.array();
    }

    @Test public void chafaFallbackUsesOnlyTheNativeBoundsProbe() {
        assertChafaPlacement(tiff(2, 2, 0));
        assertEquals(1, ObserveFactory.boundsCalls);
        assertEquals(0, ObserveFactory.decodeCalls);
    }

    @Test public void chafaFallbackAcceptsUnusedShortPadding() {
        assertChafaPlacement(tiff(2, 2, 0x1234));
    }

    private static void assertChafaPlacement(byte[] data) {
        TerminalBitmap placed = TerminalBitmap.build(screen(2, 2), 0, data, 0, 0, 1, 1, -1, -1, true);
        assertNotNull(placed);
        assertEquals(Color.GREEN, placed.getBitmap().getPixel(1, 1));
    }

    @Test public void rawKittyAndSampledTiffWriteWholeStripsIncludingThePartialTail() throws Exception {
        int width = 513, height = 263;
        for (boolean alpha : new boolean[] {false, true}) {
            int format = alpha ? 32 : 24;
            ByteBuffer raw = ByteBuffer.allocate(width * height * (format / 8));
            for (int y = 0; y < height; y++)
                for (int x = 0; x < width; x++) putRgb(raw, color(x, y), alpha);
            ObserveBitmap.writes = 0;
            Bitmap decoded = decodeKitty("f=" + format + ",s=" + width + ",v=" + height, raw.array());
            assertStripPixels(decoded, width, height, 1, alpha);
            assertEquals(3, ObserveBitmap.writes);
        }

        Class<?> decoder = terminalClass("ChafaTiffDecoder");
        Object tiff = ReflectionHelpers.callStaticMethod(decoder, "parse",
            ClassParameter.from(byte[].class, tiff(width * 2 - 1, height * 2 - 1, 0)));
        assertNotNull(tiff);
        ObserveBitmap.writes = 0;
        Bitmap decoded = ReflectionHelpers.callInstanceMethod(tiff, "decode", ClassParameter.from(int.class, 2));
        assertStripPixels(decoded, width, height, 2, true);
        assertEquals(3, ObserveBitmap.writes);
    }

    private static void assertStripPixels(Bitmap decoded, int width, int height, int sample, boolean alpha) {
        assertNotNull(decoded);
        assertEquals(width, decoded.getWidth());
        assertEquals(height, decoded.getHeight());
        for (int y = 0; y < height; y++) {
            for (int x : new int[] {0, 1, width - 1}) {
                int expected = color(x * sample, y * sample);
                if (!alpha) expected |= 0xff000000;
                if ((expected >>> 24) == 0) expected = Color.TRANSPARENT;
                assertEquals(expected, decoded.getPixel(x, y));
            }
        }
    }
}
