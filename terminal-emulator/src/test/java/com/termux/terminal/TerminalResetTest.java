package com.termux.terminal;

public class TerminalResetTest extends TerminalTestCase {
    private static final String ESC = "\033";
    private static final String CSI = "\033[";
    private static final String OSC = "\033]";
    private static final String ST = "\033\\";
    private static final String SOFT_RESET = CSI + "!p";
    private static final String HARD_RESET = ESC + "c";

    public void testResetRestoresAnsiPaletteWithoutResettingDynamicColors() {
        int fg = TextStyle.COLOR_INDEX_FOREGROUND;
        int bg = TextStyle.COLOR_INDEX_BACKGROUND;
        int cursor = TextStyle.COLOR_INDEX_CURSOR;
        for (String reset : new String[]{HARD_RESET, SOFT_RESET}) {
            withTerminalSized(4, 2).enterString(OSC + "4;5;#010203" + ST + OSC + "10;#123456;#234567;#345678" + ST);
            long version = mTerminal.getPaletteVersion();
            enterString(reset).assertColor(5, TerminalColors.COLOR_SCHEME.mDefaultColors[5])
                .assertColor(fg, 0xFF123456).assertColor(bg, 0xFF234567).assertColor(cursor, 0xFF345678);
            assertEquals(version + 1, mTerminal.getPaletteVersion());
            enterString(OSC + "110" + ST + OSC + "111" + ST + OSC + "112" + ST)
                .assertColor(fg, TerminalColors.COLOR_SCHEME.mDefaultColors[fg])
                .assertColor(bg, TerminalColors.COLOR_SCHEME.mDefaultColors[bg])
                .assertColor(cursor, TerminalColors.COLOR_SCHEME.mDefaultColors[cursor]);
        }
    }

    public void testRepHasNoPreviousCharacterAfterEitherReset() {
        withTerminalSized(5, 2).enterString("A" + HARD_RESET + CSI + "3b").assertLinesAre("     ", "     ");
        enterString("B" + SOFT_RESET + CSI + "3b" + "C" + CSI + "2b").assertLinesAre("BCCC ", "     ");
    }

    public void testDecstrResetsModesAndRenditionButPreservesTabsAndInputProtocol() {
        withTerminalSized(10, 4).enterString("abc" + ESC + "H" + CSI + "2;3r" + CSI + "?69h" + CSI + "2;6s"
            + CSI + "?6;1;1000;1004;1006;2004h" + CSI + "?7;25l" + ESC + "=" + CSI + "4h"
            + CSI + "31;42;1m" + ESC + ")0\u000e" + CSI + "2;2H" + ESC + "7" + CSI + "?2026h");
        assertTrue(mTerminal.isSynchronizedOutputActive());
        enterString(SOFT_RESET).assertCursorAt(2, 2);
        assertFalse(mTerminal.isSynchronizedOutputActive());
        assertFalse(mTerminal.isCursorKeysApplicationMode());
        assertFalse(mTerminal.isKeypadApplicationMode());
        assertTrue(mTerminal.isCursorEnabled());
        assertTrue(mTerminal.isBracketedPasteModeEnabled());
        assertTrue(mTerminal.isMouseTrackingActive());
        assertEnteringStringGivesResponse(CSI + "?1004$p" + CSI + "?1006$p", CSI + "?1004;1$y" + CSI + "?1006;1$y");
        enterString(CSI + "H\t").assertCursorAt(0, 3);
        enterString(CSI + "1;2H" + "q" + CSI + "4;10H" + "X").assertLinesAre("aqc       ", "          ", "          ", "         X");
        long style = mTerminal.getScreen().getStyleAt(0, 1);
        assertEquals(TextStyle.COLOR_INDEX_FOREGROUND, TextStyle.decodeForeColor(style));
        assertEquals(TextStyle.COLOR_INDEX_BACKGROUND, TextStyle.decodeBackColor(style));
        assertEquals(0, TextStyle.decodeEffect(style));
        enterString(ESC + "8").assertCursorAt(0, 0);
    }

    public void testDecstrDisablesHorizontalMarginModeSoCsiSSavesCursor() {
        withTerminalSized(8, 4).enterString(CSI + "?69h" + CSI + "2;6s" + SOFT_RESET);
        assertEnteringStringGivesResponse(CSI + "?69$p", CSI + "?69;2$y");
        enterString(CSI + "3;4H" + CSI + "s").assertCursorAt(2, 3);
        enterString(CSI + "H" + ESC + "8").assertCursorAt(2, 3);
    }

    public void testDecstrResetsOnlyTheActiveScreensSavedCursor() {
        withTerminalSized(8, 4).enterString(CSI + "3;5H" + CSI + "?1049h" + CSI + "2;2H" + ESC + "7" + SOFT_RESET);
        enterString(ESC + "8").assertCursorAt(0, 0);
        enterString(CSI + "?1049l").assertCursorAt(2, 4);
    }

    public void testSoftTerminalReset() {
        // See http://vt100.net/docs/vt510-rm/DECSTR and https://bugs.debian.org/cgi-bin/bugreport.cgi?bug=650304
        // "\033[?7l" is DECRST to disable wrap-around, and DECSTR ("\033[!p") should reset it.
        withTerminalSized(3, 3).enterString("\033[?7lABCD").assertLinesAre("ABD", "   ", "   ");
        enterString("\033[!pEF").assertLinesAre("ABE", "F  ", "   ");
    }
}
