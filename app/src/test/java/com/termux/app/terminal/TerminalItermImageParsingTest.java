package com.termux.app.terminal;

import android.app.Application;

import com.termux.shared.termux.terminal.TermuxTerminalSessionClientBase;
import com.termux.terminal.ITermImage;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalOutput;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

import java.util.List;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class)
public class TerminalItermImageParsingTest {
    private static final class Logs extends TermuxTerminalSessionClientBase {
        final StringBuilder messages = new StringBuilder();
        @Override public void logError(String tag, String message) { messages.append(message).append('\n'); }
        @Override public void logWarn(String tag, String message) { messages.append(message).append('\n'); }
    }

    private static final class Image extends ITermImage {
        Image(Logs logs, boolean multipart) { super(logs, multipart); }
        int encodedLength() { return ReflectionHelpers.getField(this, "mEncodedLength"); }
        byte[] staging() { return ReflectionHelpers.getField(this, "mImageData"); }
    }

    private final Logs logs = new Logs();
    private final TerminalEmulator terminal = emulator();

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

    @Test
    public void singleAndMultipartBase64PreserveUsefulProtocolForms() {
        byte[] bytes = {0, 1, 2, 3};
        String encoded = "AAECAw==";
        Image single = new Image(logs, false);
        StringBuilder args = new StringBuilder("inline=1;name=;width=50%;height=auto;preserveAspectRatio=0:").append(encoded);
        int payload = single.readArguments(terminal, args, 0);
        assertTrue(payload > 0);
        assertEquals(320, single.getWidth());
        assertEquals(-1, single.getHeight());
        assertTrue(single.isInline());
        assertFalse(single.shouldPreserveAspectRatio());
        assertTrue(single.readImage(args, payload));
        assertTrue(single.decodeImage());
        assertArrayEquals(bytes, single.getDecodedImage());

        for (String data : List.of("AAE\r\nCAw==\n", "AAECAw")) {
            ITermImage variant = new Image(logs, false);
            StringBuilder command = new StringBuilder("inline=1:").append(data);
            int start = variant.readArguments(terminal, command, 0);
            assertTrue(variant.readImage(command, start));
            assertTrue(variant.decodeImage());
            assertArrayEquals(bytes, variant.getDecodedImage());
        }

        Image multi = new Image(logs, true);
        StringBuilder header = new StringBuilder("inline=1;width=2px;height=2px");
        assertEquals(header.length(), multi.readArguments(terminal, header, 0));
        assertTrue(multi.readImage(new StringBuilder(), 0));
        assertTrue(multi.readImage(new StringBuilder(encoded.substring(0, 3)), 0));
        assertTrue(multi.readImage(new StringBuilder(encoded.substring(3)), 0));
        assertTrue(multi.setMultiPartImageRead());
        assertTrue(multi.decodeImage());
        assertArrayEquals(bytes, multi.getDecodedImage());
    }

    private static boolean canAppendEncoded(int current, int additional) {
        return ReflectionHelpers.callStaticMethod(ITermImage.class, "canAppendEncodedImage",
            ClassParameter.from(int.class, current), ClassParameter.from(int.class, additional));
    }

    @Test
    public void multipartAggregateArithmeticAndFailureReleaseStaging() {
        // Reach the wire-size boundary without allocating a full-size transfer fixture.
        int maximum = ITermImage.MAX_ENCODED_IMAGE_SIZE;
        assertTrue(canAppendEncoded(maximum - 1, 1));
        assertTrue(canAppendEncoded(maximum, 0));
        assertFalse(canAppendEncoded(maximum, 1));
        assertFalse(canAppendEncoded(1, Integer.MAX_VALUE));

        Image multi = new Image(logs, true);
        assertTrue(multi.readArguments(terminal, new StringBuilder("inline=1"), 0) >= 0);
        assertTrue(multi.readImage(new StringBuilder("AQI="), 0));
        assertFalse(multi.readImage(new StringBuilder("_"), 0));
        assertEquals(0, multi.encodedLength());
        assertNull(multi.staging());
        assertNull(multi.getDecodedImage());
        assertFalse(multi.setMultiPartImageRead());
        assertFalse(multi.decodeImage());
    }

    @Test
    public void malformedArgumentsAndBase64NeverLeakPayloadsToLogs() {
        String secret = "PRIVATE_IMAGE_PAYLOAD_MUST_NOT_BE_LOGGED";
        for (String header : List.of("inline=1;broken:", "width=999999999999999999999999px:", "width=-10px:")) {
            assertEquals(header, -1, new Image(logs, false)
                .readArguments(terminal, new StringBuilder(header).append(secret), 0));
        }
        Image badCharacter = new Image(logs, false);
        StringBuilder data = new StringBuilder("inline=1:").append(secret);
        int start = badCharacter.readArguments(terminal, data, 0);
        assertTrue(start >= 0);
        assertFalse(badCharacter.readImage(data, start));
        Image badPadding = new Image(logs, false);
        StringBuilder padding = new StringBuilder("inline=1:A===");
        int offset = badPadding.readArguments(terminal, padding, 0);
        assertTrue(badPadding.readImage(padding, offset));
        assertFalse(badPadding.decodeImage());
        assertFalse(logs.messages.toString().contains(secret));
        assertFalse(logs.messages.toString().contains("A==="));
        assertNull(badPadding.getDecodedImage());
        assertEquals(0, badPadding.encodedLength());
    }

    @Test
    public void oversizedUnknownKeysAndLeadingZerosDoNotChangeValidArguments() {
        int length = 1024 * 1024;
        StringBuilder unknown = new StringBuilder().repeat('X', length).append("=v;INLINE=1:AQI=");
        Image ignored = new Image(logs, false);
        int start = ignored.readArguments(terminal, unknown, 0);
        assertTrue(ignored.isInline());
        assertTrue(ignored.readImage(unknown, start));
        assertTrue(ignored.decodeImage());
        assertArrayEquals(new byte[] {1, 2}, ignored.getDecodedImage());

        StringBuilder zeroWidth = new StringBuilder("WiDtH=").repeat('0', length).append("2px;HeIgHt=AuTo:AQI=");
        Image dimensions = new Image(logs, false);
        assertTrue(dimensions.readArguments(terminal, zeroWidth, 0) >= 0);
        assertEquals(2, dimensions.getWidth());
        assertEquals(-1, dimensions.getHeight());
    }

    @Test(timeout = 10000)
    public void repeatedShortArgumentsAreScannedLinearly() {
        StringBuilder args = new StringBuilder().repeat("x=0;", 256 * 1024).append("inline=1:AQI=");
        Image image = new Image(logs, false);
        int separator = image.readArguments(terminal, args, 0);
        assertEquals(args.length() - 5, separator);
        assertTrue(image.isInline());
        assertTrue(image.readImage(args, separator));
        assertTrue(image.decodeImage());
        assertArrayEquals(new byte[] {1, 2}, image.getDecodedImage());
    }
}
