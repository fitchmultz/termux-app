package com.termux.terminal;

public class ResizeTest extends TerminalTestCase {

	public void testVisibleRowsAlwaysFitTranscriptRing() {
		mTerminal = new TerminalEmulator(mOutput, 4, 120, INITIAL_CELL_WIDTH_PIXELS, INITIAL_CELL_HEIGHT_PIXELS, 100, null);
		enterString("top\033[101;1Hmid\033[120;1Hlast");
		assertLineIs(0, "top ");
		assertLineIs(100, "mid ");
		resize(4, 140);
		assertLineIs(119, "last");
		enterString("\033[140;1Hend");
		resize(5, 150);
		assertLineIs(0, "top  ");
		assertLineIs(139, "end  ");
		assertEquals(0, mTerminal.getScreen().getActiveTranscriptRows());
	}

	public void testAltShrinkAndGrowKeepSurvivingRowsAndImageCells() {
		withTerminalSized(3, 6).enterString("\033[?1049hA\r\nB\r\nC\r\nD\r\nE\r\nF");
		long image = TextStyle.encodeTerminalBitmap(1, 0, 0);
		mTerminal.getScreen().setChar(2, 5, ' ', image);
		resize(3, 4).assertLinesAre("C  ", "D  ", "E  ", "F  ").assertCursorAt(3, 1);
		assertEquals(image, getStyleAt(3, 2));
		resize(3, 6).assertLinesAre("C  ", "D  ", "E  ", "F  ", "   ", "   ");
		assertEquals(image, getStyleAt(3, 2));
	}

	public void testReflowPreservesTextAndPromptBeyondCarriageReturn() {
		withTerminalSized(8, 2).enterString("abcdef\r");
		resize(3, 2).assertLinesAre("abc", "def").assertCursorAt(0, 0);

		withTerminalSized(12, 4).enterString("abcdef\033[11G$!\r");
		resize(6, 4).assertLinesAre("abcdef", "    $!", "      ", "      ").assertCursorAt(0, 0);
		resize(12, 4).assertCursorAt(0, 0);
		assertLineIs(0, "abcdef    $!");
	}

	public void testReflowPreservesStyledAndLinkedSpacesAfterCursor() {
		withTerminalSized(8, 4).enterString("a\u0301b\u0302\033[6G\033]8;;https://example.org\007 \033]8;;\007\033[44m \033[0m\r");
		resize(4, 4).assertCursorAt(0, 0);
		assertLineIs(0, "a\u0301b\u0302  ");
		assertEquals("https://example.org", mTerminal.getHyperlinkAt(1, 1));
		assertEquals(4, TextStyle.decodeBackColor(getStyleAt(1, 2)));
	}

	public void testReflowKeepsInsertionPointAfterPendingWideGlyph() {
		withTerminalSized(4, 3).enterString("ab界\u0301");
		resize(2, 3).assertCursorAt(1, 1);
		resize(6, 3).assertCursorAt(0, 4);
		enterString("!").assertLineIs(0, "ab界\u0301! ");
	}

	public void testResizeWhenHasHistory() {
		final int cols = 3;
		withTerminalSized(cols, 3).enterString("111222333444555666777888999").assertCursorAt(2, 2).assertLinesAre("777", "888", "999");
		resize(cols, 5).assertCursorAt(4, 2).assertLinesAre("555", "666", "777", "888", "999");
		resize(cols, 3).assertCursorAt(2, 2).assertLinesAre("777", "888", "999");
	}

	public void testResizeWhenInAltBuffer() {
		final int rows = 3, cols = 3;
		withTerminalSized(cols, rows).enterString("a\r\ndef$").assertLinesAre("a  ", "def", "$  ").assertCursorAt(2, 1);

		// Resize and back again while in main buffer:
		resize(cols, 5).assertLinesAre("a  ", "def", "$  ", "   ", "   ").assertCursorAt(2, 1);
		resize(cols, rows).assertLinesAre("a  ", "def", "$  ").assertCursorAt(2, 1);

		// Switch to alt buffer:
		enterString("\033[?1049h").assertLinesAre("   ", "   ", "   ").assertCursorAt(2, 1);
		enterString("h").assertLinesAre("   ", "   ", " h ").assertCursorAt(2, 2);

		resize(cols, 5).resize(cols, rows);

		// Switch from alt buffer:
		enterString("\033[?1049l").assertLinesAre("a  ", "def", "$  ").assertCursorAt(2, 1);

		// Also verify after scrolled main-buffer newlines:
		withTerminalSized(cols, rows);
		enterString("a\r\nb\r\nc\r\nd\r\ne\r\nf\r\n").assertLinesAre("e  ", "f  ", "   ").assertCursorAt(2, 0);
		assertLineWraps(false, false, false);
		enterString("\033[?1049h").assertLinesAre("   ", "   ", "   ").assertCursorAt(2, 0);
		enterString("h").assertLinesAre("   ", "   ", "h  ").assertCursorAt(2, 1);
		resize(cols, 5).assertLinesAre("   ", "   ", "h  ", "   ", "   ").assertCursorAt(2, 1);
		resize(cols, rows).assertLinesAre("   ", "   ", "h  ").assertCursorAt(2, 1);
		enterString("\033[?1049l").assertLinesAre("e  ", "f  ", "   ").assertCursorAt(2, 0);
	}

	public void testShrinkingInAltBuffer() {
		final int rows = 5;
		final int cols = 3;
		withTerminalSized(cols, rows).enterString("A\r\nB\r\nC\r\nD\r\nE").assertLinesAre("A  ", "B  ", "C  ", "D  ", "E  ");
		enterString("\033[?1049h").assertLinesAre("   ", "   ", "   ", "   ", "   ");
		resize(3, 3).enterString("\033[?1049lF").assertLinesAre("C  ", "D  ", "EF ");
	}

	public void testResizeAfterHistoryWraparound() {
		final int rows = 3;
		final int cols = 10;
		withTerminalSized(cols, rows);
		StringBuilder buffer = new StringBuilder();
		for (int i = 0; i < 24; i++) {
			String s = Integer.toString(i);
			enterString(s);
			buffer.setLength(0);
			buffer.append(s);
			while (buffer.length() < cols)
				buffer.append(' ');
			if (i > rows) {
				assertLineIs(rows - 1, buffer.toString());
			}
			enterString("\r\n");
		}
		assertLinesAre("22        ", "23        ", "          ");
		resize(cols, 2);
		assertLinesAre("23        ", "          ");
		resize(cols, 5);
		assertLinesAre("20        ", "21        ", "22        ", "23        ", "          ");
		resize(cols, rows);
		assertLinesAre("22        ", "23        ", "          ");
	}

	public void testVerticalResize() {
		final int rows = 5;
		final int cols = 3;

		withTerminalSized(cols, rows);
		// Foreground color to 119:
		enterString("\033[38;5;119m");
		// Background color to 129:
		enterString("\033[48;5;129m");
		// Clear with ED, Erase in Display:
		enterString("\033[2J");
		for (int r = 0; r < rows; r++) {
			for (int c = 0; c < cols; c++) {
				long style = getStyleAt(r, c);
				assertEquals(119, TextStyle.decodeForeColor(style));
				assertEquals(129, TextStyle.decodeBackColor(style));
			}
		}
		enterString("11\r\n22");
		assertLinesAre("11 ", "22 ", "   ", "   ", "   ").assertLineWraps(false, false, false, false, false);
		resize(cols, rows - 2).assertLinesAre("11 ", "22 ", "   ");

		// After resize, screen should still be same color:
		for (int r = 0; r < rows - 2; r++) {
			for (int c = 0; c < cols; c++) {
				long style = getStyleAt(r, c);
				assertEquals(119, TextStyle.decodeForeColor(style));
				assertEquals(129, TextStyle.decodeBackColor(style));
			}
		}

		// Background color to 200 and grow back size (which should be cleared to the new background color):
		enterString("\033[48;5;200m");
		resize(cols, rows);
		for (int r = 0; r < rows; r++) {
			for (int c = 0; c < cols; c++) {
                long style = getStyleAt(r, c);
				assertEquals(119, TextStyle.decodeForeColor(style));
				assertEquals("wrong at row=" + r, r >= 3 ? 200 : 129, TextStyle.decodeBackColor(style));
			}
		}
	}

	public void testHorizontalResize() {
		final int rows = 5;
		final int cols = 5;

		withTerminalSized(cols, rows);
		enterString("1111\r\n2222\r\n3333\r\n4444\r\n5555").assertCursorAt(4, 4);
		assertLinesAre("1111 ", "2222 ", "3333 ", "4444 ", "5555 ").assertLineWraps(false, false, false, false, false);
		resize(cols + 2, rows).assertLinesAre("1111   ", "2222   ", "3333   ", "4444   ", "5555   ").assertCursorAt(4, 4);
		assertLineWraps(false, false, false, false, false);
		resize(cols, rows).assertLinesAre("1111 ", "2222 ", "3333 ", "4444 ", "5555 ").assertCursorAt(4, 4);
		assertLineWraps(false, false, false, false, false);
		resize(cols - 1, rows).assertLinesAre("2222", "3333", "4444", "5555", "    ").assertCursorAt(4, 0);
		assertLineWraps(false, false, false, true, false);
		resize(cols - 2, rows).assertLinesAre("3  ", "444", "4  ", "555", "5  ").assertCursorAt(4, 1);
		assertLineWraps(false, true, false, true, false);
		// Back to original size:
		resize(cols, rows).assertLinesAre("1111 ", "2222 ", "3333 ", "4444 ", "5555 ").assertCursorAt(4, 4);
		assertLineWraps(false, false, false, false, false);
	}

	public void testLineWrap() {
		final int rows = 3, cols = 5;
		withTerminalSized(cols, rows).enterString("111111").assertLinesAre("11111", "1    ", "     ");
		assertCursorAt(1, 1).assertLineWraps(true, false, false);

		resize(7, rows).assertCursorAt(0, 6).assertLinesAre("111111 ", "       ", "       ").assertLineWraps(false, false, false);
		resize(cols, rows).assertCursorAt(1, 1).assertLinesAre("11111", "1    ", "     ").assertLineWraps(true, false, false);

		enterString("2").assertLinesAre("11111", "12   ", "     ").assertLineWraps(true, false, false);
		enterString("123").assertLinesAre("11111", "12123", "     ").assertLineWraps(true, false, false);
		enterString("W").assertLinesAre("11111", "12123", "W    ").assertLineWraps(true, true, false);

		withTerminalSized(cols, rows).enterString("1234512345");
		assertLinesAre("12345", "12345", "     ").assertLineWraps(true, false, false);
		enterString("W").assertLinesAre("12345", "12345", "W    ").assertLineWraps(true, true, false);
	}

	public void testCursorPositionWhenShrinking() {
		final int rows = 5, cols = 3;
		withTerminalSized(cols, rows).enterString("$ ").assertLinesAre("$  ", "   ", "   ", "   ", "   ").assertCursorAt(0, 2);
		resize(3, 3).assertLinesAre("$  ", "   ", "   ").assertCursorAt(0, 2);
		resize(cols, rows).assertLinesAre("$  ", "   ", "   ", "   ", "   ").assertCursorAt(0, 2);
	}

	public void testResizeWithCombiningCharInLastColumn() {
		withTerminalSized(3, 3).enterString("ABC\u0302DEF").assertLinesAre("ABC\u0302", "DEF", "   ");
		resize(4, 3).assertLinesAre("ABC\u0302D", "EF  ", "    ");

		// Same as above but with colors:
		withTerminalSized(3, 3).enterString("\033[37mA\033[35mB\033[33mC\u0302\033[32mD\033[31mE\033[34mF").assertLinesAre("ABC\u0302",
				"DEF", "   ");
		resize(4, 3).assertLinesAre("ABC\u0302D", "EF  ", "    ");
		assertForegroundIndices(effectLine(7, 5, 3, 2), effectLine(1, 4, 4, 4), effectLine(4, 4, 4, 4));
	}

	public void testResizeWithLineWrappingContinuing() {
		withTerminalSized(5, 3).enterString("\r\nAB DE").assertLinesAre("     ", "AB DE", "     ");
		resize(4, 3).assertLinesAre("AB D", "E   ", "    ");
		resize(3, 3).assertLinesAre("AB ", "DE ", "   ");
		resize(5, 3).assertLinesAre("     ", "AB DE", "     ");
	}

	public void testResizeWithWideChars() {
		final int rows = 3, cols = 4;
		String twoCharsWidthOne = new String(Character.toChars(TerminalRowTest.TWO_JAVA_CHARS_DISPLAY_WIDTH_ONE_1));
		withTerminalSized(cols, rows).enterString(twoCharsWidthOne).enterString("\r\n");
		enterString(twoCharsWidthOne).assertLinesAre(twoCharsWidthOne + "   ", twoCharsWidthOne + "   ", "    ");
		resize(3, 3).assertLinesAre(twoCharsWidthOne + "  ", twoCharsWidthOne + "  ", "   ");
		enterString(twoCharsWidthOne).assertLinesAre(twoCharsWidthOne + "  ", twoCharsWidthOne + twoCharsWidthOne + " ", "   ");
	}

	public void testResizeWithMoreWideChars() {
		final int rows = 4, cols = 5;

		withTerminalSized(cols, rows).enterString("qqrr").assertLinesAre("qqrr ", "     ", "     ", "     ");
		resize(2, rows).assertLinesAre("qq", "rr", "  ", "  ");
		resize(5, rows).assertLinesAre("qqrr ", "     ", "     ", "     ");

		withTerminalSized(cols, rows).enterString("ＱＲ").assertLinesAre("ＱＲ ", "     ", "     ", "     ");
		resize(2, rows).assertLinesAre("Ｑ", "Ｒ", "  ", "  ");
		resize(5, rows).assertLinesAre("ＱＲ ", "     ", "     ", "     ");
	}


    public void testReflowRepairsUnpairedLowSurrogatesInSimpleRows() {
        withTerminalSized(5, 2).enterString("abcd");
        TerminalBuffer screen = mTerminal.getScreen();
        TerminalRow source = screen.allocateFullLineIfNecessary(screen.externalToInternalRow(0));
        assertFalse(source.hasNonSimpleChars());
        source.mText[0] = '\uDC00';
        source.mText[3] = '\uDFFF';
        resize(6, 2).assertLinesAre("\uFFFDbc\uFFFD  ", "      ");
    }

    public void testReflowDoesNotWrapUnstyledCursorPaddingOrEvictVisibleRows() {
        TerminalBuffer buffer = new TerminalBuffer(10, 10, 3);
        for (int i = 0; i < 3; i++) buffer.setChar(i, 0, 'A', TextStyle.NORMAL);
        for (int i = 0; i < 3; i++) buffer.setChar(i, 1, 'B', TextStyle.NORMAL);
        buffer.setChar(0, 2, 'C', TextStyle.NORMAL);
        buffer.setChar(1, 2, 'C', TextStyle.NORMAL);
        int[] cursor = {9, 2};
        buffer.resize(3, 3, 10, cursor, TextStyle.NORMAL, false);
        assertEquals("AAA\nBBB\nCC", buffer.getSelectedText(0, 0, 2, 2));
        assertFalse(buffer.getLineWrap(0));
        assertFalse(buffer.getLineWrap(1));
        assertFalse(buffer.getLineWrap(2));
        assertEquals(2, cursor[0]);
        assertEquals(2, cursor[1]);

        TerminalBuffer blankCursorRow = new TerminalBuffer(10, 10, 3);
        for (int i = 0; i < 3; i++) blankCursorRow.setChar(i, 0, 'A', TextStyle.NORMAL);
        for (int i = 0; i < 3; i++) blankCursorRow.setChar(i, 1, 'B', TextStyle.NORMAL);
        int[] blankCursor = {9, 2};
        blankCursorRow.resize(3, 3, 10, blankCursor, TextStyle.NORMAL, false);
        assertEquals("AAA\nBBB\n", blankCursorRow.getSelectedText(0, 0, 2, 2));
        assertFalse(blankCursorRow.getLineWrap(2));
        assertEquals(2, blankCursor[0]);
        assertEquals(2, blankCursor[1]);

        TerminalBuffer fullRowWithPaddingCursor = new TerminalBuffer(10, 10, 3);
        for (int i = 0; i < 3; i++) fullRowWithPaddingCursor.setChar(i, 0, 'A', TextStyle.NORMAL);
        for (int i = 0; i < 3; i++) fullRowWithPaddingCursor.setChar(i, 1, 'B', TextStyle.NORMAL);
        for (int i = 0; i < 3; i++) fullRowWithPaddingCursor.setChar(i, 2, 'C', TextStyle.NORMAL);
        int[] fullCursor = {9, 2};
        fullRowWithPaddingCursor.resize(3, 3, 10, fullCursor, TextStyle.NORMAL, false);
        assertEquals("AAA\nBBB\nCCC", fullRowWithPaddingCursor.getSelectedText(0, 0, 2, 2));
        assertFalse(fullRowWithPaddingCursor.getLineWrap(2));
        assertEquals(2, fullCursor[0]);
        assertEquals(2, fullCursor[1]);
    }

    public void testReflowWideGlyphIntoSingleColumnReplacesInsteadOfThrowing() {
        long wideStyle = TextStyle.encode(3, 5, TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE);
        for (int initialCursorCol : new int[]{1, 2}) {
            TerminalBuffer buffer = new TerminalBuffer(4, 6, 4);
            buffer.setChar(0, 0, 'a', TextStyle.NORMAL);
            buffer.setChar(1, 0, '漢', wideStyle, 42);
            buffer.setChar(3, 0, 'b', TextStyle.NORMAL);
            int[] cursor = {initialCursorCol, 0};

            buffer.resize(1, 4, 6, cursor, TextStyle.NORMAL, false);
            assertEquals("a", buffer.getSelectedText(0, 0, 0, 0));
            assertEquals("\uFFFD", buffer.getSelectedText(0, 1, 0, 1));
            assertEquals("b", buffer.getSelectedText(0, 2, 0, 2));
            assertTrue(buffer.getLineWrap(0));
            assertTrue(buffer.getLineWrap(1));
            assertFalse(buffer.getLineWrap(2));
            assertEquals(wideStyle, buffer.getStyleAt(1, 0));
            assertEquals(42, buffer.getRowIfAllocated(buffer.externalToInternalRow(1)).getHyperlink(0));
            assertEquals(0, cursor[0]);
            assertEquals(1, cursor[1]);
        }
    }

    public void testResizeClampsCursorAxesIndependently() {
        TerminalBuffer fastBuffer = new TerminalBuffer(8, 10, 4);
        for (int row = 0; row < 4; row++) fastBuffer.setChar(0, row, 'A' + row, TextStyle.NORMAL);
        int[] fastCursor = {5, 0};
        fastBuffer.resize(8, 2, 10, fastCursor, TextStyle.NORMAL, false);
        assertEquals(5, fastCursor[0]);
        assertEquals(0, fastCursor[1]);

        TerminalBuffer reflowBuffer = new TerminalBuffer(8, 10, 2);
        for (int col = 0; col < 6; col++) {
            reflowBuffer.setChar(col, 0, '1' + col, TextStyle.NORMAL);
            reflowBuffer.setChar(col, 1, 'a' + col, TextStyle.NORMAL);
        }
        int[] reflowCursor = {4, 0};
        reflowBuffer.resize(3, 2, 10, reflowCursor, TextStyle.NORMAL, false);
        assertEquals(1, reflowCursor[0]);
        assertEquals(0, reflowCursor[1]);
    }
}
