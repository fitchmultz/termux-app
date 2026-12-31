package com.termux.terminal;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

/**
 * <pre>
 * "CSI ? Pm h", DEC Private Mode Set (DECSET)
 * </pre>
 * <p/>
 * and
 * <p/>
 * <pre>
 * "CSI ? Pm l", DEC Private Mode Reset (DECRST)
 * </pre>
 * <p/>
 * controls various aspects of the terminal
 */
public class DecSetTest extends TerminalTestCase {
    private static final String ESC = "\033";
    private static final String CSI = "\033[";

	/** DECSET 25, DECTCEM, controls visibility of the cursor. */
	public void testEnableDisableCursor() {
		withTerminalSized(3, 3);
		assertTrue("Initially the cursor should be enabled", mTerminal.isCursorEnabled());
		enterString("\033[?25l"); // Disable Cursor (DECTCEM).
		assertFalse(mTerminal.isCursorEnabled());
		enterString("\033[?25h"); // Enable Cursor (DECTCEM).
		assertTrue(mTerminal.isCursorEnabled());

		enterString("\033[?25l"); // Disable Cursor (DECTCEM), again.
		assertFalse(mTerminal.isCursorEnabled());
		mTerminal.reset();
		assertTrue("Resetting the terminal should enable the cursor", mTerminal.isCursorEnabled());

		enterString("\033[?25l");
		assertFalse(mTerminal.isCursorEnabled());
		enterString("\033c"); // RIS resetting should enabled cursor.
		assertTrue(mTerminal.isCursorEnabled());
	}

	/** DECSET 2004, controls bracketed paste mode. */
	public void testBracketedPasteMode() {
		withTerminalSized(3, 3);

		mTerminal.paste("a");
		assertEquals("Pasting 'a' should output 'a' when bracketed paste mode is disabled", "a", mOutput.getOutputAndClear());

		enterString("\033[?2004h"); // Enable bracketed paste mode.
		mTerminal.paste("a");
		assertEquals("Pasting when in bracketed paste mode should be bracketed", "\033[200~a\033[201~", mOutput.getOutputAndClear());

		enterString("\033[?2004l"); // Disable bracketed paste mode.
		mTerminal.paste("a");
		assertEquals("Pasting 'a' should output 'a' when bracketed paste mode is disabled", "a", mOutput.getOutputAndClear());

		enterString("\033[?2004h"); // Enable bracketed paste mode, again.
		mTerminal.paste("a");
		assertEquals("Pasting when in bracketed paste mode again should be bracketed", "\033[200~a\033[201~", mOutput.getOutputAndClear());

		mTerminal.paste("\033ab\033cd\033");
		assertEquals("Pasting an escape character should not input it", "\033[200~abcd\033[201~", mOutput.getOutputAndClear());
		mTerminal.paste("\u0081ab\u0081cd\u009F");
		assertEquals("Pasting C1 control codes should not input it", "\033[200~abcd\033[201~", mOutput.getOutputAndClear());

		mTerminal.reset();
		mTerminal.paste("a");
		assertEquals("Terminal reset() should disable bracketed paste mode", "a", mOutput.getOutputAndClear());
	}

	/** DECSET 2026 defers presentation while terminal state continues to update. */
	public void testSynchronizedOutputMode() {
		withTerminalSized(4, 2);

		assertFalse("Synchronized output should initially be disabled", mTerminal.isSynchronizedOutputActive());
		assertEnteringStringGivesResponse("\033[?2026$p", "\033[?2026;2$y");

		enterString("\033[?2026habc");
		assertTrue("DECSET 2026 should enable synchronized output", mTerminal.isSynchronizedOutputActive());
		assertLinesAre("abc ", "    ");
		assertEnteringStringGivesResponse("\033[?2026$p", "\033[?2026;1$y");

		enterString("\033[?2026l");
		assertFalse("DECRST 2026 should present and leave synchronized output", mTerminal.isSynchronizedOutputActive());

		enterString("\033[?2026h");
		mTerminal.reset();
		assertFalse("Resetting the terminal should end synchronized output", mTerminal.isSynchronizedOutputActive());
	}

	/** DECSET 7, DECAWM, controls wraparound mode. */
	public void testWrapAroundMode() {
		// Default with wraparound:
		withTerminalSized(3, 3).enterString("abcd").assertLinesAre("abc", "d  ", "   ");
		// With wraparound disabled:
		withTerminalSized(3, 3).enterString("\033[?7labcd").assertLinesAre("abd", "   ", "   ");
		enterString("efg").assertLinesAre("abg", "   ", "   ");
		// Re-enabling wraparound:
		enterString("\033[?7hhij").assertLinesAre("abh", "ij ", "   ");
	}


    public void testAlternateScreenModesHaveDistinctSaveAndClearBehavior() {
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
}
