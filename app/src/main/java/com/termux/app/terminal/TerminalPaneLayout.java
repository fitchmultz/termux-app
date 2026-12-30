package com.termux.app.terminal;

import android.content.Context;
import android.app.AlertDialog;
import android.graphics.Color;
import android.content.res.ColorStateList;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.Menu;
import android.view.MotionEvent;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ImageButton;
import android.widget.PopupMenu;
import android.widget.SeekBar;
import android.widget.TextView;

import androidx.core.content.ContextCompat;

import com.termux.R;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;
import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;

import java.util.function.Consumer;
import java.util.function.Function;

/** Two independent terminal views. Hiding a pane never ends or reattaches its session. */
public final class TerminalPaneLayout extends LinearLayout {
    /** Each split pane needs its 48dp header plus at least 96dp (~4-5 rows) of terminal space. */
    private static final int PANE_HEADER_DP = 48;
    private static final int MIN_PANE_TERMINAL_DP = 96;
    private static final int BORDER_DP = 2;
    private static final int DIVIDER_DP = 16;
    private static final int TITLE_SP = 13;

    private final TerminalView[] terminals = new TerminalView[2];
    private final LinearLayout[] panes = new LinearLayout[2];
    private final TextView[] titles = new TextView[2];
    private final View[] headers = new View[2];
    private View singlePaneHeader;
    private TextView singlePaneTitle;
    private View singlePaneRestore;
    private final ImageButton[] zoom = new ImageButton[2];
    private final float[] fontSizesSp = new float[2];
    private final View divider;
    private Consumer<TerminalView> onActiveChanged;
    private Runnable onPaneVisibilityChanged;
    private int active;
    /**
     * What the user asked the layout to show. {@link #DUAL_COMPACT_FORCED} keeps both panes on a
     * narrow screen, which is the explicit override the resize path clears.
     */
    private enum SplitMode { SINGLE, DUAL, DUAL_COMPACT_FORCED }
    private SplitMode mode = SplitMode.SINGLE;
    private boolean maximized, reversed, autoVertical;
    private int splitHeight = Integer.MAX_VALUE;
    private boolean rootPreparedMeasure;
    /** Measured width class; {@link #UNMEASURED} only until the first measure pass. */
    private enum WidthClass { UNMEASURED, COMPACT, WIDE }
    private WidthClass widthClass = WidthClass.UNMEASURED;
    private float fraction = 0.5f;
    private final int[] dragOrigin = new int[2];
    private boolean dragPosted;
    private float dragFraction;
    private final Runnable applyDrag = () -> {
        dragPosted = false;
        setFraction(dragFraction);
    };
    private PopupMenu optionsMenu;
    private AlertDialog resizeDialog;
    private int styledActive = -1;
    private boolean styledBoth, styledPaired;
    private final String[] displayedNames = new String[2];

    public TerminalPaneLayout(Context context, AttributeSet attrs) {
        super(context, attrs);
        setOrientation(HORIZONTAL);
        for (int i = 0; i < 2; i++) {
            final int index = i;
            LinearLayout pane = panes[i] = new LinearLayout(context);
            pane.setOrientation(VERTICAL);
            TextView title = titles[i] = new TextView(context);
            title.setGravity(Gravity.CENTER_VERTICAL);
            title.setSingleLine(true);
            title.setEllipsize(TextUtils.TruncateAt.END);
            title.setOnClickListener(v -> activate(index, true));
            title.setFocusable(true);
            LinearLayout header = new LinearLayout(context);
            headers[i] = header;
            header.addView(title, new LayoutParams(0, LayoutParams.MATCH_PARENT, 1));
            ImageButton maximize = zoom[i] = new ImageButton(context);
            maximize.setImageResource(R.drawable.ic_fold_maximize);
            maximize.setBackgroundColor(Color.TRANSPARENT);
            maximize.setOnClickListener(v -> { activate(index, true); toggleMaximize(); });
            header.addView(maximize);
            pane.addView(header);
            TerminalView terminal = terminals[i] = new TerminalView(context, null);
            terminal.setId(i == 0 ? R.id.terminal_view : R.id.terminal_view_secondary);
            terminal.setFocusableInTouchMode(true);
            terminal.setDefaultFocusHighlightEnabled(false);
            terminal.setSaveEnabled(false);
            terminal.setBackgroundColor(Color.BLACK);
            terminal.setOnTouchListener((v, event) -> {
                if (event.getActionMasked() == MotionEvent.ACTION_DOWN) activate(index, true);
                return false;
            });
            pane.addView(terminal, new LayoutParams(LayoutParams.MATCH_PARENT, 0, 1));
        }
        divider = new View(context);
        divider.setBackgroundColor(ContextCompat.getColor(context, R.color.fold_chrome_divider));
        divider.setContentDescription(context.getString(R.string.split_divider_description));
        divider.setOnTouchListener((v, event) -> {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) getParent().requestDisallowInterceptTouchEvent(true);
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP) {
                getLocationOnScreen(dragOrigin);
                boolean horizontal = getOrientation() == HORIZONTAL;
                float extent = horizontal ? getWidth() : getHeight();
                float position = horizontal ? event.getRawX() - dragOrigin[0] : event.getRawY() - dragOrigin[1];
                if (extent > 0) {
                    dragFraction = position / extent;
                    if (!dragPosted && action != MotionEvent.ACTION_UP) postOnAnimation(applyDrag);
                    dragPosted = true;
                }
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                if (dragPosted) {
                    removeCallbacks(applyDrag);
                    applyDrag.run();
                }
                if (action == MotionEvent.ACTION_UP) v.performClick();
            }
            return true;
        });
        addView(panes[0]);
        addView(divider);
        addView(panes[1]);
        updateHeaderDimensions();
        updateLayout();
    }

    public TerminalView[] getTerminals() { return terminals.clone(); }
    public TerminalView getActiveTerminal() { return terminals[active]; }
    public boolean isPaired() { return mode != SplitMode.SINGLE; }
    public boolean isShowingBoth() { return isPaired() && panes[0].getVisibility() == VISIBLE && panes[1].getVisibility() == VISIBLE; }
    public float getFraction() { return fraction; }
    public void setOnActiveChanged(Consumer<TerminalView> listener) { onActiveChanged = listener; }
    public void setOnPaneVisibilityChanged(Runnable listener) { onPaneVisibilityChanged = listener; }

    public void activate(TerminalView terminal) { activate(terminal == terminals[0] ? 0 : 1, false); }

    public void focusPairedPane() {
        if (isPaired()) activate(1 - active, true);
    }

    private void activate(int index, boolean focus) {
        if (index == active) {
            if (focus && !terminals[active].hasFocus()) terminals[active].requestFocus();
            return;
        }
        boolean moveFocus = focus || terminals[active].hasFocus();
        terminals[active].cancelPendingInputGesture();
        terminals[active].stopTextSelectionMode();
        active = index;
        updateLayout();
        if (onActiveChanged != null) onActiveChanged.accept(terminals[active]);
        if (moveFocus) terminals[active].requestFocus();
    }

    public boolean showSession(TerminalSession session) {
        if (session == null) return false;
        for (int i = 0; i < 2; i++) {
            if (terminals[i].getCurrentSession() == session) {
                activate(i, false);
                return false;
            }
        }
        boolean changed = terminals[active].attachSession(session);
        updateLayout();
        if (onActiveChanged != null) onActiveChanged.accept(terminals[active]);
        return changed;
    }

    public void openBeside(TerminalSession session) {
        if (session == null || session == getActiveTerminal().getCurrentSession()) return;
        if (getActiveTerminal().getCurrentSession() == null) { showSession(session); return; }
        int other = 1 - active;
        terminals[other].attachSession(session);
        int width = getWidth();
        boolean narrow = widthClass == WidthClass.COMPACT ||
            (widthClass == WidthClass.UNMEASURED && width != 0 && isCompactWidth(width));
        mode = narrow ? SplitMode.DUAL_COMPACT_FORCED : SplitMode.DUAL;
        maximized = false;
        if (narrow) {
            autoVertical = true;
            setOrientation(VERTICAL);
        } else {
            autoVertical = false;
        }
        activate(other, true);
    }

    public void removeSession(TerminalSession session) {
        cancelPendingDrag();
        if (session == null) return;
        for (int i = 0; i < 2; i++) {
            if (terminals[i].getCurrentSession() != session) continue;
            terminals[i].stopTextSelectionMode();
            terminals[i].attachSession(null);
            mode = SplitMode.SINGLE;
            maximized = false;
            autoVertical = false;
            if (i == active && terminals[1 - i].getCurrentSession() != null) {
                activate(1 - i, true);
                return;
            }
        }
        updateLayout();
    }

    public void singlePane() {
        cancelPendingDrag();
        terminals[1 - active].stopTextSelectionMode();
        terminals[1 - active].attachSession(null);
        mode = SplitMode.SINGLE;
        maximized = false;
        autoVertical = false;
        updateLayout();
    }

    public void toggleMaximize() {
        cancelPendingDrag();
        if (isShowingBoth()) maximized = true;
        else {
            maximized = false;
            if (isPaired() && widthClass == WidthClass.COMPACT) mode = SplitMode.DUAL_COMPACT_FORCED;
        }
        updateLayout();
    }

    public void setSplitOrientation(int orientation) {
        cancelPendingDrag();
        autoVertical = false;
        setOrientation(orientation);
        updateLayout();
    }

    public void swap() {
        cancelPendingDrag();
        reorderPanes(!reversed);
        updateLayout();
    }

    private void reorderPanes(boolean reverse) {
        if (reverse == reversed) return;
        reversed = reverse;
        // Move just the two pane containers without detaching either terminal from the window.
        View first = getChildAt(0);
        View last = getChildAt(2);
        detachViewFromParent(last);
        attachViewToParent(last, 0, last.getLayoutParams());
        detachViewFromParent(first);
        attachViewToParent(first, 2, first.getLayoutParams());
        requestLayout();
        invalidate();
    }

    public void showOptions(View anchor, Runnable newSplit) {
        dismissOptions();
        PopupMenu menu = new PopupMenu(getContext(), anchor, Gravity.END);
        optionsMenu = menu;
        menu.setOnDismissListener(dismissed -> {
            if (optionsMenu == dismissed) optionsMenu = null;
        });
        menu.getMenu().add(Menu.NONE, 1, Menu.NONE, R.string.split_new);
        if (isPaired()) {
            menu.getMenu().add(Menu.NONE, 2, Menu.NONE, R.string.split_horizontal);
            menu.getMenu().add(Menu.NONE, 3, Menu.NONE, R.string.split_vertical);
            menu.getMenu().add(Menu.NONE, 4, Menu.NONE, isShowingBoth() ? R.string.split_maximize : R.string.split_restore);
            menu.getMenu().add(Menu.NONE, 5, Menu.NONE, R.string.split_swap);
            menu.getMenu().add(Menu.NONE, 6, Menu.NONE, R.string.split_resize);
            menu.getMenu().add(Menu.NONE, 7, Menu.NONE, R.string.split_single);
        }
        menu.setOnMenuItemClickListener(item -> {
            switch (item.getItemId()) {
                case 1: newSplit.run(); break;
                case 2: setSplitOrientation(HORIZONTAL); break;
                case 3: setSplitOrientation(VERTICAL); break;
                case 4: toggleMaximize(); break;
                case 5: swap(); break;
                case 6:
                    if (resizeDialog != null) resizeDialog.dismiss();
                    SeekBar slider = new SeekBar(getContext());
                    slider.setContentDescription(getContext().getString(R.string.split_resize));
                    slider.setMax(50);
                    slider.setProgress(Math.round(fraction * 100) - 25);
                    slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                        public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                            if (fromUser && isShowingBoth()) setFraction((progress + 25) / 100f);
                        }
                        public void onStartTrackingTouch(SeekBar bar) {}
                        public void onStopTrackingTouch(SeekBar bar) {}
                    });
                    resizeDialog = new AlertDialog.Builder(getContext()).setTitle(R.string.split_resize)
                        .setView(slider).setPositiveButton(android.R.string.ok, null).create();
                    resizeDialog.setOnDismissListener(dismissed -> {
                        if (resizeDialog == dismissed) resizeDialog = null;
                    });
                    resizeDialog.show();
                    break;
                case 7: singlePane(); break;
                default: return false;
            }
            return true;
        });
        menu.show();
    }

    private void dismissOptions() {
        if (optionsMenu != null) optionsMenu.dismiss();
        if (resizeDialog != null) resizeDialog.dismiss();
        optionsMenu = null;
        resizeDialog = null;
    }

    @Override
    protected void onDetachedFromWindow() {
        cancelPendingDrag();
        dismissOptions();
        super.onDetachedFromWindow();
    }

    private void cancelPendingDrag() {
        if (dragPosted) {
            removeCallbacks(applyDrag);
            dragPosted = false;
        }
    }

    private static float clampFraction(float value) {
        return Math.max(0.25f, Math.min(0.75f, Float.isNaN(value) ? 0.5f : value));
    }

    public void setFraction(float value) {
        cancelPendingDrag();
        float clamped = clampFraction(value);
        if (Math.abs(fraction - clamped) < 0.0001f) return;
        fraction = clamped;
        updateLayout();
    }

    public void setFontSize(TerminalView terminal, int size) {
        int index = terminal == terminals[0] ? 0 : 1;
        fontSizesSp[index] = TermuxAppSharedPreferences.pxToSp(getResources().getDisplayMetrics(), size);
        terminal.setTextSize(size);
    }

    public int getFontSize(TerminalView terminal) {
        float sp = fontSizesSp[terminal == terminals[0] ? 0 : 1];
        return sp > 0f ? TermuxAppSharedPreferences.spToPx(getResources().getDisplayMetrics(), sp) : 0;
    }

    public void setFontSizeSp(TerminalView terminal, float sp) {
        int index = terminal == terminals[0] ? 0 : 1;
        android.util.DisplayMetrics metrics = getResources().getDisplayMetrics();
        float clamped = TermuxAppSharedPreferences.clampFontSizeSp(metrics, sp);
        fontSizesSp[index] = clamped;
        terminal.setTextSize(TermuxAppSharedPreferences.spToPx(metrics, clamped));
    }

    public float getFontSizeSp(TerminalView terminal) {
        return fontSizesSp[terminal == terminals[0] ? 0 : 1];
    }

    public void refreshForConfiguration() {
        styledActive = -1;
        updateHeaderDimensions();
        for (int i = 0; i < 2; i++) {
            if (fontSizesSp[i] > 0f) {
                terminals[i].setTextSize(TermuxAppSharedPreferences.spToPx(getResources().getDisplayMetrics(), fontSizesSp[i]));
            }
        }
        updateLayout();
    }

    private void updateHeaderDimensions() {
        int size = dp(PANE_HEADER_DP);
        int titlePadding = dp(10);
        float titleSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, TITLE_SP,
            getResources().getDisplayMetrics());
        for (int i = 0; i < headers.length; i++) {
            setGeometry(headers[i], LayoutParams.MATCH_PARENT, size, 0, false);
            setGeometry(zoom[i], size, LayoutParams.MATCH_PARENT, 0, false);
            if (titles[i].getTextSize() != titleSize) titles[i].setTextSize(TITLE_SP);
            if (titles[i].getPaddingLeft() != titlePadding)
                titles[i].setPadding(titlePadding, 0, titlePadding, 0);
        }
    }

    public void setSinglePaneTitle(TextView title) {
        singlePaneTitle = title;
        styledActive = -1;
        refreshTitles();
    }

    public void setSinglePaneChrome(View headerBar, TextView title, View restoreButton) {
        singlePaneHeader = headerBar;
        singlePaneTitle = title;
        title.setOnClickListener(v -> focusPairedPane());
        styledActive = -1;
        singlePaneRestore = restoreButton;
        refreshTitles();
    }

    public void refreshTitles() {
        Context context = getContext();
        boolean showingBoth = isShowingBoth();
        boolean styleChanged = styledActive != active || styledBoth != showingBoth || styledPaired != isPaired();
        for (int i = 0; i < 2; i++) {
            TerminalSession session = terminals[i].getCurrentSession();
            String name = session == null ? context.getString(R.string.split_empty) : session.mSessionName;
            if (TextUtils.isEmpty(name) && session != null) name = session.getTitle();
            if (TextUtils.isEmpty(name)) name = context.getString(R.string.split_session);
            if (!styleChanged && name.equals(displayedNames[i])) continue;
            displayedNames[i] = name;
            titles[i].setText((i == active ? "● " : "○ ") + (i == 0 ? "A · " : "B · ") + name);
            titles[i].setContentDescription(context.getString(i == active ? R.string.split_active_pane : R.string.split_focus_pane, name));
            if (singlePaneTitle != null && i == active) {
                singlePaneTitle.setText(showingBoth ? context.getString(R.string.application_name) : name);
                singlePaneTitle.setClickable(isPaired() && !showingBoth);
                singlePaneTitle.setContentDescription(isPaired() && !showingBoth
                    ? name + ", " + context.getString(R.string.split_focus_paired)
                    : titles[i].getContentDescription());
            }
        }
        if (!styleChanged) return;
        styledActive = active;
        styledBoth = showingBoth;
        styledPaired = isPaired();
        int accent = ContextCompat.getColor(context, R.color.fold_chrome_accent);
        int onAccent = ContextCompat.getColor(context, R.color.fold_chrome_on_accent);
        int inactiveSurface = ContextCompat.getColor(context, R.color.fold_chrome_surface_elevated);
        int onSurface = ContextCompat.getColor(context, R.color.fold_chrome_on_surface);
        for (int i = 0; i < 2; i++) {
            boolean isActiveHeader = i == active;
            headers[i].setBackgroundColor(isActiveHeader ? accent : inactiveSurface);
            int headerForeground = isActiveHeader ? onAccent : onSurface;
            titles[i].setTextColor(headerForeground);
            zoom[i].setImageResource(showingBoth ? R.drawable.ic_fold_maximize : R.drawable.ic_fold_unmaximize);
            zoom[i].setImageTintList(ColorStateList.valueOf(headerForeground));
            headers[i].setVisibility(singlePaneTitle == null || showingBoth ? VISIBLE : GONE);
            zoom[i].setVisibility(isPaired() ? VISIBLE : GONE);
            zoom[i].setContentDescription(context.getString(showingBoth ? R.string.split_maximize : R.string.split_restore));
            int border = showingBoth ? dp(BORDER_DP) : 0;
            panes[i].setPadding(border, border, border, border);
            panes[i].setBackgroundColor(showingBoth && isActiveHeader ? accent : Color.TRANSPARENT);
        }
        if (singlePaneHeader != null) {
            singlePaneHeader.setVisibility(showingBoth ? GONE : VISIBLE);
        }
        if (singlePaneRestore != null) {
            singlePaneRestore.setVisibility(isPaired() && !showingBoth ? VISIBLE : GONE);
        }
    }

    private int minimumPaneHeight() {
        return dp(PANE_HEADER_DP) + 2 * dp(BORDER_DP) + dp(MIN_PANE_TERMINAL_DP);
    }

    /** Space needed to avoid moving the requested divider when the toolbar can compact instead. */
    int preferredSplitHeight(int width) {
        boolean compact = isCompactWidth(width);
        if (!isPaired() || maximized ||
            (compact && (mode != SplitMode.DUAL_COMPACT_FORCED || widthClass == WidthClass.WIDE))) return 0;
        if (getOrientation() == HORIZONTAL || (autoVertical && !compact)) return minimumPaneHeight();
        return dp(DIVIDER_DP) + (int) Math.ceil(minimumPaneHeight() / Math.min(fraction, 1 - fraction));
    }

    private boolean isCompactWidth(int widthPx) { return widthPx < dp(600); }

    /** Resolve the sibling header from the final content bounds, before LinearLayout measures it. */
    void prepareForMeasure(int width, int availableHeight) {
        rootPreparedMeasure = true;
        resolveMeasureGeometry(width, availableHeight);
    }

    void finishPreparedMeasure() {
        rootPreparedMeasure = false;
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        // RelativeLayout can measure its terminal area speculatively with the toolbar still
        // unaccounted for. The root has already resolved that geometry for this entire pass.
        if (!rootPreparedMeasure) {
            int available = Integer.MAX_VALUE;
            if (MeasureSpec.getMode(heightSpec) != MeasureSpec.UNSPECIFIED) {
                available = MeasureSpec.getSize(heightSpec);
                if (singlePaneHeader != null && singlePaneHeader.getVisibility() == VISIBLE)
                    available += singlePaneHeader.getMeasuredHeight();
            }
            resolveMeasureGeometry(MeasureSpec.getSize(widthSpec), available);
        }
        super.onMeasure(widthSpec, heightSpec);
    }

    private void resolveMeasureGeometry(int width, int available) {
        WidthClass measured = isCompactWidth(width) ? WidthClass.COMPACT : WidthClass.WIDE;
        boolean layoutChanged = false;
        if (mode == SplitMode.DUAL_COMPACT_FORCED && (measured == WidthClass.WIDE || widthClass == WidthClass.WIDE)) {
            mode = SplitMode.DUAL;
            layoutChanged = true;
        }
        if (measured == WidthClass.WIDE && autoVertical) {
            autoVertical = false;
            setOrientation(HORIZONTAL);
            layoutChanged = true;
        }
        if (widthClass != measured) {
            widthClass = measured;
            layoutChanged = true;
        }
        if (available != splitHeight && isPaired()) layoutChanged = true;
        splitHeight = available;
        if (layoutChanged) {
            updateLayout(true);
            if (rootPreparedMeasure) forceLayout();
        }
    }

    private void updateLayout() {
        updateLayout(false);
    }

    private void updateLayout(boolean measuring) {
        if (divider == null) return;
        boolean compact = widthClass != WidthClass.WIDE;
        boolean horizontal = getOrientation() == HORIZONTAL;
        int minimum = minimumPaneHeight();
        int dividerSize = dp(DIVIDER_DP);
        boolean both = isPaired() && !maximized &&
            splitHeight >= (horizontal ? minimum : 2 * minimum + dividerSize) &&
            (!compact || mode == SplitMode.DUAL_COMPACT_FORCED);
        if (!both) cancelPendingDrag();
        divider.setVisibility(both ? VISIBLE : GONE);
        setGeometry(divider, horizontal ? dividerSize : LayoutParams.MATCH_PARENT,
            horizontal ? LayoutParams.MATCH_PARENT : dividerSize, 0, measuring);
        boolean visibilityChanged = false;
        for (int i = 0; i < 2; i++) {
            int visibility = both || i == active ? VISIBLE : GONE;
            if (panes[i].getVisibility() != visibility) {
                panes[i].setVisibility(visibility);
                visibilityChanged = true;
            }
            boolean first = i == (reversed ? 1 : 0);
            if (both && !horizontal && splitHeight != Integer.MAX_VALUE) {
                // Use pixels so LinearLayout's weight rounding cannot steal the last terminal row.
                int space = splitHeight - dividerSize;
                int top = Math.max(minimum, Math.min(space - minimum, Math.round(space * fraction)));
                setGeometry(panes[i], LayoutParams.MATCH_PARENT, first ? top : space - top, 0, measuring);
                continue;
            }
            float weight = both ? (first ? fraction : 1 - fraction) : 1;
            setGeometry(panes[i], horizontal ? 0 : LayoutParams.MATCH_PARENT,
                horizontal ? LayoutParams.MATCH_PARENT : 0, weight, measuring);
        }
        if (visibilityChanged && onPaneVisibilityChanged != null) onPaneVisibilityChanged.run();
        refreshTitles();
    }

    private static void setGeometry(View view, int width, int height, float weight, boolean measuring) {
        LayoutParams params = (LayoutParams) view.getLayoutParams();
        if (params.width == width && params.height == height && Math.abs(params.weight - weight) < 0.0001f) return;
        params.width = width;
        params.height = height;
        params.weight = weight;
        if (!measuring) view.requestLayout();
    }

    public Bundle saveState() {
        Bundle state = new Bundle();
        for (int i = 0; i < 2; i++) {
            TerminalSession session = terminals[i].getCurrentSession();
            if (session != null) state.putString("session" + i, session.mHandle);
            state.putFloat("fontSp" + i, fontSizesSp[i]);
        }
        state.putInt("active", active);
        state.putBoolean("paired", isPaired());
        state.putBoolean("maximized", maximized);
        state.putBoolean("reversed", reversed);
        state.putBoolean("autoVertical", autoVertical);
        state.putBoolean("allowCompact", mode == SplitMode.DUAL_COMPACT_FORCED);
        state.putInt("orientation", getOrientation());
        state.putFloat("fraction", fraction);
        return state;
    }

    public void restoreState(Bundle state, Function<String, TerminalSession> lookup) {
        restoreState(state, lookup, null);
    }

    public void restoreState(Bundle state, Function<String, TerminalSession> lookup, TerminalSession requested) {
        cancelPendingDrag();
        if (state == null) return;
        int index = state.getInt("active") == 1 ? 1 : 0;
        TerminalSession[] sessions = {lookup.apply(state.getString("session0")), lookup.apply(state.getString("session1"))};
        // Resolve a newer selection before attaching or notifying listeners about the stale pane.
        if (requested != null) {
            if (sessions[1 - index] == requested) index = 1 - index;
            else sessions[index] = requested;
        }
        if (sessions[1] == sessions[0]) sessions[1] = null;
        if (sessions[index] == null && sessions[1 - index] != null) index = 1 - index;
        boolean moveFocus = index != active && terminals[active].hasFocus();
        if (active != index) {
            terminals[active].cancelPendingInputGesture();
            terminals[active].stopTextSelectionMode();
        }
        for (int i = 0; i < 2; i++) {
            terminals[i].attachSession(sessions[i]);
            float sp = state.getFloat("fontSp" + i, 0f);
            if (sp > 0f) {
                setFontSizeSp(terminals[i], sp);
            }
        }
        boolean paired = state.getBoolean("paired") && sessions[0] != null && sessions[1] != null;
        mode = !paired ? SplitMode.SINGLE :
            state.getBoolean("allowCompact") ? SplitMode.DUAL_COMPACT_FORCED : SplitMode.DUAL;
        maximized = paired && state.getBoolean("maximized");
        autoVertical = paired && state.getBoolean("autoVertical");
        setOrientation(state.getInt("orientation") == VERTICAL ? VERTICAL : HORIZONTAL);
        fraction = clampFraction(state.getFloat("fraction", 0.5f));
        active = index;
        reorderPanes(state.getBoolean("reversed"));
        updateLayout();
        if (onActiveChanged != null) onActiveChanged.accept(terminals[active]);
        if (moveFocus) terminals[active].requestFocus();
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}
