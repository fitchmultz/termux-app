package com.termux.terminal;

import junit.framework.TestCase;
import java.util.Arrays;
import java.util.Properties;

public class TerminalColorSchemeTest extends TestCase {
    public void testParseValidatesSeparatorsComponentLengthAndSigns() {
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

    public void testParseRoundsScaledComponents() {
        assertEquals(0xFF808080, TerminalColors.parse("#800800800"));
        assertEquals(0xFF808080, TerminalColors.parse("rgb:800/800/800"));
        assertEquals(0xFF808080, TerminalColors.parse("#800080008000"));
        assertEquals(0xFF808080, TerminalColors.parse("rgb:8000/8000/8000"));
        assertEquals(0xFFFFFFFF, TerminalColors.parse("#FFF"));
        assertEquals(0xFFFFFFFF, TerminalColors.parse("rgb:ffff/ffff/ffff"));
    }

    public void testSchemeUpdatesTransactionally() {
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

    public void testParseColor() {
        assertEquals(0xFF0000FA, TerminalColors.parse("#0000FA"));
        assertEquals(0xFF000000, TerminalColors.parse("#000000"));
        assertEquals(0xFF000000, TerminalColors.parse("#000"));
        assertEquals(0xFF000000, TerminalColors.parse("#000000000"));
        assertEquals(0xFF53186f, TerminalColors.parse("#53186f"));

        assertEquals(0xFFFF00FF, TerminalColors.parse("rgb:F/0/F"));
        assertEquals(0xFF0000FA, TerminalColors.parse("rgb:00/00/FA"));
        assertEquals(0xFF53186f, TerminalColors.parse("rgb:53/18/6f"));

        assertEquals(0, TerminalColors.parse("invalid_0000FA"));
        assertEquals(0, TerminalColors.parse("#3456"));
    }
}
