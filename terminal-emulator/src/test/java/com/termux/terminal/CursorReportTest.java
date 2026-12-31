package com.termux.terminal;

public class CursorReportTest extends TerminalTestCase {
    private static final String ESC = "\033";
    private static final String CSI = "\033[";

    public void testCursorReportsAreOriginRelative() {
        withTerminalSized(10, 6).enterString(CSI + "2;5r" + CSI + "?69h" + CSI + "4;8s" + CSI + "?6h" + CSI + "2;3H");
        assertEnteringStringGivesResponse(CSI + "6n" + CSI + "?6n", CSI + "2;3R" + CSI + "?2;3;1R");
        assertEnteringStringGivesResponse(CSI + "1G" + CSI + "?6n", CSI + "?2;1;1R");
        enterString(CSI + "H" + ESC + "7" + CSI + "4;6r" + CSI + "6;9s" + ESC + "8");
        assertEnteringStringGivesResponse(CSI + "6n" + CSI + "?6n", CSI + "1;1R" + CSI + "?1;1;1R");
        assertEnteringStringGivesResponse(CSI + "?6l" + CSI + "3;6H" + CSI + "6n" + CSI + "?6n", CSI + "3;6R" + CSI + "?3;6;1R");
    }

    public void testReportTerminalSize() throws Exception {
        withTerminalSized(5, 5);
        assertEnteringStringGivesResponse("\033[18t", "\033[8;5;5t");
        resize(12, 7);
        assertEnteringStringGivesResponse("\033[18t", "\033[8;7;12t");
        resize(3, 9);
        assertEnteringStringGivesResponse("\033[18t", "\033[8;9;3t");
    }

    public void testDeviceStatusReport() throws Exception {
        withTerminalSized(5, 5);
        assertEnteringStringGivesResponse("\033[5n", "\033[0n");
    }
}
