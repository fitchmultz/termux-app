package com.termux.app.terminal;

import android.graphics.Insets;
import android.graphics.Rect;
import android.view.DisplayCutout;
import android.view.View;
import android.view.WindowInsets;
import android.widget.FrameLayout;

import androidx.core.view.ViewCompat;

import com.termux.app.TermuxActivity;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = EvidenceDockTest.TestApplication.class)
public class TermuxActivityRootViewTest {
    @Test
    @Config(sdk = 24)
    public void enteringMultiWindowClearsAppliedAndPendingKeyboardMargins() {
        TermuxActivity activity = Robolectric.buildActivity(TermuxActivity.class).get();
        TermuxActivityRootView root = new TermuxActivityRootView(activity);
        activity.setContentView(root);
        root.setActivity(activity);
        TestActivities.markStarted(activity);
        View bottom = new View(activity);
        root.addView(bottom);
        ReflectionHelpers.setField(activity, "mTermuxActivityBottomSpaceView", bottom);

        FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) root.getLayoutParams();
        params.setMargins(12, 24, 36, 120);
        root.setLayoutParams(params);
        root.marginBottom = 120;
        root.lastMarginBottom = 120;
        shadowOf(activity).setInMultiWindowMode(true);

        root.onGlobalLayout();
        root.measure(View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY));
        assertEquals(0, params.bottomMargin);
        assertNull(root.marginBottom);
        assertNull(root.lastMarginBottom);
        assertEquals(12, params.leftMargin);
        assertEquals(24, params.topMargin);
        assertEquals(36, params.rightMargin);

        // A resize can precede the next global-layout callback.
        root.marginBottom = 80;
        root.lastMarginBottom = 80;
        root.measure(View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY));
        assertEquals(0, params.bottomMargin);
        assertNull(root.lastMarginBottom);

        shadowOf(activity).setInMultiWindowMode(false);
        root.marginBottom = 80;
        root.measure(View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY));
        assertEquals("Fullscreen retains the keyboard-overlap workaround", 80, params.bottomMargin);
    }

    @Test
    public void api30PlusUnifiesSystemBarsFourSideCutoutsAndImeWithoutLegacyMargins() {
        TermuxActivity activity = Robolectric.buildActivity(TermuxActivity.class).get();
        TermuxActivityRootView root = new TermuxActivityRootView(activity);
        activity.setContentView(root);
        root.setActivity(activity);
        TestActivities.markStarted(activity);
        ViewCompat.setOnApplyWindowInsetsListener(root, new TermuxActivityRootView.WindowInsetsListener());

        DisplayCutout cutout = new DisplayCutout(
            Insets.of(48, 0, 12, 0),
            new Rect(0, 100, 48, 220),
            null,
            new Rect(1068, 100, 1080, 220),
            null);
        WindowInsets insets = new WindowInsets.Builder()
            .setInsets(WindowInsets.Type.statusBars(), Insets.of(0, 36, 0, 0))
            .setInsets(WindowInsets.Type.navigationBars(), Insets.of(0, 0, 0, 42))
            .setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, 320))
            .setVisible(WindowInsets.Type.ime(), true)
            .setDisplayCutout(cutout)
            .build();
        root.dispatchApplyWindowInsets(insets);

        assertEquals("Left landscape cutout inset applied", 48, root.getPaddingLeft());
        assertEquals("Top status bar inset applied", 36, root.getPaddingTop());
        assertEquals("Right landscape cutout inset applied", 12, root.getPaddingRight());
        assertEquals("IME bottom inset wins over nav bar", 320, root.getPaddingBottom());
        assertEquals("Nav bar height tracks navigationBars only, not IME", 42, activity.getNavBarHeight());

        // Legacy pre-R marginBottom workaround must never apply on API 30+.
        FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) root.getLayoutParams();
        params.bottomMargin = 96;
        root.marginBottom = 96;
        root.lastMarginBottom = 96;
        root.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY));
        assertEquals(0, params.bottomMargin);
        assertNull(root.marginBottom);
        assertNull(root.lastMarginBottom);
    }
}
