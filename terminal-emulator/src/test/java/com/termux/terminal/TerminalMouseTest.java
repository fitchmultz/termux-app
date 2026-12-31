package com.termux.terminal;

import java.util.Locale;

public class TerminalMouseTest extends TerminalTestCase {
    private static final String CSI = "\033[";
    private static final String DCS = "\033P";
    private static final String ST = "\033\\";

    public void testMouseClick() throws Exception {
        withTerminalSized(10, 10);
        assertFalse(mTerminal.isMouseTrackingActive());
        enterString("\033[?1000h");
        assertTrue(mTerminal.isMouseTrackingActive());
        enterString("\033[?1000l");
        assertFalse(mTerminal.isMouseTrackingActive());
        enterString("\033[?1000h");
        assertTrue(mTerminal.isMouseTrackingActive());

        enterString("\033[?1006h");
        mTerminal.sendMouseEvent(TerminalEmulator.MOUSE_LEFT_BUTTON, 3, 4, true);
        assertEquals("\033[<0;3;4M", mOutput.getOutputAndClear());
        mTerminal.sendMouseEvent(TerminalEmulator.MOUSE_LEFT_BUTTON, 3, 4, false);
        assertEquals("\033[<0;3;4m", mOutput.getOutputAndClear());

        // When the client says that a click is outside (which could happen when pixels are outside
        // the terminal area, see https://github.com/termux/termux-app/issues/501) the terminal
        // sends a click at the edge.
        mTerminal.sendMouseEvent(TerminalEmulator.MOUSE_LEFT_BUTTON, 0, 0, true);
        assertEquals("\033[<0;1;1M", mOutput.getOutputAndClear());
        mTerminal.sendMouseEvent(TerminalEmulator.MOUSE_LEFT_BUTTON, 11, 11, false);
        assertEquals("\033[<0;10;10m", mOutput.getOutputAndClear());
    }

    /** DECSET 1003 (any-event tracking). Touch has no hover, so it behaves as 1002. */
    public void testMouseAnyEventTracking() throws Exception {
        withTerminalSized(10, 10);
        assertFalse(mTerminal.isMouseTrackingActive());
        enterString("\033[?2026h\033[?1003h");
        assertTrue(mTerminal.isMouseTrackingActive());
        // DECSET 1003 must not collide with Fold's DECSET 2026 synchronized-output bit.
        assertEnteringStringGivesResponse("\033[?2026$p", "\033[?2026;1$y");
        assertEnteringStringGivesResponse("\033[?1003$p", "\033[?1003;1$y");
        enterString("\033[?2026l");

        enterString("\033[?1006h");
        mTerminal.sendMouseEvent(TerminalEmulator.MOUSE_LEFT_BUTTON, 3, 4, true);
        assertEquals("\033[<0;3;4M", mOutput.getOutputAndClear());
        mTerminal.sendMouseEvent(TerminalEmulator.MOUSE_LEFT_BUTTON_MOVED, 5, 6, true);
        assertEquals("\033[<32;5;6M", mOutput.getOutputAndClear());
        mTerminal.sendMouseEvent(TerminalEmulator.MOUSE_WHEELUP_BUTTON, 5, 6, true);
        assertEquals("\033[<64;5;6M", mOutput.getOutputAndClear());

        // The mouse modes are mutually exclusive.
        enterString("\033[?1000h");
        mTerminal.sendMouseEvent(TerminalEmulator.MOUSE_LEFT_BUTTON_MOVED, 5, 6, true);
        assertEquals("", mOutput.getOutputAndClear());
        assertEnteringStringGivesResponse("\033[?2026$p", "\033[?2026;2$y");
        enterString("\033[?1003h\033[?1003l");
        assertFalse(mTerminal.isMouseTrackingActive());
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
}
