package com.termux.app.terminal;

import android.content.Context;
import android.util.AttributeSet;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.graphics.Insets;
import androidx.core.view.WindowInsetsCompat;

import com.termux.app.TermuxActivity;
import com.termux.R;
import com.termux.app.terminal.io.TerminalToolbarViewPager;

/** Sizes the terminal and controls within the system bars, display cutout and keyboard insets. */
public class TermuxActivityRootView extends LinearLayout {

    private TermuxActivity mActivity;
    private View toolbarContainer;
    private TerminalToolbarViewPager pager;
    private View dock;
    private TerminalPaneLayout panes;
    private boolean workbenchViewsCached;

    /** Leave room for the 48dp header and about 12 readable terminal lines. */
    private static final float MIN_TERMINAL_AND_HEADER_DP = 48f + 192f;

    public TermuxActivityRootView(Context context) {
        super(context);
    }

    public TermuxActivityRootView(Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
    }

    public TermuxActivityRootView(Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    public void setActivity(TermuxActivity activity) {
        mActivity = activity;
    }

    @Override
    protected void onFinishInflate() {
        super.onFinishInflate();
        cacheWorkbenchViews();
    }

    private void cacheWorkbenchViews() {
        toolbarContainer = findViewById(R.id.terminal_toolbar_container);
        pager = findViewById(R.id.terminal_toolbar_view_pager);
        dock = findViewById(R.id.terminal_toolbar_stacked_text_input_row);
        panes = findViewById(R.id.terminal_panes);
        workbenchViewsCached = true;
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        if (!workbenchViewsCached && getChildCount() > 0) cacheWorkbenchViews();
        boolean preparePanes = panes != null && panes.isPaired()
            && MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED
            && MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.UNSPECIFIED;
        if (getChildCount() > 0 && MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.UNSPECIFIED) {
            LayoutParams content = (LayoutParams) getChildAt(0).getLayoutParams();
            float density = getResources().getDisplayMetrics().density;
            int width = Math.max(0, MeasureSpec.getSize(widthMeasureSpec) - getPaddingLeft() - getPaddingRight()
                - content.leftMargin - content.rightMargin);
            int height = Math.max(0, MeasureSpec.getSize(heightMeasureSpec) - getPaddingTop() - getPaddingBottom()
                - content.topMargin - content.bottomMargin);
            if (toolbarContainer != null && toolbarContainer.getVisibility() == VISIBLE) {
                ViewGroup.MarginLayoutParams toolbar = (ViewGroup.MarginLayoutParams) toolbarContainer.getLayoutParams();
                // Match RelativeLayout's specs for its bottom-aligned, wrap-content toolbar.
                int toolbarWidthSpec = MeasureSpec.makeMeasureSpec(Math.max(0, width - toolbar.leftMargin - toolbar.rightMargin), MeasureSpec.EXACTLY);
                int toolbarHeight = Math.max(0, height - toolbar.topMargin - toolbar.bottomMargin);
                int toolbarHeightSpec = MeasureSpec.makeMeasureSpec(toolbarHeight, MeasureSpec.AT_MOST);
                if (pager != null) {
                    int contentHeight = toolbarHeight;
                    if (dock != null && dock.getVisibility() == VISIBLE) {
                        // The dock is the toolbar's first child; it receives these same specs below.
                        LayoutParams params = (LayoutParams) dock.getLayoutParams();
                        dock.measure(
                            getChildMeasureSpec(toolbarWidthSpec, toolbarContainer.getPaddingLeft()
                                + toolbarContainer.getPaddingRight() + params.leftMargin + params.rightMargin, params.width),
                            getChildMeasureSpec(toolbarHeightSpec, toolbarContainer.getPaddingTop()
                                + toolbarContainer.getPaddingBottom() + params.topMargin + params.bottomMargin, params.height));
                        contentHeight -= dock.getMeasuredHeight();
                    }
                    int remaining = contentHeight - pager.getExpandedHeight();
                    pager.setCompactHeight(remaining < MIN_TERMINAL_AND_HEADER_DP * density ||
                        (panes != null && remaining < panes.preferredSplitHeight(width)));
                }
                if (preparePanes) {
                    // Non-adaptive controls may stay expanded even if compaction was requested.
                    toolbarContainer.measure(toolbarWidthSpec, toolbarHeightSpec);
                    height = Math.max(0, toolbarHeight - toolbarContainer.getMeasuredHeight());
                }
            }
            if (preparePanes) panes.prepareForMeasure(width, height);
        }
        try {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        } finally {
            if (preparePanes) panes.finishPreparedMeasure();
        }
    }

    public static class WindowInsetsListener implements androidx.core.view.OnApplyWindowInsetsListener {
        @NonNull
        @Override
        public WindowInsetsCompat onApplyWindowInsets(@NonNull View v, @NonNull WindowInsetsCompat insets) {
            TermuxActivityRootView root = (TermuxActivityRootView) v;
            Insets navBars = insets.getInsets(WindowInsetsCompat.Type.navigationBars());
            Insets barsAndCutout = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            Insets ime = insets.getInsets(WindowInsetsCompat.Type.ime());

            int left = Math.max(barsAndCutout.left, ime.left);
            int top = Math.max(barsAndCutout.top, ime.top);
            int right = Math.max(barsAndCutout.right, ime.right);
            int bottom = Math.max(barsAndCutout.bottom, ime.bottom);
            if (v.getPaddingLeft() != left || v.getPaddingTop() != top
                || v.getPaddingRight() != right || v.getPaddingBottom() != bottom) {
                v.setPadding(left, top, right, bottom);
            }

            TermuxActivity activity = root.mActivity;
            if (activity != null) {
                activity.setNavBarHeight(navBars.bottom);
                if (activity.getTermuxTerminalViewClient() != null) {
                    activity.getTermuxTerminalViewClient()
                        .onSoftKeyboardVisibilityChanged(insets.isVisible(WindowInsetsCompat.Type.ime()));
                }
            }
            return WindowInsetsCompat.CONSUMED;
        }
    }

}
