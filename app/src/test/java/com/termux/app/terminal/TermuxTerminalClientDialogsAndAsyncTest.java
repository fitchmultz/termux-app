package com.termux.app.terminal;

import android.app.AlertDialog;
import android.content.Intent;
import android.os.Looper;

import com.termux.app.TermuxActivity;
import com.termux.shared.activities.ReportActivity;
import com.termux.terminal.TerminalSession;

import org.junit.Test;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.shadows.ShadowDialog;
import org.robolectric.util.ReflectionHelpers;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class TermuxTerminalClientDialogsAndAsyncTest extends KeyboardNavigationFixture {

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
            if (shutdown) throw new RejectedExecutionException("shut down");
            FutureTask<?> ft = (command instanceof FutureTask<?> existing) ? existing : new FutureTask<>(command, null);
            tasks.add(ft);
            allTasks.add(ft);
        }

        int submittedCount() { return allTasks.size(); }
        FutureTask<?> lastTask() { return allTasks.isEmpty() ? null : allTasks.get(allTasks.size() - 1); }

        void runAll() {
            while (!tasks.isEmpty()) tasks.poll().run();
        }
    }

    private static void appendOutput(TerminalSession session, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        session.getEmulator().append(bytes, bytes.length);
    }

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

    @Test public void showUrlSelectionGatesOnForegroundSessionAndCancelsPendingWorkOnStopDestroy() {
        TerminalSession first = session("one");
        TerminalSession second = session("two");
        ActivityController<TermuxActivity> controller = start();
        TermuxActivity activity = controller.visible().get();
        idle();
        activity.getTermuxTerminalSessionClient().setCurrentSession(first);
        appendOutput(first, "see https://first.example/path\r\n");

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

    @Test public void shareSessionTranscriptGatesOnVisibilityAndCancelsOnStopDestroy() {
        TerminalSession s = session("one");
        ActivityController<TermuxActivity> controller = start();
        TermuxActivity activity = controller.visible().get();
        idle();
        appendOutput(s, "hello transcript\r\n");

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

    @Test public void reportIssueFromTranscriptUsesTrackedExecutorPostsToMainAndCancelsOnStop() {
        TerminalSession s = session("one");
        ActivityController<TermuxActivity> controller = start();
        TermuxActivity activity = controller.visible().get();
        idle();
        appendOutput(s, "diagnostic output\r\n");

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
        appendOutput(s1, "https://example.com\r\n");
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
}
