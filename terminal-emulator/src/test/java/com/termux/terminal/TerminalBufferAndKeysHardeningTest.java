package com.termux.terminal;

import android.view.KeyEvent;

import junit.framework.TestCase;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Properties;

public class TerminalBufferAndKeysHardeningTest extends TestCase {

    public void testS09_1_selectedTextPreservesWideGlyphWhenEndingOnBaseColumn() {
        TerminalBuffer buffer = new TerminalBuffer(8, 2, 2);
        buffer.setChar(0, 0, 'a', TextStyle.NORMAL);
        buffer.setChar(1, 0, '漢', TextStyle.NORMAL);
        buffer.setChar(3, 0, 'b', TextStyle.NORMAL);
        assertEquals("a漢", buffer.getSelectedText(0, 0, 1, 0));
        assertEquals("漢", buffer.getSelectedText(1, 0, 1, 0));
        assertEquals("a漢", buffer.getSelectedText(0, 0, 2, 0));
        assertEquals("a漢b", buffer.getSelectedText(0, 0, 3, 0));
        assertEquals("", buffer.getSelectedText(2, 0, 1, 0));

        TerminalBuffer emojiBuffer = new TerminalBuffer(8, 2, 2);
        emojiBuffer.setChar(0, 0, 'a', TextStyle.NORMAL);
        emojiBuffer.setChar(1, 0, 0x1F680, TextStyle.NORMAL);
        emojiBuffer.setChar(3, 0, 'b', TextStyle.NORMAL);
        assertEquals("a🚀", emojiBuffer.getSelectedText(0, 0, 1, 0));

        TerminalBuffer combiningBuffer = new TerminalBuffer(8, 2, 2);
        combiningBuffer.setChar(0, 0, 'a', TextStyle.NORMAL);
        combiningBuffer.setChar(1, 0, '漢', TextStyle.NORMAL);
        combiningBuffer.setChar(2, 0, 0x0301, TextStyle.NORMAL);
        combiningBuffer.setChar(3, 0, 'b', TextStyle.NORMAL);
        assertEquals("a漢\u0301", combiningBuffer.getSelectedText(0, 0, 1, 0));
    }

    public void testS09_2_reflowDoesNotWrapUnstyledCursorPaddingOrEvictVisibleRows() {
        TerminalBuffer buffer = new TerminalBuffer(10, 10, 3);
        for (int i = 0; i < 3; i++) buffer.setChar(i, 0, 'A', TextStyle.NORMAL);
        for (int i = 0; i < 3; i++) buffer.setChar(i, 1, 'B', TextStyle.NORMAL);
        buffer.setChar(0, 2, 'C', TextStyle.NORMAL);
        buffer.setChar(1, 2, 'C', TextStyle.NORMAL);
        int[] cursor = {9, 2};
        buffer.resize(3, 3, 10, cursor, TextStyle.NORMAL, false);
        assertEquals("AAA\nBBB\nCC", buffer.getSelectedText(0, 0, 2, 2));
        assertFalse(buffer.getLineWrap(0));
        assertFalse(buffer.getLineWrap(1));
        assertFalse(buffer.getLineWrap(2));
        assertEquals(2, cursor[0]);
        assertEquals(2, cursor[1]);

        TerminalBuffer blankCursorRow = new TerminalBuffer(10, 10, 3);
        for (int i = 0; i < 3; i++) blankCursorRow.setChar(i, 0, 'A', TextStyle.NORMAL);
        for (int i = 0; i < 3; i++) blankCursorRow.setChar(i, 1, 'B', TextStyle.NORMAL);
        int[] blankCursor = {9, 2};
        blankCursorRow.resize(3, 3, 10, blankCursor, TextStyle.NORMAL, false);
        assertEquals("AAA\nBBB\n", blankCursorRow.getSelectedText(0, 0, 2, 2));
        assertFalse(blankCursorRow.getLineWrap(2));
        assertEquals(2, blankCursor[0]);
        assertEquals(2, blankCursor[1]);

        TerminalBuffer fullRowWithPaddingCursor = new TerminalBuffer(10, 10, 3);
        for (int i = 0; i < 3; i++) fullRowWithPaddingCursor.setChar(i, 0, 'A', TextStyle.NORMAL);
        for (int i = 0; i < 3; i++) fullRowWithPaddingCursor.setChar(i, 1, 'B', TextStyle.NORMAL);
        for (int i = 0; i < 3; i++) fullRowWithPaddingCursor.setChar(i, 2, 'C', TextStyle.NORMAL);
        int[] fullCursor = {9, 2};
        fullRowWithPaddingCursor.resize(3, 3, 10, fullCursor, TextStyle.NORMAL, false);
        assertEquals("AAA\nBBB\nCCC", fullRowWithPaddingCursor.getSelectedText(0, 0, 2, 2));
        assertFalse(fullRowWithPaddingCursor.getLineWrap(2));
        assertEquals(2, fullCursor[0]);
        assertEquals(2, fullCursor[1]);
    }

    public void testS09_3_blockSetAndFillTileWideCharsAndBlankOddTrailingCell() {
        long style = TextStyle.encode(2, 4, TextStyle.CHARACTER_ATTRIBUTE_BOLD);
        TerminalBuffer buffer = new TerminalBuffer(5, 2, 2);
        for (int col = 0; col < 5; col++) {
            buffer.setChar(col, 0, 'a' + col, TextStyle.NORMAL);
            buffer.setChar(col, 1, 'f' + col, TextStyle.NORMAL);
        }

        buffer.blockSet(0, 0, 5, 1, '漢', style);
        TerminalRow row0 = buffer.getRowIfAllocated(buffer.externalToInternalRow(0));
        assertEquals("漢漢 ", new String(row0.mText, 0, row0.getSpaceUsed()));
        for (int col = 0; col < 5; col++) assertEquals(style, row0.getStyle(col));

        buffer.blockSet(1, 1, 3, 1, 0x1F680, style);
        TerminalRow row1 = buffer.getRowIfAllocated(buffer.externalToInternalRow(1));
        assertEquals("f🚀 j", new String(row1.mText, 0, row1.getSpaceUsed()));
        assertEquals(TextStyle.NORMAL, row1.getStyle(0));
        assertEquals(style, row1.getStyle(1));
        assertEquals(style, row1.getStyle(2));
        assertEquals(style, row1.getStyle(3));
        assertEquals(TextStyle.NORMAL, row1.getStyle(4));

        buffer.blockSet(2, 1, 1, 1, '漢', style);
        assertEquals("f   j", new String(row1.mText, 0, row1.getSpaceUsed()));
    }

    public void testS09_4_reflowWideGlyphIntoSingleColumnReplacesInsteadOfThrowing() {
        long wideStyle = TextStyle.encode(3, 5, TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE);
        for (int initialCursorCol : new int[]{1, 2}) {
            TerminalBuffer buffer = new TerminalBuffer(4, 6, 4);
            buffer.setChar(0, 0, 'a', TextStyle.NORMAL);
            buffer.setChar(1, 0, '漢', wideStyle, 42);
            buffer.setChar(3, 0, 'b', TextStyle.NORMAL);
            int[] cursor = {initialCursorCol, 0};

            buffer.resize(1, 4, 6, cursor, TextStyle.NORMAL, false);
            assertEquals("a", buffer.getSelectedText(0, 0, 0, 0));
            assertEquals("\uFFFD", buffer.getSelectedText(0, 1, 0, 1));
            assertEquals("b", buffer.getSelectedText(0, 2, 0, 2));
            assertTrue(buffer.getLineWrap(0));
            assertTrue(buffer.getLineWrap(1));
            assertFalse(buffer.getLineWrap(2));
            assertEquals(wideStyle, buffer.getStyleAt(1, 0));
            assertEquals(42, buffer.getRowIfAllocated(buffer.externalToInternalRow(1)).getHyperlink(0));
            assertEquals(0, cursor[0]);
            assertEquals(1, cursor[1]);
        }
    }

    public void testS09_5_resizeClampsCursorAxesIndependently() {
        TerminalBuffer fastBuffer = new TerminalBuffer(8, 10, 4);
        for (int row = 0; row < 4; row++) fastBuffer.setChar(0, row, 'A' + row, TextStyle.NORMAL);
        int[] fastCursor = {5, 0};
        fastBuffer.resize(8, 2, 10, fastCursor, TextStyle.NORMAL, false);
        assertEquals(5, fastCursor[0]);
        assertEquals(0, fastCursor[1]);

        TerminalBuffer reflowBuffer = new TerminalBuffer(8, 10, 2);
        for (int col = 0; col < 6; col++) {
            reflowBuffer.setChar(col, 0, '1' + col, TextStyle.NORMAL);
            reflowBuffer.setChar(col, 1, 'a' + col, TextStyle.NORMAL);
        }
        int[] reflowCursor = {4, 0};
        reflowBuffer.resize(3, 2, 10, reflowCursor, TextStyle.NORMAL, false);
        assertEquals(1, reflowCursor[0]);
        assertEquals(0, reflowCursor[1]);
    }

    public void testS09_6_wcWidthIncludesUnicode16And17WideRangesAndSortedTables() throws Exception {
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
            assertEquals("Interval mismatch for U+" + Integer.toHexString(cp), 2, WcWidth.intervalWidth(cp));
        }

        for (String fieldName : new String[]{"ZERO_WIDTH", "WIDE_EASTASIAN"}) {
            Field field = WcWidth.class.getDeclaredField(fieldName);
            field.setAccessible(true);
            int[][] table = (int[][]) field.get(null);
            int prevEnd = -1;
            for (int i = 0; i < table.length; i++) {
                int start = table[i][0];
                int end = table[i][1];
                assertTrue(fieldName + "[" + i + "] inverted", start <= end);
                assertTrue(fieldName + "[" + i + "] unsorted or overlapping", start > prevEnd);
                prevEnd = end;
            }
        }
    }

    public void testS09_7_wcWidthIncludesUnicode16And17CombiningMarks() {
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
            assertEquals("Interval mismatch for U+" + Integer.toHexString(cp), 0, WcWidth.intervalWidth(cp));
        }
    }

    public void testS09_8_wcWidthZeroWidthFormatChars() {
        assertEquals(0, WcWidth.width(0x180E));
        assertEquals(0, WcWidth.intervalWidth(0x180E));
        for (int cp = 0x2064; cp <= 0x206F; cp++) {
            assertEquals("U+" + Integer.toHexString(cp), 0, WcWidth.width(cp));
            assertEquals("U+" + Integer.toHexString(cp), 0, WcWidth.intervalWidth(cp));
        }
        assertEquals(0, WcWidth.width(0xFEFF));
        assertEquals(0, WcWidth.intervalWidth(0xFEFF));
    }

    public void testS09_9_textStyleDecodeEffectMasksOutTrueColorBits() {
        int fg = 0xFF123456;
        int bg = 0xFF654321;
        assertEquals(0, TextStyle.decodeEffect(TextStyle.encode(fg, 0, 0)));
        assertEquals(0, TextStyle.decodeEffect(TextStyle.encode(0, bg, 0)));
        assertEquals(0, TextStyle.decodeEffect(TextStyle.encode(fg, bg, 0)));
        int fx = TextStyle.CHARACTER_ATTRIBUTE_BOLD | TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE | TextStyle.CHARACTER_ATTRIBUTE_DIM;
        assertEquals(fx, TextStyle.decodeEffect(TextStyle.encode(fg, bg, fx)));
    }

    public void testS09_10_terminalColorsParseValidatesSeparatorsComponentLengthAndSigns() {
        assertEquals(0, TerminalColors.parse(null));
        assertEquals(0, TerminalColors.parse(""));
        assertEquals(0, TerminalColors.parse("#"));
        assertEquals(0, TerminalColors.parse("rgb://"));
        assertEquals(0, TerminalColors.parse("rgb:FF-00-AA"));
        assertEquals(0, TerminalColors.parse("rgb:FF/00-AA"));
        assertEquals(0, TerminalColors.parse("rgb:FF:00:AA"));
        assertEquals(0, TerminalColors.parse("#123456789012345"));
        assertEquals(0, TerminalColors.parse("rgb:12345/12345/12345"));
        assertEquals(0, TerminalColors.parse("#-1-1-1"));
        assertEquals(0, TerminalColors.parse("#+f+f+f"));
        assertEquals(0, TerminalColors.parse("rgb:+1/+2/+3"));
        assertEquals(0, TerminalColors.parse("rgb:-1/-1/-1"));

        assertEquals(0xFFFF00AA, TerminalColors.parse("#F0A"));
        assertEquals(0xFF123456, TerminalColors.parse("rgb:12/34/56"));
        assertEquals(0xFF123456, TerminalColors.parse("rgb:1212/3434/5656"));
    }

    public void testS09_11_terminalColorsParseRoundsScaledComponents() {
        assertEquals(0xFF808080, TerminalColors.parse("#800800800"));
        assertEquals(0xFF808080, TerminalColors.parse("rgb:800/800/800"));
        assertEquals(0xFF808080, TerminalColors.parse("#800080008000"));
        assertEquals(0xFF808080, TerminalColors.parse("rgb:8000/8000/8000"));
        assertEquals(0xFFFFFFFF, TerminalColors.parse("#FFF"));
        assertEquals(0xFFFFFFFF, TerminalColors.parse("rgb:ffff/ffff/ffff"));
    }

    public void testS09_12_terminalColorSchemeBoundsChecksAndUpdatesTransactionally() {
        TerminalColorScheme scheme = new TerminalColorScheme();
        Properties initial = new Properties();
        initial.setProperty("color0", "#112233");
        initial.setProperty("foreground", "#445566");
        initial.setProperty("background", "#202020");
        initial.setProperty("cursor", "#eeeeee");
        scheme.updateWith(initial);
        int[] before = scheme.mDefaultColors.clone();

        for (String badKey : new String[]{"color-1", "color256", "color257", "color258", "color999"}) {
            Properties invalid = new Properties();
            invalid.setProperty("color1", "#abcdef");
            invalid.setProperty(badKey, "#ffffff");
            try {
                scheme.updateWith(invalid);
                fail("Expected IllegalArgumentException for key " + badKey);
            } catch (IllegalArgumentException expected) {
                assertTrue("Palette must remain unchanged after failed update for " + badKey,
                    Arrays.equals(before, scheme.mDefaultColors));
            }
        }

        Properties badValue = new Properties();
        badValue.setProperty("color2", "#123456");
        badValue.setProperty("color3", "not-a-color");
        try {
            scheme.updateWith(badValue);
            fail("Expected IllegalArgumentException for invalid color value");
        } catch (IllegalArgumentException expected) {
            assertTrue("Palette must remain unchanged after invalid color value",
                Arrays.equals(before, scheme.mDefaultColors));
        }
    }

    public void testS09_13_wcWidthZeroWidthCharsCountHandlesTrailingAndUnpairedHighSurrogate() {
        assertEquals(1, WcWidth.zeroWidthCharsCount(new char[]{'a', '\u0301', '\uD83D'}, 0, 3));
        assertEquals(0, WcWidth.zeroWidthCharsCount("\uD83D\uDE80".toCharArray(), 0, 1));
        assertEquals(1, WcWidth.zeroWidthCharsCount(new char[]{'\uD83D', '\u0301'}, 0, 2));
        assertEquals(1, WcWidth.zeroWidthCharsCount(Character.toChars(0x1D167), 0, 2));
    }

    public void testS08_9_modifiedDeckpamKeypadOmitsSemicolon() {
        assertEquals("\033OM", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_ENTER, 0, false, true));
        assertEquals("\033O2M", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_ENTER, KeyHandler.KEYMOD_SHIFT, false, true));
        assertEquals("\033O3k", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_ADD, KeyHandler.KEYMOD_ALT, false, true));
        assertEquals("\033O5p", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_0,
            KeyHandler.KEYMOD_NUM_LOCK | KeyHandler.KEYMOD_CTRL, false, true));
        assertEquals("\033O6X", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_EQUALS,
            KeyHandler.KEYMOD_SHIFT | KeyHandler.KEYMOD_CTRL, false, true));
    }

    public void testS08_10_legacyGetCodeMasksCapsLockAndSuper() {
        assertEquals("\033[A", KeyHandler.getCode(KeyEvent.KEYCODE_DPAD_UP, KeyHandler.KEYMOD_CAPS_LOCK, false, false));
        assertEquals("\033OA", KeyHandler.getCode(KeyEvent.KEYCODE_DPAD_UP, KeyHandler.KEYMOD_CAPS_LOCK, true, false));
        assertEquals("\033[A", KeyHandler.getCode(KeyEvent.KEYCODE_DPAD_UP, KeyHandler.KEYMOD_SUPER, false, false));
        assertEquals("\033[1;2A", KeyHandler.getCode(KeyEvent.KEYCODE_DPAD_UP,
            KeyHandler.KEYMOD_CAPS_LOCK | KeyHandler.KEYMOD_SHIFT, false, false));
        assertEquals("\033OP", KeyHandler.getCode(KeyEvent.KEYCODE_F1, KeyHandler.KEYMOD_CAPS_LOCK, false, false));
        assertEquals("\033[1;5P", KeyHandler.getCode(KeyEvent.KEYCODE_F1,
            KeyHandler.KEYMOD_SUPER | KeyHandler.KEYMOD_CTRL, false, false));
        assertEquals("\033[5;3~", KeyHandler.getCode(KeyEvent.KEYCODE_PAGE_UP,
            KeyHandler.KEYMOD_CAPS_LOCK | KeyHandler.KEYMOD_ALT, false, false));
    }

    public void testS08_11_numpad3And9PreserveModifiersWhenNumLockOff() {
        assertEquals("\033[6~", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_3, 0, false, false));
        assertEquals("\033[6;2~", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_3, KeyHandler.KEYMOD_SHIFT, false, false));
        assertEquals("\033[6;3~", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_3, KeyHandler.KEYMOD_ALT, false, false));
        assertEquals("\033[6;5~", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_3, KeyHandler.KEYMOD_CTRL, false, false));

        assertEquals("\033[5~", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_9, 0, false, false));
        assertEquals("\033[5;2~", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_9, KeyHandler.KEYMOD_SHIFT, false, false));
        assertEquals("\033[5;3~", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_9, KeyHandler.KEYMOD_ALT, false, false));
        assertEquals("\033[5;5~", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_9, KeyHandler.KEYMOD_CTRL, false, false));
    }

    public void testS08_12_kittyCodePointRejectsSurrogatesInBothOverloads() {
        for (int surrogate : new int[]{0xD800, 0xDBFF, 0xDC00, 0xDFFF}) {
            assertNull("Expected null for U+" + Integer.toHexString(surrogate),
                KeyHandler.getKittyCodePoint(surrogate, KeyHandler.KEYMOD_CTRL));
            assertNull("Expected null for press U+" + Integer.toHexString(surrogate),
                KeyHandler.getKittyCodePoint(new KeyHandler.KittyKey(surrogate, 0, 0),
                    KeyHandler.KEYMOD_CTRL, 7, KeyHandler.KEY_EVENT_PRESS));
            assertNull("Expected null for release U+" + Integer.toHexString(surrogate),
                KeyHandler.getKittyCodePoint(new KeyHandler.KittyKey(surrogate, 0, 0),
                    0, 7, KeyHandler.KEY_EVENT_RELEASE));
        }
        assertEquals("\033[55295;5u", KeyHandler.getKittyCodePoint(0xD7FF, KeyHandler.KEYMOD_CTRL));
        assertEquals("\033[57344;5u", KeyHandler.getKittyCodePoint(0xE000, KeyHandler.KEYMOD_CTRL));
    }
}
