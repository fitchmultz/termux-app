package com.termux.terminal;

import junit.framework.TestCase;

public class WcWidthTest extends TestCase {

	private static void assertWidthIs(int expectedWidth, int codePoint) {
		int wcWidth = WcWidth.width(codePoint);
		assertEquals("U+" + Integer.toHexString(codePoint), expectedWidth, wcWidth);
	}

	public void testAllUnicodeWidthsMatchIntervalsAndBoundedVariationLookahead() {
		for (int cp = 0; cp <= Character.MAX_VALUE; cp++) {
			if (WcWidth.width(cp) != WcWidth.intervalWidth(cp)) fail("U+" + Integer.toHexString(cp));
			if (WcWidth.isEmojiVariationSequenceBase(cp) != WcWidth.intervalIsEmojiVariationSequenceBase(cp))
				fail("variation base mismatch U+" + Integer.toHexString(cp));
		}
		assertFalse(WcWidth.isEmojiVariationSequenceBase(-1));
		assertFalse(WcWidth.isEmojiVariationSequenceBase(0x10000));
		assertTrue(WcWidth.isEmojiVariationSequenceBase(0x1F5E1));
		assertTrue(WcWidth.isEmojiVariationSequenceBase(0x1F6F3));
		assertFalse(WcWidth.isEmojiVariationSequenceBase(0x1F6F4));
		assertFalse(WcWidth.isEmojiVariationSequenceBase(Character.MAX_CODE_POINT));
		for (String glyph : new String[]{"❤", "1", "🖥"}) {
			char[] sequence = (glyph + "\ufe0f").toCharArray();
			assertEquals(1, WcWidth.width(sequence, 0, glyph.length()));
			assertEquals(2, WcWidth.width(sequence, 0, sequence.length));
		}
		assertEquals(1, WcWidth.width("A\ufe0f".toCharArray(), 0));
	}

	public void testKnownCodePointWidths() {
		for (int i = 0x20; i <= 0x7E; i++) {
			assertWidthIs(1, i);
		}
		assertWidthIs(1, 'å');
		assertWidthIs(1, 'ä');
		assertWidthIs(1, 'ö');
		assertWidthIs(1, 0x23F2);

		assertWidthIs(2, 'Ａ');
		assertWidthIs(2, 'Ｂ');
		assertWidthIs(2, 'Ｃ');
		assertWidthIs(2, '中');
		assertWidthIs(2, '文');
		assertWidthIs(2, 0x679C);
		assertWidthIs(2, 0x679D);
		assertWidthIs(2, 0x2070E);
		assertWidthIs(2, 0x20731);
		assertWidthIs(1, 0x1F781);

		assertWidthIs(1, 0x1D11E);
		assertWidthIs(1, 0x1D11F);

		assertWidthIs(0, 0x0302);
		assertWidthIs(0, 0x0308);
		assertWidthIs(0, 0xFE0F);
		// U+2060 WORD JOINER produces no space.
		assertWidthIs(0, 0x2060);
		// U+00AD SOFT HYPHEN is spacing graphical width 1 in terminals.
		assertWidthIs(1, 0x00AD);
		assertWidthIs(0, 0x11A3); // Hangul jungseong (medial Jamo).

		assertWidthIs(2, 0x1F428); // KOALA.
		assertWidthIs(2, 0x231a);  // WATCH.
		assertWidthIs(2, 0x1F643); // UPSIDE-DOWN FACE (Unicode 8).
	}

	public void testEmojiVariationSequences() {
		assertEquals(1, WcWidth.width(0x2764)); // HEAVY BLACK HEART alone.
		assertEquals(1, WcWidth.width(0x1F5E1)); // DAGGER KNIFE alone.
		assertEquals(1, WcWidth.width(0x1F5FA)); // WORLD MAP alone.

		assertEquals(2, WcWidth.width(new char[]{0x2764, WcWidth.VARIATION_SELECTOR_16}, 0));
		assertEquals(1, WcWidth.width(new char[]{0x2764}, 0));
		assertEquals(2, WcWidth.width(new char[]{'1', WcWidth.VARIATION_SELECTOR_16}, 0));

		char[] dagger = new char[3];
		Character.toChars(0x1F5E1, dagger, 0);
		dagger[2] = WcWidth.VARIATION_SELECTOR_16;
		assertEquals(2, WcWidth.width(dagger, 0));
		assertEquals(2, WcWidth.width(dagger, 0, dagger.length));
		assertEquals(1, WcWidth.width(dagger, 0, 2));

		assertEquals(0, WcWidth.width(new char[]{'a', WcWidth.VARIATION_SELECTOR_16}, 1, 2));
	}


    public void testUnicode16And17WideRanges() {
        int[] expectedWide = {
            0x02630, 0x02637, 0x0268A, 0x0268F, 0x02FFC, 0x02FFF,
            0x031E4, 0x031E5, 0x031EF, 0x04DC0, 0x04DFF,
            0x16FF2, 0x16FF6, 0x187F8, 0x187FF, 0x18CFF, 0x18D09, 0x18D1E,
            0x18D80, 0x18DF2, 0x1D300, 0x1D306, 0x1D356, 0x1D360, 0x1D376,
            0x1F6D8, 0x1FA89, 0x1FA8A, 0x1FA8E, 0x1FA8F,
            0x1FABE, 0x1FAC6, 0x1FAC8, 0x1FACD, 0x1FADC,
            0x1FADF, 0x1FAE9, 0x1FAEA, 0x1FAEF
        };
        for (int cp : expectedWide) {
            assertEquals("Expected width 2 for U+" + Integer.toHexString(cp), 2, WcWidth.width(cp));

        }
    }

    public void testUnicode16And17CombiningMarks() {
        int[] expectedZero = {
            0x00897, 0x01ACF, 0x01ADD, 0x01AE0, 0x01AEB,
            0x10D69, 0x10D6D, 0x10EFA, 0x10EFC,
            0x113BB, 0x113C0, 0x113CE, 0x113D0, 0x113D2, 0x113E1, 0x113E2,
            0x11B60, 0x11B62, 0x11B64, 0x11B66,
            0x11F5A, 0x1611E, 0x16129, 0x1612D, 0x1612F,
            0x1E5EE, 0x1E5EF, 0x1E6E3, 0x1E6E6, 0x1E6EE, 0x1E6EF, 0x1E6F5
        };
        for (int cp : expectedZero) {
            assertEquals("Expected width 0 for U+" + Integer.toHexString(cp), 0, WcWidth.width(cp));
        }
    }

    public void testZeroWidthFormatChars() {
        assertEquals(0, WcWidth.width(0x180E));
        for (int cp = 0x2064; cp <= 0x206F; cp++) {
            assertEquals("U+" + Integer.toHexString(cp), 0, WcWidth.width(cp));
        }
        assertEquals(0, WcWidth.width(0xFEFF));
    }

    public void testZeroWidthCountHandlesBoundedAndMalformedSurrogates() {
        assertEquals(1, WcWidth.zeroWidthCharsCount(new char[]{'a', '\u0301', '\uD83D'}, 0, 3));
        assertEquals(0, WcWidth.zeroWidthCharsCount("\uD83D\uDE80".toCharArray(), 0, 1));
        assertEquals(1, WcWidth.zeroWidthCharsCount(new char[]{'\uD83D', '\u0301'}, 0, 2));
        assertEquals(1, WcWidth.zeroWidthCharsCount(Character.toChars(0x1D167), 0, 2));
    }
}
