package com.termux.terminal;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Properties;
import java.util.Random;

/** "ESC ]" is the Operating System Command. */
public class OperatingSystemControlTest extends TerminalTestCase {
    private static final String OSC = "\033]";
    private static final String ST = "\033\\";
    private static final String BEL = "\007";
    private static final int OSC_52_LIMIT = 512 * 1024;

	public void testSetTitle() throws Exception {
		List<ChangedTitle> expectedTitleChanges = new ArrayList<>();

		withTerminalSized(10, 10);
		enterString("\033]0;Hello, world\007");
		assertEquals("Hello, world", mTerminal.getTitle());
		expectedTitleChanges.add(new ChangedTitle(null, "Hello, world"));
		assertEquals(expectedTitleChanges, mOutput.titleChanges);

		enterString("\033]0;Goodbye, world\007");
		assertEquals("Goodbye, world", mTerminal.getTitle());
		expectedTitleChanges.add(new ChangedTitle("Hello, world", "Goodbye, world"));
		assertEquals(expectedTitleChanges, mOutput.titleChanges);

		enterString("\033]0;Goodbye, \u00F1 world\007");
		assertEquals("Goodbye, \uu00F1 world", mTerminal.getTitle());
		expectedTitleChanges.add(new ChangedTitle("Goodbye, world", "Goodbye, \uu00F1 world"));
		assertEquals(expectedTitleChanges, mOutput.titleChanges);

		// 2 should work as well (0 sets both title and icon).
		enterString("\033]2;Updated\007");
		assertEquals("Updated", mTerminal.getTitle());
		expectedTitleChanges.add(new ChangedTitle("Goodbye, \uu00F1 world", "Updated"));
		assertEquals(expectedTitleChanges, mOutput.titleChanges);

		enterString("\033[22;0t");
		enterString("\033]0;FIRST\007");
		expectedTitleChanges.add(new ChangedTitle("Updated", "FIRST"));
		assertEquals("FIRST", mTerminal.getTitle());
		assertEquals(expectedTitleChanges, mOutput.titleChanges);

		enterString("\033[22;0t");
		enterString("\033]0;SECOND\007");
		assertEquals("SECOND", mTerminal.getTitle());

		expectedTitleChanges.add(new ChangedTitle("FIRST", "SECOND"));
		assertEquals(expectedTitleChanges, mOutput.titleChanges);

		enterString("\033[23;0t");
		assertEquals("FIRST", mTerminal.getTitle());

		expectedTitleChanges.add(new ChangedTitle("SECOND", "FIRST"));
		assertEquals(expectedTitleChanges, mOutput.titleChanges);

		enterString("\033[23;0t");
		expectedTitleChanges.add(new ChangedTitle("FIRST", "Updated"));
		assertEquals(expectedTitleChanges, mOutput.titleChanges);

		enterString("\033[22;0t");
		enterString("\033[22;0t");
		enterString("\033[22;0t");
		// Popping to same title should not cause changes.
		enterString("\033[23;0t");
		enterString("\033[23;0t");
		enterString("\033[23;0t");
		assertEquals(expectedTitleChanges, mOutput.titleChanges);
	}

	public void testOscArgumentsSurviveColumnAndCellResize() {
		withTerminalSized(10, 3).enterString("\033]2;before-");
		resize(11, 3).enterString("after\007");
		assertEquals("before-after", mTerminal.getTitle());

		// Preserve an OSC whose ST is split exactly across a cell-size-only resize.
		enterString("\033]2;split-ST\033");
		mTerminal.resize(11, 3, INITIAL_CELL_WIDTH_PIXELS + 1, INITIAL_CELL_HEIGHT_PIXELS + 1);
		enterString("\\");
		assertEquals("split-ST", mTerminal.getTitle());

		enterString("\033]10;#12");
		resize(12, 3).enterString("3456\007").assertColor(TextStyle.COLOR_INDEX_FOREGROUND, 0xFF123456);

		// The tail of an OSC8 must not be reinterpreted as OSC2 and clear the title.
		enterString("\033]8;;https://example.test/");
		mTerminal.resize(12, 3, INITIAL_CELL_WIDTH_PIXELS + 2, INITIAL_CELL_HEIGHT_PIXELS + 2);
		enterString("2\033\\");
		assertEquals("split-ST", mTerminal.getTitle());
	}

	public void testSetColor() throws Exception {
		// "OSC 4; $INDEX; $COLORSPEC BEL" => Change color $INDEX to the color specified by $COLORSPEC.
		withTerminalSized(4, 4).enterString("\033]4;5;#00FF00\007");
		assertEquals(Integer.toHexString(0xFF00FF00), Integer.toHexString(mTerminal.mColors.mCurrentColors[5]));
		enterString("\033]4;5;#00FFAB\007");
		assertEquals(mTerminal.mColors.mCurrentColors[5], 0xFF00FFAB);
		enterString("\033]4;255;#ABFFAB\007");
		assertEquals(mTerminal.mColors.mCurrentColors[255], 0xFFABFFAB);
		// Two indexed colors at once:
		enterString("\033]4;7;#00FF00;8;#0000FF\007");
		assertEquals(mTerminal.mColors.mCurrentColors[7], 0xFF00FF00);
		assertEquals(mTerminal.mColors.mCurrentColors[8], 0xFF0000FF);
	}

	public void testReportIndexedColors() {
		withTerminalSized(4, 4).enterString("\033]4;5;#12AB34;8;#456789\007");
		assertEnteringStringGivesResponse("\033]4;5;?;8;?\033\\",
			"\033]4;5;rgb:1212/abab/3434\033\\\033]4;8;rgb:4545/6767/8989\033\\");
	}

	public void testAppearanceReportingMode() {
		withTerminalSized(4, 4);
		assertEnteringStringGivesResponse("\033[?996n", "\033[?997;1n");
		enterString("\033]11;#ffffff\007");
		assertEnteringStringGivesResponse("\033[?996n", "\033[?997;2n");
		assertEnteringStringGivesResponse("\033[?2031$p", "\033[?2031;2$y");
		enterString("\033[?2031h");
		assertEnteringStringGivesResponse("\033[?2031$p", "\033[?2031;1$y");
		enterString("\033[?2031l");
		assertEnteringStringGivesResponse("\033[?2031$p", "\033[?2031;2$y");
	}

	public void testPaletteUpdatesNotifySubscribedPrograms() {
		int[] original = TerminalColors.COLOR_SCHEME.mDefaultColors.clone();
		try {
			withTerminalSized(4, 4).enterString("\033[?2031h");
			Properties colors = new Properties();
			colors.setProperty("background", "#303030");
			colors.setProperty("cursor", "#ffffff");
			TerminalColors.COLOR_SCHEME.updateWith(colors);
			mTerminal.updateColorScheme(false);
			assertEquals("\033[?997;1n", mOutput.getOutputAndClear());
			assertEnteringStringGivesResponse("\033]11;?\007", "\033]11;rgb:3030/3030/3030\007");
			enterString("\033]4;3;#123456\007");
			mTerminal.updateColorScheme(false);
			assertEquals("", mOutput.getOutputAndClear());
			assertEnteringStringGivesResponse("\033]4;3;?\007", "\033]4;3;rgb:1212/3434/5656\007");
			enterString("\033[?2031l");
			colors.setProperty("background", "#202020");
			TerminalColors.COLOR_SCHEME.updateWith(colors);
			mTerminal.updateColorScheme(false);
			assertEquals("", mOutput.getOutputAndClear());
		} finally {
			System.arraycopy(original, 0, TerminalColors.COLOR_SCHEME.mDefaultColors, 0, original.length);
		}
	}

	void assertIndexColorsMatch(int[] expected) {
		for (int i = 0; i < 256; i++)
			assertEquals("index=" + i, expected[i], mTerminal.mColors.mCurrentColors[i]);
	}

	public void testResetColor() throws Exception {
		withTerminalSized(4, 4);
		int[] expectedColors = mTerminal.mColors.mCurrentColors.clone();
		Random rand = new Random(2026);
		for (String ender : new String[]{"\007", "\033\\"}) {
			// Both BEL (7) and ST (ESC \) can end an OSC sequence.
			for (int i = 0; i < 256; i++) {
				expectedColors[i] = 0xFF000000 + (rand.nextInt() & 0xFFFFFF);
				int r = (expectedColors[i] >> 16) & 0xFF;
				int g = (expectedColors[i] >> 8) & 0xFF;
				int b = expectedColors[i] & 0xFF;
				String rgbHex = String.format("%02x", r) + String.format("%02x", g) + String.format("%02x", b);
				enterString("\033]4;" + i + ";#" + rgbHex + ender);
				assertEquals(expectedColors[i], mTerminal.mColors.mCurrentColors[i]);
			}
		}

		enterString("\033]104;0\007");
		expectedColors[0] = TerminalColors.COLOR_SCHEME.mDefaultColors[0];
		assertIndexColorsMatch(expectedColors);
		enterString("\033]104;1;2\007");
		expectedColors[1] = TerminalColors.COLOR_SCHEME.mDefaultColors[1];
		expectedColors[2] = TerminalColors.COLOR_SCHEME.mDefaultColors[2];
		assertIndexColorsMatch(expectedColors);
		enterString("\033]104\007"); // Reset all colors.
		assertIndexColorsMatch(TerminalColors.COLOR_SCHEME.mDefaultColors);
	}

	public void testClipboardQueriesLeaveClipboardUntouchedAndEmptyClears() {
		withTerminalSized(10, 2);
		enterString("\033]52;c;SGVsbG8=\007");
		assertEnteringStringGivesResponse("\033]52;c;?\007", "");
		assertEnteringStringGivesResponse("\033]52;;?\033\\", "");
		assertEnteringStringGivesResponse("\033]52;c; ? \007", "");
		assertEnteringStringGivesResponse("\033]52;c;??\007", "");
		assertEquals(List.of("Hello"), mOutput.clipboardPuts);

		enterString("\033]52;c;\007");
		assertEquals(List.of("Hello", ""), mOutput.clipboardPuts);
	}

	public void testLargeClipboardPayloadAndOverflowRecovery() {
		withTerminalSized(10, 2);
		String largeText = "x".repeat(12 * 1024);
		String largeBase64 = Base64.getEncoder().encodeToString(largeText.getBytes(StandardCharsets.UTF_8));
		enterString("\033]52;c;" + largeBase64 + "\007");
		assertEquals(List.of(largeText), mOutput.clipboardPuts);
		assertLinesAre("          ", "          ");

		int clipboardLimit = 512 * 1024;
		enterString("\033]52;c;" + "A".repeat(clipboardLimit - "52;c;".length() + 1) + "\007");
		assertEquals(List.of(largeText), mOutput.clipboardPuts);
		assertLinesAre("          ", "          ");

		enterString("OK\033]52;c;SGVsbG8=\007");
		assertLinesAre("OK        ", "          ");
		assertEquals(List.of(largeText, "Hello"), mOutput.clipboardPuts);
	}

	public void testOverflowWhileCollectingEscapeDoesNotResumeOsc() {
		for (int payloadLength : new int[]{8189, 8190}) {
			withTerminalSized(6, 2);
			StringBuilder sequence = new StringBuilder("\033]0;");
			for (int i = 0; i < payloadLength; i++) sequence.append('a');
			enterString(sequence.append("\033QOK").toString());
			assertLinesAre("OK    ", "      ");
		}
	}

	public void testResettingTerminalResetsColor() throws Exception {
		// "OSC 4; $INDEX; $COLORSPEC BEL" => Change color $INDEX to the color specified by $COLORSPEC.
		withTerminalSized(4, 4).enterString("\033]4;5;#00FF00\007");
		enterString("\033]4;5;#00FFAB\007").assertColor(5, 0xFF00FFAB);
		enterString("\033]4;255;#ABFFAB\007").assertColor(255, 0xFFABFFAB);
		mTerminal.reset();
		assertIndexColorsMatch(TerminalColors.COLOR_SCHEME.mDefaultColors);
	}

	public void testSettingDynamicColors() {
		// "${OSC}${DYNAMIC};${COLORSPEC}${BEL_OR_STRINGTERMINATOR}" => Change ${DYNAMIC} color to the color specified by $COLORSPEC where:
		// DYNAMIC=10: Text foreground color.
		// DYNAMIC=11: Text background color.
		// DYNAMIC=12: Text cursor color.
		withTerminalSized(3, 3).enterString("\033]10;#ABCD00\007").assertColor(TextStyle.COLOR_INDEX_FOREGROUND, 0xFFABCD00);
		enterString("\033]11;#0ABCD0\007").assertColor(TextStyle.COLOR_INDEX_BACKGROUND, 0xFF0ABCD0);
		enterString("\033]12;#00ABCD\007").assertColor(TextStyle.COLOR_INDEX_CURSOR, 0xFF00ABCD);
		// Two special colors at once
		// ("Each successive parameter changes the next color in the list. The value of P s tells the starting point in the list"):
		enterString("\033]10;#FF0000;#00FF00\007").assertColor(TextStyle.COLOR_INDEX_FOREGROUND, 0xFFFF0000);
		assertColor(TextStyle.COLOR_INDEX_BACKGROUND, 0xFF00FF00);
		// Three at once:
		enterString("\033]10;#0000FF;#00FF00;#FF0000\007").assertColor(TextStyle.COLOR_INDEX_FOREGROUND, 0xFF0000FF);
		assertColor(TextStyle.COLOR_INDEX_BACKGROUND, 0xFF00FF00).assertColor(TextStyle.COLOR_INDEX_CURSOR, 0xFFFF0000);

		// Without ending semicolon:
		enterString("\033]10;#FF0000\007").assertColor(TextStyle.COLOR_INDEX_FOREGROUND, 0xFFFF0000);
		// For background and cursor:
		enterString("\033]11;#FFFF00;\007").assertColor(TextStyle.COLOR_INDEX_BACKGROUND, 0xFFFFFF00);
		enterString("\033]12;#00FFFF;\007").assertColor(TextStyle.COLOR_INDEX_CURSOR, 0xFF00FFFF);

		// Using string terminator:
		String stringTerminator = "\033\\";
		enterString("\033]10;#FF0000" + stringTerminator).assertColor(TextStyle.COLOR_INDEX_FOREGROUND, 0xFFFF0000);
		// For background and cursor:
		enterString("\033]11;#FFFF00;" + stringTerminator).assertColor(TextStyle.COLOR_INDEX_BACKGROUND, 0xFFFFFF00);
		enterString("\033]12;#00FFFF;" + stringTerminator).assertColor(TextStyle.COLOR_INDEX_CURSOR, 0xFF00FFFF);
	}

	public void testReportSpecialColors() {
		// "${OSC}${DYNAMIC};?${BEL}" => Terminal responds with the control sequence which would set the current color.
		// Both xterm and libvte (gnome-terminal and others) use the longest color representation, which means that
		// the response is "${OSC}rgb:RRRR/GGGG/BBBB"
		withTerminalSized(3, 3).enterString("\033]10;#ABCD00\007").assertColor(TextStyle.COLOR_INDEX_FOREGROUND, 0xFFABCD00);
		assertEnteringStringGivesResponse("\033]10;?\007", "\033]10;rgb:abab/cdcd/0000\007");
		// Same as above but with string terminator. xterm uses the same string terminator in the response, which
		// e.g. script posted at http://superuser.com/questions/157563/programmatic-access-to-current-xterm-background-color
		// relies on:
		assertEnteringStringGivesResponse("\033]10;?\033\\", "\033]10;rgb:abab/cdcd/0000\033\\");
	}

	public void testOsc104MultiParameterAndBounds() {
		withTerminalSized(4, 4);
		int orig1 = mTerminal.mColors.mCurrentColors[1];
		int orig12 = mTerminal.mColors.mCurrentColors[12];
		enterString("\033]4;1;#112233;12;#445566\007");
		assertEquals(0xFF112233, mTerminal.mColors.mCurrentColors[1]);
		assertEquals(0xFF445566, mTerminal.mColors.mCurrentColors[12]);

		// Resetting multiple semicolon-separated indices must not skip the first digit after ';' or crash on out-of-range values.
		enterString("\033]104;-1;1;12;999\007");
		assertEquals(orig1, mTerminal.mColors.mCurrentColors[1]);
		assertEquals(orig12, mTerminal.mColors.mCurrentColors[12]);
	}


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

    public void testOscColorListsStopOnInvalidSpecWithoutNotifyingForNoops() {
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
}
