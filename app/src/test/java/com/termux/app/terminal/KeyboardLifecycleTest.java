package com.termux.app.terminal;

import android.content.Context;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.InputMethodManager;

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
    @Test public void returnThroughActivityLifecycleKeepsKeyboardHidden() {
        TerminalSession terminal = session("one");
        ActivityController<TermuxActivity> controller = start();
        TermuxActivity activity = controller.get();
        TestActivities.size(activity.findViewById(com.termux.R.id.activity_termux_root_view), 900, 650);
        InputMethodManager input = (InputMethodManager) activity.getSystemService(Context.INPUT_METHOD_SERVICE);
        idle();
        assertTrue(Shadows.shadowOf(input).isSoftInputVisible());
        key(activity, activity.getString(com.termux.shared.R.string.extra_keyboard)).performClick();
        assertFalse(Shadows.shadowOf(input).isSoftInputVisible());
        controller.pause().resume().visible().windowFocusChanged(true);
        idle();
        assertFalse(Shadows.shadowOf(input).isSoftInputVisible());
        assertTrue(activity.getTerminalView().hasFocus());
        controller.pause().stop().restart().start().resume().visible().windowFocusChanged(true);
        idle();
        assertFalse(Shadows.shadowOf(input).isSoftInputVisible());
        assertTrue(activity.getTerminalView().hasFocus());
        assertTrue(activity.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)));
        assertEquals("a", input(terminal));
        key(activity, activity.getString(com.termux.shared.R.string.extra_keyboard)).performClick();
        assertTrue(Shadows.shadowOf(input).isSoftInputVisible());
        controller.pause().resume().visible().windowFocusChanged(true);
        idle();
        assertFalse(Shadows.shadowOf(input).isSoftInputVisible());
        key(activity, activity.getString(com.termux.shared.R.string.extra_keyboard)).performClick();
        assertTrue(Shadows.shadowOf(input).isSoftInputVisible());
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
            InputMethodManager input = (InputMethodManager) activity.getSystemService(Context.INPUT_METHOD_SERVICE);
            idle();
            assertTrue(Shadows.shadowOf(input).isSoftInputVisible());
            key(activity, activity.getString(com.termux.shared.R.string.extra_keyboard)).performClick();
            assertFalse(Shadows.shadowOf(input).isSoftInputVisible());
            controller.pause().stop().restart().start().resume().visible().windowFocusChanged(true);
            idle();
            assertTrue(Shadows.shadowOf(input).isSoftInputVisible());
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
            InputMethodManager input = (InputMethodManager) activity.getSystemService(Context.INPUT_METHOD_SERVICE);
            idle();
            controller.pause().stop().restart().start().resume().visible().windowFocusChanged(true);
            idle();
            assertFalse(Shadows.shadowOf(input).isSoftInputVisible());
            key(activity, activity.getString(com.termux.shared.R.string.extra_keyboard)).performClick();
            assertTrue(Shadows.shadowOf(input).isSoftInputVisible());
            controller.pause().stop().restart().start().resume().visible().windowFocusChanged(true);
            idle();
            assertFalse(Shadows.shadowOf(input).isSoftInputVisible());
            activity.getPreferences().setSoftKeyboardEnabled(false);
            controller.pause().resume().visible().windowFocusChanged(true);
            key(activity, activity.getString(com.termux.shared.R.string.extra_keyboard)).performClick();
            assertFalse(Shadows.shadowOf(input).isSoftInputVisible());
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
            InputMethodManager input = (InputMethodManager) activity.getSystemService(Context.INPUT_METHOD_SERVICE);
            idle();
            key(activity, activity.getString(com.termux.shared.R.string.extra_keyboard)).performClick();
            assertFalse(activity.getPreferences().isSoftKeyboardEnabled());
            assertFalse(Shadows.shadowOf(input).isSoftInputVisible());
            controller.pause().stop().restart().start().resume().visible().windowFocusChanged(true);
            idle();
            assertFalse(activity.getPreferences().isSoftKeyboardEnabled());
            assertFalse(Shadows.shadowOf(input).isSoftInputVisible());
            key(activity, activity.getString(com.termux.shared.R.string.extra_keyboard)).performClick();
            idle();
            assertTrue(activity.getPreferences().isSoftKeyboardEnabled());
            assertTrue(Shadows.shadowOf(input).isSoftInputVisible());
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
        InputMethodManager input = (InputMethodManager) activity.getSystemService(Context.INPUT_METHOD_SERVICE);
        input.showSoftInput(activity.getTerminalView(), 0);
        key(activity, activity.getString(com.termux.shared.R.string.extra_keyboard)).performClick();
        assertFalse(Shadows.shadowOf(input).isSoftInputVisible());
        idle();
        assertFalse(Shadows.shadowOf(input).isSoftInputVisible());
    }

    @Test
    public void hidingKeyboardCancelsPendingAutomaticShow() {
        session("one");
        ActivityController<TermuxActivity> controller = start();
        TermuxActivity activity = controller.get();
        InputMethodManager input = (InputMethodManager) activity.getSystemService(Context.INPUT_METHOD_SERVICE);
        View root = activity.findViewById(com.termux.R.id.activity_termux_root_view);
        input.showSoftInput(activity.getTerminalView(), 0);
        root.dispatchApplyWindowInsets(new WindowInsets.Builder().setVisible(WindowInsets.Type.ime(), true).build());
        input.hideSoftInputFromWindow(activity.getTerminalView().getWindowToken(), 0);
        root.dispatchApplyWindowInsets(new WindowInsets.Builder().setVisible(WindowInsets.Type.ime(), false).build());
        idle();
        assertFalse(Shadows.shadowOf(input).isSoftInputVisible());
    }
}
