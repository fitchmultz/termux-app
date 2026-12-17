package com.termux.app.terminal;

import android.graphics.Insets;
import android.graphics.Rect;
import android.view.DisplayCutout;
import android.view.WindowInsets;

import androidx.core.view.ViewCompat;

import com.termux.app.TermuxActivity;
import com.termux.app.TestApplication;

import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = TestApplication.class)
public class TermuxActivityRootViewTest {
    @Rule public final TestActivities activities = new TestActivities();

    @Test
    public void combinesSystemBarsFourSideCutoutsAndIme() {
        TermuxActivity activity = activities.build(TermuxActivity.class).get();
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
    }
}
