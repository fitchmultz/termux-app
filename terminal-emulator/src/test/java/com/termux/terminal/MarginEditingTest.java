package com.termux.terminal;

import java.util.List;

public class MarginEditingTest extends TerminalTestCase {
    private static final String CSI = "\033[";
    private static final String REGIONAL_CONTENT = "abcdef\r\nABCDEF\r\n123456\r\nUVWXYZ";
    private static final String MARGINS = CSI + "2;3r" + CSI + "?69h" + CSI + "2;5s";

    private TerminalTestCase withColumnEditRegion() {
        return withTerminalSized(6, 4)
            .enterString("abcdef\r\nABCDEF\r\n123456\r\nUVWXYZ" + CSI + "2;3r" + CSI + "?69h" + CSI + "2;5s");
    }

    public void testEditingCommandsRespectBothMargins() {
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
}
