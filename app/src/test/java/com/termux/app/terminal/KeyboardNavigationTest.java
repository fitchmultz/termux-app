package com.termux.app.terminal;

import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;

import com.termux.app.TermuxActivity;
import com.termux.shared.termux.settings.properties.TermuxPropertyConstants;
import com.termux.terminal.TerminalSession;

import org.junit.Test;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

import java.util.Map;

import static org.junit.Assert.*;

public class KeyboardNavigationTest extends KeyboardNavigationFixture {
    @Test public void nextPreservesKeyboardVisibilityAcrossExistingPanes() {
        TerminalSession first = session("one"), second = session("two");
        ActivityController<TermuxActivity> controller = start();
        TermuxActivity activity = controller.get();
        View root = activity.findViewById(com.termux.R.id.activity_termux_root_view);
        TestActivities.size(root, 900, 650);
        activity.getTerminalPanes().openBeside(first);
        TestActivities.size(root, 900, 650);
        idle();
        assertSame(first, activity.getCurrentSession());
        assertNotNull(activity.getTerminalView().mEmulator);
        assertEquals(2, activity.getTermuxService().getTermuxSessionsSize());
        assertTrue(imeRequested(activity));
        publishIme(activity, true);
        key(activity, activity.getString(com.termux.shared.R.string.extra_keyboard)).performClick();
        assertFalse(imeRequested(activity));
        key(activity, "NEXT").performClick();
        idle();
        assertSame(second, activity.getCurrentSession());
        assertNotNull(activity.getTerminalView().mEmulator);
        assertTrue(activity.getTerminalView().hasFocus());
        assertFalse(imeRequested(activity));
        assertTrue(activity.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)));
        assertEquals("a", input(second));
        publishIme(activity, false);
        key(activity, activity.getString(com.termux.shared.R.string.extra_keyboard)).performClick();
        assertTrue(imeRequested(activity));
        key(activity, "NEXT").performClick();
        idle();
        assertSame(first, activity.getCurrentSession());
        assertTrue(imeRequested(activity));
        activity.getWindow().getInsetsController().hide(WindowInsets.Type.ime());
        assertFalse(imeRequested(activity));
        key(activity, "NEXT").performClick();
        idle();
        assertSame(second, activity.getCurrentSession());
        assertFalse(imeRequested(activity));

        // Tapping the other pane's header must not pop the hidden soft keyboard when show-soft-keyboard-on-navigation=false.
        android.view.ViewGroup otherPane = (android.view.ViewGroup) activity.getTerminalPanes().getChildAt(2);
        android.view.ViewGroup otherHeader = (android.view.ViewGroup) otherPane.getChildAt(0);
        otherHeader.getChildAt(0).performClick();
        idle();
        assertSame(first, activity.getCurrentSession());
        assertFalse("Pane header tap must not pop hidden soft keyboard", imeRequested(activity));

        // Hiding the terminal toolbar must also hide the Evidence Dock so Back/state agree with visibility.
        activity.toggleTerminalToolbarTextInput();
        assertTrue(activity.isEvidenceDockVisible());
        idle();
        assertTrue("Opening Evidence Dock / Compose must still show the soft keyboard",
            imeRequested(activity));
        activity.toggleTerminalToolbar();
        assertFalse("Hiding toolbar must collapse Evidence Dock", activity.isEvidenceDockVisible());
        assertEquals(View.GONE, activity.findViewById(com.termux.R.id.terminal_toolbar_stacked_text_input_row).getVisibility());

        // Hiding startup keyboard must preserve SOFT_INPUT_ADJUST_RESIZE.
        com.termux.shared.view.KeyboardUtils.setSoftInputModeAdjustResize(activity);
        com.termux.shared.view.KeyboardUtils.setSoftKeyboardAlwaysHiddenFlags(activity);
        int softInputMode = activity.getWindow().getAttributes().softInputMode;
        assertEquals(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN,
            softInputMode & android.view.WindowManager.LayoutParams.SOFT_INPUT_MASK_STATE);
        assertEquals(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE,
            softInputMode & android.view.WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST);

    }

    @Test public void legacyPagerPageOnePaneSwitchKeepsHiddenKeyboardHidden() {
        TerminalSession first = session("one"), second = session("two");
        ActivityController<TermuxActivity> controller = start();
        TermuxActivity activity = controller.get();
        Object shared = ReflectionHelpers.getField(activity.getProperties(), "mSharedProperties");
        Map<String, Object> values = ReflectionHelpers.getField(shared, "mMap");
        String key = TermuxPropertyConstants.KEY_SHOW_TERMINAL_TOOLBAR_TEXT_INPUT;
        Object previous = values.put(key, false);
        try {
            androidx.viewpager.widget.ViewPager pager = activity.getTerminalToolbarViewPager();
            pager.clearOnPageChangeListeners();
            ReflectionHelpers.callInstanceMethod(activity, "setTerminalToolbarView",
                ClassParameter.from(android.os.Bundle.class, null));
            View root = activity.findViewById(com.termux.R.id.activity_termux_root_view);
            TestActivities.size(root, 900, 650);
            activity.getTerminalPanes().openBeside(first);
            TestActivities.size(root, 900, 650);
            idle();
            assertEquals("Legacy toolbar pager must have 2 pages when show-terminal-toolbar-text-input=false",
                2, pager.getAdapter().getCount());

            // Hide IME, then select page 1 (text input): focusing legacy text bar still opens the IME.
            activity.getWindow().getInsetsController().hide(WindowInsets.Type.ime());
            assertFalse(imeRequested(activity));
            pager.setCurrentItem(1, false);
            idle();
            assertEquals(1, pager.getCurrentItem());
            assertTrue(activity.isTerminalToolbarTextInputViewSelected());
            assertTrue("Selecting legacy text-input page must still show the soft keyboard",
                imeRequested(activity));

            // Hide IME while staying on page 1, then tap the other pane's header: must keep IME hidden.
            activity.getWindow().getInsetsController().hide(WindowInsets.Type.ime());
            assertFalse(imeRequested(activity));
            assertSame(first, activity.getCurrentSession());
            android.view.ViewGroup otherPane = (android.view.ViewGroup) activity.getTerminalPanes().getChildAt(0);
            android.view.ViewGroup otherHeader = (android.view.ViewGroup) otherPane.getChildAt(0);
            otherHeader.getChildAt(0).performClick();
            idle();
            assertSame(second, activity.getCurrentSession());
            assertTrue(activity.getTerminalView().hasFocus());
            assertEquals(1, pager.getCurrentItem());
            assertFalse("Pane header tap must not pop hidden soft keyboard when legacy pager is on page 1",
                imeRequested(activity));
        } finally {
            if (previous == null) values.remove(key); else values.put(key, previous);
        }
    }
}
