package com.termux.app.terminal;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;
import android.widget.EditText;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.app.TermuxActivityTestBridge;
import com.termux.app.TermuxApplication;
import com.termux.app.TermuxService;
import com.termux.app.terminal.io.TermuxTerminalExtraKeys;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_SERVICE;
import com.termux.shared.termux.extrakeys.ExtraKeysConstants;
import com.termux.shared.termux.extrakeys.ExtraKeysInfo;
import com.termux.shared.termux.settings.properties.TermuxPropertyConstants;
import com.termux.terminal.TerminalSession;

import org.junit.Test;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

import java.nio.charset.StandardCharsets;

import static org.junit.Assert.*;

public class KeyboardNavigationTest extends KeyboardNavigationFixture {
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
        byte[] history = "line\r\n".repeat(180).getBytes(StandardCharsets.UTF_8);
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
        assertSame(active, activity.getCurrentSession());
        TestSessions.markShell(failed, -1);
        ReflectionHelpers.setField(failed, "mShellExitStatus", 7);
        service.onTerminalSessionFinished(failed);
        Notification notification = Shadows.shadowOf(manager).getNotification(TermuxConstants.TERMUX_APP_NOTIFICATION_ID);
        assertTrue(notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains("exited (7)"));
        assertTrue((notification.flags & Notification.FLAG_ONLY_ALERT_ONCE) != 0);
        var channel = manager.getNotificationChannel(notification.getChannelId());
        assertEquals(NotificationManager.IMPORTANCE_LOW, channel.getImportance());
        assertFalse(channel.shouldVibrate());
        Intent tap = new Intent(Shadows.shadowOf(notification.contentIntent).getSavedIntent());
        controller.newIntent(tap);
        assertSame(failed, activity.getCurrentSession());
        assertSame(failed, service.getTerminalSessionForHandle(failed.mHandle));
        Notification cleared = Shadows.shadowOf(manager).getNotification(TermuxConstants.TERMUX_APP_NOTIFICATION_ID);
        assertFalse(cleared.extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains("exited"));
    }

    static void openPairedPanes(TermuxActivity activity, TerminalSession first) {
        View root = activity.findViewById(com.termux.R.id.activity_termux_root_view);
        TestActivities.size(root, 900, 650);
        activity.getTerminalPanes().openBeside(first);
        TestActivities.size(root, 900, 650);
    }

    @Test public void nextPreservesKeyboardVisibilityAcrossExistingPanes() {
        TerminalSession first = session("one"), second = session("two");
        TermuxActivity activity = start().get();
        openPairedPanes(activity, first);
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

        // Hiding the startup keyboard must leave IME inset handling to the activity.
        com.termux.shared.view.KeyboardUtils.useImeInsetsForLayout(activity);
        com.termux.shared.view.KeyboardUtils.setSoftKeyboardAlwaysHiddenFlags(activity);
        int softInputMode = activity.getWindow().getAttributes().softInputMode;
        assertEquals(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN,
            softInputMode & android.view.WindowManager.LayoutParams.SOFT_INPUT_MASK_STATE);
        assertEquals(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING,
            softInputMode & android.view.WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST);
    }

    @Test public void legacyPagerPageOnePaneSwitchKeepsHiddenKeyboardHidden() {
        TerminalSession first = session("one"), second = session("two");
        TermuxActivity activity = start().get();
        KeyboardLifecycleTest.withProperty(activity, TermuxPropertyConstants.KEY_SHOW_TERMINAL_TOOLBAR_TEXT_INPUT, false, () -> {
            androidx.viewpager.widget.ViewPager pager = activity.getTerminalToolbarViewPager();
            pager.clearOnPageChangeListeners();
            TermuxActivityTestBridge.initializeToolbar(activity);
            openPairedPanes(activity, first);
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
        });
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
