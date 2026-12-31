package com.termux.terminal;

/**
 * "\033P" is a device control string.
 */
public class DeviceControlStringTest extends TerminalTestCase {
    private static final String ESC = "\033";
    private static final String DCS = "\033P";
    private static final String ST = "\033\\";

	private static String hexEncode(String s) {
		StringBuilder result = new StringBuilder();
		for (int i = 0; i < s.length(); i++)
			result.append(String.format("%02X", (int) s.charAt(i)));
		return result.toString();
	}

	private void assertCapabilityResponse(String cap, String expectedResponse) {
		String input = "\033P+q" + hexEncode(cap) + "\033\\";
		assertEnteringStringGivesResponse(input, "\033P1+r" + hexEncode(cap) + "=" + hexEncode(expectedResponse) + "\033\\");
	}

	public void testReportColorsAndName() {
		// Request Termcap/Terminfo String. The string following the "q" is a list of names encoded in
		// hexadecimal (2 digits per character) separated by ; which correspond to termcap or terminfo key
		// names.
		// Two special features are also recognized, which are not key names: Co for termcap colors (or colors
		// for terminfo colors), and TN for termcap name (or name for terminfo name).
		// xterm responds with DCS 1 + r P t ST for valid requests, adding to P t an = , and the value of the
		// corresponding string that xterm would send, or DCS 0 + r P t ST for invalid requests. The strings are
		// encoded in hexadecimal (2 digits per character).
		withTerminalSized(3, 3).enterString("A");
		assertCapabilityResponse("Co", "256");
		assertCapabilityResponse("colors", "256");
		assertCapabilityResponse("TN", "xterm");
		assertCapabilityResponse("name", "xterm");
		enterString("B").assertLinesAre("AB ", "   ", "   ");
	}

	public void testQueryArgumentsSurviveColumnAndCellResize() {
		withTerminalSized(10, 3).enterString("\033P+q43");
		resize(11, 3);
		assertEnteringStringGivesResponse("6F\033\\", "\033P1+r436F=323536\033\\");

		enterString("\033P$q");
		mTerminal.resize(11, 3, INITIAL_CELL_WIDTH_PIXELS + 1, INITIAL_CELL_HEIGHT_PIXELS + 1);
		assertEnteringStringGivesResponse("\"p\033\\", "\033P1$r64;1\"p\033\\");
	}

	public void testReportKeys() {
		withTerminalSized(3, 3);
		assertCapabilityResponse("kB", "\033[Z");
	}

	public void testBackslashAloneDoesNotTerminateDeviceControlString() {
		withTerminalSized(6, 2)
			.enterString("\033Pignored\\payload\033\\OK")
			.assertLinesAre("OK    ", "      ");
	}

	public void testNonSixelDcsOverflowDiscardsExcessByteAndResumesPrinting() {
		withTerminalSized(3, 2).enterString("\033P" + "a".repeat(8_192)).assertLinesAre("   ", "   ");
		enterString("!").assertLinesAre("   ", "   ");
		enterString("abcdef").assertLinesAre("abc", "def");
	}


    public void testEscInsideDcsIsNotSilentlyRemovedFromQuery() {
        withTerminalSized(4, 2).enterString(DCS + "$q" + ESC);
        assertEnteringStringGivesResponse("\"p" + ST, "");
        assertEnteringStringGivesResponse(DCS + "$q\"p" + ESC + ST, "");
        assertEnteringStringGivesResponse(DCS + "$q\"p" + ST + "OK", DCS + "1$r64;1\"p" + ST);
        assertLinesAre("OK  ", "    ");
    }

    public void testResizePreservesPartialNonSixelStringTerminator() {
        withTerminalSized(8, 3).enterString(DCS + "$q\"p\033");
        mTerminal.resize(9, 3, 15, 16);
        assertEnteringStringGivesResponse("\\OK", DCS + "1$r64;1\"p" + ST);
        assertEquals("OK", mTerminal.getScreen().getTranscriptText());
    }
}
