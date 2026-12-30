package com.termux.terminal;

import static android.view.KeyEvent.KEYCODE_BACK;
import static android.view.KeyEvent.KEYCODE_DPAD_CENTER;
import static android.view.KeyEvent.KEYCODE_ESCAPE;
import static android.view.KeyEvent.KEYCODE_TAB;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

public class TerminalCoreRegressionTest extends TerminalTestCase {
    private static final String ESC = "\033";
    private static final String CSI = ESC + "[";
    private static final String OSC = ESC + "]";
    private static final String DCS = ESC + "P";
    private static final String ST = ESC + "\\";
    private static final String SOFT_RESET = CSI + "!p";
    private static final String HARD_RESET = ESC + "c";
    private static final String REGIONAL_CONTENT = "abcdef\r\nABCDEF\r\n123456\r\nUVWXYZ";
    private static final String MARGINS = CSI + "2;3r" + CSI + "?69h" + CSI + "2;5s";

    public void testR19_1IgnoresSosAndPmUntilTerminatorOrCancellation() {
        for (String start : new String[]{ESC + "X", ESC + "^"}) {
            withTerminalSized(4, 2).enterString("A" + start + "ignored\u0007\r\n" + CSI + "2J" + OSC + "2;hidden" + ESC);
            enterString("\\B" + start + "discarded\u0018C" + start + ESC + "\u001aD")
                .assertLinesAre("ABCD", "    ");
            assertNull(mTerminal.getTitle());
            assertEquals(0, mOutput.bellsRung);
        }
    }

    public void testR19_2DrainsUnsupportedCsiBytesWithoutActingOnTheFinal() {
        withTerminalSized(6, 2).enterString("A");
        for (String sequence : new String[]{"1%z", "?1%z", ">1%z", "?1=2z", ">1=2z", "1!%2p",
            "?1$%p", "1?25l"}) {
            enterString(CSI + sequence).assertLinesAre("A     ", "      ").assertCursorAt(0, 1);
            assertTrue(mTerminal.isCursorEnabled());
        }
        enterString("B").assertLinesAre("AB    ", "      ");
    }

    public void testR19_2KittyPrivateMarkersCannotFollowParameters() {
        withTerminalSized(6, 2).enterString(CSI + ">1u" + CSI + ">2u");
        assertEnteringStringGivesResponse(CSI + "1<2u" + CSI + "?u", CSI + "?2u");
        assertEnteringStringGivesResponse(CSI + "1=1u" + CSI + "?u", CSI + "?2u");
    }

    public void testR19_3EscInsideDcsIsNotSilentlyRemovedFromQuery() {
        withTerminalSized(4, 2).enterString(DCS + "$q" + ESC);
        assertEnteringStringGivesResponse("\"p" + ST, "");
        assertEnteringStringGivesResponse(DCS + "$q\"p" + ESC + ST, "");
        assertEnteringStringGivesResponse(DCS + "$q\"p" + ST + "OK", DCS + "1$r64;1\"p" + ST);
        assertLinesAre("OK  ", "    ");
    }

    public void testR19_3SixelRejectsTheEscBeforeAnotherCommandAndDrainsToSt() {
        List<String> errors = new ArrayList<>();
        var client = (TerminalSessionClient) Proxy.newProxyInstance(TerminalSessionClient.class.getClassLoader(),
            new Class<?>[]{TerminalSessionClient.class}, (proxy, method, args) -> {
                if (method.getName().equals("logError")) errors.add((String) args[1]);
                return null;
            });
        mTerminal = new TerminalEmulator(mOutput, 4, 2, INITIAL_CELL_WIDTH_PIXELS, INITIAL_CELL_HEIGHT_PIXELS, 4, client);
        enterString(DCS + "q#1" + ESC);
        enterString("#2");
        assertTrue(errors.toString(), errors.stream().anyMatch(e -> e.contains("(27)")));
        enterString(CSI + "2Jignored" + ST + "OK").assertLinesAre("OK  ", "    ");
    }

    public void testR19_3SixelOverflowDoesNotTreatANonadjacentBackslashAsSt() {
        withTerminalSized(12, 2).enterString(DCS + "q" + "0".repeat(8192) + ESC);
        enterString("X\\INJECTED" + ST + "OK").assertLinesAre("OK          ", "            ");
    }

    public void testR19_4CprAndDecxcprReportTheSameOriginRelativeCoordinates() {
        withTerminalSized(10, 6).enterString(CSI + "2;5r" + CSI + "?69h" + CSI + "4;8s" + CSI + "?6h" + CSI + "2;3H");
        assertEnteringStringGivesResponse(CSI + "6n" + CSI + "?6n", CSI + "2;3R" + CSI + "?2;3;1R");
        enterString(CSI + "H" + ESC + "7" + CSI + "4;6r" + CSI + "6;9s" + ESC + "8");
        assertEnteringStringGivesResponse(CSI + "6n" + CSI + "?6n", CSI + "1;1R" + CSI + "?1;1;1R");
        assertEnteringStringGivesResponse(CSI + "?6l" + CSI + "3;6H" + CSI + "6n", CSI + "3;6R");
    }

    public void testR19_5SelectiveEraseUsesWholeRowsAwayFromCursor() {
        String content = "abc" + CSI + "1\"qP" + CSI + "0\"q\r\nABCD\r\n"
            + CSI + "1\"qQ" + CSI + "0\"q234" + CSI + "2;2H";
        withTerminalSized(4, 3).enterString(content + CSI + "?0J").assertLinesAre("abcP", "A   ", "Q   ");
        withTerminalSized(4, 3).enterString(content + CSI + "?1J").assertLinesAre("   P", "  CD", "Q234");
        withTerminalSized(4, 3).enterString(content + CSI + "?1K").assertLinesAre("abcP", "  CD", "Q234");
    }

    public void testR19_6InvalidVerticalMarginsLeaveRegionAndCursorUntouched() {
        withTerminalSized(6, 5).enterString(CSI + "2;4r" + CSI + "?6h" + CSI + "2;3H");
        for (String bounds : new String[]{"3;3", "4;3", "6;99", "5;99"}) {
            enterString(CSI + bounds + "r").assertCursorAt(2, 2);
            enterString(CSI + "99;3H").assertCursorAt(3, 2);
            enterString(CSI + "H").assertCursorAt(1, 0);
            enterString(CSI + "2;3H");
        }
        enterString(CSI + "3;99r").assertCursorAt(2, 0);
        enterString(CSI + "99;3H").assertCursorAt(4, 2);
    }

    public void testR19_6ZeroTopMarginDefaultsToFirstRowAndHomesCursor() {
        withTerminalSized(6, 5).enterString(CSI + "?6h" + CSI + "2;4r").assertCursorAt(1, 0);
        enterString(CSI + "2;3H" + CSI + "0;4r").assertCursorAt(0, 0);
        enterString(CSI + "99;3H").assertCursorAt(3, 2);
        enterString(CSI + "2;4r" + CSI + "2;3H" + CSI + "0r").assertCursorAt(0, 0);
        enterString(CSI + "99;3H").assertCursorAt(4, 2);
    }

    public void testR19_7EditingCommandsRespectBothMargins() {
        for (String edit : new String[]{"@", "P", "L", "M"}) {
            withTerminalSized(6, 4).enterString(REGIONAL_CONTENT + MARGINS);
            for (String outside : new String[]{"1;3", "4;3", "2;1", "2;6"}) {
                enterString(CSI + outside + "H" + CSI + edit).assertLinesAre("abcdef", "ABCDEF", "123456", "UVWXYZ");
            }
        }
        withTerminalSized(6, 4).enterString(REGIONAL_CONTENT + MARGINS + CSI + "2;3H" + CSI + "2@")
            .assertLinesAre("abcdef", "AB  CF", "123456", "UVWXYZ");
        withTerminalSized(6, 4).enterString(REGIONAL_CONTENT + MARGINS + CSI + "2;3H" + CSI + "P")
            .assertLinesAre("abcdef", "ABDE F", "123456", "UVWXYZ");
        enterString(CSI + "99P").assertLinesAre("abcdef", "AB   F", "123456", "UVWXYZ");
        withTerminalSized(6, 4).enterString(REGIONAL_CONTENT + MARGINS + CSI + "2;3H" + CSI + "L")
            .assertLinesAre("abcdef", "A    F", "1BCDE6", "UVWXYZ");
        withTerminalSized(6, 4).enterString(REGIONAL_CONTENT + MARGINS + CSI + "2;3H" + CSI + "M")
            .assertLinesAre("abcdef", "A2345F", "1    6", "UVWXYZ");
    }

    public void testR19_8ChaAndHpaUseTheSameColumnOriginAndLimit() {
        withTerminalSized(8, 3).enterString(CSI + "?69h" + CSI + "3;6s" + CSI + "?6h" + CSI + "2;1H");
        for (String command : new String[]{"G", "`"}) {
            enterString(CSI + "2" + command).assertCursorAt(1, 3);
            enterString(CSI + "99" + command).assertCursorAt(1, 5);
            enterString(CSI + command).assertCursorAt(1, 2);
        }
        enterString(CSI + "?6l" + CSI + "8G").assertCursorAt(0, 7);
    }

    public void testR19_9SavedCursorRestoresPendingWrapAndCombiningPosition() {
        withTerminalSized(3, 3).enterString("abc" + ESC + "7" + CSI + "3;2H" + ESC + "8\u0301d")
            .assertLinesAre("abc\u0301", "d  ", "   ").assertCursorAt(1, 1);
        withTerminalSized(3, 2).enterString(CSI + "?7l" + "abc" + ESC + "7\r" + ESC + "8\u0301")
            .assertLinesAre("abc\u0301", "   ").assertCursorAt(0, 2);
    }

    public void testR19_10AlternateScreenModesHaveDistinctSaveAndClearBehavior() {
        withTerminalSized(4, 2).enterString("M" + ESC + "7" + CSI + "2;3H" + CSI + "?47h")
            .assertCursorAt(1, 2);
        enterString(CSI + "H" + "A" + CSI + "2;2H" + CSI + "?47l")
            .assertCursorAt(1, 1).assertLinesAre("M   ", "    ");
        enterString(ESC + "8").assertCursorAt(0, 1);
        enterString(CSI + "2;2H");
        enterString(CSI + "?1047h").assertLinesAre("A   ", "    ");
        enterString(CSI + "2;3H" + CSI + "?1047l").assertCursorAt(1, 2);
        enterString(ESC + "8").assertCursorAt(0, 1);
        enterString(CSI + "?47h").assertLinesAre("    ", "    ");
        enterString(CSI + "H" + "B" + CSI + "?47l" + CSI + "2;4H" + CSI + "?1049h")
            .assertLinesAre("    ", "    ");
        enterString(CSI + "H" + "C" + CSI + "?1049l").assertCursorAt(1, 3).assertLinesAre("M   ", "    ");
        enterString(CSI + "?47h").assertLinesAre("C   ", "    ");
    }

    public void testR19_11ResetRestoresAnsiPaletteWithoutResettingDynamicColors() {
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

    public void testR19_12RepHasNoPreviousCharacterAfterEitherReset() {
        withTerminalSized(5, 2).enterString("A" + HARD_RESET + CSI + "3b").assertLinesAre("     ", "     ");
        enterString("B" + SOFT_RESET + CSI + "3b" + "C" + CSI + "2b").assertLinesAre("BCCC ", "     ");
    }

    public void testR19_13DecstrResetsModesAndRenditionButPreservesTabsAndInputProtocol() {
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

    public void testR19_13DecstrDisablesHorizontalMarginModeSoCsiSSavesCursor() {
        withTerminalSized(8, 4).enterString(CSI + "?69h" + CSI + "2;6s" + SOFT_RESET);
        assertEnteringStringGivesResponse(CSI + "?69$p", CSI + "?69;2$y");
        enterString(CSI + "3;4H" + CSI + "s").assertCursorAt(2, 3);
        enterString(CSI + "H" + ESC + "8").assertCursorAt(2, 3);
    }

    public void testR19_13DecstrResetsOnlyTheActiveScreensSavedCursor() {
        withTerminalSized(8, 4).enterString(CSI + "3;5H" + CSI + "?1049h" + CSI + "2;2H" + ESC + "7" + SOFT_RESET);
        enterString(ESC + "8").assertCursorAt(0, 0);
        enterString(CSI + "?1049l").assertCursorAt(2, 4);
    }

    public void testR19_14OscColorListsStopOnInvalidSpecWithoutNotifyingForNoops() {
        withTerminalSized(4, 2).enterString(OSC + "4;5;#010203" + ST + OSC + "10;#123456;#234567;#345678" + ST);
        int changes = mOutput.colorsChanged;
        long version = mTerminal.getPaletteVersion();
        assertEnteringStringGivesResponse(OSC + "4;5;?;5;#010203;6;invalid;5;?" + ST, OSC + "4;5;rgb:0101/0202/0303" + ST);
        enterString(OSC + "4;5;#010203;6;invalid;5;#FFFFFF" + ST + OSC + "10;#123456;invalid;#FFFFFF" + ST
            + OSC + "11;invalid;#FFFFFF" + ST + OSC + "12;invalid" + ST)
            .assertColor(5, 0xFF010203).assertColor(TextStyle.COLOR_INDEX_CURSOR, 0xFF345678);
        assertEquals(changes, mOutput.colorsChanged);
        assertEquals(version, mTerminal.getPaletteVersion());
        enterString(OSC + "10;;#234567;#FFFFFF" + ST).assertColor(TextStyle.COLOR_INDEX_CURSOR, 0xFFFFFFFF);
        assertEquals(changes + 1, mOutput.colorsChanged);
    }

    public void testR19_15NonspacingFormatControlsDoNotAdvanceCursor() {
        int[] controls = {0x61C, 0x13430, 0x1343F, 0x1BCA0, 0x1BCA3, 0x1D173, 0x1D17A, 0xE0001, 0xE0020, 0xE007F};
        for (int codePoint : controls) {
            String mark = Character.toString(codePoint);
            withTerminalSized(4, 2).enterString("A" + mark + "B").assertLinesAre("A" + mark + "B  ", "    ");
        }
        for (int spacing : new int[]{0xAD, 0x600, 0x605, 0x6DD, 0x70F, 0x890, 0x891, 0x8E2, 0x110BD, 0x110CD})
            assertEquals(Integer.toHexString(spacing), 1, WcWidth.width(spacing));
    }

    public void testR19_16HangulJamoMedialsAndFinalsJoinTheLeadingCell() {
        assertEquals(2, WcWidth.width(0x115F));
        assertEquals(0, WcWidth.width(0x11FF));
        assertEquals(0, WcWidth.width(0xD7FF));
        withTerminalSized(5, 2).enterString("\u115F\u1160\u11A8\uD7B0\uD7CBX")
            .assertLinesAre("\u115F\u1160\u11A8\uD7B0\uD7CBX  ", "     ").assertCursorAt(0, 3);
    }

    public void testR19_17ReflowRepairsUnpairedLowSurrogatesInSimpleRows() {
        withTerminalSized(5, 2).enterString("abcd");
        TerminalBuffer screen = mTerminal.getScreen();
        TerminalRow source = screen.allocateFullLineIfNecessary(screen.externalToInternalRow(0));
        assertFalse(source.hasNonSimpleChars());
        source.mText[0] = '\uDC00';
        source.mText[3] = '\uDFFF';
        resize(6, 2).assertLinesAre("\uFFFDbc\uFFFD  ", "      ");
    }

    public void testR19_18LegacyAltPrefixesSpecialKeysIncludingBackTab() {
        int alt = KeyHandler.KEYMOD_ALT;
        assertEquals(ESC + ESC, KeyHandler.getCode(KEYCODE_ESCAPE, alt, false, false));
        assertEquals(ESC + ESC, KeyHandler.getCode(KEYCODE_BACK, alt, false, false));
        assertEquals(ESC + "\r", KeyHandler.getCode(KEYCODE_DPAD_CENTER, alt, false, false));
        assertEquals(ESC + "\t", KeyHandler.getCode(KEYCODE_TAB, alt, false, false));
        assertEquals(ESC + CSI + "Z", KeyHandler.getCode(KEYCODE_TAB, alt | KeyHandler.KEYMOD_SHIFT, false, false));
    }
}
