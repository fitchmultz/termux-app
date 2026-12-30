package com.termux.app.terminal;

import android.graphics.Insets;
import android.graphics.Rect;
import android.content.Context;
import android.view.DisplayCutout;
import android.view.View;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.RelativeLayout;

import androidx.core.view.ViewCompat;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.app.TestApplication;
import com.termux.app.terminal.io.TerminalToolbarViewPager;

import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = TestApplication.class, qualifiers = "mdpi")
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

    private static final class CountingDock extends FrameLayout {
        int measures;

        CountingDock(Context context) { super(context); }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            measures++;
            super.onMeasure(widthSpec, heightSpec);
        }
    }

    private static final class ProbePager extends TerminalToolbarViewPager {
        int updates;
        boolean compact;

        ProbePager(Context context) { super(context, null); }

        @Override public void setCompactHeight(boolean compact) {
            updates++;
            this.compact = compact;
            super.setCompactHeight(compact);
        }
    }

    private static final class Workbench {
        final Context context = RuntimeEnvironment.getApplication();
        final TermuxActivityRootView root = new TermuxActivityRootView(context);
        final LinearLayout.LayoutParams contentParams = new LinearLayout.LayoutParams(-1, 0, 1);
        final LinearLayout toolbar = new LinearLayout(context);
        final CountingDock dock = new CountingDock(context);
        final ProbePager pager = new ProbePager(context);

        Workbench() {
            root.setOrientation(LinearLayout.VERTICAL);
            RelativeLayout content = new RelativeLayout(context);
            root.addView(content, contentParams);
            toolbar.setId(R.id.terminal_toolbar_container);
            toolbar.setOrientation(LinearLayout.VERTICAL);
            RelativeLayout.LayoutParams toolbarParams = new RelativeLayout.LayoutParams(-1, -2);
            toolbarParams.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM);
            content.addView(toolbar, toolbarParams);
            dock.setId(R.id.terminal_toolbar_stacked_text_input_row);
            dock.setMinimumHeight(24);
            toolbar.addView(dock, new LinearLayout.LayoutParams(-1, -2));
            pager.setId(R.id.terminal_toolbar_view_pager);
            toolbar.addView(pager, new LinearLayout.LayoutParams(-1, 48));
            pager.setRowHeight(48, 2);
        }
    }

    @Test
    public void verticalMarginsCountAgainstUsableTerminalHeight() {
        Workbench bench = new Workbench();
        bench.dock.setVisibility(View.GONE);
        bench.contentParams.topMargin = 5;
        bench.contentParams.bottomMargin = 7;
        TestActivities.size(bench.root, 400, 347);
        assertTrue(bench.pager.compact);
        TestActivities.size(bench.root, 400, 348);
        assertFalse(bench.pager.compact);
    }

    @Test
    public void hiddenControlsDoNotMeasureTheDockOrUpdateCompaction() {
        Workbench bench = new Workbench();
        bench.toolbar.setVisibility(View.GONE);
        TestActivities.size(bench.root, 400, 320);
        assertEquals(0, bench.dock.measures);
        assertEquals(0, bench.pager.updates);
        bench.toolbar.setVisibility(View.VISIBLE);
        TestActivities.size(bench.root, 400, 320);
        assertTrue(bench.dock.measures > 0);
        assertTrue(bench.pager.updates > 0);
        assertTrue(bench.pager.compact);
    }

    @Test
    public void dockPreflightMatchesTheRealToolbarMeasureSpecs() {
        Workbench bench = new Workbench();
        bench.contentParams.setMargins(3, 12, 3, 12);
        bench.toolbar.setPadding(2, 3, 2, 5);
        TestActivities.size(bench.root, 400, 420);
        bench.dock.measures = 0;
        TestActivities.size(bench.root, 420, 420);
        assertEquals(410, bench.dock.getWidth());
        assertEquals(24, bench.dock.getHeight());
        assertEquals(1, bench.dock.measures);
    }

    @Test
    public void compactionTracksTheActualConfiguredToolbarHeight() {
        Workbench bench = new Workbench();
        bench.dock.setVisibility(View.GONE);
        for (int[] rows : new int[][]{{48, 2}, {48, 1}, {72, 2}}) {
            bench.pager.setRowHeight(rows[0], rows[1]);
            int threshold = 240 + rows[0] * rows[1];
            TestActivities.size(bench.root, 400, threshold - 1);
            assertTrue(bench.pager.compact);
            TestActivities.size(bench.root, 400, threshold);
            assertFalse(bench.pager.compact);
        }
    }
}
