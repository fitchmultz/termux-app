package com.termux.app.terminal;

import android.app.Activity;
import android.os.Bundle;
import android.view.View;
import android.widget.LinearLayout;

import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;

import org.junit.Test;
import org.robolectric.Robolectric;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.util.ReflectionHelpers;

import static org.junit.Assert.*;

public class TerminalPaneSizingTest extends TerminalPaneLayoutFixture {
    @Test public void terminalMinimumIncludesBordersAndDividerAndDoesNotRewriteTheRatio() {
        TerminalPaneLayout panes = layout(activities.build(Activity.class).setup().get());
        panes.showSession(session("Agent"));
        panes.openBeside(session("Tests"));
        TestActivities.size(panes, 900, 147);
        assertFalse(panes.isShowingBoth());
        TestActivities.size(panes, 900, 148);
        assertTrue(panes.isShowingBoth());
        for (TerminalView terminal : panes.getTerminals()) assertEquals(96, terminal.getHeight());

        panes.setSplitOrientation(LinearLayout.VERTICAL);
        for (float ratio : new float[]{0.25f, 0.75f}) {
            panes.setFraction(ratio);
            TestActivities.size(panes, 900, 311);
            assertFalse(panes.isShowingBoth());
            assertTrue(panes.isPaired());
            for (int height : new int[]{312, 313, 430}) {
                TestActivities.size(panes, 900, height);
                assertTrue(panes.isShowingBoth());
                for (TerminalView terminal : panes.getTerminals()) assertTrue(terminal.getHeight() >= 96);
                assertEquals(ratio, panes.saveState().getFloat("fraction"), 0);
            }
            TestActivities.size(panes, 900, 816);
            assertEquals(Math.round(800 * ratio) - 52, panes.getTerminals()[0].getHeight());
        }
    }

    @Test
    public void splitHeadersKeep48DpTouchTargetsAcrossDensityChanges() {
        try (ActivityController<Activity> controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            android.util.DisplayMetrics metrics = activity.getResources().getDisplayMetrics();
            metrics.density = 2.25f; // 360 dpi
            TerminalPaneLayout panes = unmeasuredLayout(activity);
            TestActivities.size(panes, 2400, 1800);
            panes.showSession(session("Agent"));
            panes.openBeside(session("Tests"));

            for (float density : new float[]{2.25f, 3.375f, 2.25f}) {
                metrics.density = density; // 360 -> 540 -> 360 dpi on the same views
                panes.refreshForConfiguration();
                TestActivities.size(panes, 2400, 1800);
                assertTrue(panes.isShowingBoth());
                int targetPx = density == 2.25f ? 108 : 162;
                int titlePaddingPx = density == 2.25f ? 23 : 34;
                for (TerminalView terminal : panes.getTerminals()) {
                    LinearLayout pane = (LinearLayout) terminal.getParent();
                    LinearLayout header = (LinearLayout) pane.getChildAt(0);
                    View title = header.getChildAt(0);
                    View maximize = header.getChildAt(1);
                    assertEquals("Maximize button width", targetPx, maximize.getWidth());
                    assertEquals("Maximize button height", targetPx, maximize.getHeight());
                    assertEquals("Header height", targetPx, header.getHeight());
                    assertEquals("Title height", targetPx, title.getHeight());
                    assertEquals("Title left padding", titlePaddingPx, title.getPaddingLeft());
                    assertEquals("Title right padding", titlePaddingPx, title.getPaddingRight());
                }
            }
        }
    }

    @Test
    public void perPaneFontSizesScaleLogicallyAcrossDensityAndFontScaleChanges() {
        Activity activity = activities.build(Activity.class).setup().get();
        android.util.DisplayMetrics metrics = activity.getResources().getDisplayMetrics();
        metrics.density = 1.0f;
        metrics.scaledDensity = 1.0f;
        TerminalPaneLayout panes = layout(activity);
        TerminalSession a = session("Agent"), b = session("Tests");
        panes.showSession(a);
        panes.openBeside(b);
        panes.setFontSizeSp(panes.getTerminals()[0], 12f);
        panes.setFontSizeSp(panes.getTerminals()[1], 18f);
        assertEquals(12, panes.getFontSize(panes.getTerminals()[0]));
        assertEquals(18, panes.getFontSize(panes.getTerminals()[1]));
        assertEquals(12, (int) ReflectionHelpers.getField(panes.getTerminals()[0].mRenderer, "mTextSize"));
        assertEquals(18, (int) ReflectionHelpers.getField(panes.getTerminals()[1].mRenderer, "mTextSize"));

        // Simulate moving from 1x density to a 2.5x display with 1.2x user font scale (3.0x sp).
        metrics.density = 2.5f;
        metrics.scaledDensity = 3.0f;
        panes.refreshForConfiguration();
        assertEquals(12f, panes.getFontSizeSp(panes.getTerminals()[0]), 0.01f);
        assertEquals(18f, panes.getFontSizeSp(panes.getTerminals()[1]), 0.01f);
        assertEquals(36, panes.getFontSize(panes.getTerminals()[0]));
        assertEquals(54, panes.getFontSize(panes.getTerminals()[1]));
        assertEquals(36, (int) ReflectionHelpers.getField(panes.getTerminals()[0].mRenderer, "mTextSize"));
        assertEquals(54, (int) ReflectionHelpers.getField(panes.getTerminals()[1].mRenderer, "mTextSize"));

        // Saving and restoring preserves independent logical sp sizes across density differences.
        Bundle saved = panes.saveState();
        Activity secondActivity = activities.build(Activity.class).setup().get();
        secondActivity.getResources().getDisplayMetrics().density = 2.0f;
        secondActivity.getResources().getDisplayMetrics().scaledDensity = 2.0f;
        TerminalPaneLayout restored = unmeasuredLayout(secondActivity);
        restored.restoreState(saved, handle -> a.mHandle.equals(handle) ? a : b.mHandle.equals(handle) ? b : null);
        assertEquals(12f, restored.getFontSizeSp(restored.getTerminals()[0]), 0.01f);
        assertEquals(18f, restored.getFontSizeSp(restored.getTerminals()[1]), 0.01f);
        assertEquals(24, restored.getFontSize(restored.getTerminals()[0]));
        assertEquals(36, restored.getFontSize(restored.getTerminals()[1]));
        assertEquals(24, (int) ReflectionHelpers.getField(restored.getTerminals()[0].mRenderer, "mTextSize"));
        assertEquals(36, (int) ReflectionHelpers.getField(restored.getTerminals()[1].mRenderer, "mTextSize"));

        activity.finish();
        secondActivity.finish();
    }
}
