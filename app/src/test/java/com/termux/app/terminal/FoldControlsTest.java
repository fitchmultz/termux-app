package com.termux.app.terminal;

import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.os.Looper;
import android.util.TypedValue;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.core.content.ContextCompat;
import androidx.core.graphics.ColorUtils;
import androidx.drawerlayout.widget.DrawerLayout;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.app.TermuxActivityTestBridge;
import com.termux.app.TestApplication;
import com.termux.shared.termux.extrakeys.ExtraKeysView;
import com.termux.shared.termux.extrakeys.SpecialButton;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;
import com.termux.shared.termux.settings.properties.TermuxAppSharedProperties;
import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;

import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.util.ReflectionHelpers;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = TestApplication.class,
    qualifiers = "w900dp-h1000dp-mdpi", shadows = TestSessions.NoPty.class)
public class FoldControlsTest {
    @Rule public final TestActivities activities = new TestActivities();

    static TermuxActivity createActivity(TestActivities activities) {
        ActivityController<TermuxActivity> controller = activities.build(TermuxActivity.class);
        TermuxActivity activity = controller.get();
        activity.setTheme(R.style.Theme_TermuxActivity_DayNight_NoActionBar);
        activity.setContentView(R.layout.activity_termux);
        ReflectionHelpers.setField(activity, "mPreferences", TermuxAppSharedPreferences.build(activity));
        ReflectionHelpers.setField(activity, "mProperties", TermuxAppSharedProperties.init(activity));
        ReflectionHelpers.callInstanceMethod(activity, "setTermuxTerminalViewAndClients");
        TermuxActivityTestBridge.initializeToolbar(activity);
        activity.getTerminalToolbarContainer().setVisibility(View.VISIBLE);
        View drawer = activity.findViewById(R.id.terminal_sessions_drawer);
        ((DrawerLayout.LayoutParams) drawer.getLayoutParams()).gravity = activity.getTerminalSessionDrawerGravity();
        controller.visible();
        return activity;
    }

    private TermuxActivity activity() {
        return createActivity(activities);
    }

    private void checkTheme() {
        TermuxActivity activity = activity();
        View root = activity.findViewById(R.id.activity_termux_root_view);
        TerminalPaneLayout panes = activity.getTerminalPanes();
        // Session routing is covered separately; this test does not start Android services.
        panes.setOnActiveChanged(null);
        TerminalSession first = TestSessions.create("Agent"), second = TestSessions.create("Tests");
        panes.showSession(first);
        TestActivities.size(root, 900, 650);
        TextView dock = activity.findViewById(R.id.evidence_dock_toggle);
        TextView options = activity.findViewById(R.id.terminal_pane_options);
        int expectedChromeText = ContextCompat.getColor(activity, R.color.fold_chrome_on_surface);
        int expectedChromeSurface = ContextCompat.getColor(activity, R.color.fold_chrome_surface_elevated);
        assertEquals(expectedChromeText, dock.getCurrentTextColor());
        assertEquals(expectedChromeText, options.getCurrentTextColor());
        assertTrue("Drawer action bar meets WCAG AA contrast",
            ColorUtils.calculateContrast(expectedChromeText, expectedChromeSurface) >= 4.5);

        panes.openBeside(second);
        panes.setSplitOrientation(LinearLayout.HORIZONTAL);
        TestActivities.size(root, 900, 650);
        View[] paneHeaders = ReflectionHelpers.getField(panes, "headers");
        TextView[] paneTitles = ReflectionHelpers.getField(panes, "titles");
        for (int i = 0; i < 2; i++) {
            int bg = ((ColorDrawable) paneHeaders[i].getBackground()).getColor();
            int fg = paneTitles[i].getCurrentTextColor();
            assertEquals("Pane " + i + " header has opaque background", 255, Color.alpha(bg));
            assertTrue("Pane " + i + " header meets WCAG AA contrast", ColorUtils.calculateContrast(fg, bg) >= 4.5);
        }
        int surfaceBg = ContextCompat.getColor(activity, R.color.fold_chrome_surface);
        int accentText = ContextCompat.getColor(activity, R.color.fold_chrome_accent_text);
        assertTrue("Accent text on chrome surface meets WCAG AA contrast", ColorUtils.calculateContrast(accentText, surfaceBg) >= 4.5);
        TypedValue activeTextTv = new TypedValue();
        TypedValue activeBgTv = new TypedValue();
        activity.getTheme().resolveAttribute(com.termux.shared.R.attr.extraKeysButtonActiveTextColor, activeTextTv, true);
        activity.getTheme().resolveAttribute(com.termux.shared.R.attr.extraKeysButtonActiveBackgroundColor, activeBgTv, true);
        int activeKeyText = activeTextTv.resourceId != 0 ? ContextCompat.getColor(activity, activeTextTv.resourceId) : activeTextTv.data;
        int activeKeyBg = activeBgTv.resourceId != 0 ? ContextCompat.getColor(activity, activeBgTv.resourceId) : activeBgTv.data;
        assertTrue("Active extra-key text meets WCAG AA contrast on active button surface",
            ColorUtils.calculateContrast(activeKeyText, activeKeyBg) >= 4.5);
        EditText legacyInput = (EditText) LayoutInflater.from(activity)
            .inflate(R.layout.view_terminal_toolbar_text_input, null);
        assertTrue("Legacy toolbar text input meets WCAG AA contrast on chrome surface",
            ColorUtils.calculateContrast(legacyInput.getCurrentTextColor(), surfaceBg) >= 4.5);
    }

    @Test @Config(qualifiers = "w900dp-h1000dp-notnight-mdpi")
    public void lightControlsMeetContrastRequirements() { checkTheme(); }

    @Test @Config(qualifiers = "w900dp-h1000dp-night-mdpi")
    public void darkControlsMeetContrastRequirements() { checkTheme(); }

    @Test
    public void controlsStayReachableWithoutLosingState() {
        TermuxActivity activity = activity();
        View root = activity.findViewById(R.id.activity_termux_root_view);
        TerminalPaneLayout panes = activity.getTerminalPanes();
        // Session routing is covered separately; this test does not start Android services.
        panes.setOnActiveChanged(null);
        TerminalSession first = TestSessions.create("Agent"), second = TestSessions.create("Tests");
        panes.showSession(first);
        TestActivities.size(root, 900, 650);
        TextView dock = activity.findViewById(R.id.evidence_dock_toggle);
        TextView options = activity.findViewById(R.id.terminal_pane_options);
        assertEquals("Compose", dock.getText().toString());
        assertEquals("Split", options.getText().toString());
        assertTrue(dock.getHeight() >= 48);
        assertTrue(options.getWidth() >= 48);
        View header = activity.findViewById(R.id.terminal_single_pane_header);
        View headerSessions = activity.findViewById(R.id.terminal_header_sessions_button);
        View headerRestore = activity.findViewById(R.id.terminal_restore_split_button);
        assertEquals(View.VISIBLE, header.getVisibility());
        assertEquals(View.VISIBLE, headerSessions.getVisibility());
        assertTrue(headerSessions.getWidth() >= 48);
        assertEquals(View.GONE, headerRestore.getVisibility());
        assertEquals("Single-pane terminal has no duplicate header or focus border", 0, panes.getActiveTerminal().getTop());
        assertEquals(48, panes.getTop());
        assertEquals("Drawer fills full window height independent of toolbar",
            activity.findViewById(R.id.activity_termux_root_relative_layout).getHeight(),
            activity.findViewById(R.id.terminal_sessions_drawer).getHeight());
        ExtraKeysView keys = activity.getExtraKeysView();
        assertNotNull(keys);
        assertEquals(2, keys.getRowCount());
        assertEquals(96, activity.getTerminalToolbarViewPager().getHeight());
        for (int i = 0; i < keys.getChildCount(); i++) {
            assertTrue(keys.getChildAt(i).getWidth() >= 48);
            assertTrue(keys.getChildAt(i).getHeight() >= 48);
        }
        View ctrl = keys.getChildAt(0);
        int rightInset = keys.getWidth() - keys.getChildAt(5).getRight();
        int keyWidth = keys.getChildAt(5).getWidth();
        assertTrue("Wide screens keep controls near the right hand", keys.getChildAt(0).getLeft() > keys.getWidth() / 2);
        ctrl.performClick();
        assertTrue(keys.readSpecialButton(SpecialButton.CTRL, false));
        assertEquals("↑", ((TextView) keys.getChildAt(2)).getText().toString());
        assertEquals("↓", ((TextView) keys.getChildAt(8)).getText().toString());
        TestActivities.size(root, 400, 450);
        assertEquals(2, keys.getRowCount());
        assertEquals(96, activity.getTerminalToolbarViewPager().getHeight());
        assertSame(ctrl, keys.getChildAt(0));
        assertEquals(rightInset, keys.getWidth() - keys.getChildAt(5).getRight());
        assertEquals(keyWidth, keys.getChildAt(5).getWidth());
        assertEquals("TAB", ((TextView) keys.getChildAt(4)).getText().toString());
        assertEquals("Next session", keys.getChildAt(10).getContentDescription());
        assertEquals("Sessions", keys.getChildAt(5).getContentDescription());
        assertEquals("New session", keys.getChildAt(6).getContentDescription());
        assertTrue(keys.readSpecialButton(SpecialButton.CTRL, false));
        assertSame(first, panes.getActiveTerminal().getCurrentSession());
        // Short window (e.g. cover landscape with keyboard open) compacts adaptive keys to 1 scrollable row.
        TestActivities.size(root, 658, 220);
        assertEquals(1, keys.getRowCount());
        assertEquals(48, activity.getTerminalToolbarViewPager().getHeight());
        assertSame("Short-window compaction keeps button instances", ctrl, keys.getChildAt(0));
        assertTrue("Short-window compaction preserves latched modifiers", keys.readSpecialButton(SpecialButton.CTRL, false));
        // Real Android applies IME/status-bar insets as root padding rather than shrinking heightMeasureSpec.
        root.setPadding(0, 24, 0, 280);
        TestActivities.size(root, 658, 411);
        assertEquals("IME bottom padding compacts adaptive keys to 1 row", 1, keys.getRowCount());
        assertEquals(48, activity.getTerminalToolbarViewPager().getHeight());
        root.setPadding(0, 0, 0, 0);
        TestActivities.size(root, 900, 650);
        assertEquals(2, keys.getRowCount());
        assertEquals(96, activity.getTerminalToolbarViewPager().getHeight());
        headerSessions.performClick();
        TestActivities.size(root, 900, 650);
        for (int i = 0; i < 20; i++) {
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50));
            activity.getDrawer().computeScroll();
        }
        assertTrue("Header Sessions button opens the drawer",
            activity.getDrawer().isDrawerVisible(activity.getTerminalSessionDrawerGravity())
                || activity.getDrawer().isDrawerOpen(activity.getTerminalSessionDrawerGravity()));
        activity.getDrawer().closeDrawers();
        panes.openBeside(second);
        panes.setSplitOrientation(LinearLayout.HORIZONTAL);
        TestActivities.size(root, 900, 650);
        assertTrue(panes.isShowingBoth());
        // Folding a split created on a wide screen to cover width collapses cleanly, even across restore.
        Bundle savedPanes = panes.saveState();
        assertFalse("Wide split does not set compact-forced flag", savedPanes.getBoolean("allowCompact"));
        TestActivities.size(root, 400, 650);
        assertFalse("Wide split auto-collapses when folded to cover width", panes.isShowingBoth());
        assertEquals(View.VISIBLE, header.getVisibility());
        assertEquals(View.VISIBLE, headerRestore.getVisibility());
        TestActivities.size(root, 900, 650);
        assertTrue(panes.isShowingBoth());
        assertEquals("Split mode hides the redundant single-pane header", View.GONE, header.getVisibility());
        assertEquals(0, panes.getTop());
        assertEquals(50, panes.getActiveTerminal().getTop());
        assertEquals(48, activity.findViewById(R.id.terminal_header_sessions_button).getLayoutParams().height);
        assertEquals(48, activity.findViewById(R.id.terminal_restore_split_button).getLayoutParams().height);
        panes.toggleMaximize();
        TestActivities.size(root, 900, 650);
        assertEquals(0, panes.getActiveTerminal().getTop());
        assertSame(second, panes.getActiveTerminal().getCurrentSession());
        assertEquals(View.VISIBLE, header.getVisibility());
        assertEquals(View.VISIBLE, headerRestore.getVisibility());
        headerRestore.performClick();
        TestActivities.size(root, 900, 650);
        assertTrue(panes.isShowingBoth());
        // Vertical split auto-collapses when height is too tight without dropping the paired session.
        panes.setSplitOrientation(LinearLayout.VERTICAL);
        TestActivities.size(root, 400, 220);
        assertFalse(panes.isShowingBoth());
        assertTrue(panes.isPaired());
        assertEquals(View.VISIBLE, headerRestore.getVisibility());
        // The 312dp split needs a compact toolbar here; reclaim the single-pane header immediately.
        TestActivities.size(root, 900, 390);
        assertTrue("Vertical split restores cleanly without a 48dp single-pane header dead band", panes.isShowingBoth());
        assertEquals(1, keys.getRowCount());
        assertEquals(View.GONE, header.getVisibility());
        TestActivities.size(root, 900, 650);
        assertTrue(panes.isShowingBoth());
    }

    @Test
    public void wrappedComposeAndAttachmentsCompactControlsBeforeClampingTheSplit() {
        TermuxActivity activity = activity();
        View root = activity.findViewById(R.id.activity_termux_root_view);
        TestActivities.size(root, 900, 900);
        TerminalPaneLayout panes = activity.getTerminalPanes();
        panes.setOnActiveChanged(null);
        panes.showSession(TestSessions.create("Agent"));
        panes.openBeside(TestSessions.create("Tests"));
        panes.setSplitOrientation(LinearLayout.VERTICAL);
        panes.setFraction(0.25f);
        activity.showEvidenceDock();
        ((TextView) activity.findViewById(R.id.terminal_toolbar_stacked_text_input)).setText("one\ntwo\nthree\nfour");
        LinearLayout chips = activity.findViewById(R.id.evidence_attachments);
        chips.addView(new View(activity), 80, 48);
        TestActivities.size(root, 900, 900);
        int dock = activity.findViewById(R.id.terminal_toolbar_stacked_text_input_row).getHeight();
        assertTrue(dock > 96);
        TestActivities.size(root, 900, dock + 660);
        assertEquals(1, activity.getExtraKeysView().getRowCount());
        assertEquals(97, panes.getTerminals()[0].getHeight());
        TestActivities.size(root, 900, dock + 360);
        for (TerminalView terminal : panes.getTerminals()) assertEquals(96, terminal.getHeight());
        TestActivities.size(root, 900, dock + 359);
        assertFalse(panes.isShowingBoth());
        TestActivities.size(root, 900, dock + 360);
        assertTrue(panes.isShowingBoth());
        assertEquals(312, panes.getHeight());
        assertEquals(panes.getHeight(), panes.getChildAt(2).getBottom());
        activity.toggleTerminalToolbarTextInput();
        TestActivities.size(root, 900, 912);
        assertEquals(2, activity.getExtraKeysView().getRowCount());
        assertEquals(148, panes.getTerminals()[0].getHeight());
    }

    @Test
    public void stackedHeightThresholdUsesTheFinalHeaderAndPaneGeometryInOnePass() {
        TermuxActivity activity = activity();
        View root = activity.findViewById(R.id.activity_termux_root_view);
        View header = activity.findViewById(R.id.terminal_single_pane_header);
        TerminalPaneLayout panes = activity.getTerminalPanes();
        panes.setOnActiveChanged(null);
        TestActivities.size(root, 900, 650);
        panes.showSession(TestSessions.create("Agent"));
        panes.openBeside(TestSessions.create("Tests"));
        panes.setSplitOrientation(LinearLayout.VERTICAL);
        TestActivities.size(root, 900, 360);
        assertTrue(panes.isShowingBoth());
        List<Boolean> transitions = new ArrayList<>();
        panes.setOnPaneVisibilityChanged(() -> transitions.add(panes.isShowingBoth()));

        TestActivities.size(root, 900, 359);
        assertEquals(List.of(false), transitions);
        assertEquals(View.VISIBLE, header.getVisibility());
        assertEquals(48, panes.getTop());
        assertEquals(359 - 48 - 48, panes.getActiveTerminal().getHeight());

        TestActivities.size(root, 900, 360);
        assertEquals(List.of(false, true), transitions);
        assertEquals(View.GONE, header.getVisibility());
        assertEquals(0, panes.getTop());
        for (TerminalView terminal : panes.getTerminals()) assertEquals(96, terminal.getHeight());
    }

    @Test
    public void largeLabelsExpandTheClusterWithoutClipping() {
        TermuxActivity activity = activity();
        View root = activity.findViewById(R.id.activity_termux_root_view);
        TestActivities.size(root, 900, 650);
        ExtraKeysView keys = activity.getExtraKeysView();
        for (int i = 0; i < keys.getChildCount(); i++) ((TextView) keys.getChildAt(i)).setTextSize(32);
        TestActivities.size(root, 900, 650);
        assertEquals(2, keys.getRowCount());
        assertEquals(96, activity.getTerminalToolbarViewPager().getHeight());
        for (int i = 0; i < keys.getChildCount(); i++) {
            TextView key = (TextView) keys.getChildAt(i);
            assertTrue(key.getWidth() >= key.getPaint().measureText(key.getText().toString()) + 16);
        }
        TestActivities.size(root, 400, 650);
        HorizontalScrollView scroll = (HorizontalScrollView) keys.getParent();
        assertTrue("Oversized rows scroll instead of shrinking targets", keys.getWidth() > scroll.getWidth());
        scroll.scrollTo(keys.getWidth(), 0);
        assertTrue(scroll.getScrollX() > 0);
        assertTrue(keys.getChildAt(keys.getChildCount() - 1).getRight() - scroll.getScrollX() <= scroll.getWidth());
    }
}
