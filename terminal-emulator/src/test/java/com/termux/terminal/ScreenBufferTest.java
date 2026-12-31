package com.termux.terminal;

public class ScreenBufferTest extends TerminalTestCase {

	public void testBasics() {
		TerminalBuffer screen = new TerminalBuffer(5, 3, 3);
		assertEquals("", screen.getTranscriptText());
		screen.setChar(0, 0, 'a', 0);
		assertEquals("a", screen.getTranscriptText());
		screen.setChar(0, 0, 'b', 0);
		assertEquals("b", screen.getTranscriptText());
		screen.setChar(2, 0, 'c', 0);
		assertEquals("b c", screen.getTranscriptText());
		screen.setChar(2, 2, 'f', 0);
		assertEquals("b c\n\n  f", screen.getTranscriptText());
	}

	public void testBlockSet() {
		TerminalBuffer screen = new TerminalBuffer(5, 3, 3);
		screen.blockSet(0, 0, 2, 2, 'X', 0);
		assertEquals("XX\nXX", screen.getTranscriptText());
		screen.blockSet(1, 1, 2, 2, 'Y', 0);
		assertEquals("XX\nXYY\n YY", screen.getTranscriptText());
	}

	public void testGetSelectedText() {
		withTerminalSized(5, 3).enterString("ABCDEFGHIJ").assertLinesAre("ABCDE", "FGHIJ", "     ");
		assertEquals("AB", mTerminal.getSelectedText(0, 0, 1, 0));
		assertEquals("BC", mTerminal.getSelectedText(1, 0, 2, 0));
		assertEquals("CDE", mTerminal.getSelectedText(2, 0, 4, 0));
		assertEquals("FG", mTerminal.getSelectedText(0, 1, 1, 1));
		assertEquals("GH", mTerminal.getSelectedText(1, 1, 2, 1));
		assertEquals("HIJ", mTerminal.getSelectedText(2, 1, 4, 1));

		assertEquals("ABCDEFG", mTerminal.getSelectedText(0, 0, 1, 1));
		withTerminalSized(5, 3).enterString("ABCDE\r\nFGHIJ").assertLinesAre("ABCDE", "FGHIJ", "     ");
		assertEquals("ABCDE\nFG", mTerminal.getSelectedText(0, 0, 1, 1));
	}

	public void testGetSelectedTextJoinFullLines() {
		withTerminalSized(5, 3).enterString("ABCDE\r\nFG");
		assertEquals("ABCDEFG", mTerminal.getScreen().getSelectedText(0, 0, 1, 1, true, true));

		withTerminalSized(5, 3).enterString("ABC\r\nFG");
		assertEquals("ABC\nFG", mTerminal.getScreen().getSelectedText(0, 0, 1, 1, true, true));
	}

	public void testErasingRightEdgeBreaksWrappedSelection() {
		// EL, whole-line EL, ECH, ED and whole-display ED all erase through the right edge.
		for (String erase : new String[]{"\033[K", "\033[2K", "\033[5X", "\033[J", "\033[2J"}) {
			withTerminalSized(5, 3).enterString("ABCDEZ\033[H" + erase + "1\r\n2");
			assertEquals("After " + erase, "1\n2", mTerminal.getSelectedText(0, 0, 4, 1));
		}

		// Erasing only the left part of a wrapped row must keep its continuation.
		withTerminalSized(5, 3).enterString("ABCDEZ\033[H\033[2X");
		assertEquals("  CDEZ", mTerminal.getSelectedText(0, 0, 4, 1));
	}

	public void testGetWordAtLocation() {
		withTerminalSized(5, 3).enterString("ABCDEFGHIJ\r\nKLMNO");
		assertEquals("ABCDEFGHIJKLMNO", mTerminal.getScreen().getWordAtLocation(0, 0));
		assertEquals("ABCDEFGHIJKLMNO", mTerminal.getScreen().getWordAtLocation(4, 1));
		assertEquals("ABCDEFGHIJKLMNO", mTerminal.getScreen().getWordAtLocation(4, 2));

		withTerminalSized(5, 3).enterString("ABC DEF GHI ");
		assertEquals("ABC", mTerminal.getScreen().getWordAtLocation(0, 0));
		assertEquals("", mTerminal.getScreen().getWordAtLocation(3, 0));
		assertEquals("DEF", mTerminal.getScreen().getWordAtLocation(4, 0));
		assertEquals("DEF", mTerminal.getScreen().getWordAtLocation(0, 1));
		assertEquals("DEF", mTerminal.getScreen().getWordAtLocation(1, 1));
		assertEquals("GHI", mTerminal.getScreen().getWordAtLocation(0, 2));
		assertEquals("", mTerminal.getScreen().getWordAtLocation(1, 2));
		assertEquals("", mTerminal.getScreen().getWordAtLocation(2, 2));
	}

	public void testGetWordAtLocationAcrossTranscriptBoundary() {
		// A wrapped word whose head has scrolled into the transcript must
		// still be returned whole when tapping its visible tail (#5368).
		String url = "https://www.google.com/search?q=termux+terminal+onclick+url+open+wrapped+long+url+tap+opens+only+first+line";
		withTerminalSized(80, 3).enterString("pad1\r\npad2\r\npad3\r\npad4\r\n" + url + "\r\n$ \r\nlast");
		assertEquals(url, mTerminal.getScreen().getWordAtLocation(5, 0));
		assertEquals(url, mTerminal.getScreen().getWordAtLocation(10, -1));
	}

	public void testExternalToInternalRowAndMarginScrollWrapParity() {
		TerminalBuffer screen = new TerminalBuffer(4, 7, 5);
		for (int i = 0; i < 5; i++) screen.setChar(0, i, 'A' + i, 0);
		for (int step = 0; step < 20; step++) {
			screen.scrollDownOneLine(1, 4, 0);
			int active = screen.getActiveTranscriptRows();
			for (int ext = -active; ext <= 5; ext++) {
				int internal = screen.externalToInternalRow(ext);
				assertTrue(internal >= 0 && internal < 7);
			}
			try {
				screen.externalToInternalRow(-active - 1);
				fail("Expected IllegalArgumentException for below-transcript row");
			} catch (IllegalArgumentException e) {
				assertEquals("extRow=" + (-active - 1) + ", mScreenRows=5, mActiveTranscriptRows=" + active, e.getMessage());
			}
			try {
				screen.externalToInternalRow(6);
				fail("Expected IllegalArgumentException for above-screen row");
			} catch (IllegalArgumentException e) {
				assertEquals("extRow=6, mScreenRows=5, mActiveTranscriptRows=" + active, e.getMessage());
			}
			// Fixed top margin (row 0) and fixed bottom margin (row 4) stay anchored across ring wrap.
			assertEquals('A', screen.mLines[screen.externalToInternalRow(0)].mText[0]);
			assertEquals('E', screen.mLines[screen.externalToInternalRow(4)].mText[0]);
		}
	}

    public void testSelectedTextPreservesWideGlyphWhenEndingOnBaseColumn() {
        TerminalBuffer buffer = new TerminalBuffer(8, 2, 2);
        buffer.setChar(0, 0, 'a', TextStyle.NORMAL);
        buffer.setChar(1, 0, '漢', TextStyle.NORMAL);
        buffer.setChar(3, 0, 'b', TextStyle.NORMAL);
        assertEquals("a漢", buffer.getSelectedText(0, 0, 1, 0));
        assertEquals("漢", buffer.getSelectedText(1, 0, 1, 0));
        assertEquals("a漢", buffer.getSelectedText(0, 0, 2, 0));
        assertEquals("a漢b", buffer.getSelectedText(0, 0, 3, 0));
        assertEquals("", buffer.getSelectedText(2, 0, 1, 0));

        TerminalBuffer emojiBuffer = new TerminalBuffer(8, 2, 2);
        emojiBuffer.setChar(0, 0, 'a', TextStyle.NORMAL);
        emojiBuffer.setChar(1, 0, 0x1F680, TextStyle.NORMAL);
        emojiBuffer.setChar(3, 0, 'b', TextStyle.NORMAL);
        assertEquals("a🚀", emojiBuffer.getSelectedText(0, 0, 1, 0));

        TerminalBuffer combiningBuffer = new TerminalBuffer(8, 2, 2);
        combiningBuffer.setChar(0, 0, 'a', TextStyle.NORMAL);
        combiningBuffer.setChar(1, 0, '漢', TextStyle.NORMAL);
        combiningBuffer.setChar(2, 0, 0x0301, TextStyle.NORMAL);
        combiningBuffer.setChar(3, 0, 'b', TextStyle.NORMAL);
        assertEquals("a漢\u0301", combiningBuffer.getSelectedText(0, 0, 1, 0));
    }

    public void testBlockSetAndFillTileWideCharsAndBlankOddTrailingCell() {
        long style = TextStyle.encode(2, 4, TextStyle.CHARACTER_ATTRIBUTE_BOLD);
        TerminalBuffer buffer = new TerminalBuffer(5, 2, 2);
        for (int col = 0; col < 5; col++) {
            buffer.setChar(col, 0, 'a' + col, TextStyle.NORMAL);
            buffer.setChar(col, 1, 'f' + col, TextStyle.NORMAL);
        }

        buffer.blockSet(0, 0, 5, 1, '漢', style);
        TerminalRow row0 = buffer.getRowIfAllocated(buffer.externalToInternalRow(0));
        assertEquals("漢漢 ", new String(row0.mText, 0, row0.getSpaceUsed()));
        for (int col = 0; col < 5; col++) assertEquals(style, row0.getStyle(col));

        buffer.blockSet(1, 1, 3, 1, 0x1F680, style);
        TerminalRow row1 = buffer.getRowIfAllocated(buffer.externalToInternalRow(1));
        assertEquals("f🚀 j", new String(row1.mText, 0, row1.getSpaceUsed()));
        assertEquals(TextStyle.NORMAL, row1.getStyle(0));
        assertEquals(style, row1.getStyle(1));
        assertEquals(style, row1.getStyle(2));
        assertEquals(style, row1.getStyle(3));
        assertEquals(TextStyle.NORMAL, row1.getStyle(4));

        buffer.blockSet(2, 1, 1, 1, '漢', style);
        assertEquals("f   j", new String(row1.mText, 0, row1.getSpaceUsed()));
    }
}
