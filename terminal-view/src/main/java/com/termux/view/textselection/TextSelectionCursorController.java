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
import com.termux.terminal.TerminalRendererState;
import com.termux.terminal.TerminalRow;
import com.termux.view.R;
import com.termux.view.TerminalView;

public final class TextSelectionCursorController implements CursorController {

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
        if (!terminalView.isAttachedToWindow() || terminalView.getWindowToken() == null || terminalView.mEmulator == null) {
            return;
        }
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
        if (!isActive() || terminalView.mEmulator == null) return;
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
        boolean pendingOrientation = mStartHandle.hasPendingOrientationCheck() || mEndHandle.hasPendingOrientationCheck();
        if (!force && !pendingOrientation && dragging == mWasDragging && mLastPositions.left == x1 && mLastPositions.right == x2 &&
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
        TerminalRendererState state = terminalView.mEmulator.getRendererState();
        TerminalBuffer screen = state.getScreen();
        int last = state.getColumns() - 1;
        mSelX1 = mSelX2 = Math.max(0, Math.min(last, columnAndRow[0]));
        mSelY1 = mSelY2 = Math.max(-screen.getActiveTranscriptRows(), Math.min(state.getRows() - 1, columnAndRow[1]));
        TerminalRow line = screen.getRowIfAllocated(screen.externalToInternalRow(mSelY1));
        if (line == null || line.isSpace(mSelX1)) return;

        // Match single-cell selection: a wrapped right margin preserves trailing spaces.
        // The row index makes each neighbor lookup O(1), including wide/combining cells.
        boolean wrapped = screen.getLineWrap(mSelY1);
        while (mSelX1 > 0 && !line.isSpace(mSelX1 - 1)) mSelX1--;
        while (mSelX2 < last && ((wrapped && mSelX2 + 1 == last) || !line.isSpace(mSelX2 + 1))) mSelX2++;
    }

    public void setActionModeCallBacks() {
        mActionMode = terminalView.startActionMode(new ActionMode.Callback2() {
            @Override
            public boolean onCreateActionMode(ActionMode mode, Menu menu) {
                int show = MenuItem.SHOW_AS_ACTION_IF_ROOM | MenuItem.SHOW_AS_ACTION_WITH_TEXT;

                ClipboardManager clipboard = (ClipboardManager) terminalView.getContext().getSystemService(Context.CLIPBOARD_SERVICE);
                menu.add(Menu.NONE, ACTION_COPY, Menu.NONE, R.string.copy_text).setShowAsAction(show);
                menu.add(Menu.NONE, ACTION_PASTE, Menu.NONE, R.string.paste_text)
                    .setEnabled(clipboard != null && (terminalView.mClient.hasPendingCopy() || clipboard.hasPrimaryClip()))
                    .setShowAsAction(show);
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
                        performSelectionAction(TerminalSelectionSnapshot.Action.COPY);
                        break;
                    case ACTION_PASTE:
                        terminalView.stopTextSelectionMode();
                        terminalView.mTermSession.onPasteTextFromClipboard();
                        break;
                    case ACTION_MORE:
                        performSelectionAction(TerminalSelectionSnapshot.Action.MORE);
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
                if (!isActive() || terminalView.mEmulator == null || terminalView.mRenderer == null) {
                    outRect.setEmpty();
                    return;
                }

                int viewWidth = terminalView.getWidth();
                int viewHeight = terminalView.getHeight();
                int x1;
                int x2;
                if (mSelY1 == mSelY2) {
                    int leftCol = Math.min(mSelX1, mSelX2);
                    int rightCol = Math.max(mSelX1, mSelX2);
                    float fontWidth = terminalView.mRenderer.getFontWidth();
                    x1 = Math.max(0, Math.min(viewWidth, Math.round(leftCol * fontWidth)));
                    x2 = Math.max(x1, Math.min(viewWidth, Math.round((rightCol + 1) * fontWidth)));
                } else {
                    x1 = 0;
                    x2 = viewWidth;
                }

                int top = Math.max(0, Math.min(viewHeight, terminalView.getPointY(mSelY1)));
                int bottom = Math.max(top, Math.min(viewHeight, terminalView.getPointY(mSelY2 + 1) + mHandleHeight));

                outRect.set(x1, top, x2, bottom);
            }
        }, ActionMode.TYPE_FLOATING);
    }

    @Override
    public void updatePosition(TextSelectionHandleView handle, int x, int y) {
        if (!isActive() || terminalView.mEmulator == null) return;
        TerminalRendererState state = terminalView.mEmulator.getRendererState();
        TerminalBuffer screen = state.getScreen();
        int oldest = -screen.getActiveTranscriptRows();
        int maxRow = state.getRows() - 1;
        if (mSelY1 < oldest || mSelY2 < oldest || mSelY1 > maxRow || mSelY2 > maxRow || mSelY1 > mSelY2) {
            terminalView.stopTextSelectionMode();
            return;
        }
        int last = state.getColumns() - 1;
        int column = Math.max(0, Math.min(last, terminalView.getCursorX(x)));
        int rawRow = terminalView.getCursorY(y);
        int row = Math.max(oldest, Math.min(maxRow, rawRow));
        if (handle == mStartHandle) {
            row = mSelY1 = Math.max(oldest, Math.min(row, mSelY2));
            int maxCol = row == mSelY2 ? Math.min(mSelX2, last) : last;
            column = Math.min(column, maxCol);
            // Snap off the trailing half of a wide glyph: forward when room permits, else back to its lead.
            TerminalRow line = screen.getRowIfAllocated(screen.externalToInternalRow(row));
            if (line != null && column > 0 &&
                line.findStartOfColumn(column) == line.findStartOfColumn(column - 1)) {
                column = column < maxCol ? column + 1 : column - 1;
            }
            mSelX1 = column;
        } else {
            row = mSelY2 = Math.min(maxRow, Math.max(row, mSelY1));
            int minCol = row == mSelY1 ? Math.max(0, Math.min(mSelX1, last)) : 0;
            column = Math.max(column, minCol);
            // The end column is inclusive, so snap a wide glyph's lead half to its trailing cell.
            TerminalRow line = screen.getRowIfAllocated(screen.externalToInternalRow(row));
            if (line != null && column < last &&
                line.findStartOfColumn(column + 1) == line.findStartOfColumn(column)) {
                column++;
            }
            mSelX2 = column;
        }
        if (oldest < 0) {
            int top = terminalView.getPresentedTopRow();
            if (y < 0) terminalView.setTopRow(Math.max(oldest, top - 1));
            else if (rawRow >= top + state.getRows()) terminalView.setTopRow(Math.min(0, top + 1));
        }
        terminalView.invalidate();
    }

    public void decrementYTextSelectionCursors(int decrement) {
        if (!isActive()) return;
        mSelY1 -= decrement;
        mSelY2 -= decrement;
        if (terminalView.mEmulator != null) {
            int oldest = -terminalView.mEmulator.getRendererState().getScreen().getActiveTranscriptRows();
            if (mSelY1 < oldest || mSelY2 < oldest) {
                terminalView.stopTextSelectionMode();
            }
        }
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

    private void performSelectionAction(TerminalSelectionSnapshot.Action action) {
        TerminalSelectionSnapshot snapshot = new TerminalSelectionSnapshot(action, terminalView.mTermSession,
            terminalView.mEmulator.getRendererState(), terminalView.mEmulator.getScreen(),
            terminalView.getPresentedTopRow(), terminalView.mEmulator.isMouseTrackingActive(),
            mSelX1, mSelY1, mSelX2, mSelY2);
        terminalView.stopTextSelectionMode();
        if (!terminalView.mClient.onSelectionAction(terminalView, snapshot)) {
            terminalView.completeSelectionAction(snapshot, snapshot.rawFallbackText);
        }
    }

    public void setStoredSelectedText(String text) {
        mStoredSelectedText = text;
    }

    /** Get the currently selected text. */
    public String getSelectedText() {
        return TerminalSelectionSnapshot.extractSelectedText(
            terminalView.mEmulator.getRendererState().getScreen(),
            terminalView.mEmulator.getScreen(),
            mSelX1, mSelY1, mSelX2, mSelY2);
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
