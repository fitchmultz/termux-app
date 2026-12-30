package com.termux.terminal;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class TerminalEmulatorHardeningTest extends TerminalTestCase {
    private static final String CSI = "\033[";
    private static final String OSC = "\033]";
    private static final String DCS = "\033P";
    private static final String ST = "\033\\";
    private static final String BEL = "\007";
    private static final int OSC_52_LIMIT = 512 * 1024;

    private void appendBytes(int... values) {
        byte[] bytes = new byte[values.length];
        for (int i = 0; i < values.length; i++) bytes[i] = (byte) values[i];
        mTerminal.append(bytes, bytes.length);
    }

    private Object emulatorField(String... path) throws ReflectiveOperationException {
        Object value = mTerminal;
        for (String name : path) {
            var field = value.getClass().getDeclaredField(name);
            field.setAccessible(true);
            value = field.get(value);
        }
        return value;
    }

    public void testInvalidUtf8ScalarsAndOverlongBoundariesAreReplaced() {
        withTerminalSized(8, 2);
        appendBytes(0xC1, 0xBF, 0xE0, 0x9F);
        appendBytes(0xBF, 0xF0, 0x8F, 0xBF, 0xBF, 0xED, 0xA0, 0x80, 0xF4, 0x90, 0x80, 0x80);
        enterString("OK").assertLinesAre("\uFFFD\uFFFD\uFFFD\uFFFD\uFFFDOK ", "        ");
    }

    public void testTruncatedUtf8ReplacementStaysInControlString() {
        withTerminalSized(8, 2).enterString(OSC + "2;A");
        appendBytes(0xE2, 0x82);
        enterString("B" + ST + DCS + "ignored");
        appendBytes(0xE2, 0x82);
        enterString(ST + "\033_ignored");
        appendBytes(0xE2, 0x82);
        enterString(ST + "OK").assertLinesAre("OK      ", "        ");
        assertEquals("A\uFFFDB", mTerminal.getTitle());
    }

    private TerminalTestCase withColumnEditRegion() {
        return withTerminalSized(6, 4)
            .enterString("abcdef\r\nABCDEF\r\n123456\r\nUVWXYZ" + CSI + "2;3r" + CSI + "?69h" + CSI + "2;5s");
    }

    public void testInsertColumnsAffectsOnlyScrollingRectangle() {
        withColumnEditRegion().enterString(CSI + "2;3H" + CSI + "2'}")
            .assertLinesAre("abcdef", "AB  CF", "12  36", "UVWXYZ");
    }

    public void testDeleteColumnsClearsVacatedCellsOnlyInsideScrollingRectangle() {
        withColumnEditRegion().enterString(CSI + "2;3H" + CSI + "'~")
            .assertLinesAre("abcdef", "ABDE F", "1245 6", "UVWXYZ");
        enterString(CSI + "99'~").assertLinesAre("abcdef", "AB   F", "12   6", "UVWXYZ");
    }

    public void testColumnEditsAreIgnoredWhenCursorIsOutsideMargins() {
        withColumnEditRegion();
        for (String position : List.of("1;3", "4;3", "2;1", "2;6")) {
            enterString(CSI + position + "H" + CSI + "'}" + CSI + "'~")
                .assertLinesAre("abcdef", "ABCDEF", "123456", "UVWXYZ");
        }
    }

    public void testExtendedCursorReportRespectsOriginMode() {
        withTerminalSized(10, 6).enterString(CSI + "2;5r" + CSI + "?69h" + CSI + "4;8s");
        assertEnteringStringGivesResponse(CSI + "?6h" + CSI + "2;3H" + CSI + "?6n", CSI + "?2;3;1R");
        assertEnteringStringGivesResponse(CSI + "1G" + CSI + "?6n", CSI + "?2;1;1R");

        // Restoring a saved cursor can put it above and left of the current margins.
        enterString(CSI + "H\0337" + CSI + "4;6r" + CSI + "6;9s" + "\0338").assertCursorAt(1, 3);
        assertEnteringStringGivesResponse(CSI + "?6n", CSI + "?1;1;1R");
        assertEnteringStringGivesResponse(CSI + "?6l" + CSI + "3;6H" + CSI + "?6n", CSI + "?3;6;1R");
    }

    public void testOriginModeSetAndResetHomeTheCursor() {
        withTerminalSized(10, 6).enterString(CSI + "2;5r" + CSI + "?69h" + CSI + "4;8s" + CSI + "4;7H");
        enterString(CSI + "?6h").assertCursorAt(1, 3);
        enterString(CSI + "2;2H" + CSI + "?6l").assertCursorAt(0, 0);
    }

    public void testCarriageReturnFromLeftOfMarginDoesNotMoveRight() {
        withTerminalSized(10, 4).enterString(CSI + "?69h" + CSI + "4;8s" + CSI + "2;2H\r")
            .assertCursorAt(1, 0);
        enterString(CSI + "2;5H\r").assertCursorAt(1, 3);
        enterString(CSI + "?6h" + CSI + "2;2H" + CSI + "2G\r").assertCursorAt(1, 3);
    }

    public void testTabCannotLandPastRightMargin() {
        withTerminalSized(20, 3).enterString(CSI + "?69h" + CSI + "2;8s" + CSI + "1;2H\t")
            .assertCursorAt(0, 7);
        enterString(CSI + "1;2H" + CSI + "2I").assertCursorAt(0, 7);
    }

    public void testForwardTabBeyondRightMarginUsesScreenWidth() {
        withTerminalSized(20, 3).enterString(CSI + "?69h" + CSI + "2;8s");
        enterString(CSI + "9G\t").assertCursorAt(0, 16);
        enterString(CSI + "10G" + CSI + "I").assertCursorAt(0, 16);
        enterString("\t").assertCursorAt(0, 19);
        enterString(CSI + "10G" + CSI + "2I").assertCursorAt(0, 19);
    }

    public void testResizePreservesPartialNonSixelStringTerminator() {
        withTerminalSized(8, 3).enterString(DCS + "$q\"p\033");
        mTerminal.resize(9, 3, 15, 16);
        assertEnteringStringGivesResponse("\\OK", DCS + "1$r64;1\"p" + ST);
        assertEquals("OK", mTerminal.getScreen().getTranscriptText());
    }

    public void testInvalidResizePreservesCellSizeAndInFlightImage() throws Exception {
        withTerminalSized(8, 3).enterString(OSC + "1337;MultipartFile=inline=1" + BEL);
        Object pending = emulatorField("mEscapeParser", "mOsc", "mITermImage");
        assertNotNull(pending);
        for (int[] dimensions : new int[][]{{1, 3}, {8, 1}}) {
            try {
                mTerminal.resize(dimensions[0], dimensions[1], 22, 23);
                fail("The terminal must be at least 2 by 2");
            } catch (IllegalArgumentException expected) {
                assertSame(pending, emulatorField("mEscapeParser", "mOsc", "mITermImage"));
                assertEnteringStringGivesResponse(CSI + "16t", CSI + "6;15;13t");
            }
        }
    }

    public void testOnlyCursorVisibilityModeNotifiesCursorState() {
        List<Boolean> cursorStates = new ArrayList<>();
        var client = (TerminalSessionClient) Proxy.newProxyInstance(TerminalSessionClient.class.getClassLoader(),
            new Class<?>[]{TerminalSessionClient.class}, (proxy, method, args) -> {
                if (method.getName().equals("onTerminalCursorStateChange")) cursorStates.add((Boolean) args[0]);
                return null;
            });
        mTerminal = new TerminalEmulator(mOutput, 8, 3, 13, 15, 100, client);
        enterString(CSI + "?7;8;9;12l" + CSI + "?7;8;9;12h");
        enterString(CSI + "?2026h" + CSI + "?7l" + CSI + "?2026l");
        assertEquals(List.of(), cursorStates);
        enterString(CSI + "?25l" + CSI + "?25h");
        assertEquals(List.of(false, true), cursorStates);
    }

    public void testInvalidSixelRasterDoesNotPreallocateFromDimensions() throws Exception {
        withTerminalSized(8, 3).enterString(DCS + "q\"1;1;1000000;1#");
        assertTrue(((StringBuilder) emulatorField("mEscapeParser", "mTerminalControlArgs")).capacity() < 8192);
        enterString("1" + ST + "OK").assertLinesAre("OK      ", "        ", "        ");
    }

    public void testSixelReusesArgsBufferAcrossCommandAndDataFlushes() throws Exception {
        withTerminalSized(8, 3).enterString(DCS + "q#1;2;100;100;100????");
        Object buffer = emulatorField("mEscapeParser", "mTerminalControlArgs");
        enterString("#1");
        assertSame(buffer, emulatorField("mEscapeParser", "mTerminalControlArgs"));
        enterString("?".repeat(8192));
        assertSame(buffer, emulatorField("mEscapeParser", "mTerminalControlArgs"));
        enterString(ST);
        assertNotSame(buffer, emulatorField("mEscapeParser", "mTerminalControlArgs"));
    }

    public void testSgrMouseReportUsesAsciiDigitsInArabicLocale() {
        withTerminalSized(20, 10).enterString(CSI + "?1000;1006h");
        Locale previous = Locale.getDefault(Locale.Category.FORMAT);
        try {
            Locale.setDefault(Locale.Category.FORMAT, Locale.forLanguageTag("ar-EG"));
            mTerminal.sendMouseEvent(0, 12, 7, true);
            assertEquals(CSI + "<0;12;7M", mOutput.getOutputAndClear());
            assertEnteringStringGivesResponse(DCS + "+q6B75" + ST, DCS + "1+r6B75=1B5B41" + ST);
        } finally {
            Locale.setDefault(Locale.Category.FORMAT, previous);
        }
    }

    public void testOverflowingOscCommandCannotAliasRealCommands() {
        withTerminalSized(8, 3).enterString(OSC + "2;good" + BEL);
        enterString(OSC + "4294967298;bad" + BEL + OSC + "4294967348;c;SGVsbG8=" + ST
            + OSC + "4294967300;1;?" + ST);
        assertEquals("good", mTerminal.getTitle());
        assertTrue(mOutput.clipboardPuts.isEmpty());
        assertEquals("", mOutput.getOutputAndClear());
    }

    public void testOverflowingOscPrefixCannotSelectLargerImageLimit() throws Exception {
        withTerminalSized(8, 3).enterString(OSC + "4294968633;");
        assertEquals(8192, emulatorField("mEscapeParser", "mTerminalControlArgsMaxLength"));
    }

    public void testOverflowingOscPaletteIndexDoesNotAliasValidColor() {
        withTerminalSized(8, 3);
        int original = mTerminal.mColors.mCurrentColors[1];
        enterString(OSC + "4;4294967297;#123456" + BEL).assertColor(1, original);
        enterString(OSC + "4;1;#123456" + BEL).assertColor(1, 0xFF123456);
    }

    public void testOverflowingClipboardPayloadIsDrainedUntilBelOrSt() {
        for (String terminator : List.of(BEL, ST)) {
            withTerminalSized(8, 2).enterString(OSC + "52;c;" + "A".repeat(OSC_52_LIMIT));
            appendBytes(0xE2, 0x82); // The replacement must also stay in the discard state.
            enterString("discard" + terminator + "OK").assertLinesAre("OK      ", "        ");
            assertTrue(mOutput.clipboardPuts.isEmpty());
        }
    }

    public void testOverflowDuringOscEscapeDoesNotTreatLaterBackslashAsSt() {
        withTerminalSized(8, 2).enterString(OSC + "52;c;" + "A".repeat(OSC_52_LIMIT - 5) + "\033");
        enterString("X\\discard" + ST + "OK").assertLinesAre("OK      ", "        ");
        assertTrue(mOutput.clipboardPuts.isEmpty());
    }

    public void testClipboardRequiresSeparatorBeforeData() {
        withTerminalSized(8, 2).enterString(OSC + "52;SGVsbG8=" + BEL);
        assertEquals(List.of(), mOutput.clipboardPuts);
        enterString(OSC + "52;;SGVsbG8=" + ST);
        assertEquals(List.of("Hello"), mOutput.clipboardPuts);
    }

    public void testSpecialColorParametersKeepEmptySlotsAndReportTheirOwnCodes() {
        withTerminalSized(8, 3);
        int oldBackground = mTerminal.mColors.mCurrentColors[TextStyle.COLOR_INDEX_BACKGROUND];
        enterString(OSC + "10;#112233;;#AABBCC" + ST)
            .assertColor(TextStyle.COLOR_INDEX_FOREGROUND, 0xFF112233)
            .assertColor(TextStyle.COLOR_INDEX_BACKGROUND, oldBackground)
            .assertColor(TextStyle.COLOR_INDEX_CURSOR, 0xFFAABBCC);
        assertEnteringStringGivesResponse(OSC + "10;?;;?" + ST,
            OSC + "10;rgb:1111/2222/3333" + ST + OSC + "12;rgb:aaaa/bbbb/cccc" + ST);
        assertEnteringStringGivesResponse(OSC + "11;#445566;?" + BEL, OSC + "12;rgb:aaaa/bbbb/cccc" + BEL);
    }

    public void testMalformedOscReleasesArgsAndPendingMultipartImage() throws Exception {
        for (String malformed : List.of("bad;ignored", "4;abc;?", "4;256;?", "1337", "1337;")) {
            withTerminalSized(8, 2).enterString(OSC + "1337;MultipartFile=inline=1" + BEL);
            assertNotNull(emulatorField("mEscapeParser", "mOsc", "mITermImage"));
            enterString(OSC + malformed + BEL + "OK").assertLinesAre("OK      ", "        ");
            assertNull("Retained multipart image after " + malformed, emulatorField("mEscapeParser", "mOsc", "mITermImage"));
            assertEquals(0, ((StringBuilder) emulatorField("mEscapeParser", "mTerminalControlArgs")).length());
        }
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

    public void testIndexedPaletteResetDoesNotResetDynamicColors() {
        withTerminalSized(8, 2).enterString(OSC + "10;#112233;#445566;#778899" + BEL);
        for (String reset : List.of("104;255;256;257;258", "104")) {
            enterString(OSC + "4;255;#ABCDEF" + BEL).assertColor(255, 0xFFABCDEF);
            int beforeReset = mOutput.colorsChanged;
            enterString(OSC + reset + BEL)
                .assertColor(255, TerminalColors.COLOR_SCHEME.mDefaultColors[255])
                .assertColor(TextStyle.COLOR_INDEX_FOREGROUND, 0xFF112233)
                .assertColor(TextStyle.COLOR_INDEX_BACKGROUND, 0xFF445566)
                .assertColor(TextStyle.COLOR_INDEX_CURSOR, 0xFF778899);
            assertEquals(beforeReset + 1, mOutput.colorsChanged);
        }
    }

    public void testOneColumnMarginRequestLeavesExistingMarginsAndCursor() {
        withTerminalSized(8, 3).enterString(CSI + "?69h" + CSI + "2;5s" + CSI + "?6h" + CSI + "2;2H");
        enterString(CSI + "4;4s").assertCursorAt(1, 2);
        enterString(CSI + "2;99H").assertCursorAt(1, 4);
        enterString(CSI + "4;5s").assertCursorAt(0, 3);
        enterString(CSI + "2;99H").assertCursorAt(1, 4);
    }

    public void testRisReleasesObsoleteHyperlinksButKeepsOtherScreenLinks() throws Exception {
        withTerminalSized(8, 2).enterString(OSC + "8;;https://main.example" + ST + "M"
            + CSI + "?1049h" + CSI + "H" + OSC + "8;;https://alt.example" + ST + "A");
        TerminalRow row = mTerminal.getScreen().mLines[mTerminal.getScreen().externalToInternalRow(0)];
        int altLink = row.getHyperlink(0);
        assertEquals("https://alt.example", mTerminal.getHyperlinkUri(altLink));
        enterString("\033c");
        assertNull(mTerminal.getHyperlinkUri(altLink));
        assertEquals(0, emulatorField("mHyperlinks", "mHyperlinkOpensSinceSweep"));
        enterString(CSI + "?1049l");
        assertEquals("https://main.example", mTerminal.getHyperlinkAt(0, 0));
    }
}
