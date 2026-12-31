package com.termux.terminal;

import junit.framework.TestCase;

public class TextStyleTest extends TestCase {

	private static final int[] ALL_EFFECTS = new int[]{0, TextStyle.CHARACTER_ATTRIBUTE_BOLD, TextStyle.CHARACTER_ATTRIBUTE_ITALIC,
			TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE, TextStyle.CHARACTER_ATTRIBUTE_BLINK, TextStyle.CHARACTER_ATTRIBUTE_INVERSE,
			TextStyle.CHARACTER_ATTRIBUTE_INVISIBLE, TextStyle.CHARACTER_ATTRIBUTE_STRIKETHROUGH, TextStyle.CHARACTER_ATTRIBUTE_PROTECTED,
			TextStyle.CHARACTER_ATTRIBUTE_DIM};

	public void testEncodingSingle() {
		int[] colors = {0, 1, 127, 255, 256, 257, 258};
		for (int fx : ALL_EFFECTS) {
			for (int fg : colors) {
				for (int bg : colors) {
					long encoded = TextStyle.encode(fg, bg, fx);
					assertEquals(fg, TextStyle.decodeForeColor(encoded));
					assertEquals(bg, TextStyle.decodeBackColor(encoded));
					assertEquals(fx, TextStyle.decodeEffect(encoded));
				}
			}
		}
	}

	public void testEncoding24Bit() {
		int[] values = {255, 240, 127, 1, 0};
		for (int red : values) {
			for (int green : values) {
				for (int blue : values) {
					int argb = 0xFF000000 | (red << 16) | (green << 8) | blue;
					long encoded = TextStyle.encode(argb, 0, 0);
					assertEquals(argb, TextStyle.decodeForeColor(encoded));
					encoded = TextStyle.encode(0, argb, 0);
					assertEquals(argb, TextStyle.decodeBackColor(encoded));
				}
			}
		}
	}


	public void testEncodingCombinations() {
		for (int f1 : ALL_EFFECTS) {
			for (int f2 : ALL_EFFECTS) {
				int combined = f1 | f2;
				assertEquals(combined, TextStyle.decodeEffect(TextStyle.encode(0, 0, combined)));
			}
		}
	}

    public void testBitmapCellFieldsRoundTripWithoutSignedOrCoordinateTruncation() {
        for (int bitmap : new int[]{0, 32768, 65535}) {
            for (int coordinate : new int[]{0, 4096, 65535}) {
                long style = TextStyle.encodeTerminalBitmap(bitmap, coordinate, coordinate);
                assertTrue(TextStyle.isTerminalBitmap(style));
                assertEquals(bitmap, TextStyle.getTerminalBitmapNum(style));
                assertEquals(coordinate, TextStyle.getTerminalBitmapX(style));
                assertEquals(coordinate, TextStyle.getTerminalBitmapY(style));
            }
        }
        assertEquals(-1, TextStyle.getTerminalBitmapNum(TextStyle.NORMAL));
        try {
            TextStyle.encodeTerminalBitmap(65536, 0, 0);
            fail("Bitmap IDs must fit their style field");
        } catch (IllegalArgumentException expected) {}
    }


    public void testDecodeEffectMasksOutTrueColorBits() {
        int fg = 0xFF123456;
        int bg = 0xFF654321;
        assertEquals(0, TextStyle.decodeEffect(TextStyle.encode(fg, 0, 0)));
        assertEquals(0, TextStyle.decodeEffect(TextStyle.encode(0, bg, 0)));
        assertEquals(0, TextStyle.decodeEffect(TextStyle.encode(fg, bg, 0)));
        int fx = TextStyle.CHARACTER_ATTRIBUTE_BOLD | TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE | TextStyle.CHARACTER_ATTRIBUTE_DIM;
        assertEquals(fx, TextStyle.decodeEffect(TextStyle.encode(fg, bg, fx)));
    }
}
