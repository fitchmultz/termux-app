package com.termux.app.terminal;

import android.content.Context;
import android.util.AttributeSet;
import android.view.View;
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

    /**
     * Compact multi-row adaptive extra keys into a single scrollable row when usable height
     * (after status bar and IME padding) drops below 48dp header + 96dp two-row controls +
     * 192dp (~12 readable terminal lines) = 336dp. Keeping 2 rows above 336dp preserves all
     * thumb controls in Fold 8 cover portrait with the soft keyboard open (~400dp usable)
     * while compacting in cover landscape with the soft keyboard open.
     */
    private static final float COMPACT_TOOLBAR_HEIGHT_DP = 48f + (2f * 48f) + 192f;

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
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        if (MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.UNSPECIFIED) {
            float density = getResources().getDisplayMetrics().density;
            int contentHeight = Math.max(0, MeasureSpec.getSize(heightMeasureSpec) - getPaddingTop() - getPaddingBottom());
            TerminalToolbarViewPager pager = findViewById(R.id.terminal_toolbar_view_pager);
            if (pager != null) {
                LayoutParams content = (LayoutParams) getChildAt(0).getLayoutParams();
                int width = Math.max(0, MeasureSpec.getSize(widthMeasureSpec) - getPaddingLeft() - getPaddingRight()
                    - content.leftMargin - content.rightMargin);
                View dock = findViewById(R.id.terminal_toolbar_stacked_text_input_row);
                if (dock != null && dock.getVisibility() == VISIBLE) {
                    // Measure this frame's wrapped text and attachments, not the previous IME geometry.
                    dock.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(contentHeight, MeasureSpec.AT_MOST));
                    contentHeight -= dock.getMeasuredHeight();
                }
                TerminalPaneLayout panes = findViewById(R.id.terminal_panes);
                pager.setCompactHeight(contentHeight < COMPACT_TOOLBAR_HEIGHT_DP * density ||
                    (panes != null && contentHeight - pager.getExpandedHeight() < panes.preferredSplitHeight(width)));
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);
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
