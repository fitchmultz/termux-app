package com.termux.view.textselection;

import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.ActionMode;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;

import androidx.annotation.Nullable;

import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalRow;
import com.termux.view.R;
import com.termux.view.TerminalView;

public class TextSelectionCursorController implements CursorController {

    private final TerminalView terminalView;
    private final TextSelectionHandleView mStartHandle, mEndHandle;
    /** Text kept for "MORE" after the selection it came from was stopped. */
    private String mStoredSelectedText;
    /**
     * Selection lifecycle. {@link #JUST_SHOWN} exists only to ignore hide calls that arrive
     * immediately after a show (a long-pressed key, for example); otherwise the controller is
     * {@link #ACTIVE} until it hides, and the action mode it owns lives exactly as long.
     */
    private enum SelectionState { HIDDEN, JUST_SHOWN, ACTIVE }
    private SelectionState mSelectionState = SelectionState.HIDDEN;
    private long mShowStartTime = SystemClock.uptimeMillis();

    private final int mHandleHeight;
    private final int[] mWindowOrigin = new int[2];
    private final Rect mLastPositions = new Rect();
    private final Rect mLastClip = new Rect(), mClip = new Rect();
    private boolean mWasDragging;
    private int mSelX1 = -1, mSelX2 = -1, mSelY1 = -1, mSelY2 = -1;

    private ActionMode mActionMode;
    public final int ACTION_COPY = 1;
    public final int ACTION_PASTE = 2;
    public final int ACTION_MORE = 3;

    public TextSelectionCursorController(TerminalView terminalView) {
        this.terminalView = terminalView;
        mStartHandle = new TextSelectionHandleView(terminalView, this, TextSelectionHandleView.LEFT);
        mEndHandle = new TextSelectionHandleView(terminalView, this, TextSelectionHandleView.RIGHT);

        mHandleHeight = Math.max(mStartHandle.getHandleHeight(), mEndHandle.getHandleHeight());
    }

    @Override
    public void show(MotionEvent event) {
        finish();
        setInitialTextSelectionPosition(event);
        positionHandles(true);

        mShowStartTime = SystemClock.uptimeMillis();
        mSelectionState = SelectionState.JUST_SHOWN;
        setActionModeCallBacks();
    }

    @Override
    public boolean hide() {
        if (!isActive()) return false;

        // prevent hide calls right after a show call, like long pressing the down key
        // 300ms seems long enough that it wouldn't cause hide problems if action button
        // is quickly clicked after the show, otherwise decrease it
        if (mSelectionState == SelectionState.JUST_SHOWN &&
            SystemClock.uptimeMillis() - mShowStartTime < 300) {
            return false;
        }

        return finish();
    }

    /** End ownership immediately, even during the gesture-dismissal grace period. */
    public boolean finish() {
        boolean wasActive = isActive();
        ActionMode mode = mActionMode;
        mActionMode = null;
        mSelX1 = mSelY1 = mSelX2 = mSelY2 = -1;
        mSelectionState = SelectionState.HIDDEN;
        mStartHandle.hide();
        mEndHandle.hide();
        if (mode != null) mode.finish();
        return wasActive;
    }

    private void onActionModeDestroyed(ActionMode mode) {
        if (mActionMode != mode) return;
        mActionMode = null;
        terminalView.stopTextSelectionMode();
    }

    @Override
    public void render() {
        if (!isActive()) return;
        if (mSelectionState == SelectionState.JUST_SHOWN &&
            SystemClock.uptimeMillis() - mShowStartTime >= 300) mSelectionState = SelectionState.ACTIVE;

        if (positionHandles(false) && mActionMode != null) mActionMode.invalidate();
    }

    private boolean positionHandles(boolean force) {
        // A pane may move or become clipped without either terminal coordinate changing.
        terminalView.getLocationInWindow(mWindowOrigin);
        if (!terminalView.getLocalVisibleRect(mClip)) mClip.setEmpty();
        int x1 = mWindowOrigin[0] + terminalView.getPointX(mSelX1);
        int x2 = mWindowOrigin[0] + terminalView.getPointX(mSelX2 + 1);
        int y1 = mWindowOrigin[1] + terminalView.getPointY(mSelY1 + 1);
        int y2 = mWindowOrigin[1] + terminalView.getPointY(mSelY2 + 1);
        boolean dragging = mStartHandle.isDragging() || mEndHandle.isDragging();
        if (!force && dragging == mWasDragging && mLastPositions.left == x1 && mLastPositions.right == x2 &&
            mLastPositions.top == y1 && mLastPositions.bottom == y2 && mLastClip.equals(mClip)) return false;
        mLastPositions.set(x1, y1, x2, y2);
        mLastClip.set(mClip);
        mWasDragging = dragging;
        mStartHandle.positionAtCursor(mSelX1, mSelY1, force);
        mEndHandle.positionAtCursor(mSelX2 + 1, mSelY2, force);
        return true;
    }

    public void setInitialTextSelectionPosition(MotionEvent event) {
        int[] columnAndRow = terminalView.getColumnAndRow(event, true);
        mSelX1 = mSelX2 = columnAndRow[0];
        mSelY1 = mSelY2 = columnAndRow[1];

        TerminalBuffer screen = terminalView.mEmulator.getScreen();
        TerminalRow line = screen.getRowIfAllocated(screen.externalToInternalRow(mSelY1));
        int last = terminalView.mEmulator.mColumns - 1;
        if (line == null || mSelX1 < 0 || mSelX1 > last || isSpace(line, mSelX1)) return;

        // Match single-cell selection: a wrapped right margin preserves trailing spaces.
        // The row index makes each neighbor lookup O(1), including wide/combining cells.
        boolean wrapped = screen.getLineWrap(mSelY1);
        while (mSelX1 > 0 && !isSpace(line, mSelX1 - 1)) mSelX1--;
        while (mSelX2 < last && ((wrapped && mSelX2 + 1 == last) || !isSpace(line, mSelX2 + 1))) mSelX2++;
    }

    private static boolean isSpace(TerminalRow line, int column) {
        int start = line.findStartOfColumn(column);
        return line.mText[start] == ' ' && line.findStartOfColumn(column + 1) == start + 1;
    }
    
    public void setActionModeCallBacks() {
        mActionMode = terminalView.startActionMode(new ActionMode.Callback2() {
            @Override
            public boolean onCreateActionMode(ActionMode mode, Menu menu) {
                int show = MenuItem.SHOW_AS_ACTION_IF_ROOM | MenuItem.SHOW_AS_ACTION_WITH_TEXT;

                ClipboardManager clipboard = (ClipboardManager) terminalView.getContext().getSystemService(Context.CLIPBOARD_SERVICE);
                menu.add(Menu.NONE, ACTION_COPY, Menu.NONE, R.string.copy_text).setShowAsAction(show);
                menu.add(Menu.NONE, ACTION_PASTE, Menu.NONE, R.string.paste_text).setEnabled(clipboard != null && clipboard.hasPrimaryClip()).setShowAsAction(show);
                menu.add(Menu.NONE, ACTION_MORE, Menu.NONE, R.string.text_selection_more);
                return true;
            }

            @Override
            public boolean onPrepareActionMode(ActionMode mode, Menu menu) {
                return false;
            }

            @Override
            public boolean onActionItemClicked(ActionMode mode, MenuItem item) {
                if (!isActive()) {
                    // Fix issue where the dialog is pressed while being dismissed.
                    return true;
                }

                switch (item.getItemId()) {
                    case ACTION_COPY:
                        String selectedText = getSelectedText();
                        terminalView.mTermSession.onCopyTextToClipboard(selectedText);
                        terminalView.stopTextSelectionMode();
                        break;
                    case ACTION_PASTE:
                        terminalView.stopTextSelectionMode();
                        terminalView.mTermSession.onPasteTextFromClipboard();
                        break;
                    case ACTION_MORE:
                        // We first store the selected text in case TerminalViewClient needs the
                        // selected text before MORE button was pressed since we are going to
                        // stop selection mode
                        mStoredSelectedText = getSelectedText();
                        // The text selection needs to be stopped before showing context menu,
                        // otherwise handles will show above popup
                        terminalView.stopTextSelectionMode();
                        terminalView.showContextMenu();
                        break;
                }

                return true;
            }

            @Override
            public void onDestroyActionMode(ActionMode mode) {
                onActionModeDestroyed(mode);
            }

            @Override
            public void onGetContentRect(ActionMode mode, View view, Rect outRect) {
                int x1 = Math.round(mSelX1 * terminalView.mRenderer.getFontWidth());
                int x2 = Math.round(mSelX2 * terminalView.mRenderer.getFontWidth());
                int y1 = Math.round((mSelY1 - 1 - terminalView.getTopRow()) * terminalView.mRenderer.getFontLineSpacing());
                int y2 = Math.round((mSelY2 + 1 - terminalView.getTopRow()) * terminalView.mRenderer.getFontLineSpacing());

                if (x1 > x2) {
                    int tmp = x1;
                    x1 = x2;
                    x2 = tmp;
                }

                int terminalBottom = terminalView.getBottom();
                int top = y1 + mHandleHeight;
                int bottom = y2 + mHandleHeight;
                if (top > terminalBottom) top = terminalBottom;
                if (bottom > terminalBottom) bottom = terminalBottom;

                outRect.set(x1, top, x2, bottom);
            }
        }, ActionMode.TYPE_FLOATING);
    }

    @Override
    public void updatePosition(TextSelectionHandleView handle, int x, int y) {
        TerminalBuffer screen = terminalView.mEmulator.getScreen();
        final int scrollRows = screen.getActiveRows() - terminalView.mEmulator.mRows;
        if (handle == mStartHandle) {
            mSelX1 = terminalView.getCursorX(x);
            mSelY1 = terminalView.getCursorY(y);
            if (mSelX1 < 0) {
                mSelX1 = 0;
            }

            if (mSelY1 < -scrollRows) {
                mSelY1 = -scrollRows;

            } else if (mSelY1 > terminalView.mEmulator.mRows - 1) {
                mSelY1 = terminalView.mEmulator.mRows - 1;

            }

            if (mSelY1 > mSelY2) {
                mSelY1 = mSelY2;
            }
            if (mSelY1 == mSelY2 && mSelX1 > mSelX2) {
                mSelX1 = mSelX2;
            }

            if (!terminalView.mEmulator.isAlternateBufferActive()) {
                int topRow = terminalView.getTopRow();

                if (mSelY1 <= topRow) {
                    topRow--;
                    if (topRow < -scrollRows) {
                        topRow = -scrollRows;
                    }
                } else if (mSelY1 >= topRow + terminalView.mEmulator.mRows) {
                    topRow++;
                    if (topRow > 0) {
                        topRow = 0;
                    }
                }

                terminalView.setTopRow(topRow);
            }

            mSelX1 = getValidCurX(screen, mSelY1, mSelX1);

        } else {
            mSelX2 = terminalView.getCursorX(x);
            mSelY2 = terminalView.getCursorY(y);
            if (mSelX2 < 0) {
                mSelX2 = 0;
            }

            if (mSelY2 < -scrollRows) {
                mSelY2 = -scrollRows;
            } else if (mSelY2 > terminalView.mEmulator.mRows - 1) {
                mSelY2 = terminalView.mEmulator.mRows - 1;
            }

            if (mSelY1 > mSelY2) {
                mSelY2 = mSelY1;
            }
            if (mSelY1 == mSelY2 && mSelX1 > mSelX2) {
                mSelX2 = mSelX1;
            }

            if (!terminalView.mEmulator.isAlternateBufferActive()) {
                int topRow = terminalView.getTopRow();

                if (mSelY2 <= topRow) {
                    topRow--;
                    if (topRow < -scrollRows) {
                        topRow = -scrollRows;
                    }
                } else if (mSelY2 >= topRow + terminalView.mEmulator.mRows) {
                    topRow++;
                    if (topRow > 0) {
                        topRow = 0;
                    }
                }

                terminalView.setTopRow(topRow);
            }

            mSelX2 = getValidEndX(screen, mSelY2, mSelX2);
        }

        terminalView.invalidate();
    }

    private int getValidCurX(TerminalBuffer screen, int cy, int cx) {
        // A start drag into the trailing half of a wide glyph snaps to its right edge.
        if (cx <= 0 || cx >= terminalView.mEmulator.mColumns) return cx;
        TerminalRow line = screen.getRowIfAllocated(screen.externalToInternalRow(cy));
        return line != null && line.findStartOfColumn(cx) == line.findStartOfColumn(cx - 1) ? cx + 1 : cx;
    }

    private int getValidEndX(TerminalBuffer screen, int cy, int cx) {
        // mSelX2 is inclusive: the trailing half of a wide glyph is already its right edge,
        // so never push past it into the following column.
        if (cx < 0 || cx >= terminalView.mEmulator.mColumns) return cx;
        return cx;
    }

    public void decrementYTextSelectionCursors(int decrement) {
        mSelY1 -= decrement;
        mSelY2 -= decrement;
    }

    public boolean onTouchEvent(MotionEvent event) {
        return false;
    }

    public void onTouchModeChanged(boolean isInTouchMode) {
        if (!isInTouchMode) {
            terminalView.stopTextSelectionMode();
        }
    }

    @Override
    public void onDetached() {
        finish();
    }

    @Override
    public boolean isActive() {
        return mSelectionState != SelectionState.HIDDEN;
    }

    public void getSelectors(int[] sel) {
        if (sel == null || sel.length != 4) {
            return;
        }

        sel[0] = mSelY1;
        sel[1] = mSelY2;
        sel[2] = mSelX1;
        sel[3] = mSelX2;
    }

    /** Get the currently selected text. */
    public String getSelectedText() {
        return terminalView.mEmulator.getSelectedText(mSelX1, mSelY1, mSelX2, mSelY2);
    }

    /** Get the selected text stored before "MORE" button was pressed on the context menu. */
    @Nullable
    public String getStoredSelectedText() {
        return mStoredSelectedText;
    }

    /** Unset the selected text stored before "MORE" button was pressed on the context menu. */
    public void unsetStoredSelectedText() {
        mStoredSelectedText = null;
    }

    public ActionMode getActionMode() {
        return mActionMode;
    }

    /**
     * @return true if this controller is currently used to move the start selection.
     */
    public boolean isSelectionStartDragged() {
        return mStartHandle.isDragging();
    }

    /**
     * @return true if this controller is currently used to move the end selection.
     */
    public boolean isSelectionEndDragged() {
        return mEndHandle.isDragging();
    }

}
