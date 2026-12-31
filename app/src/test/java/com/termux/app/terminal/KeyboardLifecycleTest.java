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

import java.util.Map;

import static org.junit.Assert.*;

public class KeyboardLifecycleTest extends KeyboardNavigationFixture {
    static void withProperty(TermuxActivity activity, String key, Object value, Runnable body) {
        Object properties = ReflectionHelpers.getField(activity.getProperties(), "mSharedProperties");
        Map<String, Object> values = ReflectionHelpers.getField(properties, "mMap");
        Object previous = values.put(key, value);
        try {
            body.run();
        } finally {
            if (previous == null) values.remove(key); else values.put(key, previous);
        }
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
        withProperty(activity, TermuxPropertyConstants.KEY_SHOW_SOFT_KEYBOARD_ON_NAVIGATION, true, () -> {
            idle();
            assertTrue(imeRequested(activity));
            publishIme(activity, true);
            key(activity, activity.getString(com.termux.shared.R.string.extra_keyboard)).performClick();
            assertFalse(imeRequested(activity));
            controller.pause().stop().restart().start().resume().visible().windowFocusChanged(true);
            idle();
            assertTrue(imeRequested(activity));
        });
    }

    @Test public void startupHideAndDisabledKeyboardPreferencesRemainEffective() {
        session("one");
        ActivityController<TermuxActivity> controller = start();
        TermuxActivity activity = controller.get();
        withProperty(activity, TermuxPropertyConstants.KEY_HIDE_SOFT_KEYBOARD_ON_STARTUP, true, () -> {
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
                activity.getPreferences().setSoftKeyboardEnabled(true);
            }
        });
    }

    @Test public void enableDisableKeyboardControlStillWorksAcrossReturn() {
        session("one");
        ActivityController<TermuxActivity> controller = start();
        TermuxActivity activity = controller.get();
        withProperty(activity, TermuxPropertyConstants.KEY_SOFT_KEYBOARD_TOGGLE_BEHAVIOUR,
            TermuxPropertyConstants.IVALUE_SOFT_KEYBOARD_TOGGLE_BEHAVIOUR_ENABLE_DISABLE, () -> {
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
                activity.getPreferences().setSoftKeyboardEnabled(true);
            }
        });
    }

    @Test public void keyboardControlCancelsPendingAutomaticShow() {
        session("one");
        TermuxActivity activity = start().get();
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
        TermuxActivity activity = start().get();
        activity.getWindow().getInsetsController().show(WindowInsets.Type.ime());
        publishIme(activity, true);
        activity.getWindow().getInsetsController().hide(WindowInsets.Type.ime());
        publishIme(activity, false);
        idle();
        assertFalse(imeRequested(activity));
    }
}
