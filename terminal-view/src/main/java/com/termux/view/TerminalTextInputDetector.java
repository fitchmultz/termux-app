package com.termux.view;

import androidx.annotation.Nullable;

import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalRendererState;
import com.termux.terminal.TerminalRow;
import com.termux.terminal.TextStyle;

/** Identifies the keyboard target in a mouse-tracked terminal's displayed frame. */
public final class TerminalTextInputDetector {
    private static final String HORIZONTAL_RULES = "─━═";
    private static final String VERTICAL_WALLS = "│┃║";
    private static final String PANE_DIVIDERS = VERTICAL_WALLS
        + "╽╿"
        + "├┝┞┟┠┡┢┣"
        + "┤┥┦┧┨┩┪┫"
        + "┬┭┮┯┰┱┲┳"
        + "┴┵┶┷┸┹┺┻"
        + "┼┽┾┿╀╁╂╃╄╅╆╇╈╉╊╋"
        + "╞╟╠╡╢╣╤╥╦╧╨╩╪╫╬";

    private TerminalTextInputDetector() {}

    public enum RegionKind { BOXED_INPUT, BORDERED_EDITOR, EMBEDDED_PROMPT, CURSOR_LINE }

    /** Inclusive, zero-based viewport coordinates. */
    public record TextInputRegion(RegionKind kind, int topRow, int bottomRow, int leftCol, int rightCol) {
        public boolean contains(int col, int row) {
            return col >= leftCol && col <= rightCol && row >= topRow && row <= bottomRow;
        }
    }

    public static boolean shouldInterceptMouseTrackedTap(boolean mouseTrackingActive,
                                                         @Nullable TerminalRendererState state,
                                                         int tapCol, int tapRow) {
        if (!mouseTrackingActive) return false;
        if (state == null) return true;
        return shouldInterceptMouseTrackedTap(state, detectActiveTextInputRegion(state), tapCol, tapRow);
    }

    public static boolean shouldInterceptMouseTrackedTap(TerminalRendererState state, @Nullable TextInputRegion region,
                                                         int tapCol, int tapRow) {
        // Shells under tmux and visible-cursor editors like vim keep tap-anywhere focus.
        if (state.isCursorEnabled() && region != null && region.kind() == RegionKind.CURSOR_LINE) return false;
        return region == null || !region.contains(tapCol, tapRow);
    }

    public static boolean isReplyActionTap(TerminalRendererState state, @Nullable TextInputRegion region,
                                           int tapCol, int tapRow) {
        return region != null && tapCol >= region.leftCol() && tapCol <= region.rightCol()
            && tapRow >= Math.max(0, region.topRow() - 2) && tapRow < region.topRow()
            && state.getScreen().getSelectedText(region.leftCol(), tapRow, region.rightCol(), tapRow).trim().equals("Reply");
    }

    @Nullable
    public static TextInputRegion detectActiveTextInputRegion(TerminalRendererState state) {
        int cols = state.getColumns(), rows = state.getRows(), row = state.getCursorRow();
        if (cols <= 0 || rows <= 0 || row < 0 || row >= rows) return null;
        int col = Math.max(0, Math.min(cols - 1, state.getCursorCol()));
        TerminalBuffer screen = state.getScreen();
        TerminalRow line = lineAt(screen, row);
        if (!state.isCursorEnabled() && !hasFakeCursorAt(line, cols, col)) return null;

        TextInputRegion box = findBoxedInputRegion(screen, line, col, row, cols, rows);
        if (box != null) return box;

        int left = col, right = col;
        while (left > 0 && !isPaneDivider(screen, line, left - 1, row, rows)) left--;
        while (right + 1 < cols && !isPaneDivider(screen, line, right + 1, row, rows)) right++;
        int top = row - 1, bottom = row + 1;
        while (top >= 0 && !isHorizontalRuleRow(lineAt(screen, top), left, right)) top--;
        while (bottom < rows && !isHorizontalRuleRow(lineAt(screen, bottom), left, right)) bottom++;
        if (top < 0 || bottom >= rows)
            return new TextInputRegion(RegionKind.CURSOR_LINE, row, row, left, right);
        if (isEmbeddedPrompt(screen, row, top, bottom, left, right))
            return new TextInputRegion(RegionKind.EMBEDDED_PROMPT, row, row, left, right);
        return new TextInputRegion(RegionKind.BORDERED_EDITOR, top, bottom, left, right);
    }

    @Nullable
    private static TerminalRow lineAt(TerminalBuffer screen, int row) {
        return screen.getRowIfAllocated(screen.externalToInternalRow(row));
    }

    // Only single-unit cells can be delimiters. Wide leads and combined glyphs are nonblank;
    // wide trails have no text. The column index includes the end offset after the last cell.
    private static char cellChar(@Nullable TerminalRow line, int col) {
        if (line == null) return 0;
        int start = line.findStartOfColumn(col);
        if (col > 0 && start == line.findStartOfColumn(col - 1)) return 0;
        return line.findStartOfColumn(col + 1) == start + 1 ? line.mText[start] : '\ufffd';
    }

    // Pi hides the hardware cursor and draws a reverse-video caret. Longer runs are highlights.
    private static boolean hasFakeCursorAt(@Nullable TerminalRow line, int cols, int col) {
        if (line == null || !isInverseCell(line, col)) return false;
        int left = col, right = col;
        while (left > 0 && col - left < 3 && isInverseCell(line, left - 1)) left--;
        while (right + 1 < cols && right - left < 3 && isInverseCell(line, right + 1)) right++;
        return right - left + 1 <= 2;
    }

    private static boolean isInverseCell(TerminalRow line, int col) {
        // A wide glyph's trailing cell can retain an unrelated style.
        if (col > 0 && line.findStartOfColumn(col) == line.findStartOfColumn(col - 1)) col--;
        long style = line.getStyle(col);
        return !TextStyle.isTerminalBitmap(style)
            && (TextStyle.decodeEffect(style) & TextStyle.CHARACTER_ATTRIBUTE_INVERSE) != 0;
    }

    @Nullable
    private static TextInputRegion findBoxedInputRegion(TerminalBuffer screen, @Nullable TerminalRow line,
                                                        int col, int row, int cols, int rows) {
        int left = col - 1, right = col + 1;
        while (left >= 0 && VERTICAL_WALLS.indexOf(cellChar(line, left)) < 0) left--;
        if (left < 0) return null;
        while (right < cols && VERTICAL_WALLS.indexOf(cellChar(line, right)) < 0) right++;
        if (right >= cols) return null;
        int top = findBoxBorder(screen, row, rows, left, right, true);
        if (top < 0) return null;
        int bottom = findBoxBorder(screen, row, rows, left, right, false);
        if (bottom < 0) return null;
        return new TextInputRegion(RegionKind.BOXED_INPUT, top + 1, bottom - 1, left + 1, right - 1);
    }

    private static int findBoxBorder(TerminalBuffer screen, int row, int rows, int left, int right, boolean top) {
        int step = top ? -1 : 1, end = top ? -1 : rows;
        String leftCorners = top ? "┌╭┏╔" : "└╰┗╚", rightCorners = top ? "┐╮┓╗" : "┘╯┛╝";
        for (int r = row + step; r != end; r += step) {
            TerminalRow line = lineAt(screen, r);
            char first = cellChar(line, left), last = cellChar(line, right);
            if (leftCorners.indexOf(first) >= 0 && rightCorners.indexOf(last) >= 0) {
                for (int c = left + 1; c < right; c++) {
                    if (HORIZONTAL_RULES.indexOf(cellChar(line, c)) >= 0) return r;
                }
            }
            if (VERTICAL_WALLS.indexOf(first) < 0 || VERTICAL_WALLS.indexOf(last) < 0) break;
        }
        return -1;
    }

    private static boolean isPaneDivider(TerminalBuffer screen, @Nullable TerminalRow line, int col, int row, int rows) {
        if (PANE_DIVIDERS.indexOf(cellChar(line, col)) < 0) return false;
        int neighbors = 0;
        for (int r = Math.max(0, row - 2); r <= Math.min(rows - 1, row + 2); r++) {
            if (r != row && PANE_DIVIDERS.indexOf(cellChar(lineAt(screen, r), col)) >= 0) neighbors++;
        }
        return neighbors >= 2;
    }

    private static boolean isHorizontalRuleRow(@Nullable TerminalRow line, int left, int right) {
        int width = right - left + 1;
        if (width < 6) return false;
        char rule = cellChar(line, left);
        if (HORIZONTAL_RULES.indexOf(rule) < 0 || cellChar(line, right) != rule) return false;
        // Editor borders can carry status or scroll annotations between short runs of rules.
        int minimum = Math.min(4, Math.max(3, width / 4));
        int count = 0;
        for (int c = left; c <= right; c++) {
            if (cellChar(line, c) == rule && ++count >= minimum) return true;
        }
        return false;
    }

    private static boolean isPureHorizontalRuleRow(@Nullable TerminalRow line, int left, int right) {
        char rule = cellChar(line, left);
        if (HORIZONTAL_RULES.indexOf(rule) < 0) return false;
        for (int c = left + 1; c <= right; c++) {
            if (cellChar(line, c) != rule) return false;
        }
        return true;
    }

    // Only a selector dialog narrows the keyboard target to its search prompt. A Markdown
    // blockquote in a multiline editor can also start with "> " and be surrounded by blanks.
    private static boolean isEmbeddedPrompt(TerminalBuffer screen, int row, int top, int bottom, int left, int right) {
        if (row + 1 >= bottom) return false;
        TerminalRow prompt = lineAt(screen, row);
        char second = cellChar(prompt, left + 1);
        if (cellChar(prompt, left) != '>' || (second != ' ' && second != 0)) return false;
        if (!isPureHorizontalRuleRow(lineAt(screen, top), left, right)
            || !isPureHorizontalRuleRow(lineAt(screen, bottom), left, right)) return false;
        if (row != top + 1 && (!isBlankSpan(lineAt(screen, top + 1), left, right)
            || !isBlankSpan(lineAt(screen, row - 1), left, right))) return false;
        boolean blankAfterPrompt = isBlankSpan(lineAt(screen, row + 1), left, right);
        if (!blankAfterPrompt && !hasHeaderRow(screen, top + 2, row - 2, left, right)) return false;
        int firstActionRow = blankAfterPrompt ? row + 2 : row + 1;
        if (firstActionRow >= bottom) return false;
        int maxArrowCol = Math.min(right - 1, left + 4);
        for (int r = firstActionRow; r < bottom; r++) {
            TerminalRow line = lineAt(screen, r);
            int arrowCol = left;
            while (arrowCol < maxArrowCol && isBlank(cellChar(line, arrowCol))) arrowCol++;
            char arrow = cellChar(line, arrowCol);
            if ((arrow == '→' || arrow == '›') && isBlank(cellChar(line, arrowCol + 1))) return true;
        }
        return false;
    }

    private static boolean hasHeaderRow(TerminalBuffer screen, int fromRow, int toRow, int left, int right) {
        for (int r = fromRow; r <= toRow; r++) {
            if (!isBlankSpan(lineAt(screen, r), left, right)) return true;
        }
        return false;
    }

    private static boolean isBlankSpan(@Nullable TerminalRow line, int left, int right) {
        for (int c = left; c <= right; c++) {
            if (!isBlank(cellChar(line, c))) return false;
        }
        return true;
    }

    private static boolean isBlank(char ch) {
        return ch == 0 || ch == ' ' || (ch >= '\t' && ch <= '\r') || ch == '\ufeff' || Character.isSpaceChar(ch);
    }
}
