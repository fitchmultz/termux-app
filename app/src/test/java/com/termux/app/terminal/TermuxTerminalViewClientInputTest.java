package com.termux.app.terminal;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.widget.EditText;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.app.terminal.io.TerminalToolbarViewPager;
import com.termux.app.terminal.io.TermuxTerminalExtraKeys;
import com.termux.shared.termux.extrakeys.ExtraKeysConstants;
import com.termux.shared.termux.settings.properties.TermuxPropertyConstants;
import com.termux.terminal.TerminalSession;

import org.junit.Test;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.shadows.ShadowDialog;
import org.robolectric.util.ReflectionHelpers;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.Assert.*;

public class TermuxTerminalViewClientInputTest extends KeyboardNavigationFixture {

    private void attachServiceRemovalClient(TermuxActivity activity, TerminalSession session) {
        var service = activity.getTermuxService();
        ReflectionHelpers.setField(service.getTermuxSessionForTerminalSession(session), "mTermuxSessionClient", service);
    }

    private static void withSharedProperty(TermuxActivity activity, String key, Object value, Runnable action) {
        Object properties = ReflectionHelpers.getField(activity.getProperties(), "mSharedProperties");
        Map<String, Object> values = ReflectionHelpers.getField(properties, "mMap");
        Object previous = values.put(key, value);
        try {
            action.run();
        } finally {
            if (previous == null) values.remove(key); else values.put(key, previous);
        }
    }

    @Test public void ctrlAltShortcutRepeatsAreConsumedWithoutRefiringWhileUnknownRepeatsPassThrough() {
        TerminalSession first = session("one");
        TerminalSession second = session("two");
        TermuxActivity activity = start().visible().get();
        idle();
        TermuxTerminalViewClient client = activity.getTermuxTerminalViewClient();
        activity.getTermuxTerminalSessionClient().setCurrentSession(first);
        int modifiers = KeyEvent.META_CTRL_ON | KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON;

        // Ctrl+Alt+N switches once on press; repeat is consumed without switching again.
        assertTrue(client.onKeyDown(KeyEvent.KEYCODE_N, new KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_N, 0, modifiers), first));
        assertSame(second, activity.getCurrentSession());
        assertTrue(client.onKeyDown(KeyEvent.KEYCODE_N, new KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_N, 1, modifiers), second));
        assertSame("Repeat of Ctrl+Alt+N must not switch again", second, activity.getCurrentSession());

        // Ctrl+Alt+V pastes once on press; repeat is consumed without pasting again.
        activity.getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("clip", "hello"));
        assertTrue(client.onKeyDown(KeyEvent.KEYCODE_V, new KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_V, 0, modifiers), second));
        assertEquals("hello", input(second));
        assertTrue(client.onKeyDown(KeyEvent.KEYCODE_V, new KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_V, 1, modifiers), second));
        assertEquals("Repeat of Ctrl+Alt+V must not paste again", "", input(second));

        // Ctrl+Alt+R opens rename dialog once on press; repeat after dismiss does not reopen it.
        ShadowDialog.reset();
        assertTrue(client.onKeyDown(KeyEvent.KEYCODE_R, new KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_R, 0, modifiers), second));
        AlertDialog renameDialog = (AlertDialog) ShadowDialog.getLatestDialog();
        assertNotNull(renameDialog);
        assertTrue(renameDialog.isShowing());
        renameDialog.dismiss();
        ShadowDialog.reset();
        assertTrue(client.onKeyDown(KeyEvent.KEYCODE_R, new KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_R, 1, modifiers), second));
        assertNull("Repeat of Ctrl+Alt+R must not reopen rename dialog", ShadowDialog.getLatestDialog());

        // Ctrl+Alt+Minus changes font size once on press; repeat is consumed without further shrinking.
        float beforeSp = activity.getTerminalPanes().getFontSizeSp(activity.getTerminalView());
        assertTrue(client.onKeyDown(KeyEvent.KEYCODE_MINUS, new KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MINUS, 0, modifiers), second));
        float afterPressSp = activity.getTerminalPanes().getFontSizeSp(activity.getTerminalView());
        assertTrue("Initial Ctrl+Alt+- must shrink font size", afterPressSp < beforeSp);
        assertTrue(client.onKeyDown(KeyEvent.KEYCODE_MINUS, new KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MINUS, 1, modifiers), second));
        assertEquals("Repeat of Ctrl+Alt+- must not shrink font size again",
            afterPressSp, activity.getTerminalPanes().getFontSizeSp(activity.getTerminalView()), 0.001f);

        // Ctrl+Alt+C repeat is consumed without creating a session.
        int sessionsBefore = activity.getTermuxService().getTermuxSessionsSize();
        assertTrue(client.onKeyDown(KeyEvent.KEYCODE_C, new KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_C, 1, modifiers), second));
        assertEquals("Repeat of Ctrl+Alt+C must not create a session", sessionsBefore, activity.getTermuxService().getTermuxSessionsSize());

        // Unrecognized Ctrl+Alt+X repeat remains unconsumed so it passes through to the terminal.
        assertFalse(client.onKeyDown(KeyEvent.KEYCODE_X, new KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_X, 1, modifiers), second));
    }

    @Test public void imeCommittedEnterDismissesFinishedSessionConsistentlyWithHardwareEnter() {
        record EnterCase(int codePoint, boolean ctrlDown) {}
        List<EnterCase> cases = List.of(
            new EnterCase('\r', false),
            new EnterCase('\n', false),
            new EnterCase('j', true),
            new EnterCase('m', true));
        TerminalSession imeTarget = session("ime");
        TerminalSession survivor = session("survivor");
        TermuxActivity activity = start().visible().get();
        idle();
        attachServiceRemovalClient(activity, imeTarget);
        attachServiceRemovalClient(activity, survivor);
        TermuxTerminalViewClient client = activity.getTermuxTerminalViewClient();

        // Real IME commitText("\n", 1) path through TerminalView (reverses \n -> \r -> 'm' with ctrlDown=true).
        activity.getTermuxTerminalSessionClient().setCurrentSession(imeTarget);
        TestSessions.markShell(imeTarget, -1);
        assertFalse("Plain 'm' without Ctrl must not dismiss finished session", client.onCodePoint('m', false, imeTarget));
        assertEquals(2, activity.getTermuxService().getTermuxSessionsSize());
        InputConnection ic = activity.getTerminalView().onCreateInputConnection(new EditorInfo());
        assertTrue(ic.commitText("\n", 1));
        assertEquals("IME commitText(\"\\n\") must remove finished session", 1, activity.getTermuxService().getTermuxSessionsSize());

        // Direct \r, \n, Ctrl+j, and Ctrl+m all dismiss a finished session.
        for (EnterCase enter : cases) {
            TerminalSession finished = session("enter-" + enter.codePoint());
            attachServiceRemovalClient(activity, finished);
            TestSessions.markShell(finished, -1);
            assertTrue(client.onCodePoint(enter.codePoint(), enter.ctrlDown(), finished));
            assertEquals(1, activity.getTermuxService().getTermuxSessionsSize());
        }

        // Finished-session IME Enter also removes the session when virtual Fn (Volume-Up) is latched.
        TerminalSession fnTarget = session("fn");
        attachServiceRemovalClient(activity, fnTarget);
        TestSessions.markShell(fnTarget, -1);
        client.mVirtualFnKeyDown = true;
        try {
            assertTrue(client.onCodePoint('m', true, fnTarget));
            assertEquals("Latched virtual Fn must not block finished-session IME Enter removal",
                1, activity.getTermuxService().getTermuxSessionsSize());
        } finally {
            client.mVirtualFnKeyDown = false;
        }

        // Running session is never removed by Ctrl+m or \r.
        assertFalse(client.onCodePoint('m', true, survivor));
        assertFalse(client.onCodePoint('\r', false, survivor));
        assertEquals(1, activity.getTermuxService().getTermuxSessionsSize());
    }

    @Test public void latchedVirtualFnAgainstNullEmulatorDoesNotThrowNpe() {
        TerminalSession s = session("one");
        TermuxActivity activity = start().visible().get();
        idle();
        ReflectionHelpers.setField(s, "mEmulator", null);
        TermuxTerminalViewClient client = activity.getTermuxTerminalViewClient();
        client.mVirtualFnKeyDown = true;
        // 'w' -> DPAD_UP (keyCode), 'h' -> '~' (codePoint), 'b' -> Alt+b (codePoint with altDown).
        for (int ch : new int[]{'w', 'h', 'b'}) {
            assertTrue(client.onCodePoint(ch, false, s));
        }
    }

    @Test public void showKeyboardAfterTapCancelsPendingStartupAutoShow() {
        session("one");
        TermuxActivity activity = start().visible().get();
        // Do NOT call idle(): the 300ms startup showRunnable is still pending on TerminalView.
        long now = SystemClock.uptimeMillis();
        MotionEvent tap = MotionEvent.obtain(now, now, MotionEvent.ACTION_UP, 10f, 10f, 0);
        tap.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        try {
            activity.getTermuxTerminalViewClient().onSingleTapUp(tap);
        } finally {
            tap.recycle();
        }
        assertTrue("Tap immediately requests keyboard", imeRequested(activity));

        // User hides keyboard before IME visibility has toggled true -> false.
        activity.getWindow().getInsetsController().hide(WindowInsets.Type.ime());
        assertFalse(imeRequested(activity));

        // Advancing past the 300ms startup delay must NOT reopen the keyboard.
        idle();
        assertFalse("Pending 300ms startup show must have been cancelled by showKeyboardAfterTap", imeRequested(activity));
    }

    @Test public void pauseStopDestroyAndWindowFocusLossCancelPendingKeyboardShow() {
        session("one");
        TermuxActivity activity = start().visible().get();
        record Event(String label, Consumer<TermuxTerminalViewClient> trigger) {}
        List<Event> events = List.of(
            new Event("onPause", TermuxTerminalViewClient::onPause),
            new Event("onWindowFocusChanged(false)", c -> c.onWindowFocusChanged(false)),
            new Event("onStop", TermuxTerminalViewClient::onStop),
            new Event("onDestroy", TermuxTerminalViewClient::onDestroy));

        withSharedProperty(activity, TermuxPropertyConstants.KEY_SHOW_SOFT_KEYBOARD_ON_NAVIGATION, true, () -> {
            TermuxTerminalViewClient client = activity.getTermuxTerminalViewClient();
            idle();
            activity.getWindow().getInsetsController().hide(WindowInsets.Type.ime());
            assertFalse(imeRequested(activity));
            for (Event event : events) {
                client.setSoftKeyboardState(false, false);
                event.trigger().accept(client);
                idle();
                assertFalse(event.label() + " must cancel pending delayed show", imeRequested(activity));
            }
        });
    }

    @Test public void startupHideClearsIgnoreNextShowWhenAlreadyFocusedAndNeverBlocksCompose() {
        session("one");
        ActivityController<TermuxActivity> controller = start();
        TermuxActivity activity = controller.visible().get();
        withSharedProperty(activity, TermuxPropertyConstants.KEY_HIDE_SOFT_KEYBOARD_ON_STARTUP, true, () -> {
            idle();
            // Warm return while terminal is ALREADY focused: requestFocus() emits no focus-change event.
            controller.pause().stop().restart().start().resume().visible().windowFocusChanged(true);
            idle();
            assertTrue(activity.getTerminalView().hasFocus());
            assertFalse("Keyboard stays hidden on startup return", imeRequested(activity));

            // Tapping Compose must still open the keyboard instead of having ignoreNextShow swallow it.
            activity.toggleTerminalToolbarTextInput();
            idle();
            assertNotNull("Compose editor must be focused", activity.getFocusedComposeEditor());
            assertTrue("Tapping Compose after startup hide must open soft keyboard", imeRequested(activity));

            // Warm return while Compose was focused: startup moves focus back to terminal pane and stays hidden,
            // then tapping Compose again still opens the keyboard.
            controller.pause().stop().restart().start().resume().visible().windowFocusChanged(true);
            idle();
            assertTrue(activity.getTerminalView().hasFocus());
            assertFalse("Startup return from Compose keeps keyboard hidden on terminal pane", imeRequested(activity));

            activity.findViewById(R.id.terminal_toolbar_stacked_text_input).requestFocus();
            idle();
            assertTrue("Focusing Compose after startup pane focus must open soft keyboard", imeRequested(activity));
        });
    }

    @Test public void toolbarViewPagerAlwaysSetsMeasuredDimensionWhenShrinkingBelowClusterWidth() {
        session("one");
        TermuxActivity activity = start().visible().get();
        idle();
        View root = activity.findViewById(R.id.activity_termux_root_view);
        TerminalToolbarViewPager pager = (TerminalToolbarViewPager) activity.getTerminalToolbarViewPager();
        TestActivities.size(root, 900, 650);
        assertTrue(pager.getMeasuredHeight() > 0);

        // Shrink width below extra-keys cluster width, including re-measuring with identical exact heightSpec.
        for (int narrowWidth : new int[]{240, 120, 60}) {
            TestActivities.size(root, narrowWidth, 650);
            assertTrue(pager.getMeasuredWidth() > 0 && pager.getMeasuredWidth() <= narrowWidth);
            assertTrue(pager.getMeasuredHeight() > 0);
            pager.measure(
                View.MeasureSpec.makeMeasureSpec(narrowWidth, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(pager.getMeasuredHeight(), View.MeasureSpec.EXACTLY));
            assertEquals(narrowWidth, pager.getMeasuredWidth());
            assertTrue(pager.getMeasuredHeight() > 0);
        }

        // Freshly populated pager measured directly at a narrow width with matching exact heightSpec.
        TerminalToolbarViewPager fresh = new TerminalToolbarViewPager(activity, null);
        fresh.setRowHeight(48, 2);
        fresh.setAdapter(new TerminalToolbarViewPager.PageAdapter(activity, null, true));
        fresh.measure(
            View.MeasureSpec.makeMeasureSpec(120, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(96, View.MeasureSpec.EXACTLY));
        assertEquals(120, fresh.getMeasuredWidth());
        assertEquals(96, fresh.getMeasuredHeight());
    }

    @Test public void scrollExtraKeyTogglesAutoScrollWithoutInsertingLiteralScrollIntoComposeDraft() {
        TerminalSession s = session("one");
        TermuxActivity activity = start().visible().get();
        idle();
        activity.toggleTerminalToolbarTextInput();
        EditText editor = activity.getFocusedComposeEditor();
        assertNotNull(editor);
        editor.setText("hello");
        editor.setSelection(5);

        assertFalse(s.getEmulator().isAutoScrollDisabled());
        TermuxTerminalExtraKeys keys = activity.getTermuxTerminalExtraKeys();
        keys.onTerminalExtraKeyButtonClick(null, ExtraKeysConstants.ACTION_SCROLL, false, false, false, false);
        assertTrue("SCROLL must toggle terminal auto-scroll even when compose is focused",
            s.getEmulator().isAutoScrollDisabled());
        assertEquals("SCROLL must never insert literal text into compose draft",
            "hello", editor.getText().toString());
    }

    @Test public void legacyToolbarTextInputPreservesUnsentDraftWhenRemovingFinishedSession() {
        TerminalSession finished = session("finished");
        TerminalSession running = session("running");
        TermuxActivity activity = start().visible().get();
        idle();
        attachServiceRemovalClient(activity, finished);
        attachServiceRemovalClient(activity, running);
        activity.getTermuxTerminalSessionClient().setCurrentSession(finished);

        EditText editText = new EditText(activity);
        TerminalToolbarViewPager.setupTextInput(activity, editText, "unsent draft");
        TestSessions.markShell(finished, -1);

        // Removing finished session must preserve the user's unsent draft.
        editText.onEditorAction(EditorInfo.IME_ACTION_SEND);
        assertEquals(1, activity.getTermuxService().getTermuxSessionsSize());
        assertSame(running, activity.getCurrentSession());
        assertEquals("Removing a finished session must preserve unsent draft text",
            "unsent draft", editText.getText().toString());

        // Sending to the running session admits the draft and clears the EditText.
        editText.onEditorAction(EditorInfo.IME_ACTION_SEND);
        assertEquals("unsent draft", input(running));
        assertEquals("Admitted input on a running session must clear the EditText",
            "", editText.getText().toString());
    }
}
