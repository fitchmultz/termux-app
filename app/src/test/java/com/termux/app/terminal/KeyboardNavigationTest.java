package com.termux.app.terminal;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.widget.EditText;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.app.TermuxApplication;
import com.termux.app.TermuxService;
import com.termux.app.terminal.io.TermuxTerminalExtraKeys;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_SERVICE;
import com.termux.shared.termux.extrakeys.ExtraKeysConstants;
import com.termux.shared.termux.extrakeys.ExtraKeysInfo;
import com.termux.shared.termux.settings.properties.TermuxPropertyConstants;
import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;

import org.junit.Test;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.Assert.*;

public class KeyboardNavigationTest extends KeyboardNavigationFixture {
    private void tap(TerminalView terminal, int row, int source) {
        tap(terminal, row, source, 2.5f * terminal.mRenderer.getFontWidth());
    }

    private void tap(TerminalView terminal, int row, int source, float x) {
        long now = SystemClock.uptimeMillis();
        float y = terminal.getPointY(row + 1) - 1;
        for (int action : new int[]{MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP}) {
            MotionEvent event = MotionEvent.obtain(now, now + action, action, x, y, 0);
            event.setSource(source);
            terminal.dispatchTouchEvent(event);
            event.recycle();
        }
    }

    @Test public void piEditorTapsRouteKeyboardWithoutConsumingMouseReports() {
        TerminalSession session = session("Pi");
        TermuxActivity activity = start().get();
        idle();
        TerminalView terminal = activity.getTerminalView();
        activity.getWindow().getInsetsController().hide(WindowInsets.Type.ime());
        publishIme(activity, false);
        String border = "─".repeat(session.getEmulator().getColumns());
        byte[] frame = ("\033[?1049h\033[?1000h\033[?1006h\033[?25l\033[2;1HTranscript\033[3;1H  Reply"
            + "\033[4;1H" + border + "\033[5;1H> \033[7m \033[0m"
            + "\033[6;1H" + border + "\033[7;1HAutocomplete\033[5;3H").getBytes(StandardCharsets.UTF_8);
        session.getEmulator().append(frame, frame.length);

        activity.getTermuxTerminalViewClient().setSoftKeyboardState(false, false);
        tap(terminal, 1, InputDevice.SOURCE_TOUCHSCREEN);
        idle();
        assertFalse(imeRequested(activity));
        assertEquals("\033[<0;3;2M\033[<0;3;2m", input(session));
        tap(terminal, 4, InputDevice.SOURCE_TOUCHSCREEN);
        assertTrue(imeRequested(activity));
        assertEquals("\033[<0;3;5M\033[<0;3;5m", input(session));
        publishIme(activity, true);
        tap(terminal, 2, InputDevice.SOURCE_TOUCHSCREEN);
        assertTrue(imeRequested(activity));
        assertEquals("\033[<0;3;3M\033[<0;3;3m", input(session));
        tap(terminal, 6, InputDevice.SOURCE_TOUCHSCREEN);
        assertTrue(imeRequested(activity));
        assertEquals("\033[<0;3;7M\033[<0;3;7m", input(session));
        tap(terminal, 1, InputDevice.SOURCE_TOUCHSCREEN);
        assertFalse(imeRequested(activity));
        assertEquals("\033[<0;3;2M\033[<0;3;2m", input(session));
        publishIme(activity, false);
        tap(terminal, 4, InputDevice.SOURCE_MOUSE);
        assertFalse(imeRequested(activity));
        assertEquals("\033[<0;3;5M\033[<0;3;5m", input(session));
        tap(terminal, 2, InputDevice.SOURCE_TOUCHSCREEN);
        assertTrue(imeRequested(activity));
        activity.getWindow().getInsetsController().hide(WindowInsets.Type.ime());
        assertFalse(imeRequested(activity));
        tap(terminal, 4, InputDevice.SOURCE_TOUCHSCREEN,
            (session.getEmulator().getColumns() + 0.01f) * terminal.mRenderer.getFontWidth());
        assertTrue(imeRequested(activity));
    }

    @Test public void trackedLinksFocusKeyboardWithoutOpeningUrlsEvenWhenUrlOpeningIsEnabled() {
        TerminalSession session = session("Pi");
        TermuxActivity activity = start().get();
        idle();
        Object properties = ReflectionHelpers.getField(activity.getProperties(), "mSharedProperties");
        Map<String, Object> values = ReflectionHelpers.getField(properties, "mMap");
        String key = TermuxPropertyConstants.KEY_TERMINAL_ONCLICK_URL_OPEN;
        Object previous = values.put(key, true);
        try {
            byte[] frame = ("\033[?1000h\033[?1006h\033[Hhttps://ordinary.example"
                + "\033[2;1H\033]8;;https://linked.example\033\\label\033]8;;\033\\").getBytes(StandardCharsets.UTF_8);
            session.getEmulator().append(frame, frame.length);
            activity.getWindow().getInsetsController().hide(WindowInsets.Type.ime());
            publishIme(activity, false);
            assertFalse(imeRequested(activity));
            tap(activity.getTerminalView(), 0, InputDevice.SOURCE_TOUCHSCREEN);
            tap(activity.getTerminalView(), 1, InputDevice.SOURCE_TOUCHSCREEN);
            assertTrue(imeRequested(activity));
            assertEquals("\033[<0;3;1M\033[<0;3;1m\033[<0;3;2M\033[<0;3;2m", input(session));
            assertNull(Shadows.shadowOf(activity).getNextStartedActivity());
        } finally {
            if (previous == null) values.remove(key); else values.put(key, previous);
        }
    }

    @Test public void plainShellTapStillOpensKeyboardWithoutMouseReports() {
        TerminalSession session = session("shell");
        TermuxActivity activity = start().get();
        idle();
        activity.getWindow().getInsetsController().hide(WindowInsets.Type.ime());
        publishIme(activity, false);
        assertFalse(imeRequested(activity));
        tap(activity.getTerminalView(), 1, InputDevice.SOURCE_MOUSE);
        assertFalse(imeRequested(activity));
        tap(activity.getTerminalView(), 1, InputDevice.SOURCE_TOUCHSCREEN);
        assertTrue(imeRequested(activity));
        assertEquals("", input(session));
    }

    @Test public void untrackedPhysicalMouseClickStillOpensLinksWithoutShowingKeyboard() {
        TerminalSession session = session("shell");
        TermuxActivity activity = start().get();
        idle();
        Object properties = ReflectionHelpers.getField(activity.getProperties(), "mSharedProperties");
        Map<String, Object> values = ReflectionHelpers.getField(properties, "mMap");
        String key = TermuxPropertyConstants.KEY_TERMINAL_ONCLICK_URL_OPEN;
        Object previous = values.put(key, true);
        try {
            byte[] frame = ("\033[Hhttps://ordinary.example"
                + "\033[2;1H\033]8;;https://linked.example\033\\label\033]8;;\033\\").getBytes(StandardCharsets.UTF_8);
            session.getEmulator().append(frame, frame.length);
            activity.getWindow().getInsetsController().hide(WindowInsets.Type.ime());
            publishIme(activity, false);
            assertFalse(imeRequested(activity));
            tap(activity.getTerminalView(), 0, InputDevice.SOURCE_MOUSE);
            Intent first = Shadows.shadowOf(activity).getNextStartedActivity();
            assertNotNull(first);
            assertEquals("https://ordinary.example", first.getDataString());
            assertFalse(imeRequested(activity));
            tap(activity.getTerminalView(), 1, InputDevice.SOURCE_MOUSE);
            Intent second = Shadows.shadowOf(activity).getNextStartedActivity();
            assertNotNull(second);
            assertEquals("https://linked.example", second.getDataString());
            assertFalse(imeRequested(activity));
        } finally {
            if (previous == null) values.remove(key); else values.put(key, previous);
        }
    }

    @Test public void composeOwnsEditingPasteAndMacrosUntilTheTerminalIsFocused() throws Exception {
        TerminalSession terminal = session("shell");
        TermuxActivity activity = start().get();
        activity.toggleTerminalToolbarTextInput();
        idle();
        EditText editor = activity.findViewById(R.id.terminal_toolbar_stacked_text_input);
        assertTrue(editor.hasFocus());
        editor.setText("abc");
        editor.setSelection(2);
        TermuxTerminalExtraKeys keys = activity.getTermuxTerminalExtraKeys();
        keys.onTerminalExtraKeyButtonClick(null, "LEFT", false, false, false, false);
        assertEquals(1, editor.getSelectionStart());
        keys.onTerminalExtraKeyButtonClick(null, "DEL", false, false, false, false);
        keys.onTerminalExtraKeyButtonClick(null, "BACKSPACE", false, false, false, false);
        assertEquals("c", editor.getText().toString());
        keys.onTerminalExtraKeyButtonClick(null, "END", false, false, false, false);
        keys.onTerminalExtraKeyButtonClick(null, "TAB", false, false, false, false);
        keys.onTerminalExtraKeyButtonClick(null, "ENTER", false, false, false, false);
        activity.getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("text", "paste"));
        keys.onTerminalExtraKeyButtonClick(null, "PASTE", false, false, false, false);
        assertEquals("c\t\npaste", editor.getText().toString());
        for (String key : new String[]{"UP", "DOWN", "HOME", "RIGHT", "ESC", "literal"})
            keys.onTerminalExtraKeyButtonClick(null, key, false, false, false, false);
        var macro = new ExtraKeysInfo("[[{macro:'CTRL c ENTER TEXTBAR x'}]]", "default",
            ExtraKeysConstants.CONTROL_CHARS_ALIASES).getMatrix()[0][0];
        keys.onExtraKeyButtonClick(null, macro, null);
        assertEquals("c\t\npliteralaste", editor.getText().toString());
        assertTrue(editor.hasFocus());
        assertEquals("", input(terminal));
        key(activity, "CTRL").performClick();
        activity.getTerminalView().requestFocus();
        assertTrue(activity.isEvidenceDockVisible());
        keys.onTerminalExtraKeyButtonClick(null, "x", false, false, false, false);
        assertEquals("x", input(terminal));
    }

    @Test public void typingCheckpointsBeforeStopAndCloseDoesNotWaitForTheNextTimer() {
        TerminalSession terminal = session("one");
        TermuxActivity activity = start().get();
        activity.toggleTerminalToolbarTextInput();
        EditText editor = activity.getFocusedComposeEditor();
        EvidenceStore store = ((TermuxApplication) app).getEvidenceStore();
        editor.setText("typing");
        editor.append(" more");
        idle();
        store.flush();
        assertEquals("typing more", new EvidenceStore(app).get(terminal.mHandle).text);
        editor.append(" again");
        activity.toggleTerminalToolbarTextInput();
        store.flush();
        assertEquals("typing more again", new EvidenceStore(app).get(terminal.mHandle).text);
    }

    @Test public void pairedFocusSkipsUnrelatedSessionsWithoutLosingMaximizationOrDrafts() {
        TerminalSession a = session("A"), b = session("B"), c = session("C");
        TermuxActivity activity = start().get();
        TerminalPaneLayout panes = activity.getTerminalPanes();
        panes.openBeside(a);
        activity.toggleTerminalToolbarTextInput();
        activity.getFocusedComposeEditor().setText("draft A");
        activity.toggleTerminalToolbarTextInput();
        panes.toggleMaximize();
        byte[] history = "line\r\n".repeat(180).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        a.getEmulator().append(history, history.length);
        activity.getTerminalView().setTopRow(-3);
        activity.findViewById(R.id.terminal_session_title).performClick();
        assertSame(c, activity.getCurrentSession());
        assertFalse(panes.isShowingBoth());
        assertTrue(activity.dispatchKeyEvent(new KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_TAB, 0,
            KeyEvent.META_CTRL_ON | KeyEvent.META_ALT_ON)));
        assertSame(a, activity.getCurrentSession());
        assertTrue(panes.saveState().getBoolean("maximized"));
        assertEquals(-3, activity.getTerminalView().getTopRow());
        assertEquals("draft A", ((EditText) activity.findViewById(R.id.terminal_toolbar_stacked_text_input)).getText().toString());
        activity.getTermuxTerminalExtraKeys().onTerminalExtraKeyButtonClick(null,
            TermuxTerminalExtraKeys.ACTION_FOCUS_PAIRED, false, false, false, false);
        assertSame(c, activity.getCurrentSession());
        assertSame(a, panes.getTerminals()[1].getCurrentSession());
        assertEquals("", input(b));
        assertEquals("", input(c));
    }

    @Test public void detachedPluginSwitchOverridesTheSavedActivePaneOnlyOnce() {
        TerminalSession a = session("A"), c = session("C");
        ActivityController<TermuxActivity> controller = start();
        TermuxActivity activity = controller.get();
        activity.getTerminalPanes().openBeside(a);
        TermuxService service = activity.getTermuxService();
        Bundle saved = new Bundle();
        controller.pause().stop().saveInstanceState(saved);
        service.unsetTermuxTerminalSessionClient();
        ReflectionHelpers.callInstanceMethod(service, "handleSessionAction",
            ClassParameter.from(int.class, TERMUX_SERVICE.VALUE_EXTRA_SESSION_ACTION_SWITCH_TO_NEW_SESSION_AND_DONT_OPEN_ACTIVITY),
            ClassParameter.from(TerminalSession.class, c));
        try (ActivityController<TermuxActivity> replacement = org.robolectric.Robolectric.buildActivity(TermuxActivity.class).setup(saved)) {
            assertSame(c, replacement.get().getCurrentSession());
            assertTrue(replacement.get().getTerminalPanes().isPaired());
            replacement.get().getTerminalPanes().focusPairedPane();
            assertSame(a, replacement.get().getCurrentSession());
            replacement.recreate();
            assertSame(a, replacement.get().getCurrentSession());
        }
    }

    @Test public void retainedBackgroundFailureChangesOnlyTheQuietOngoingNotificationAndTapInspectsIt() {
        TerminalSession failed = session("failed"), active = session("active");
        ActivityController<TermuxActivity> controller = start();
        TermuxActivity activity = controller.get();
        TermuxService service = activity.getTermuxService();
        NotificationManager manager = app.getSystemService(NotificationManager.class);
        assertEquals(NotificationManager.IMPORTANCE_LOW,
            manager.getNotificationChannel(TermuxConstants.TERMUX_APP_NOTIFICATION_CHANNEL_ID).getImportance());
        assertSame(active, activity.getCurrentSession());
        TestSessions.markShell(failed, -1);
        ReflectionHelpers.setField(failed, "mShellExitStatus", 7);
        service.onTerminalSessionFinished(failed);
        Notification notification = Shadows.shadowOf(manager).getNotification(TermuxConstants.TERMUX_APP_NOTIFICATION_ID);
        assertTrue(notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains("exited (7)"));
        assertTrue((notification.flags & Notification.FLAG_ONLY_ALERT_ONCE) != 0);
        assertNull(notification.sound);
        assertNull(notification.vibrate);
        Intent tap = new Intent(Shadows.shadowOf(notification.contentIntent).getSavedIntent());
        controller.newIntent(tap);
        assertSame(failed, activity.getCurrentSession());
        assertSame(failed, service.getTerminalSessionForHandle(failed.mHandle));
        Notification cleared = Shadows.shadowOf(manager).getNotification(TermuxConstants.TERMUX_APP_NOTIFICATION_ID);
        assertFalse(cleared.extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains("exited"));
    }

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

    @Test public void composeExtraKeysGuardUnsetSelectionAndFocusLossClearsVirtualModifiers() {
        TerminalSession terminal = session("one");
        TermuxActivity activity = start().get();
        activity.toggleTerminalToolbarTextInput();
        EditText editor = activity.getFocusedComposeEditor();
        editor.setText("draft");
        android.text.Selection.removeSelection(editor.getText());
        assertEquals(-1, editor.getSelectionStart());
        TermuxTerminalExtraKeys keys = activity.getTermuxTerminalExtraKeys();
        keys.onTerminalExtraKeyButtonClick(null, "ENTER", false, false, false, false);
        android.text.Selection.removeSelection(editor.getText());
        keys.onTerminalExtraKeyButtonClick(null, "TAB", false, false, false, false);
        assertEquals("draft\n\t", editor.getText().toString());

        TermuxTerminalViewClient client = activity.getTermuxTerminalViewClient();
        client.onKeyDown(KeyEvent.KEYCODE_VOLUME_DOWN, new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN), terminal);
        client.onKeyDown(KeyEvent.KEYCODE_VOLUME_UP, new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP), terminal);
        assertTrue(client.readControlKey());
        assertTrue(client.mVirtualFnKeyDown);
        client.onWindowFocusChanged(false);
        assertFalse(client.readControlKey());
        assertFalse(client.mVirtualFnKeyDown);

        client.onKeyDown(KeyEvent.KEYCODE_VOLUME_DOWN, new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN), terminal);
        client.onPause();
        assertFalse(client.readControlKey());
    }
}
