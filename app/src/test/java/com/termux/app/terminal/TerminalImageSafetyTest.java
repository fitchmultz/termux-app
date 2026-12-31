package com.termux.app.terminal;

import android.app.Application;
import android.graphics.Bitmap;
import android.graphics.Color;

import com.termux.shared.termux.terminal.TermuxTerminalSessionClientBase;
import com.termux.terminal.ITermImage;
import com.termux.terminal.TerminalBitmap;
import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalOutput;
import com.termux.terminal.TerminalRendererState;
import com.termux.terminal.TerminalSessionClient;
import com.termux.terminal.TerminalSixel;
import com.termux.terminal.TextStyle;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.util.ReflectionHelpers;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;

import static org.junit.Assert.*;

/** Native BitmapFactory/Canvas coverage; deliberately does not replace graphics with shadows. */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application.class)
public class TerminalImageSafetyTest {
    private static final class Logs extends TermuxTerminalSessionClientBase {
        final StringBuilder messages = new StringBuilder();
        @Override public void logError(String tag, String message) { messages.append(message).append('\n'); }
        @Override public void logWarn(String tag, String message) { messages.append(message).append('\n'); }
    }

    private final Logs logs = new Logs();

    private TerminalBuffer screen(int columns, int rows) {
        return new TerminalBuffer(logs, columns, rows + 24, rows);
    }

    private TerminalEmulator emulator() {
        TerminalOutput output = new TerminalOutput() {
            @Override public void write(byte[] data, int offset, int count) {}
            @Override public void titleChanged(String oldTitle, String newTitle) {}
            @Override public void onCopyTextToClipboard(String text) {}
            @Override public void onPasteTextFromClipboard() {}
            @Override public void onBell() {}
            @Override public void onColorsChanged() {}
        };
        return new TerminalEmulator(output, 80, 24, 8, 16, 100, logs);
    }

    private static Bitmap colors() {
        Bitmap bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888);
        bitmap.setPixel(0, 0, Color.RED);
        bitmap.setPixel(1, 0, Color.GREEN);
        bitmap.setPixel(0, 1, Color.BLUE);
        bitmap.setPixel(1, 1, Color.YELLOW);
        return bitmap;
    }

    private static byte[] png(Bitmap bitmap) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes));
        return bytes.toByteArray();
    }

    @Test
    public void retainedScreensImagesAndTransfersFollowClientReplacement() {
        TerminalEmulator emulator = emulator();
        TerminalBuffer main = emulator.getScreen();
        main.addTerminalBitmapForImage(png(colors()), 0, 0, 8, 16, -1, -1, true);
        TerminalBitmap image = main.getTerminalBitmap(main.getStyleAt(0, 0));
        assertNotNull(image);
        byte[] beginFrame = "\033[?2026h".getBytes(StandardCharsets.UTF_8);
        emulator.append(beginFrame, beginFrame.length);
        TerminalRendererState completed = emulator.getRendererState();

        byte[] multipart = "\033]1337;MultipartFile=inline=1\007".getBytes(StandardCharsets.UTF_8);
        emulator.append(multipart, multipart.length);
        Object escapeParser = ReflectionHelpers.getField(emulator, "mEscapeParser");
        Object oscProcessor = ReflectionHelpers.getField(escapeParser, "mOsc");
        ITermImage transfer = ReflectionHelpers.getField(oscProcessor, "mITermImage");
        assertNotNull(transfer);
        main.sixelStart(1, 6);
        TerminalSixel sixel = ReflectionHelpers.getField(main, "mTerminalSixel");
        assertNotNull(sixel);
        TerminalBuffer alternate = ReflectionHelpers.getField(emulator, "mAltBuffer");

        Logs replacement = new Logs();
        emulator.updateTerminalSessionClient(replacement);
        TerminalSessionClient[] retainedClients = {
            main.getClient(), alternate.getClient(), completed.getScreen().getClient(),
            image.getClient(), completed.getScreen().getTerminalBitmap(
                completed.getScreen().getStyleAt(0, 0)).getClient(),
            transfer.getClient(), sixel.getClient()
        };
        for (TerminalSessionClient client : retainedClients) client.logError("test", "replacement");
        assertEquals("", logs.messages.toString());
        assertEquals("replacement\n".repeat(retainedClients.length), replacement.messages.toString());

        // A second replacement must release the first replacement too, not chain delegates.
        emulator.updateTerminalSessionClient(logs);
        for (TerminalSessionClient client : retainedClients) client.logError("test", "original");
        assertEquals("original\n".repeat(retainedClients.length), logs.messages.toString());
        assertEquals("replacement\n".repeat(retainedClients.length), replacement.messages.toString());

        emulator.updateTerminalSessionClient(null);
        for (TerminalSessionClient client : retainedClients) client.logError("replacement-null", "fallback");
        assertEquals(retainedClients.length, org.robolectric.shadows.ShadowLog.getLogsForTag("replacement-null").size());
        assertEquals("fallback", org.robolectric.shadows.ShadowLog.getLogsForTag("replacement-null").get(0).msg);
    }

    @Test
    public void checkedLongDimensionsRespectAndroidDrawLimits() {
        assertTrue(TerminalBitmap.isBitmapSizeValid(1, 1));
        assertFalse(TerminalBitmap.isBitmapSizeValid(0, 1));
        assertFalse(TerminalBitmap.isBitmapSizeValid(1, -1));
        assertFalse(TerminalBitmap.isBitmapSizeValid(Integer.MAX_VALUE, Integer.MAX_VALUE));
        assertFalse(TerminalBitmap.isBitmapSizeValid(Long.MAX_VALUE, Long.MAX_VALUE));
        assertFalse(TerminalBitmap.isBitmapSizeValid(TerminalBitmap.MAX_BITMAP_DIMENSION + 1L, 1));
        int width = 4096;
        int height = TerminalBitmap.MAX_BITMAP_SIZE / (width * 4);
        assertTrue(TerminalBitmap.isBitmapSizeValid(width, height));
        assertFalse(TerminalBitmap.isBitmapSizeValid(width, height + 1L));
    }

    @Test
    public void resizeCopiesPixelsAndPadsTransparentlyWithoutChangingSource() {
        Bitmap source = colors();
        source.setDensity(1); // Copy geometry must not depend on source/display density.
        Bitmap padded = TerminalBitmap.resizeBitmap("test", "image", logs, source, 4, 4);
        assertNotNull(padded);
        assertEquals(Color.RED, padded.getPixel(0, 0));
        assertEquals(Color.YELLOW, padded.getPixel(1, 1));
        assertEquals(Color.TRANSPARENT, padded.getPixel(3, 3));
        assertEquals(2, source.getWidth());
        assertEquals(Color.GREEN, source.getPixel(1, 0));
        Bitmap cropped = TerminalBitmap.resizeBitmap("test", "image", logs, source, 1, 2);
        assertNotNull(cropped);
        assertEquals(Color.BLUE, cropped.getPixel(0, 1));
        assertNull(TerminalBitmap.resizeBitmap("test", "image", logs, source, 65536, 65536));
        assertNull(TerminalBitmap.resizeBitmapConstrained("test", "image", logs, source,
            2, 2, Integer.MAX_VALUE, Integer.MAX_VALUE, 80));
        assertNull(TerminalBitmap.resizeBitmapConstrained("test", "image", logs, source, 2, 2, 0, 1, 80));
        assertFalse(source.isRecycled());
    }

    @Test
    public void imageDecodePadsScalesAndClipsTheVisibleLeftPortion() {
        byte[] image = png(colors());
        TerminalBuffer buffer = screen(4, 8);
        TerminalBitmap padded = TerminalBitmap.build(buffer, 65535, image, 0, 0, 4, 4, -1, -1, true);
        assertNotNull(padded);
        assertEquals(4, padded.getBitmap().getWidth());
        assertEquals(4, padded.getBitmap().getHeight());
        assertEquals(Color.YELLOW, padded.getBitmap().getPixel(1, 1));
        assertEquals(Color.TRANSPARENT, padded.getBitmap().getPixel(3, 3));
        assertArrayEquals(new int[] {1, 1}, padded.getCursorDelta());
        assertEquals(65535, TextStyle.getTerminalBitmapNum(buffer.getStyleAt(0, 0)));

        TerminalBitmap preserve = TerminalBitmap.build(buffer, 0, image, 0, 1, 2, 2, 8, 4, true);
        assertNotNull(preserve);
        assertEquals(4, preserve.getBitmap().getWidth());
        assertEquals(4, preserve.getBitmap().getHeight());
        TerminalBitmap stretch = TerminalBitmap.build(buffer, 1, image, 0, 1, 2, 2, 8, 4, false);
        assertNotNull(stretch);
        assertEquals(8, stretch.getBitmap().getWidth());
        assertEquals(4, stretch.getBitmap().getHeight());

        Bitmap stripes = Bitmap.createBitmap(4, 2, Bitmap.Config.ARGB_8888);
        stripes.eraseColor(Color.GREEN);
        stripes.setPixel(0, 0, Color.RED);
        stripes.setPixel(1, 0, Color.RED);
        stripes.setPixel(0, 1, Color.RED);
        stripes.setPixel(1, 1, Color.RED);
        TerminalBitmap clipped = TerminalBitmap.build(buffer, 2, png(stripes), 3, 0, 2, 2, -1, -1, true);
        assertNotNull(clipped);
        assertEquals(2, clipped.getBitmap().getWidth());
        assertEquals(2, clipped.getBitmap().getHeight());
        assertEquals(Color.RED, clipped.getBitmap().getPixel(1, 1));
    }

    @Test(timeout = 10000)
    public void invalidImageHeadersAndPlacementsFailBeforeChangingCells() {
        TerminalBuffer buffer = screen(4, 4);
        buffer.setChar(0, 0, 'X', 0);
        long originalStyle = buffer.getStyleAt(0, 0);
        // Upstream's requested-size sampling loop could hang when decodeBounds returned -1.
        assertNull(TerminalBitmap.build(buffer, 0, new byte[] {1, 2, 3}, 0, 0, 2, 2, 8, 8, true));
        assertNull(TerminalBitmap.build(buffer, 0, colors(), 0, 0, 0, 2));
        assertNull(TerminalBitmap.build(buffer, 65536, colors(), 0, 0, 2, 2));
        assertNull(TerminalBitmap.build(buffer, 0, colors(), 4, 0, 2, 2));
        assertNull(TerminalBitmap.build(buffer, 0, colors(), 0, -1, 2, 2));
        assertNull(TerminalBitmap.build(buffer, 0, png(colors()), 0, 0, Integer.MAX_VALUE, 2, -1, -1, true));

        // Keep a valid PNG header/CRC but request the full undrawable width. Header
        // preflight must reject it before pixel decode; requested downsampling is separate.
        byte[] hugeHeader = png(colors());
        ByteBuffer.wrap(hugeHeader).putInt(16, 65536);
        CRC32 crc = new CRC32();
        crc.update(hugeHeader, 12, 17);
        ByteBuffer.wrap(hugeHeader).putInt(29, (int) crc.getValue());
        assertNull(TerminalBitmap.build(buffer, 0, hugeHeader, 0, 0, 2, 2, -1, -1, true));
        assertEquals(originalStyle, buffer.getStyleAt(0, 0));
        assertEquals("X", buffer.getSelectedText(0, 0, 0, 0));
    }

    @Test
    public void placementReportsInternalScrollsAndPreservesSixteenBitCellOffsets() {
        TerminalBuffer buffer = screen(2, 2);
        Bitmap tall = Bitmap.createBitmap(1, 4100, Bitmap.Config.ARGB_8888);
        TerminalBitmap image = TerminalBitmap.build(buffer, 65535, tall, 0, 1, 1, 1);
        assertNotNull(image);
        assertEquals(4099, image.getBufferScrollLines());
        assertEquals(1, image.getScrollLines());
        long lastCell = buffer.getStyleAt(1, 0);
        assertEquals(65535, TextStyle.getTerminalBitmapNum(lastCell));
        assertEquals(4099, TextStyle.getTerminalBitmapY(lastCell));
        assertEquals(0, TextStyle.getTerminalBitmapX(lastCell));

        TerminalBuffer wideBuffer = screen(4100, 1);
        Bitmap wide = Bitmap.createBitmap(4100, 1, Bitmap.Config.ARGB_8888);
        assertNotNull(TerminalBitmap.build(wideBuffer, 65535, wide, 0, 0, 1, 1));
        assertEquals(4099, TextStyle.getTerminalBitmapX(wideBuffer.getStyleAt(0, 4099)));
    }

    @Test
    public void sixelPixelsOverprintGrowAndHonorRasterExtents() {
        TerminalSixel sixel = TerminalSixel.build(logs, 1, 1);
        assertNotNull(sixel);
        sixel.setRGBColor(1, 100, 0, 0);
        assertTrue(sixel.readData('~', 2));
        assertEquals(Color.RED, sixel.getBitmap().getPixel(1, 5));
        sixel.setRGBColor(2, 0, 100, 0);
        assertTrue(sixel.readData('$', 1));
        assertTrue(sixel.readData('@', 1));
        assertEquals(Color.GREEN, sixel.getBitmap().getPixel(0, 0));
        assertEquals(Color.RED, sixel.getBitmap().getPixel(0, 1));
        assertTrue(sixel.readData('-', 1));
        assertTrue(sixel.readData('~', 1));
        assertEquals(Color.GREEN, sixel.getBitmap().getPixel(0, 11));
        assertEquals(2, sixel.getWidth());
        assertEquals(12, sixel.getHeight());
        assertTrue(sixel.resize(8, 18));
        TerminalBitmap image = TerminalBitmap.build(screen(8, 8), 0, sixel, 0, 0, 4, 6);
        assertNotNull(image);
        assertEquals(8, image.getBitmap().getWidth());
        assertEquals(18, image.getBitmap().getHeight());
        assertEquals(Color.TRANSPARENT, image.getBitmap().getPixel(7, 17));
    }

    @Test
    public void invalidSixelDimensionsRepeatsAndColorsCannotOverflowOrAllocate() {
        assertNull(TerminalSixel.build(logs, 0, 6));
        assertNull(TerminalSixel.build(logs, Integer.MAX_VALUE, Integer.MAX_VALUE));
        TerminalSixel sixel = TerminalSixel.build(logs, 1, 6);
        assertNotNull(sixel);
        assertFalse(sixel.resize(65536, 65536));
        assertFalse(sixel.resize(-1, 6));
        assertFalse(sixel.readData('~', -1));
        assertTrue(sixel.readData('~', 0));
        assertFalse(sixel.readData('~', Integer.MAX_VALUE));
        assertFalse(sixel.readData('!', 1));
        assertEquals(1, sixel.getBitmap().getWidth());
        int color = sixel.getColor();
        sixel.setRGBColor(1, Integer.MAX_VALUE, -1, 100);
        assertEquals(color, sixel.getColor());
        assertTrue(sixel.readData('?', TerminalSixel.SIXEL__MAX_REPEAT));
        int x = sixel.getCurX();
        assertFalse(sixel.readData('?', 1));
        assertEquals(x, sixel.getCurX());
        for (int i = 0; i < TerminalBitmap.MAX_BITMAP_DIMENSION / 6; i++) {
            assertTrue(sixel.readData('-', 1));
        }
        assertFalse(sixel.readData('-', 1));
        assertTrue(sixel.getCurY() <= TerminalBitmap.MAX_BITMAP_DIMENSION);
    }


}
