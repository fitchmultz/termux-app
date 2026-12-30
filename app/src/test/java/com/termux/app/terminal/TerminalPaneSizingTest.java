package com.termux.app.terminal;

import android.app.Activity;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;

import org.junit.Test;
import org.robolectric.Robolectric;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.util.ReflectionHelpers;

import static org.junit.Assert.*;

public class TerminalPaneSizingTest extends TerminalPaneLayoutFixture {
    @Test
    public void onlyExplicitCompactSplitsSurviveCoverWidthAndTheOverrideClearsOnWideMeasure() {
        TerminalPaneLayout panes = unmeasuredLayout(activities.build(Activity.class).setup().get());
        TerminalSession a = session("Agent"), b = session("Tests");
        panes.showSession(a);
        panes.openBeside(b);
        assertFalse(panes.saveState().getBoolean("allowCompact"));
        TestActivities.size(panes, 599, 1000);
        assertFalse(panes.isShowingBoth());
        assertEquals(0, panes.preferredSplitHeight(599));
        panes.toggleMaximize();
        assertTrue(panes.isShowingBoth());
        assertTrue(panes.saveState().getBoolean("allowCompact"));
        assertTrue(panes.preferredSplitHeight(599) > 0);
        Bundle compact = panes.saveState();

        TerminalPaneLayout restored = unmeasuredLayout(activities.build(Activity.class).setup().get());
        restored.restoreState(compact, handle -> a.mHandle.equals(handle) ? a : b);
        assertTrue(restored.saveState().getBoolean("allowCompact"));
        TestActivities.size(restored, 600, 1000);
        assertTrue(restored.isShowingBoth());
        assertFalse(restored.saveState().getBoolean("allowCompact"));
        restored.restoreState(compact, handle -> a.mHandle.equals(handle) ? a : b);
        assertEquals(0, restored.preferredSplitHeight(599));
        TestActivities.size(restored, 599, 1000);
        assertFalse(restored.isShowingBoth());
        assertFalse(restored.saveState().getBoolean("allowCompact"));
    }

    @Test
    public void wideMaximizeRestoreDoesNotPersistACompactOverride() {
        TerminalPaneLayout panes = layout(activities.build(Activity.class).setup().get());
        panes.showSession(session("Agent"));
        panes.openBeside(session("Tests"));
        panes.toggleMaximize();
        assertFalse(panes.isShowingBoth());
        panes.toggleMaximize();
        assertTrue(panes.isShowingBoth());
        assertFalse(panes.saveState().getBoolean("allowCompact"));
        TestActivities.size(panes, 599, 1000);
        assertFalse(panes.isShowingBoth());
    }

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
        RuntimeEnvironment.setQualifiers("+360dpi");
        RuntimeEnvironment.setFontScale(1.2f);
        try (ActivityController<Activity> controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            TerminalPaneLayout panes = unmeasuredLayout(activity);
            TestActivities.size(panes, 2400, 1800);
            panes.showSession(session("Agent"));
            panes.openBeside(session("Tests"));

            LinearLayout firstHeader = (LinearLayout) ((LinearLayout) panes.getTerminals()[0].getParent()).getChildAt(0);
            var headerParams = firstHeader.getLayoutParams();
            var buttonParams = firstHeader.getChildAt(1).getLayoutParams();
            for (int densityDpi : new int[]{360, 540, 360}) {
                RuntimeEnvironment.setQualifiers("+" + densityDpi + "dpi");
                var metrics = activity.getResources().getDisplayMetrics();
                panes.refreshForConfiguration();
                TestActivities.size(panes, 2400, 1800);
                assertTrue(panes.isShowingBoth());
                assertSame(headerParams, firstHeader.getLayoutParams());
                assertSame(buttonParams, firstHeader.getChildAt(1).getLayoutParams());
                int targetPx = densityDpi == 360 ? 108 : 162;
                int titlePaddingPx = densityDpi == 360 ? 23 : 34;
                for (TerminalView terminal : panes.getTerminals()) {
                    LinearLayout pane = (LinearLayout) terminal.getParent();
                    LinearLayout header = (LinearLayout) pane.getChildAt(0);
                    TextView title = (TextView) header.getChildAt(0);
                    View maximize = header.getChildAt(1);
                    assertEquals("Maximize button width", targetPx, maximize.getWidth());
                    assertEquals("Maximize button height", targetPx, maximize.getHeight());
                    assertEquals("Header height", targetPx, header.getHeight());
                    assertEquals("Title height", targetPx, title.getHeight());
                    assertEquals("Title left padding", titlePaddingPx, title.getPaddingLeft());
                    assertEquals("Title right padding", titlePaddingPx, title.getPaddingRight());
                    assertEquals("Title follows logical SP at the current DPI",
                        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 13f, metrics), title.getTextSize(), 0f);
                }
            }
        }
    }

    @Test
    public void perPaneFontSizesScaleLogicallyAcrossDensityAndFontScaleChanges() {
        RuntimeEnvironment.setQualifiers("+mdpi");
        Activity activity = activities.build(Activity.class).setup().get();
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

        // Simulate moving to a 2.5x display and enabling 1.2x font scaling.
        RuntimeEnvironment.setQualifiers("+400dpi");
        RuntimeEnvironment.setFontScale(1.2f);
        panes.refreshForConfiguration();
        var metrics = activity.getResources().getDisplayMetrics();
        int firstPx = Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12f, metrics));
        int secondPx = Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 18f, metrics));
        assertTrue(firstPx > 30);
        assertTrue(secondPx > 45);
        assertEquals(12f, panes.getFontSizeSp(panes.getTerminals()[0]), 0.01f);
        assertEquals(18f, panes.getFontSizeSp(panes.getTerminals()[1]), 0.01f);
        assertEquals(firstPx, panes.getFontSize(panes.getTerminals()[0]));
        assertEquals(secondPx, panes.getFontSize(panes.getTerminals()[1]));
        assertEquals(firstPx, (int) ReflectionHelpers.getField(panes.getTerminals()[0].mRenderer, "mTextSize"));
        assertEquals(secondPx, (int) ReflectionHelpers.getField(panes.getTerminals()[1].mRenderer, "mTextSize"));

        // Saving and restoring preserves independent logical sp sizes across density differences.
        Bundle saved = panes.saveState();
        RuntimeEnvironment.setQualifiers("+xhdpi");
        RuntimeEnvironment.setFontScale(1.0f);
        Activity secondActivity = activities.build(Activity.class).setup().get();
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
