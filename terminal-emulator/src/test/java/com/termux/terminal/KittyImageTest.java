package com.termux.terminal;

import java.lang.reflect.Field;
import java.util.Base64;
import java.util.List;
import java.util.Random;
import static org.junit.Assert.assertArrayEquals;

public class KittyImageTest extends TerminalTestCase {
    private static KittyImage kitty(String controls) {
        return new KittyImage(new StringBuilder(controls));
    }

    private static void read(KittyImage image, String data) {
        data.chars().forEach(image::read);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    public void testRawAndCacheLimitOverflowHaveDistinctErrors() throws Exception {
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

    public void testBase64AllowsOnlyProtocolWhitespace() {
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

    public void testOnlyRawUploadDimensionsAreBoundedAfterParsing() {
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

    public void testPngUsesBoundedChunksAndReleasesThem() {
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

        List<byte[]> chunks = png.chunks;
        byte[] current = png.data;
        assertNotNull(chunks);
        assertEquals(1, chunks.size());
        assertEquals(KittyImage.MAX_PNG_CHUNK_SIZE, chunks.get(0).length);
        assertEquals(KittyImage.MAX_PNG_CHUNK_SIZE, current.length);

        byte[] finished = png.finish();
        assertArrayEquals(payload, finished);
        assertNull(png.chunks);
        assertNull(png.data);

        KittyImage failed = kitty("f=100");
        failed.start();
        for (int i = 0; i < encoded.length(); i++) {
            failed.read(encoded.charAt(i));
        }
        assertNotNull(failed.chunks);
        failed.fail("EINVAL");
        assertNull(failed.chunks);
        assertNull(failed.data);
    }

    public void testTailAcceptsOnlyCanonicalPadBits() {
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

    public void testLargeRawDeclarationAllocatesForReceivedBytes() {
        KittyImage image = kitty("s=4096,v=4096,m=1");
        image.start();
        read(image, "AA");
        assertTrue(image.data.length <= 4096);
        image.fail("EINVAL");
        assertNull(image.data);

        byte[] pixels = new byte[4 * 128 * 17];
        new Random(7).nextBytes(pixels);
        KittyImage complete = kitty("s=128,v=17");
        complete.start();
        read(complete, Base64.getEncoder().encodeToString(pixels));
        assertArrayEquals(pixels, complete.finish());
    }

    public void testRawUploadReturnsItsBufferWithoutCopyingTheTail() {
        int expectedLength = 257 * 64 * 4; // One RGBA column larger than 64 KiB.
        int beforeGrowth = ((32 * 1024) * 8 + 5) / 6;
        int fullPayload = (expectedLength * 8 + 5) / 6;
        KittyImage image = kitty("s=257,v=64");
        image.start();
        read(image, "A".repeat(beforeGrowth));
        assertEquals(32 * 1024, image.data.length);
        image.read('A');
        byte[] buffer = image.data;
        assertEquals(expectedLength, buffer.length);
        read(image, "A".repeat(fullPayload - beforeGrowth - 1));
        assertSame(buffer, image.finish());
    }

    public void testPaddedChunkCanEndWithAnEmptyTerminator() {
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

    public void testUnknownHeaderKeysKeepThePendingTransferAttached() {
        withTerminalSized(8, 2).enterString("\033_Gi=77,s=1,v=1,m=1;ABEi\033\\");
        // Invalid padding is attributed to the pending transfer before bitmap decoding.
        assertEnteringStringGivesResponse("\033_Gm=0,Z=1;Mw=A\033\\",
            "\033_Gi=77;EBADDATA:graphics command failed\033\\");
    }

    public void testQuietOnlyCommandDoesNotCompleteAnEarlierTransfer() {
        withTerminalSized(8, 2).enterString("\033_Gi=51,s=1,v=1,m=1;AAAA\033\\");
        assertEnteringStringGivesResponse("\033_Gq=1;AA==\033\\", "");
        assertEnteringStringGivesResponse("\033_Ga=p,i=51\033\\",
            "\033_Gi=51;ENOENT:graphics command failed\033\\");
    }
}
