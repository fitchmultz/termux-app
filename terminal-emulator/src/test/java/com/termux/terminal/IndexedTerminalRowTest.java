package com.termux.terminal;

import junit.framework.TestCase;

import java.util.Random;

public class IndexedTerminalRowTest extends TestCase {
    /** Walk the UTF-16 text independently of the index, including both halves of wide cells. */
    private static void assertRow(TerminalRow row, String expected, long[] styles, int[] links, boolean wrapped) {
        assertEquals(expected, new String(row.mText, 0, row.getSpaceUsed()));
        assertEquals(wrapped, row.mLineWrap);
        char[] text = expected.toCharArray();
        int col = 0;
        boolean complex = false;
        for (int i = 0; i < text.length; ) {
            int width = WcWidth.width(text, i, text.length);
            int units = Character.charCount(Character.codePointAt(text, i));
            complex |= width != 1 || units != 1;
            for (int j = 0; j < width; j++, col++) {
                assertEquals(i, row.findStartOfColumn(col));
                assertEquals(styles[col], row.getStyle(col));
                assertEquals(links[col], row.getHyperlink(col));
            }
            i += units;
        }
        assertEquals(styles.length, col);
        assertEquals(text.length, row.findStartOfColumn(col));
        assertEquals(complex, row.hasNonSimpleChars());
    }

    public void testSimpleTierReturnsWhenWideAndCombiningCellsAreReplaced() {
        String simple = "│─╭╰●✓→…éΩЯ";
        TerminalRow row = new TerminalRow(simple.length(), 0);
        for (int i = 0; i < simple.length(); i++) row.setChar(i, simple.charAt(i), 0);
        assertRow(row, simple, new long[simple.length()], new int[simple.length()], false);
        row.setChar(0, '日', 1, 1);
        row.setChar(2, 0x1f680, 2, 2);
        row.setChar(3, 0x301, 2);
        row.setChar(4, '❤', 3, 3);
        row.setChar(4, 0xfe0f, 3);
        assertTrue(row.hasNonSimpleChars());
        row.setChar(1, 'X', 4, 4); // Right half.
        row.setChar(2, 'Y', 5, 5); // Left half, including the attached accent.
        row.setAscii(4, new byte[]{'a', 'b'}, 0, 2, 6, 6);
        assertRow(row, " XY ab→…éΩЯ", new long[]{4,4,5,2,6,6,0,0,0,0,0},
            new int[]{0,4,5,0,6,6,0,0,0,0,0}, false);
    }

    /** Compare bulk edits against replaying each original glyph from immutable source text. */
    public void testOverlappingCopiesAndFillsAgainstScalarWrites() {
        int columns = 24;
        Random random = new Random(2026);
        int[] points = "a│─日本語🚀❤\ufe0fé𝄞\u0301".codePoints().toArray();
        TerminalBuffer buffer = new TerminalBuffer(columns, 2, 2);
        TerminalRow row = buffer.getRowIfAllocated(0);
        TerminalRow scalar = new TerminalRow(columns, TextStyle.NORMAL);
        for (int step = 0; step < 2000; step++) {
            int from = random.nextInt(columns);
            int length = 1 + random.nextInt(columns - from);
            int dest = random.nextInt(columns - length + 1);
            long version = row.getVersion();
            boolean mayDropSelector = false;
            long style = random.nextInt(8);
            int link = random.nextInt(5);
            if (step % 5 == 0) {
                buffer.blockCopy(from, 0, length, 1, dest, 0);
                TerminalRow source = new TerminalRow(scalar);
                int end = source.findStartOfColumn(from + length);
                boolean clipped = from > 0 && source.findStartOfColumn(from) == source.findStartOfColumn(from - 1);
                int advance = 0;
                for (int i = source.findStartOfColumn(from); i < end; ) {
                    int point = Character.codePointAt(source.mText, i, end);
                    int width = clipped ? 1 : WcWidth.width(source.mText, i, end);
                    if (width > 0) {
                        from += advance;
                        dest += advance;
                        advance = width;
                    }
                    scalar.setChar(dest, clipped ? ' ' : point, source.getStyle(from), source.getHyperlink(from));
                    clipped = false;
                    i += Character.charCount(point);
                }
            } else if (step % 7 == 0) {
                buffer.blockSet(from, 0, length, 1, ' ', style);
                for (int i = 0; i < length; i++) scalar.setChar(from + i, ' ', style);
            } else {
                int point = points[random.nextInt(points.length)];
                if (WcWidth.width(point) == 2 && from == columns - 1) from--;
                buffer.setChar(from, 0, point, style, link);
                scalar.setChar(from, point, style, link);
                mayDropSelector = point == 0xfe0f;
            }
            if (!mayDropSelector) assertTrue(row.getVersion() > version);
            assertRow(row, new String(scalar.mText, 0, scalar.getSpaceUsed()), scalar.mStyle,
                scalar.mLinks == null ? new int[columns] : scalar.mLinks, false);
        }
    }

    public void testReflowAtWideBoundaryLeavesUnusedHistoryUnallocated() {
        TerminalBuffer buffer = new TerminalBuffer(16, 20000, 2);
        int col = 0;
        int id = 0;
        for (String glyph : new String[]{"│", "─", "日", "本", "語", "🚀", "❤️", "e\u0301"}) {
            id++;
            for (int cp : glyph.codePoints().toArray()) buffer.setChar(col, 0, cp, id, id);
            col += WcWidth.width(glyph.toCharArray(), 0);
        }
        int[] cursor = {0, 1};
        buffer.resize(7, 3, 20000, cursor, 0, false);
        assertRow(buffer.getRowIfAllocated(0), "│─日本 ", new long[]{1,2,3,0,4,0,0}, new int[]{1,2,3,3,4,4,0}, true);
        assertRow(buffer.getRowIfAllocated(1), "語🚀❤️e\u0301", new long[]{5,0,6,0,7,0,8}, new int[]{5,5,6,6,7,7,8}, false);
        assertEquals(0, cursor[0]);
        assertEquals(2, cursor[1]);
        for (int i = 3; i < 20000; i++) assertNull(buffer.getRowIfAllocated(i));
        buffer.mLines[2] = null;
        assertEquals("語🚀❤️e\u0301\n", buffer.getSelectedText(0, 1, 6, 2));
        assertNull(buffer.getRowIfAllocated(2));
    }

    public void testReflowKeepsWideMarkStyleAndCursorCluster() {
        TerminalBuffer buffer = new TerminalBuffer(5, 10, 2);
        buffer.setChar(0, 1, '日', 7, 1);
        buffer.setChar(1, 1, 0x301, 7);
        buffer.setChar(2, 1, 'a', 3, 2);
        buffer.setChar(2, 1, 0x301, 3);
        int[] cursor = {2, 1};
        buffer.resize(4, 2, 10, cursor, 0, false);
        assertRow(buffer.getRowIfAllocated(1), "日\u0301a\u0301 ", new long[]{7,7,3,0}, new int[]{1,1,2,0}, false);
    }
}
