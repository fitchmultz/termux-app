package com.termux.app.terminal;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.os.Looper;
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
import com.termux.shared.activities.ReportActivity;
import com.termux.shared.termux.extrakeys.ExtraKeysConstants;
import com.termux.shared.termux.settings.properties.TermuxPropertyConstants;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;
import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;

import org.junit.Test;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.shadows.ShadowDialog;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** Falsifiable regressions for terminal view/session/toolbar client fixes (R03-1, R03-3..R03-15). */
public class TermuxTerminalClientsHardeningTest extends KeyboardNavigationFixture {

    private static final class ManualExecutorService extends AbstractExecutorService {
        private final Queue<FutureTask<?>> tasks = new ArrayDeque<>();
        private final List<FutureTask<?>> allTasks = new ArrayList<>();
        private boolean shutdown;

        @Override public void shutdown() { shutdown = true; }

        @Override public List<Runnable> shutdownNow() {
            shutdown = true;
            List<Runnable> remaining = new ArrayList<>(tasks);
            tasks.clear();
            return remaining;
        }

        @Override public boolean isShutdown() { return shutdown; }
        @Override public boolean isTerminated() { return shutdown && tasks.isEmpty(); }
        @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }

        @Override public void execute(Runnable command) {
            if (shutdown) throw new java.util.concurrent.RejectedExecutionException("shut down");
            FutureTask<?> ft = (command instanceof FutureTask) ? (FutureTask<?>) command : new FutureTask<>(command, null);
            tasks.add(ft);
            allTasks.add(ft);
        }

        int submittedCount() { return allTasks.size(); }
        FutureTask<?> lastTask() { return allTasks.isEmpty() ? null : allTasks.get(allTasks.size() - 1); }

        void runAll() {
            while (!tasks.isEmpty()) tasks.poll().run();
        }
    }

    private void attachServiceRemovalClient(TermuxActivity activity, TerminalSession session) {
        int index = activity.getTermuxService().getIndexOfSession(session);
        TermuxSession existing = manager.mTermuxSessions.get(index);
        manager.mTermuxSessions.set(index, ReflectionHelpers.callConstructor(TermuxSession.class,
            ClassParameter.from(TerminalSession.class, session),
            ClassParameter.from(com.termux.shared.shell.command.ExecutionCommand.class, existing.getExecutionCommand()),
            ClassParameter.from(TermuxSession.TermuxSessionClient.class, activity.getTermuxService()),
            ClassParameter.from(boolean.class, false)));
    }

    // R03-1: Ctrl+Alt hardware shortcuts consume repeats without re-firing actions; unrecognized keys pass through.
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

    // R03-3: IME-committed Enter (\r, \n, Ctrl+j, IME-reversed Ctrl+m) dismisses a finished session.
    @Test public void imeCommittedEnterDismissesFinishedSessionConsistentlyWithHardwareEnter() {
        TerminalSession s1 = session("s1");
        TerminalSession s2 = session("s2");
        TerminalSession s3 = session("s3");
        TerminalSession s4 = session("s4");
        TerminalSession s5 = session("s5");
        TerminalSession survivor = session("survivor");
        TermuxActivity activity = start().visible().get();
        idle();
        for (TerminalSession s : new TerminalSession[]{s1, s2, s3, s4, s5, survivor}) {
            attachServiceRemovalClient(activity, s);
        }
        TermuxTerminalViewClient client = activity.getTermuxTerminalViewClient();

        // 1. Real IME commitText("\n", 1) path through TerminalView (reverses \n -> \r -> 'm' with ctrlDown=true).
        activity.getTermuxTerminalSessionClient().setCurrentSession(s1);
        TestSessions.markShell(s1, -1);
        assertFalse("Plain 'm' without Ctrl must not dismiss finished session", client.onCodePoint('m', false, s1));
        assertEquals(6, activity.getTermuxService().getTermuxSessionsSize());

        InputConnection ic = activity.getTerminalView().onCreateInputConnection(new EditorInfo());
        assertTrue(ic.commitText("\n", 1));
        assertEquals("IME commitText(\"\\n\") must remove finished session", 5, activity.getTermuxService().getTermuxSessionsSize());

        // 2. Direct \r without ctrlDown.
        TestSessions.markShell(s2, -1);
        assertTrue(client.onCodePoint('\r', false, s2));
        assertEquals(4, activity.getTermuxService().getTermuxSessionsSize());

        // 3. Direct \n without ctrlDown.
        TestSessions.markShell(s3, -1);
        assertTrue(client.onCodePoint('\n', false, s3));
        assertEquals(3, activity.getTermuxService().getTermuxSessionsSize());

        // 4. Ctrl+j (106).
        TestSessions.markShell(s4, -1);
        assertTrue(client.onCodePoint('j', true, s4));
        assertEquals(2, activity.getTermuxService().getTermuxSessionsSize());

        // 5. Ctrl+m (109).
        TestSessions.markShell(s5, -1);
        assertTrue(client.onCodePoint('m', true, s5));
        assertEquals(1, activity.getTermuxService().getTermuxSessionsSize());

        // 6. Finished-session IME Enter also removes the session when virtual Fn (Volume-Up) is latched.
        TerminalSession s6 = session("s6");
        attachServiceRemovalClient(activity, s6);
        TestSessions.markShell(s6, -1);
        client.mVirtualFnKeyDown = true;
        try {
            assertTrue(client.onCodePoint('m', true, s6));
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

    // R03-4: Latched virtual Fn key against a session with null emulator never throws NPE.
    @Test public void latchedVirtualFnAgainstNullEmulatorDoesNotThrowNpe() {
        TerminalSession s = session("one");
        TermuxActivity activity = start().visible().get();
        idle();
        ReflectionHelpers.setField(s, "mEmulator", null);
        TermuxTerminalViewClient client = activity.getTermuxTerminalViewClient();
        client.mVirtualFnKeyDown = true;

        // resultingKeyCode != -1 ('w' -> DPAD_UP)
        assertTrue(client.onCodePoint('w', false, s));
        // resultingCodePoint != -1 ('h' -> '~')
        assertTrue(client.onCodePoint('h', false, s));
        // resultingCodePoint != -1 with altDown ('b' -> Alt+b)
        assertTrue(client.onCodePoint('b', false, s));
    }

    // R03-5: showUrlSelection with null emulator returns immediately without queuing a crashing worker.
    @Test public void showUrlSelectionWithNullEmulatorReturnsCleanlyWithoutBackgroundNpe() {
        TerminalSession s = session("one");
        TermuxActivity activity = start().visible().get();
        idle();
        ReflectionHelpers.setField(s, "mEmulator", null);
        ManualExecutorService executor = new ManualExecutorService();
        TermuxTerminalViewClient client = activity.getTermuxTerminalViewClient();
        client.setBackgroundExecutorForTesting(executor);
        ShadowDialog.reset();

        client.showUrlSelection();
        assertEquals("Null transcript must not submit background extraction", 0, executor.submittedCount());
        assertNull(ShadowDialog.getLatestDialog());
    }

    // R03-6: showUrlSelection gates dialog on foreground lifecycle + session/generation and cancels on stop/destroy.
    @Test public void showUrlSelectionGatesOnForegroundSessionAndCancelsPendingWorkOnStopDestroy() {
        TerminalSession first = session("one");
        TerminalSession second = session("two");
        ActivityController<TermuxActivity> controller = start();
        TermuxActivity activity = controller.visible().get();
        idle();
        activity.getTermuxTerminalSessionClient().setCurrentSession(first);
        byte[] line = "see https://first.example/path\r\n".getBytes(StandardCharsets.UTF_8);
        first.getEmulator().append(line, line.length);

        ManualExecutorService executor = new ManualExecutorService();
        TermuxTerminalViewClient client = activity.getTermuxTerminalViewClient();
        client.setBackgroundExecutorForTesting(executor);

        // Session switch before URL scan finishes must suppress the stale dialog.
        ShadowDialog.reset();
        client.showUrlSelection();
        assertEquals(1, executor.submittedCount());
        activity.getTermuxTerminalSessionClient().setCurrentSession(second);
        executor.runAll();
        idle();
        assertNull("Stale URL dialog from previous session must not appear", ShadowDialog.getLatestDialog());

        // Stopping while URL scan is pending cancels the future and suppresses UI display.
        activity.getTermuxTerminalSessionClient().setCurrentSession(first);
        ShadowDialog.reset();
        client.showUrlSelection();
        FutureTask<?> pending = executor.lastTask();
        assertNotNull(pending);
        assertFalse(pending.isCancelled());
        controller.pause().stop();
        assertTrue("onStop must cancel pending URL scan", pending.isCancelled());
        executor.runAll();
        idle();
        assertNull("Stopped activity must not show URL dialog", ShadowDialog.getLatestDialog());

        // Foreground happy path shows URL dialog.
        controller.restart().start().resume().visible();
        idle();
        ShadowDialog.reset();
        client.showUrlSelection();
        executor.runAll();
        idle();
        AlertDialog shown = (AlertDialog) ShadowDialog.getLatestDialog();
        assertNotNull("Foreground URL scan must show dialog", shown);
        assertTrue(shown.isShowing());
        shown.dismiss();

        // Queued URL scan completing after reportIssueFromTranscript opens must be cancelled and must NOT replace it.
        ShadowDialog.reset();
        client.showUrlSelection();
        FutureTask<?> urlTask = executor.lastTask();
        assertNotNull(urlTask);
        assertFalse(urlTask.isCancelled());
        client.reportIssueFromTranscript();
        AlertDialog reportDialog = (AlertDialog) ShadowDialog.getLatestDialog();
        assertNotNull("Report Issue confirmation dialog must open", reportDialog);
        assertTrue(reportDialog.isShowing());
        assertTrue("Opening Report Issue dialog must cancel in-flight URL selection task", urlTask.isCancelled());
        executor.runAll();
        idle();
        assertTrue("Late URL selection completion must not dismiss Report Issue dialog", reportDialog.isShowing());
        assertSame("Late URL selection completion must not replace Report Issue dialog",
            reportDialog, ShadowDialog.getLatestDialog());

        // Even if URL extraction already posted its UI callback before reportIssueFromTranscript opens, the fence blocks it.
        reportDialog.dismiss();
        ShadowDialog.reset();
        client.showUrlSelection();
        executor.runAll(); // Posts URL dialog runnable onto mMainHandler without idling yet.
        client.reportIssueFromTranscript();
        AlertDialog reportDialog2 = (AlertDialog) ShadowDialog.getLatestDialog();
        assertNotNull(reportDialog2);
        assertTrue(reportDialog2.isShowing());
        idle();
        assertTrue("Already-posted stale URL dialog runnable must not dismiss Report Issue dialog",
            reportDialog2.isShowing());
        assertSame("Already-posted stale URL dialog runnable must not replace Report Issue dialog",
            reportDialog2, ShadowDialog.getLatestDialog());
    }

    // R03-7: shareSessionTranscript requires foreground visibility and cancels/generation-fences on stop/destroy.
    @Test public void shareSessionTranscriptGatesOnVisibilityAndCancelsOnStopDestroy() {
        TerminalSession s = session("one");
        ActivityController<TermuxActivity> controller = start();
        TermuxActivity activity = controller.visible().get();
        idle();
        byte[] line = "hello transcript\r\n".getBytes(StandardCharsets.UTF_8);
        s.getEmulator().append(line, line.length);

        ManualExecutorService executor = new ManualExecutorService();
        TermuxTerminalViewClient client = activity.getTermuxTerminalViewClient();
        client.setBackgroundExecutorForTesting(executor);

        // Stop while background truncation is pending cancels the job and launches no chooser.
        client.shareSessionTranscript();
        FutureTask<?> pending = executor.lastTask();
        assertNotNull(pending);
        controller.pause().stop();
        assertTrue("onStop must cancel pending share job", pending.isCancelled());
        executor.runAll();
        idle();
        assertNull("Stopped activity must not launch share chooser", Shadows.shadowOf(activity).getNextStartedActivity());

        // Even if the UI callback was already posted, becoming invisible blocks chooser launch.
        controller.restart().start().resume().visible();
        idle();
        client.shareSessionTranscript();
        executor.runAll();
        TestActivities.markCreated(activity);
        idle();
        assertNull("Invisible activity must not launch share chooser", Shadows.shadowOf(activity).getNextStartedActivity());

        // Foreground visible activity launches chooser.
        TestActivities.markStarted(activity);
        client.shareSessionTranscript();
        executor.runAll();
        idle();
        Intent chooser = Shadows.shadowOf(activity).getNextStartedActivity();
        assertNotNull("Visible activity must launch share chooser", chooser);
        assertEquals(Intent.ACTION_CHOOSER, chooser.getAction());
    }

    // R03-8: reportIssueFromTranscript uses tracked executor, posts ReportActivity to main, and cancels on stop.
    @Test public void reportIssueFromTranscriptUsesTrackedExecutorPostsToMainAndCancelsOnStop() {
        TerminalSession s = session("one");
        ActivityController<TermuxActivity> controller = start();
        TermuxActivity activity = controller.visible().get();
        idle();
        byte[] line = "diagnostic output\r\n".getBytes(StandardCharsets.UTF_8);
        s.getEmulator().append(line, line.length);

        ManualExecutorService executor = new ManualExecutorService();
        TermuxTerminalViewClient client = activity.getTermuxTerminalViewClient();
        client.setBackgroundExecutorForTesting(executor);

        // Confirming "No" submits report generation to the tracked executor; onStop cancels it before launch.
        ShadowDialog.reset();
        client.reportIssueFromTranscript();
        AlertDialog confirm = (AlertDialog) ShadowDialog.getLatestDialog();
        assertNotNull(confirm);
        assertTrue(confirm.isShowing());
        confirm.getButton(AlertDialog.BUTTON_NEGATIVE).performClick();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals("Report generation must use the tracked background executor", 1, executor.submittedCount());
        FutureTask<?> pending = executor.lastTask();
        controller.pause().stop();
        assertTrue("onStop must cancel pending report task", pending.isCancelled());
        executor.runAll();
        idle();
        assertNull("Cancelled report must not start ReportActivity", Shadows.shadowOf(activity).getNextStartedActivity());

        // Foreground completion posts ReportActivity launch onto the main looper.
        controller.restart().start().resume().visible();
        idle();
        ShadowDialog.reset();
        client.reportIssueFromTranscript();
        confirm = (AlertDialog) ShadowDialog.getLatestDialog();
        assertNotNull(confirm);
        confirm.getButton(AlertDialog.BUTTON_NEGATIVE).performClick();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(2, executor.submittedCount());
        executor.runAll();
        assertNull("ReportActivity launch must be posted to main, not called synchronously off-main",
            Shadows.shadowOf(activity).getNextStartedActivity());
        idle();
        Intent reportIntent = Shadows.shadowOf(activity).getNextStartedActivity();
        assertNotNull("Visible foreground activity must launch ReportActivity on main", reportIntent);
        assertEquals(ReportActivity.class.getName(), reportIntent.getComponent().getClassName());
    }

    // R03-9: showKeyboardAfterTap cancels a pending 300ms startup auto-show so hiding immediately sticks.
    @Test public void showKeyboardAfterTapCancelsPendingStartupAutoShow() {
        session("one");
        ActivityController<TermuxActivity> controller = start();
        TermuxActivity activity = controller.visible().get();
        // Do NOT call idle(): the 300ms startup showRunnable is still pending on TerminalView.
        TerminalView terminal = activity.getTerminalView();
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

    // R03-10: onPause, onStop, onDestroy, and onWindowFocusChanged(false) unconditionally cancel pending keyboard shows.
    @Test public void pauseStopDestroyAndWindowFocusLossCancelPendingKeyboardShow() {
        session("one");
        ActivityController<TermuxActivity> controller = start();
        TermuxActivity activity = controller.visible().get();
        Object properties = ReflectionHelpers.getField(activity.getProperties(), "mSharedProperties");
        Map<String, Object> values = ReflectionHelpers.getField(properties, "mMap");
        String navKey = TermuxPropertyConstants.KEY_SHOW_SOFT_KEYBOARD_ON_NAVIGATION;
        Object previous = values.put(navKey, true);
        try {
            TermuxTerminalViewClient client = activity.getTermuxTerminalViewClient();
            idle();
            activity.getWindow().getInsetsController().hide(WindowInsets.Type.ime());
            assertFalse(imeRequested(activity));

            // 1. onPause cancels pending show even when show-soft-keyboard-on-navigation=true.
            client.setSoftKeyboardState(false, false);
            client.onPause();
            idle();
            assertFalse("onPause must cancel pending delayed show", imeRequested(activity));

            // 2. onWindowFocusChanged(false) cancels pending show.
            client.setSoftKeyboardState(false, false);
            client.onWindowFocusChanged(false);
            idle();
            assertFalse("onWindowFocusChanged(false) must cancel pending delayed show", imeRequested(activity));

            // 3. onStop cancels pending show.
            client.setSoftKeyboardState(false, false);
            client.onStop();
            idle();
            assertFalse("onStop must cancel pending delayed show", imeRequested(activity));

            // 4. onDestroy cancels pending show.
            client.setSoftKeyboardState(false, false);
            client.onDestroy();
            idle();
            assertFalse("onDestroy must cancel pending delayed show", imeRequested(activity));
        } finally {
            if (previous == null) values.remove(navKey); else values.put(navKey, previous);
        }
    }

    // R03-11: ignoreNextShow is consumed only for terminal pane focus and cleared when terminal is already focused.
    @Test public void startupHideClearsIgnoreNextShowWhenAlreadyFocusedAndNeverBlocksCompose() {
        session("one");
        ActivityController<TermuxActivity> controller = start();
        TermuxActivity activity = controller.visible().get();
        Object properties = ReflectionHelpers.getField(activity.getProperties(), "mSharedProperties");
        Map<String, Object> values = ReflectionHelpers.getField(properties, "mMap");
        String hideKey = TermuxPropertyConstants.KEY_HIDE_SOFT_KEYBOARD_ON_STARTUP;
        Object previous = values.put(hideKey, true);
        try {
            idle();
            // Warm return while terminal is ALREADY focused: requestFocus() emits no focus-change event.
            controller.pause().stop().restart().start().resume().visible().windowFocusChanged(true);
            idle();
            assertTrue(activity.getTerminalView().hasFocus());
            assertFalse("Keyboard stays hidden on startup return", imeRequested(activity));

            // Tapping Compose must still open the keyboard instead of having ignoreNextShow swallow it.
            activity.toggleTerminalToolbarTextInput();
            idle();
            assertTrue("Compose editor must be focused", activity.getFocusedComposeEditor() != null);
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
        } finally {
            if (previous == null) values.remove(hideKey); else values.put(hideKey, previous);
        }
    }

    // R03-12: Active dialogs across both clients are dismissed on replacement, onStop, and onDestroy.
    @Test public void clientDialogsAreDismissedOnReplacementStopAndDestroy() {
        TerminalSession s1 = session("one");
        ActivityController<TermuxActivity> controller = start();
        TermuxActivity activity = controller.visible().get();
        idle();
        TermuxTerminalSessionActivityClient sessionClient = activity.getTermuxTerminalSessionClient();
        TermuxTerminalViewClient viewClient = activity.getTermuxTerminalViewClient();

        // Session client: confirmSessionExit replaced by renameSession, then dismissed by onStop.
        ShadowDialog.reset();
        sessionClient.confirmSessionExit(s1);
        AlertDialog confirmDialog = (AlertDialog) ShadowDialog.getLatestDialog();
        assertNotNull(confirmDialog);
        assertTrue(confirmDialog.isShowing());

        sessionClient.renameSession(s1);
        AlertDialog renameDialog = (AlertDialog) ShadowDialog.getLatestDialog();
        assertNotNull(renameDialog);
        assertNotSame(confirmDialog, renameDialog);
        assertFalse("Opening renameSession must dismiss prior confirm dialog", confirmDialog.isShowing());
        assertTrue(renameDialog.isShowing());

        controller.pause().stop();
        assertFalse("onStop must dismiss active rename dialog", renameDialog.isShowing());

        // Session client: max-sessions dialog dismissed by onDestroy.
        controller.restart().start().resume().visible();
        idle();
        for (int i = 2; i <= 8; i++) session("s" + i);
        ShadowDialog.reset();
        sessionClient.addNewSession(false, null);
        AlertDialog maxDialog = (AlertDialog) ShadowDialog.getLatestDialog();
        assertNotNull(maxDialog);
        assertTrue(maxDialog.isShowing());
        sessionClient.onDestroy();
        assertFalse("onDestroy must dismiss active max-sessions dialog", maxDialog.isShowing());

        // View client: showUrlSelection dialog replaced by reportIssueFromTranscript dialog, then dismissed by onStop.
        byte[] line = "https://example.com\r\n".getBytes(StandardCharsets.UTF_8);
        s1.getEmulator().append(line, line.length);
        ManualExecutorService executor = new ManualExecutorService();
        viewClient.setBackgroundExecutorForTesting(executor);
        ShadowDialog.reset();
        viewClient.showUrlSelection();
        executor.runAll();
        idle();
        AlertDialog urlDialog = (AlertDialog) ShadowDialog.getLatestDialog();
        assertNotNull(urlDialog);
        assertTrue(urlDialog.isShowing());

        viewClient.reportIssueFromTranscript();
        AlertDialog reportDialog = (AlertDialog) ShadowDialog.getLatestDialog();
        assertNotNull(reportDialog);
        assertNotSame(urlDialog, reportDialog);
        assertFalse("Opening report dialog must dismiss prior URL dialog", urlDialog.isShowing());
        assertTrue(reportDialog.isShowing());

        controller.pause().stop();
        assertFalse("onStop must dismiss active report confirmation dialog", reportDialog.isShowing());

        // View client: report confirmation dialog dismissed by onDestroy.
        controller.restart().start().resume().visible();
        idle();
        ShadowDialog.reset();
        viewClient.reportIssueFromTranscript();
        AlertDialog destroyDialog = (AlertDialog) ShadowDialog.getLatestDialog();
        assertNotNull(destroyDialog);
        assertTrue(destroyDialog.isShowing());
        viewClient.onDestroy();
        assertFalse("onDestroy must dismiss active view-client dialog", destroyDialog.isShowing());
    }

    // R03-13: TerminalToolbarViewPager.onMeasure always sets measured dimension when width shrinks below cluster width.
    @Test public void toolbarViewPagerAlwaysSetsMeasuredDimensionWhenShrinkingBelowClusterWidth() {
        session("one");
        TermuxActivity activity = start().visible().get();
        idle();
        View root = activity.findViewById(R.id.activity_termux_root_view);
        TerminalToolbarViewPager pager = (TerminalToolbarViewPager) activity.getTerminalToolbarViewPager();
        TestActivities.size(root, 900, 650);
        int expectedHeight = pager.getMeasuredHeight();
        assertTrue(expectedHeight > 0);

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

    // R03-14: Tapping SCROLL while Compose editor is focused toggles auto-scroll and never inserts "SCROLL".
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

    // R03-15: Legacy toolbar text input preserves unsent draft when removing a finished session, clearing only on running admit.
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
