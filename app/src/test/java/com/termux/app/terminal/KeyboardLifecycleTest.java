package com.termux.app.terminal;

import android.graphics.Insets;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.autofill.AutofillManager;
import android.view.autofill.AutofillValue;
import android.widget.PopupMenu;

import com.termux.app.TermuxActivity;
import com.termux.shared.termux.settings.properties.TermuxPropertyConstants;
import com.termux.terminal.TerminalSession;

import org.junit.Test;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.util.ReflectionHelpers;

import java.util.Map;

import static org.junit.Assert.*;

public class KeyboardLifecycleTest extends KeyboardNavigationFixture {
    @Test public void edgeToEdgeAppliesSystemAndKeyboardInsetsExactlyOnce() {
        session("one");
        TermuxActivity activity = start().get();
        View decor = activity.getWindow().getDecorView();
        View root = activity.findViewById(com.termux.R.id.activity_termux_root_view);
        WindowInsets insets = new WindowInsets.Builder()
            .setInsets(WindowInsets.Type.statusBars(), Insets.of(0, 36, 0, 0))
            .setInsets(WindowInsets.Type.navigationBars(), Insets.of(0, 0, 0, 42))
            .setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, 320))
            .setVisible(WindowInsets.Type.ime(), true).build();
        decor.dispatchApplyWindowInsets(insets);
        decor.dispatchApplyWindowInsets(insets);
        TestActivities.size(decor, 900, 650);
        assertEquals(650, root.getHeight());
        assertEquals(36, root.getPaddingTop());
        assertEquals(320, root.getPaddingBottom());
    }

    @Test public void toggleFollowsObservedInsetsEvenWhenTheImeIgnoredTheLastRequest() {
        session("one");
        TermuxActivity activity = start().get();
        idle();
        activity.toggleTerminalToolbarTextInput();
        View composer = activity.findViewById(com.termux.R.id.terminal_toolbar_stacked_text_input);
        assertTrue(composer.hasFocus());
        View keyboard = key(activity, activity.getString(com.termux.shared.R.string.extra_keyboard));
        publishIme(activity, true);
        keyboard.performClick();
        assertFalse(imeRequested(activity));
        keyboard.performClick();
        assertFalse("The IME is still visible", imeRequested(activity));
        publishIme(activity, false);
        keyboard.performClick();
        assertTrue(imeRequested(activity));
        assertTrue(composer.hasFocus());
    }

    @Test public void backClosesDrawerThenDockThenSelectionBeforeReturningToTheSystem() {
        session("one");
        TermuxActivity activity = start().get();
        idle();
        var dispatcher = activity.getOnBackPressedDispatcher();
        assertFalse(dispatcher.hasEnabledCallbacks());
        activity.showEvidenceDock();
        int gravity = activity.getTerminalSessionDrawerGravity();
        activity.getDrawer().openDrawer(gravity, false);
        dispatcher.onBackPressed();
        idle();
        assertFalse(activity.getDrawer().isDrawerOpen(gravity));
        assertTrue(activity.isEvidenceDockVisible());
        dispatcher.onBackPressed();
        assertFalse(activity.isEvidenceDockVisible());
        assertFalse(dispatcher.hasEnabledCallbacks());

        var terminal = activity.getTerminalView();
        long now = SystemClock.uptimeMillis();
        MotionEvent press = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN,
            terminal.mRenderer.getFontWidth(), terminal.getPointY(1) - 1, 0);
        terminal.startTextSelectionMode(press);
        press.recycle();
        assertTrue(terminal.isSelectingText());
        assertTrue(dispatcher.hasEnabledCallbacks());
        dispatcher.onBackPressed();
        assertFalse(terminal.isSelectingText());
        assertFalse(dispatcher.hasEnabledCallbacks());
        assertFalse(activity.isFinishing());
    }

    @Test public void backInterceptsOnlyThePendingAutofillRequest() {
        session("one");
        TermuxActivity activity = start().get();
        idle();
        var terminal = activity.getTerminalView();
        var dispatcher = activity.getOnBackPressedDispatcher();
        Shadows.shadowOf(activity.getSystemService(AutofillManager.class)).setEnabled(true);
        int id = ReflectionHelpers.getStaticField(TermuxActivity.class, "CONTEXT_MENU_AUTOFILL_USERNAME");
        var request = new PopupMenu(activity, terminal).getMenu().add(0, id, 0, "Username");
        activity.onContextItemSelected(request);
        assertTrue(dispatcher.hasEnabledCallbacks());
        dispatcher.onBackPressed();
        assertEquals(View.AUTOFILL_TYPE_NONE, terminal.getAutofillType());
        assertFalse(dispatcher.hasEnabledCallbacks());
        activity.onContextItemSelected(request);
        assertTrue(dispatcher.hasEnabledCallbacks());
        terminal.autofill(AutofillValue.forText("user"));
        terminal.getViewTreeObserver().dispatchOnPreDraw();
        assertFalse(dispatcher.hasEnabledCallbacks());
    }

    @Test public void backAsEscapeSendsOneEscapeToTheActiveSession() {
        TerminalSession terminal = session("one");
        TermuxActivity activity = start().get();
        idle();
        Object properties = ReflectionHelpers.getField(activity.getProperties(), "mSharedProperties");
        Map<String, Object> values = ReflectionHelpers.getField(properties, "mMap");
        String key = TermuxPropertyConstants.KEY_BACK_KEY_BEHAVIOUR;
        Object previous = values.put(key, TermuxPropertyConstants.IVALUE_BACK_KEY_BEHAVIOUR_ESCAPE);
        try {
            activity.updateBackCallback();
            assertTrue(activity.getOnBackPressedDispatcher().hasEnabledCallbacks());
            activity.getOnBackPressedDispatcher().onBackPressed();
            assertEquals("\033", input(terminal));
            assertFalse(activity.isFinishing());
        } finally {
            if (previous == null) values.remove(key); else values.put(key, previous);
        }
    }

    @Test public void returnThroughActivityLifecycleKeepsKeyboardHidden() {
        TerminalSession terminal = session("one");
        ActivityController<TermuxActivity> controller = start();
        TermuxActivity activity = controller.get();
        TestActivities.size(activity.findViewById(com.termux.R.id.activity_termux_root_view), 900, 650);
        idle();
        assertTrue(imeRequested(activity));
        publishIme(activity, true);
        key(activity, activity.getString(com.termux.shared.R.string.extra_keyboard)).performClick();
        assertFalse(imeRequested(activity));
        controller.pause().resume().visible().windowFocusChanged(true);
        idle();
        assertFalse(imeRequested(activity));
        assertTrue(activity.getTerminalView().hasFocus());
        controller.pause().stop().restart().start().resume().visible().windowFocusChanged(true);
        idle();
        assertFalse(imeRequested(activity));
        assertTrue(activity.getTerminalView().hasFocus());
        assertTrue(activity.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)));
        assertEquals("a", input(terminal));
        publishIme(activity, false);
        key(activity, activity.getString(com.termux.shared.R.string.extra_keyboard)).performClick();
        assertTrue(imeRequested(activity));
        controller.pause().resume().visible().windowFocusChanged(true);
        idle();
        assertFalse(imeRequested(activity));
        key(activity, activity.getString(com.termux.shared.R.string.extra_keyboard)).performClick();
        assertTrue(imeRequested(activity));
    }

    @Test public void navigationPropertyRestoresAutomaticShowing() {
        session("one");
        ActivityController<TermuxActivity> controller = start();
        TermuxActivity activity = controller.get();
        Object properties = ReflectionHelpers.getField(activity.getProperties(), "mSharedProperties");
        Map<String, Object> values = ReflectionHelpers.getField(properties, "mMap");
        String key = TermuxPropertyConstants.KEY_SHOW_SOFT_KEYBOARD_ON_NAVIGATION;
        Object previous = values.put(key, true);
        try {
            idle();
            assertTrue(imeRequested(activity));
            publishIme(activity, true);
            key(activity, activity.getString(com.termux.shared.R.string.extra_keyboard)).performClick();
            assertFalse(imeRequested(activity));
            controller.pause().stop().restart().start().resume().visible().windowFocusChanged(true);
            idle();
            assertTrue(imeRequested(activity));
        } finally {
            if (previous == null) values.remove(key); else values.put(key, previous);
        }
    }

    @Test public void startupHideAndDisabledKeyboardPreferencesRemainEffective() {
        session("one");
        ActivityController<TermuxActivity> controller = start();
        TermuxActivity activity = controller.get();
        Object properties = ReflectionHelpers.getField(activity.getProperties(), "mSharedProperties");
        Map<String, Object> values = ReflectionHelpers.getField(properties, "mMap");
        String key = TermuxPropertyConstants.KEY_HIDE_SOFT_KEYBOARD_ON_STARTUP;
        Object previous = values.put(key, true);
        try {
            idle();
            controller.pause().stop().restart().start().resume().visible().windowFocusChanged(true);
            idle();
            assertFalse(imeRequested(activity));
            key(activity, activity.getString(com.termux.shared.R.string.extra_keyboard)).performClick();
            assertTrue(imeRequested(activity));
            controller.pause().stop().restart().start().resume().visible().windowFocusChanged(true);
            idle();
            assertFalse(imeRequested(activity));
            activity.getPreferences().setSoftKeyboardEnabled(false);
            controller.pause().resume().visible().windowFocusChanged(true);
            key(activity, activity.getString(com.termux.shared.R.string.extra_keyboard)).performClick();
            assertFalse(imeRequested(activity));
            assertFalse(activity.getPreferences().isSoftKeyboardEnabled());
        } finally {
            if (previous == null) values.remove(key); else values.put(key, previous);
            activity.getPreferences().setSoftKeyboardEnabled(true);
        }
    }

    @Test public void enableDisableKeyboardControlStillWorksAcrossReturn() {
        session("one");
        ActivityController<TermuxActivity> controller = start();
        TermuxActivity activity = controller.get();
        Object properties = ReflectionHelpers.getField(activity.getProperties(), "mSharedProperties");
        Map<String, Object> values = ReflectionHelpers.getField(properties, "mMap");
        String key = TermuxPropertyConstants.KEY_SOFT_KEYBOARD_TOGGLE_BEHAVIOUR;
        Object previous = values.put(key, TermuxPropertyConstants.IVALUE_SOFT_KEYBOARD_TOGGLE_BEHAVIOUR_ENABLE_DISABLE);
        try {
            idle();
            key(activity, activity.getString(com.termux.shared.R.string.extra_keyboard)).performClick();
            assertFalse(activity.getPreferences().isSoftKeyboardEnabled());
            assertFalse(imeRequested(activity));
            controller.pause().stop().restart().start().resume().visible().windowFocusChanged(true);
            idle();
            assertFalse(activity.getPreferences().isSoftKeyboardEnabled());
            assertFalse(imeRequested(activity));
            key(activity, activity.getString(com.termux.shared.R.string.extra_keyboard)).performClick();
            idle();
            assertTrue(activity.getPreferences().isSoftKeyboardEnabled());
            assertTrue(imeRequested(activity));
            key(activity, activity.getString(com.termux.shared.R.string.extra_keyboard)).performClick();
            assertFalse(activity.getPreferences().isSoftKeyboardEnabled());
        } finally {
            if (previous == null) values.remove(key); else values.put(key, previous);
            activity.getPreferences().setSoftKeyboardEnabled(true);
        }
    }

    @Test public void keyboardControlCancelsPendingAutomaticShow() {
        session("one");
        ActivityController<TermuxActivity> controller = start();
        TermuxActivity activity = controller.get();
        activity.getWindow().getInsetsController().show(WindowInsets.Type.ime());
        publishIme(activity, true);
        key(activity, activity.getString(com.termux.shared.R.string.extra_keyboard)).performClick();
        assertFalse(imeRequested(activity));
        idle();
        assertFalse(imeRequested(activity));
    }

    @Test
    public void hidingKeyboardCancelsPendingAutomaticShow() {
        session("one");
        ActivityController<TermuxActivity> controller = start();
        TermuxActivity activity = controller.get();
        activity.getWindow().getInsetsController().show(WindowInsets.Type.ime());
        publishIme(activity, true);
        activity.getWindow().getInsetsController().hide(WindowInsets.Type.ime());
        publishIme(activity, false);
        idle();
        assertFalse(imeRequested(activity));
    }
}
