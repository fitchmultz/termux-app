package com.termux.terminal;

public class SgrTest extends TerminalTestCase {
    private static final String CSI = "\033[";

    private void selectGraphicsTestRun(char separator) {
        withTerminalSized(5, 5);
        enterString("\033[31m");
        assertEquals(mTerminal.mForeColor, 1);
        enterString("\033[32m");
        assertEquals(mTerminal.mForeColor, 2);
        enterString("\033[43m");
        assertEquals(2, mTerminal.mForeColor);
        assertEquals(3, mTerminal.mBackColor);

        // SGR 0 should reset both foreground and background color.
        enterString("\033[0m");
        assertEquals(TextStyle.COLOR_INDEX_FOREGROUND, mTerminal.mForeColor);
        assertEquals(TextStyle.COLOR_INDEX_BACKGROUND, mTerminal.mBackColor);

        // Test CSI resetting to default if sequence starts with ; or has sequential ;;
        // Check TerminalEmulator.parseArg()
        enterString("\033[31m\033[m");
        assertEquals(TextStyle.COLOR_INDEX_FOREGROUND, mTerminal.mForeColor);
        enterString("\033[31m\033[;m".replace(';', separator));
        assertEquals(TextStyle.COLOR_INDEX_FOREGROUND, mTerminal.mForeColor);
        enterString("\033[31m\033[0m");
        assertEquals(TextStyle.COLOR_INDEX_FOREGROUND, mTerminal.mForeColor);
        enterString("\033[31m\033[0;m".replace(';', separator));
        assertEquals(TextStyle.COLOR_INDEX_FOREGROUND, mTerminal.mForeColor);
        enterString("\033[31;;m");
        assertEquals(TextStyle.COLOR_INDEX_FOREGROUND, mTerminal.mForeColor);
        enterString("\033[31::m");
        assertEquals(1, mTerminal.mForeColor);
        enterString("\033[31;m");
        assertEquals(TextStyle.COLOR_INDEX_FOREGROUND, mTerminal.mForeColor);
        enterString("\033[31:m");
        assertEquals(1, mTerminal.mForeColor);
        enterString("\033[31;;41m");
        assertEquals(TextStyle.COLOR_INDEX_FOREGROUND, mTerminal.mForeColor);
        assertEquals(1, mTerminal.mBackColor);
        enterString("\033[0m");
        assertEquals(TextStyle.COLOR_INDEX_BACKGROUND, mTerminal.mBackColor);

        // 256 colors:
        enterString("\033[38;5;119m".replace(';', separator));
        assertEquals(119, mTerminal.mForeColor);
        assertEquals(TextStyle.COLOR_INDEX_BACKGROUND, mTerminal.mBackColor);
        enterString("\033[48;5;129m".replace(';', separator));
        assertEquals(119, mTerminal.mForeColor);
        assertEquals(129, mTerminal.mBackColor);

        // Invalid parameter:
        enterString("\033[48;8;129m".replace(';', separator));
        assertEquals(119, mTerminal.mForeColor);
        assertEquals(129, mTerminal.mBackColor);

        // Multiple parameters at once:
        enterString("\033[38;5;178".replace(';', separator) + ";" + "48;5;179m".replace(';', separator));
        assertEquals(178, mTerminal.mForeColor);
        assertEquals(179, mTerminal.mBackColor);

        // Omitted parameter means zero:
        enterString("\033[38;5;m".replace(';', separator));
        assertEquals(0, mTerminal.mForeColor);
        assertEquals(179, mTerminal.mBackColor);
        enterString("\033[48;5;m".replace(';', separator));
        assertEquals(0, mTerminal.mForeColor);
        assertEquals(0, mTerminal.mBackColor);

        // 24 bit colors:
        enterString(("\033[0m")); // Reset fg and bg colors.
        enterString("\033[38;2;255;127;2m".replace(';', separator));
        int expectedForeground = 0xff000000 | (255 << 16) | (127 << 8) | 2;
        assertEquals(expectedForeground, mTerminal.mForeColor);
        assertEquals(TextStyle.COLOR_INDEX_BACKGROUND, mTerminal.mBackColor);
        enterString("\033[48;2;1;2;254m".replace(';', separator));
        int expectedBackground = 0xff000000 | (1 << 16) | (2 << 8) | 254;
        assertEquals(expectedForeground, mTerminal.mForeColor);
        assertEquals(expectedBackground, mTerminal.mBackColor);

        // 24 bit colors, set fg and bg at once:
        enterString(("\033[0m")); // Reset fg and bg colors.
        assertEquals(TextStyle.COLOR_INDEX_FOREGROUND, mTerminal.mForeColor);
        assertEquals(TextStyle.COLOR_INDEX_BACKGROUND, mTerminal.mBackColor);
        enterString("\033[38;2;255;127;2".replace(';', separator) + ";" + "48;2;1;2;254m".replace(';', separator));
        assertEquals(expectedForeground, mTerminal.mForeColor);
        assertEquals(expectedBackground, mTerminal.mBackColor);

        // 24 bit colors, invalid input:
        enterString("\033[38;2;300;127;2;48;2;1;300;254m".replace(';', separator));
        assertEquals(expectedForeground, mTerminal.mForeColor);
        assertEquals(expectedBackground, mTerminal.mBackColor);

        // 24 bit colors, omitted parameter means zero:
        enterString("\033[38;2;255;127;m".replace(';', separator));
        expectedForeground = 0xff000000 | (255 << 16) | (127 << 8);
        assertEquals(expectedForeground, mTerminal.mForeColor);
        assertEquals(expectedBackground, mTerminal.mBackColor);
        enterString("\033[38;2;123;;77m".replace(';', separator));
        expectedForeground = 0xff000000 | (123 << 16) | 77;
        assertEquals(expectedForeground, mTerminal.mForeColor);
        assertEquals(expectedBackground, mTerminal.mBackColor);

        // 24 bit colors, extra sub-parameters are skipped:
        expectedForeground = 0xff000000 | (255 << 16) | (127 << 8) | 2;
        enterString("\033[0;38:2:255:127:2:48:2:1:2:254m");
        assertEquals(expectedForeground, mTerminal.mForeColor);
        assertEquals(TextStyle.COLOR_INDEX_BACKGROUND, mTerminal.mBackColor);
    }

    public void testSelectGraphics() {
        selectGraphicsTestRun(';');
        selectGraphicsTestRun(':');
    }

    public void testMalformedSgrColorDoesNotApplyArgumentsAsAttributes() {
        withTerminalSized(8, 2);
        enterString(CSI + "1;38;5mA" + CSI + "0;48;2;1mB" + CSI + "0;58;3;4mC");
        assertEquals(TextStyle.CHARACTER_ATTRIBUTE_BOLD, TextStyle.decodeEffect(getStyleAt(0, 0)));
        assertEquals(0, TextStyle.decodeEffect(getStyleAt(0, 1)));
        assertEquals(0, TextStyle.decodeEffect(getStyleAt(0, 2)));
        enterString(CSI + "38;2;999;1;2;4mD");
        assertEquals(TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE, TextStyle.decodeEffect(getStyleAt(0, 3)));
    }

    public void testIndexedSgrColorsDoNotSelectInternalColorSlots() {
        withTerminalSized(8, 2).enterString(CSI + "38;5;255;48;5;255;58;5;255m");
        for (int internal : new int[]{256, 257, 258}) {
            enterString(CSI + "38;5;" + internal + ";48;5;" + internal + ";58;5;" + internal + "m");
            assertEquals(255, mTerminal.mForeColor);
            assertEquals(255, mTerminal.mBackColor);
            assertEquals(255, mTerminal.mUnderlineColor);
        }
    }

    public void testBackgroundColorErase() {
        final int rows = 3;
        final int cols = 3;
        withTerminalSized(cols, rows);
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < cols; c++) {
                long style = getStyleAt(r, c);
                assertEquals(TextStyle.COLOR_INDEX_FOREGROUND, TextStyle.decodeForeColor(style));
                assertEquals(TextStyle.COLOR_INDEX_BACKGROUND, TextStyle.decodeBackColor(style));
            }
        }
        // Foreground color to 119:
        enterString("\033[38;5;119m");
        // Background color to 129:
        enterString("\033[48;5;129m");
        // Clear with ED, Erase in Display:
        enterString("\033[2J");
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < cols; c++) {
                long style = getStyleAt(r, c);
                assertEquals(119, TextStyle.decodeForeColor(style));
                assertEquals(129, TextStyle.decodeBackColor(style));
            }
        }
        // Background color to 139:
        enterString("\033[48;5;139m");
        // Insert two blank lines.
        enterString("\033[2L");
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < cols; c++) {
                long style = getStyleAt(r, c);
                assertEquals((r == 0 || r == 1) ? 139 : 129, TextStyle.decodeBackColor(style));
            }
        }

        withTerminalSized(cols, rows);
        // Background color to 129:
        enterString("\033[48;5;129m");
        // Erase two characters, filling them with background color:
        enterString("\033[2X");
        assertEquals(129, TextStyle.decodeBackColor(getStyleAt(0, 0)));
        assertEquals(129, TextStyle.decodeBackColor(getStyleAt(0, 1)));
        assertEquals(TextStyle.COLOR_INDEX_BACKGROUND, TextStyle.decodeBackColor(getStyleAt(0, 2)));
    }
}
