package com.termux.terminal;

import junit.framework.TestCase;

/** Exercises the real final buffer directly, without test-only inheritance or timing policy. */
public class WordLookupTest extends TestCase {
    public void testWrappedUrlUsesCellOffsetsAcrossTranscriptAndUnicode() {
        TerminalBuffer buffer = new TerminalBuffer(12, 8, 2);
        buffer.setChar(0, 0, '界', TextStyle.NORMAL);
        buffer.setChar(2, 0, '中', TextStyle.NORMAL);
        buffer.setChar(4, 0, 0x1f680, TextStyle.NORMAL);
        String url = "https://example.org";
        for (int i = 0; i < url.length(); i++) {
            int col = (7 + i) % 12;
            if (col == 0) {
                buffer.setLineWrap(0);
                buffer.scrollDownOneLine(0, 2, TextStyle.NORMAL);
            }
            buffer.setChar(col, 0, url.charAt(i), TextStyle.NORMAL);
        }
        assertEquals(url, buffer.getWordAtLocation(7, -2));
        assertEquals(url, buffer.getWordAtLocation(1, 0));
        assertEquals("", buffer.getWordAtLocation(6, -2));
        assertEquals("界中🚀", buffer.getWordAtLocation(5, -2));
        assertEquals("", buffer.getWordAtLocation(12, -2));
    }

    public void testCombiningSuffixDoesNotShiftTapIntoPreviousWord() {
        TerminalBuffer buffer = new TerminalBuffer(8, 8, 2);
        buffer.setChar(0, 0, 'a', TextStyle.NORMAL);
        buffer.setChar(0, 0, 0x301, TextStyle.NORMAL);
        buffer.setChar(2, 0, 'b', TextStyle.NORMAL);
        assertEquals("b", buffer.getWordAtLocation(2, 0));
        assertEquals("", buffer.getWordAtLocation(1, 0));
    }

    public void testLongWrappedTranscriptWordsAreCompleteFromEitherDirection() {
        int columns = 80, screenRows = 4, historyRows = 10;
        TerminalBuffer buffer = new TerminalBuffer(columns, historyRows + screenRows, screenRows);
        for (int row = 0; row < screenRows; row++) {
            buffer.blockSet(0, row, columns, 1, 'x', TextStyle.NORMAL);
            buffer.setLineWrap(row);
        }
        for (int row = 0; row < historyRows; row++) {
            buffer.scrollDownOneLine(0, screenRows, TextStyle.NORMAL);
            buffer.blockSet(0, screenRows - 1, columns, 1, 'x', TextStyle.NORMAL);
            buffer.setLineWrap(screenRows - 1);
        }
        assertEquals(historyRows, buffer.getActiveTranscriptRows());
        String expected = "x".repeat((historyRows + screenRows) * columns);
        // Visible tap expands upward; a scrolled-back tap expands downward. The production
        // implementation checks each adjacent boundary once, then serializes this full word.
        for (int tappedRow : new int[]{screenRows / 2, -historyRows + 1})
            assertEquals(expected, buffer.getWordAtLocation(40, tappedRow));
    }
}
