package com.termux.terminal;

import java.lang.reflect.Field;
import java.util.Base64;
import java.util.List;
import java.util.Random;
import static org.junit.Assert.assertArrayEquals;

public class ITermImageTest extends TerminalTestCase {
    private static final String CSI = "\033[";
    private static final String OSC = "\033]";
    private static final String BEL = "\007";

    private Object emulatorField(String... path) throws ReflectiveOperationException {
        Object value = mTerminal;
        for (String name : path) {
            var field = value.getClass().getDeclaredField(name);
            field.setAccessible(true);
            value = field.get(value);
        }
        return value;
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

    public void testDecodesAcrossSingleCharacterParts() {
        mTerminal = new TerminalEmulator(mOutput, 29, 6, 8, 16, 100, null);
        byte[] bytes = new byte[12500];
        new Random(19).nextBytes(bytes);
        String encoded = Base64.getEncoder().encodeToString(bytes);
        ITermImage image = new ITermImage(null, true);
        image.readArguments(mTerminal, new StringBuilder("inline=1"), 0);
        for (int i = 0; i < encoded.length(); i++) {
            assertTrue(image.readImage(new StringBuilder().append(encoded.charAt(i)).append(" \n"), 0));
        }
        assertNull(image.getDecodedImage());
        assertTrue(image.setMultiPartImageRead());
        assertTrue(image.decodeImage());
        assertArrayEquals(bytes, image.getDecodedImage());
    }

    public void testPercentageKeepsTheExactPixelAtAWholeNumberBoundary() {
        mTerminal = new TerminalEmulator(mOutput, 29, 6, 8, 16, 100, null);
        ITermImage image = new ITermImage(null, true);
        StringBuilder arguments = new StringBuilder("width=25%;height=25%");
        assertEquals(arguments.length(), image.readArguments(mTerminal, arguments, 0));
        assertEquals(58, image.getWidth());
        assertEquals(24, image.getHeight());
    }

    public void testDataAfterPaddingFailsAndDecodedCapacityIsBounded() throws Exception {
        withTerminalSized(29, 6);
        ITermImage multi = new ITermImage(null, true);
        assertTrue(multi.readArguments(mTerminal, new StringBuilder("inline=1"), 0) >= 0);
        assertTrue(multi.readImage(new StringBuilder("AQI="), 0));
        assertNotNull(field(multi, "mImageData"));

        assertFalse(multi.readImage(new StringBuilder(" \nA"), 0));
        assertEquals(ITermImage.ImageState.FAILED, multi.getCurrentState());
        assertNull(field(multi, "mImageData"));
        assertNull(multi.getDecodedImage());

        // Trailing whitespace after '=' remains valid.
        ITermImage trailingSpace = new ITermImage(null, false);
        StringBuilder validArgs = new StringBuilder("inline=1:AQI= \r\n");
        int sep = trailingSpace.readArguments(mTerminal, validArgs, 0);
        assertTrue(trailingSpace.readImage(validArgs, sep));
        assertTrue(trailingSpace.decodeImage());
        assertArrayEquals(new byte[] {1, 2}, trailingSpace.getDecodedImage());

        // Buffer growth is capped at (MAX_ENCODED_IMAGE_SIZE / 4L) * 3L = 112.5 MiB (117,964,800 bytes).
        assertEquals(117_964_800, ITermImage.MAX_DECODED_IMAGE_SIZE);
        assertEquals(ITermImage.MAX_DECODED_IMAGE_SIZE,
            ITermImage.nextDecodedBufferCapacity(64 * 1024 * 1024));
        assertEquals(ITermImage.MAX_DECODED_IMAGE_SIZE,
            ITermImage.nextDecodedBufferCapacity(ITermImage.MAX_DECODED_IMAGE_SIZE - 1));

        ITermImage atCap = new ITermImage(null, true);
        assertTrue(atCap.readArguments(mTerminal, new StringBuilder("inline=1"), 0) >= 0);
        assertTrue(atCap.readImage(new StringBuilder("AAAA"), 0));
        setField(atCap, "mImageLength", ITermImage.MAX_DECODED_IMAGE_SIZE);
        assertFalse(atCap.readImage(new StringBuilder("AA=="), 0));
        assertEquals(ITermImage.ImageState.FAILED, atCap.getCurrentState());
        assertNull(field(atCap, "mImageData"));
    }

    public void testInvalidResizePreservesCellSizeAndInFlightImage() throws Exception {
        withTerminalSized(8, 3).enterString(OSC + "1337;MultipartFile=inline=1" + BEL);
        Object pending = emulatorField("mEscapeParser", "mOsc", "mITermImage");
        assertNotNull(pending);
        for (int[] dimensions : new int[][]{{1, 3}, {8, 1}}) {
            try {
                mTerminal.resize(dimensions[0], dimensions[1], 22, 23);
                fail("The terminal must be at least 2 by 2");
            } catch (IllegalArgumentException expected) {
                assertSame(pending, emulatorField("mEscapeParser", "mOsc", "mITermImage"));
                assertEnteringStringGivesResponse(CSI + "16t", CSI + "6;15;13t");
            }
        }
    }

    public void testMalformedOscDiscardsThePendingMultipartImage() throws Exception {
        for (String malformed : List.of("bad;ignored", "4;abc;?", "4;256;?", "1337", "1337;")) {
            withTerminalSized(8, 2).enterString(OSC + "1337;MultipartFile=inline=1" + BEL);
            assertNotNull(emulatorField("mEscapeParser", "mOsc", "mITermImage"));
            enterString(OSC + malformed + BEL + "OK").assertLinesAre("OK      ", "        ");
            assertNull("Retained multipart image after " + malformed, emulatorField("mEscapeParser", "mOsc", "mITermImage"));
        }
    }
}
