package com.termux.app.terminal;

import android.os.Bundle;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.graphics.drawable.ColorDrawable;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;

import androidx.core.content.ContextCompat;
import androidx.core.graphics.ColorUtils;
import androidx.core.view.ViewCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;

import com.google.android.material.button.MaterialButton;
import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.app.TestApplication;
import com.termux.shared.termux.extrakeys.ExtraKeysView;
import com.termux.shared.termux.extrakeys.ExtraKeyButton;
import com.termux.shared.termux.extrakeys.ExtraKeysInfo;
import com.termux.shared.termux.extrakeys.ExtraKeysConstants;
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
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.LooperMode;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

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

    private TermuxActivity activity() {
        org.robolectric.android.controller.ActivityController<TermuxActivity> controller = activities.build(TermuxActivity.class);
        TermuxActivity activity = controller.get();
        activity.setTheme(R.style.Theme_TermuxActivity_DayNight_NoActionBar);
        activity.setContentView(R.layout.activity_termux);
        ReflectionHelpers.setField(activity, "mPreferences", TermuxAppSharedPreferences.build(activity));
        ReflectionHelpers.setField(activity, "mProperties", TermuxAppSharedProperties.init(activity));
        ReflectionHelpers.callInstanceMethod(activity, "setTermuxTerminalViewAndClients");
        ReflectionHelpers.callInstanceMethod(activity, "setTerminalToolbarView", ClassParameter.from(Bundle.class, null));
        activity.getTerminalToolbarContainer().setVisibility(View.VISIBLE);
        View drawer = activity.findViewById(R.id.terminal_sessions_drawer);
        ((androidx.drawerlayout.widget.DrawerLayout.LayoutParams) drawer.getLayoutParams()).gravity = activity.getTerminalSessionDrawerGravity();
        controller.visible();
        return activity;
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
            assertTrue("Pane " + i + " header has opaque background", android.graphics.Color.alpha(bg) == 255);
            assertTrue("Pane " + i + " header meets WCAG AA contrast", ColorUtils.calculateContrast(fg, bg) >= 4.5);
        }
        int surfaceBg = ContextCompat.getColor(activity, R.color.fold_chrome_surface);
        int accentText = ContextCompat.getColor(activity, R.color.fold_chrome_accent_text);
        assertTrue("Accent text on chrome surface meets WCAG AA contrast", ColorUtils.calculateContrast(accentText, surfaceBg) >= 4.5);
        android.util.TypedValue activeTextTv = new android.util.TypedValue();
        android.util.TypedValue activeBgTv = new android.util.TypedValue();
        activity.getTheme().resolveAttribute(com.termux.shared.R.attr.extraKeysButtonActiveTextColor, activeTextTv, true);
        activity.getTheme().resolveAttribute(com.termux.shared.R.attr.extraKeysButtonActiveBackgroundColor, activeBgTv, true);
        int activeKeyText = activeTextTv.resourceId != 0 ? ContextCompat.getColor(activity, activeTextTv.resourceId) : activeTextTv.data;
        int activeKeyBg = activeBgTv.resourceId != 0 ? ContextCompat.getColor(activity, activeBgTv.resourceId) : activeBgTv.data;
        assertTrue("Active extra-key text meets WCAG AA contrast on active button surface",
            ColorUtils.calculateContrast(activeKeyText, activeKeyBg) >= 4.5);
        android.widget.EditText legacyInput = (android.widget.EditText) android.view.LayoutInflater.from(activity)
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
        android.os.Bundle savedPanes = panes.saveState();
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

    @Test public void wrappedComposeAndAttachmentsCompactControlsBeforeClampingTheSplit() {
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

    @Test public void stackedHeightThresholdUsesTheFinalHeaderAndPaneGeometryInOnePass() {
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
        android.widget.HorizontalScrollView scroll = (android.widget.HorizontalScrollView) keys.getParent();
        assertTrue("Oversized rows scroll instead of shrinking targets", keys.getWidth() > scroll.getWidth());
        scroll.scrollTo(keys.getWidth(), 0);
        assertTrue(scroll.getScrollX() > 0);
        assertTrue(keys.getChildAt(keys.getChildCount() - 1).getRight() - scroll.getScrollX() <= scroll.getWidth());
    }

    @Test
    @LooperMode(LooperMode.Mode.PAUSED)
    public void customMatricesKeepTheirRowsLabelsAndFullWidth() throws Exception {
        TermuxActivity activity = activity();
        View root = activity.findViewById(R.id.activity_termux_root_view);
        TestActivities.size(root, 900, 650);
        ExtraKeysView keys = activity.getExtraKeysView();
        keys.setAdaptiveRows(false);
        keys.reload(new com.termux.shared.termux.extrakeys.ExtraKeysInfo(
            "[[ESC, TAB], [LEFT, RIGHT]]", "default",
            com.termux.shared.termux.extrakeys.ExtraKeysConstants.CONTROL_CHARS_ALIASES));
        for (int width : new int[]{900, 400, 900}) {
            TestActivities.size(root, width, 650);
            assertEquals(2, keys.getRowCount());
            assertEquals(0, keys.getPaddingLeft());
            assertEquals("↹", ((TextView) keys.getChildAt(1)).getText().toString());
            assertTrue(keys.getChildAt(0).getWidth() >= (keys.getWidth() - 1) / 2);
        }

        ExtraKeysInfo modifiers = new ExtraKeysInfo("[[CTRL, LEFT]]", "default",
            ExtraKeysConstants.CONTROL_CHARS_ALIASES);
        keys.reload(modifiers);
        View ctrl = keys.getChildAt(0);
        touch(ctrl, MotionEvent.ACTION_DOWN, 1);
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(keys.getLongPressTimeout()));
        touch(ctrl, MotionEvent.ACTION_UP, 1);
        assertTrue(keys.readSpecialButton(SpecialButton.CTRL, true));
        keys.reload(modifiers);
        assertTrue("A modifier still in the layout keeps its lock", keys.readSpecialButton(SpecialButton.CTRL, true));
        keys.reload(new ExtraKeysInfo("[[{key: LEFT, popup: CTRL}]]", "default",
            ExtraKeysConstants.CONTROL_CHARS_ALIASES));
        assertTrue("A modifier available through a popup keeps its lock", keys.readSpecialButton(SpecialButton.CTRL, true));
        keys.reload(new ExtraKeysInfo("[[LEFT, RIGHT]]", "default",
            ExtraKeysConstants.CONTROL_CHARS_ALIASES));
        assertFalse("A removed modifier cannot affect terminal input", keys.readSpecialButton(SpecialButton.CTRL, true));
        keys.reload(modifiers);
        assertFalse("Re-adding a modifier cannot revive its old lock", keys.readSpecialButton(SpecialButton.CTRL, true));
    }

    private static void touch(View view, int action, float y) {
        long now = SystemClock.uptimeMillis();
        MotionEvent event = MotionEvent.obtain(now, now, action, 1, y, 0);
        try {
            assertTrue(view.dispatchTouchEvent(event));
        } finally {
            event.recycle();
        }
    }

    @Test
    @LooperMode(LooperMode.Mode.PAUSED)
    public void heldKeysRepeatOnMainAndStopOnReleaseReloadOrDetach() throws Exception {
        TermuxActivity activity = activity();
        TerminalPaneLayout panes = activity.getTerminalPanes();
        panes.setOnActiveChanged(null);
        panes.showSession(TestSessions.create("Keys"));
        View root = activity.findViewById(R.id.activity_termux_root_view);
        ExtraKeysView keys = activity.getExtraKeysView();
        ExtraKeysInfo layout = new ExtraKeysInfo("[[CTRL, LEFT]]", "default",
            ExtraKeysConstants.CONTROL_CHARS_ALIASES);
        keys.reload(layout);
        TestActivities.size(root, 900, 650);
        ExtraKeysView.IExtraKeysView client = keys.getExtraKeysViewClient();
        List<String> delivered = new ArrayList<>();
        keys.setExtraKeysViewClient(new ExtraKeysView.IExtraKeysView() {
            @Override
            public void onExtraKeyButtonClick(View view, ExtraKeyButton info, MaterialButton button) {
                assertSame(Looper.getMainLooper(), Looper.myLooper());
                delivered.add(info.getKey());
                client.onExtraKeyButtonClick(view, info, button);
            }

            @Override
            public boolean performExtraKeyButtonHapticFeedback(View view, ExtraKeyButton info, MaterialButton button) {
                return true;
            }
        });
        keys.getChildAt(0).performClick();
        View left = keys.getChildAt(1);
        touch(left, MotionEvent.ACTION_DOWN, 1);
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(keys.getLongPressTimeout()));
        assertEquals(1, delivered.size());
        assertFalse("Repeated input consumes the one-shot modifier", keys.readSpecialButton(SpecialButton.CTRL, false));
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(keys.getLongPressRepeatDelay()));
        assertEquals(2, delivered.size());
        touch(left, MotionEvent.ACTION_UP, 1);
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(keys.getLongPressRepeatDelay()));
        assertEquals("Release neither repeats nor clicks again", 2, delivered.size());

        touch(left, MotionEvent.ACTION_DOWN, 1);
        touch(left, MotionEvent.ACTION_CANCEL, 1);
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(keys.getLongPressTimeout()));
        assertEquals(2, delivered.size());
        touch(left, MotionEvent.ACTION_DOWN, 1);
        keys.reload(layout);
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(keys.getLongPressTimeout()));
        assertEquals(2, delivered.size());
        touch(keys.getChildAt(1), MotionEvent.ACTION_DOWN, 1);
        ((ViewGroup) keys.getParent()).removeView(keys);
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(keys.getLongPressTimeout()));
        assertEquals(2, delivered.size());
    }

    @Test
    @LooperMode(LooperMode.Mode.PAUSED)
    public void popupOwnershipEndsOnCancelDismissReloadOrDetach() throws Exception {
        TermuxActivity activity = activity();
        ExtraKeysView keys = activity.getExtraKeysView();
        ExtraKeysInfo layout = new ExtraKeysInfo("[[{key: LEFT, popup: HOME}]]", "default",
            ExtraKeysConstants.CONTROL_CHARS_ALIASES);
        keys.reload(layout);
        List<String> delivered = new ArrayList<>();
        keys.setExtraKeysViewClient(new ExtraKeysView.IExtraKeysView() {
            @Override
            public void onExtraKeyButtonClick(View view, ExtraKeyButton info, MaterialButton button) {
                delivered.add(info.getKey());
            }

            @Override
            public boolean performExtraKeyButtonHapticFeedback(View view, ExtraKeyButton info, MaterialButton button) {
                return true;
            }
        });
        View root = activity.findViewById(R.id.activity_termux_root_view);
        TestActivities.size(root, 900, 650);
        View left = keys.getChildAt(0);
        touch(left, MotionEvent.ACTION_DOWN, 24);
        touch(left, MotionEvent.ACTION_MOVE, -16);
        PopupWindow popup = ReflectionHelpers.getField(keys, "mPopupWindow");
        assertTrue(popup.isShowing());
        touch(left, MotionEvent.ACTION_CANCEL, -16);
        assertFalse(popup.isShowing());
        assertNull(ReflectionHelpers.getField(keys, "mPopupWindow"));

        touch(left, MotionEvent.ACTION_DOWN, 24);
        touch(left, MotionEvent.ACTION_MOVE, -16);
        popup = ReflectionHelpers.getField(keys, "mPopupWindow");
        popup.dismiss();
        assertNull("Framework dismissal releases the reference", ReflectionHelpers.getField(keys, "mPopupWindow"));
        touch(left, MotionEvent.ACTION_CANCEL, -16);

        touch(left, MotionEvent.ACTION_DOWN, 24);
        touch(left, MotionEvent.ACTION_MOVE, -16);
        popup = ReflectionHelpers.getField(keys, "mPopupWindow");
        keys.reload(layout);
        assertFalse(popup.isShowing());
        assertNull(ReflectionHelpers.getField(keys, "mPopupWindow"));
        assertTrue("Cancelled or dismissed popups never send a key", delivered.isEmpty());
        TestActivities.size(root, 900, 650);
        left = keys.getChildAt(0);
        touch(left, MotionEvent.ACTION_DOWN, 24);
        touch(left, MotionEvent.ACTION_MOVE, -16);
        touch(left, MotionEvent.ACTION_UP, -16);
        assertEquals(java.util.Collections.singletonList("HOME"), delivered);
        assertNull(ReflectionHelpers.getField(keys, "mPopupWindow"));
        touch(left, MotionEvent.ACTION_DOWN, 24);
        touch(left, MotionEvent.ACTION_MOVE, -16);
        popup = ReflectionHelpers.getField(keys, "mPopupWindow");
        ((ViewGroup) keys.getParent()).removeView(keys);
        assertFalse(popup.isShowing());
        assertNull(ReflectionHelpers.getField(keys, "mPopupWindow"));
        assertEquals("Detach cannot deliver an alternate key", java.util.Collections.singletonList("HOME"), delivered);
    }

    @Test
    public void extraKeysEnforceTouchSlopOffKeyCancelAccessibilityAndCustom48dpTargets() throws Exception {
        TermuxActivity activity = activity();
        ExtraKeysView keys = activity.getExtraKeysView();
        List<String> clicks = new ArrayList<>();
        keys.setExtraKeysViewClient(new ExtraKeysView.IExtraKeysView() {
            @Override public void onExtraKeyButtonClick(View view, ExtraKeyButton buttonInfo, MaterialButton button) {
                clicks.add(buttonInfo.getKey());
            }
            @Override public boolean performExtraKeyButtonHapticFeedback(View view, ExtraKeyButton buttonInfo, MaterialButton button) {
                return true;
            }
        });
        ExtraKeysInfo custom = new ExtraKeysInfo(
            "[[ESC, TAB, {key: UP, popup: PGUP}, DOWN, LEFT, RIGHT, HOME, END, ENTER, BACKSPACE]]",
            "default", ExtraKeysConstants.CONTROL_CHARS_ALIASES);
        keys.setAdaptiveRows(false);
        keys.reload(custom);
        keys.fitRows(360);
        assertTrue("Custom layouts keep >= 48dp minimum target width per key", keys.getMinimumWidth() >= 480);

        View up = keys.getChildAt(2);
        up.layout(0, 0, 48, 48);
        int slop = ViewConfiguration.get(activity).getScaledTouchSlop();
        // 2px brush above top border from near the top edge must not trigger popup (below touch slop).
        long now = 1000L;
        up.dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 24f, 1f, 0));
        up.dispatchTouchEvent(MotionEvent.obtain(now, now + 10, MotionEvent.ACTION_MOVE, 24f, -1f, 0));
        up.dispatchTouchEvent(MotionEvent.obtain(now, now + 20, MotionEvent.ACTION_UP, 24f, -1f, 0));
        assertEquals(java.util.Collections.singletonList("UP"), clicks);

        // Dragging sideways past slop cancels the tap instead of firing on release.
        clicks.clear();
        up.dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 24f, 24f, 0));
        up.dispatchTouchEvent(MotionEvent.obtain(now, now + 10, MotionEvent.ACTION_MOVE, 48f + slop + 4f, 24f, 0));
        up.dispatchTouchEvent(MotionEvent.obtain(now, now + 20, MotionEvent.ACTION_UP, 48f + slop + 4f, 24f, 0));
        assertTrue("Off-key release must cancel tap", clicks.isEmpty());

        // Intentional upward swipe past slop triggers the popup alternate.
        up.dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 24f, 36f, 0));
        up.dispatchTouchEvent(MotionEvent.obtain(now, now + 10, MotionEvent.ACTION_MOVE, 24f, -slop - 4f, 0));
        up.dispatchTouchEvent(MotionEvent.obtain(now, now + 20, MotionEvent.ACTION_UP, 24f, -slop - 4f, 0));
        assertEquals(java.util.Collections.singletonList("PGUP"), clicks);

        // Popup alternate is also exposed as a TalkBack accessibility action.
        clicks.clear();
        AccessibilityNodeInfoCompat node = AccessibilityNodeInfoCompat.obtain();
        ViewCompat.onInitializeAccessibilityNodeInfo(up, node);
        AccessibilityNodeInfoCompat.AccessibilityActionCompat popupAction = null;
        for (AccessibilityNodeInfoCompat.AccessibilityActionCompat action : node.getActionList()) {
            if ("PGUP".equals(String.valueOf(action.getLabel()))) { popupAction = action; break; }
        }
        assertNotNull("Swipe-up popup must expose an accessibility action", popupAction);
        assertTrue(ViewCompat.performAccessibilityAction(up, popupAction.getId(), null));
        assertEquals(java.util.Collections.singletonList("PGUP"), clicks);
    }
}
