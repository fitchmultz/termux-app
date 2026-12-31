package com.termux.terminal;

public class MarginEditingTest extends TerminalTestCase {
    private static final String CSI = "\033[";
    private record Edit(String command, String first, String second) {}

    private TerminalTestCase withEditRegion() {
        return withTerminalSized(6, 4)
            .enterString("abcdef\r\nABCDEF\r\n123456\r\nUVWXYZ" + CSI + "2;3r" + CSI + "?69h" + CSI + "2;5s");
    }

    public void testEditingCommandsAreIgnoredOutsideTheRegion() {
        for (String outside : new String[]{"1;3", "4;3", "2;1", "2;6"}) {
            withEditRegion().enterString(CSI + outside + "H");
            for (String edit : new String[]{"@", "P", "L", "M", "'}", "'~"})
                enterString(CSI + edit).assertLinesAre("abcdef", "ABCDEF", "123456", "UVWXYZ");
        }
    }

    public void testEditingCommandsChangeOnlyCellsInsideTheRegion() {
        Edit[] edits = {
            new Edit("2@", "AB  CF", "123456"),
            new Edit("P", "ABDE F", "123456"),
            new Edit("99P", "AB   F", "123456"),
            new Edit("L", "A    F", "1BCDE6"),
            new Edit("M", "A2345F", "1    6"),
            new Edit("2'}", "AB  CF", "12  36"),
            new Edit("'~", "ABDE F", "1245 6"),
            new Edit("99'~", "AB   F", "12   6")
        };
        for (Edit edit : edits) {
            withEditRegion().enterString(CSI + "2;3H" + CSI + edit.command)
                .assertLinesAre("abcdef", edit.first, edit.second, "UVWXYZ");
        }
    }
}
