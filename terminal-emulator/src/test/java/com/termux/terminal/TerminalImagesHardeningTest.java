package com.termux.terminal;

import org.junit.Test;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Random;

import static org.junit.Assert.*;

public class TerminalImagesHardeningTest {
    private final TerminalTestCase.MockTerminalOutput output = new TerminalTestCase.MockTerminalOutput();
    private final TerminalEmulator terminal = new TerminalEmulator(output, 29, 6, 8, 16, 100, null);

    private static KittyImage kitty(String controls) {
        return new KittyImage(new StringBuilder(controls));
    }

    private static void read(KittyImage image, String data) {
        data.chars().forEach(image::read);
    }

    private void append(String value) {
        byte[] bytes = value.getBytes(StandardCharsets.US_ASCII);
        terminal.append(bytes, bytes.length);
    }

    @Test public void largeRawKittyDeclarationAllocatesOnlyForBytesReceived() throws Exception {
        KittyImage image = kitty("s=4096,v=4096,m=1");
        image.start();
        read(image, "AA");
        Field data = KittyImage.class.getDeclaredField("data");
        data.setAccessible(true);
        assertTrue(((byte[]) data.get(image)).length <= 4096);
        image.fail("EINVAL");
        assertNull(data.get(image));

        byte[] pixels = new byte[4 * 128 * 17];
        new Random(7).nextBytes(pixels);
        KittyImage complete = kitty("s=128,v=17");
        complete.start();
        read(complete, Base64.getEncoder().encodeToString(pixels));
        assertArrayEquals(pixels, complete.finish());
    }

    @Test public void quietOnlyCommandDoesNotCompleteAnEarlierKittyTransfer() {
        append("\033_Gi=51,s=1,v=1,m=1;AAAA\033\\");
        append("\033_Gq=1;AA==\033\\");
        assertEquals("", output.getOutputAndClear());
        append("\033_Ga=p,i=51\033\\");
        assertTrue(output.getOutputAndClear().contains("ENOENT"));
    }

    @Test public void kittyPaddedChunkCanEndWithAnEmptyTerminator() {
        KittyImage image = kitty("s=1,v=1,m=1");
        image.start();
        read(image, "ABEiMw==");
        assertNull(image.error);
        image.continueWith(kitty("m=0"));
        assertArrayEquals(new byte[] {0, 17, 34, 51}, image.finish());

        for (String invalid : new String[] {"ABEiMw=A", "ABEiMw==A", "ABEiMw=", "ABEiMw==="}) {
            KittyImage rejected = kitty("s=1,v=1,m=1");
            rejected.start();
            read(rejected, invalid);
            rejected.continueWith(kitty("m=0"));
            assertNull(invalid, rejected.finish());
            assertEquals("EBADDATA", rejected.error);
        }
    }

    @Test public void itermCollectsDecodedBytesAcrossSingleCharacterParts() throws Exception {
        byte[] bytes = new byte[12500];
        new Random(19).nextBytes(bytes);
        String encoded = Base64.getEncoder().encodeToString(bytes);
        ITermImage image = new ITermImage(null, true);
        image.readArguments(terminal, new StringBuilder("inline=1"), 0);
        for (int i = 0; i < encoded.length(); i++) {
            assertTrue(image.readImage(new StringBuilder().append(encoded.charAt(i)).append(" \n"), 0));
        }
        Field staging = ITermImage.class.getDeclaredField("mImageData");
        staging.setAccessible(true);
        byte[] collected = (byte[]) staging.get(image);
        assertTrue(collected.length < encoded.length());
        for (int i = 0; i < bytes.length; i++) assertEquals(bytes[i], collected[i]);
        assertNull(image.getDecodedImage());
        assertTrue(image.setMultiPartImageRead());
        assertTrue(image.decodeImage());
        assertArrayEquals(bytes, image.getDecodedImage());
        assertNull(staging.get(image));
    }

    @Test public void itermPercentageKeepsAnExactPixelAtAWholeNumberBoundary() {
        ITermImage image = new ITermImage(null, true);
        StringBuilder arguments = new StringBuilder("width=25%;height=25%");
        assertEquals(arguments.length(), image.readArguments(terminal, arguments, 0));
        assertEquals(58, image.getWidth());
        assertEquals(24, image.getHeight());
    }
}
