package com.termux.app.terminal;

import android.app.Activity;
import android.app.Application;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Looper;
import android.content.DialogInterface;
import android.os.Bundle;
import android.widget.EditText;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.app.TestApplication;
import com.termux.app.TermuxApplication;
import com.termux.app.TermuxService;
import com.termux.shared.shell.command.ExecutionCommand;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.settings.properties.TermuxAppSharedProperties;
import com.termux.shared.termux.shell.TermuxShellManager;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;
import com.termux.shared.termux.settings.preferences.TermuxPreferenceConstants;
import com.termux.shared.termux.terminal.TermuxTerminalViewClientBase;
import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;

import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowActivity;
import org.robolectric.shadows.ShadowAlertDialog;
import org.robolectric.shadows.ShadowToast;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = TestApplication.class, shadows = TestSessions.NoPty.class)
public class EvidenceDockTest {
    @Rule public final TestActivities activities = new TestActivities();

    @Test
    public void pickerStagesBothDocumentsForTheOriginalSessionAfterRecreation() throws Exception {
        ActivityController<TermuxActivity> controller = startPicker(Runnable::run);
        TerminalSession target = controller.get().getCurrentSession();
        ShadowActivity.IntentForResult picker = Shadows.shadowOf(controller.get()).getNextStartedActivityForResult();
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, picker.intent.getAction());
        assertTrue(picker.intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false));
        controller.recreate();
        TermuxActivity activity = controller.get();
        TerminalSession other = TestSessions.create("Other");
        activity.getTerminalPanes().showSession(other);
        Uri first = Uri.parse("content://files/first"), second = Uri.parse("content://files/second");
        Shadows.shadowOf(activity.getContentResolver()).registerInputStream(first, new ByteArrayInputStream(new byte[]{1}));
        Shadows.shadowOf(activity.getContentResolver()).registerInputStream(second, new ByteArrayInputStream(new byte[]{2}));
        ClipData files = ClipData.newRawUri("first", first);
        files.addItem(new ClipData.Item(second));
        Intent data = new Intent();
        data.setClipData(files);
        assertTrue(activity.getActivityResultRegistry().dispatchResult(picker.requestCode, Activity.RESULT_OK, data));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        EvidenceStore store = ((TermuxApplication) activity.getApplication()).getEvidenceStore();
        assertTrue(store.get(other.mHandle).files.isEmpty());
        assertEquals(2, store.get(target.mHandle).files.size());
        for (int i = 0; i < 2; i++) {
            File file = new File(store.get(target.mHandle).files.get(i));
            assertArrayEquals(new byte[]{(byte) (i + 1)}, Files.readAllBytes(file.toPath()));
        }
    }

    @Test
    public void pickerReportsImportFailureWhenTheWorkerCannotStart() {
        TermuxActivity activity = startPicker(task -> {
            throw new RejectedExecutionException();
        }).get();
        ShadowActivity.IntentForResult picker = Shadows.shadowOf(activity).getNextStartedActivityForResult();
        Intent data = new Intent().setData(Uri.parse("content://files/first"));
        assertTrue(activity.getActivityResultRegistry().dispatchResult(picker.requestCode, Activity.RESULT_OK, data));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(activity.getString(R.string.evidence_import_failed), ShadowToast.getTextOfLatestToast());
        assertFalse(((TermuxApplication) activity.getApplication()).getEvidenceStore().isImporting());
    }

    private ActivityController<TermuxActivity> startPicker(Executor imports) {
        Application app = RuntimeEnvironment.getApplication();
        TermuxAppSharedProperties.init(app);
        EvidenceStore store = new EvidenceStore(app, new File(app.getCacheDir(), "evidence"), imports, Runnable::run);
        ReflectionHelpers.setField(app, "mEvidenceStore", store);
        TermuxShellManager manager = new TermuxShellManager(app);
        TestSessions.register("Original", manager);
        TermuxService service = Robolectric.buildService(TermuxService.class).get();
        ReflectionHelpers.setField(service, "mShellManager", manager);
        Shadows.shadowOf(app).setComponentNameAndServiceForBindService(
            new ComponentName(app, TermuxService.class), service.onBind(new Intent(app, TermuxService.class)));
        ActivityController<TermuxActivity> controller = activities.build(TermuxActivity.class).setup();
        TermuxActivity activity = controller.get();
        activity.showEvidenceDock();
        activity.findViewById(R.id.evidence_add_files).performClick();
        return controller;
    }

    @Test
    public void draftsRoutePerSessionAndOnlyExplicitControlsWriteBracketedInput() {
        // Attach real app views without starting Termux's process/service lifecycle.
        TermuxActivity activity = activities.build(TermuxActivity.class).get();
        activity.setTheme(R.style.Theme_TermuxActivity_DayNight_NoActionBar);
        activity.setContentView(R.layout.activity_termux);
        TerminalPaneLayout panes = activity.findViewById(R.id.terminal_panes);
        ReflectionHelpers.setField(activity, "mTerminalPanes", panes);
        for (TerminalView terminal : panes.getTerminals()) {
            terminal.setTerminalViewClient(new TermuxTerminalViewClientBase());
            panes.setFontSize(terminal, 16);
        }
        EvidenceDock dock = new EvidenceDock(activity);
        ReflectionHelpers.setField(activity, "mEvidenceDock", dock);
        panes.setOnActiveChanged(view -> ReflectionHelpers.callInstanceMethod(activity, "onTerminalPaneChanged", ClassParameter.from(TerminalView.class, view)));
        TerminalSession a = TestSessions.create("Agent"), b = TestSessions.create("Tests");
        panes.showSession(a);
        EditText editor = activity.findViewById(R.id.terminal_toolbar_stacked_text_input);
        editor.setText("line one\nline two");
        assertEquals("", TestSessions.input(a));
        activity.findViewById(R.id.evidence_insert).performClick();
        assertEquals("", TestSessions.input(a));
        assertEquals("line one\nline two", editor.getText().toString());
        byte[] enable = "\033[?2004h".getBytes(StandardCharsets.UTF_8);
        a.getEmulator().append(enable, enable.length);
        activity.findViewById(R.id.evidence_insert).performClick();
        assertEquals("\033[200~line one\rline two\033[201~", TestSessions.input(a));
        assertEquals("", editor.getText().toString());
        editor.setText("draft A");
        panes.openBeside(b);
        assertEquals("", editor.getText().toString());
        editor.setText("draft B");
        panes.showSession(a);
        assertEquals("draft A", editor.getText().toString());
        activity.findViewById(R.id.evidence_send).performClick();
        assertEquals("", TestSessions.input(a));
        android.app.AlertDialog staleConfirmation = ShadowAlertDialog.getLatestAlertDialog();
        panes.showSession(b);
        staleConfirmation.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        assertEquals("", TestSessions.input(a));
        assertEquals("", TestSessions.input(b));
        panes.showSession(a);
        activity.findViewById(R.id.evidence_send).performClick();
        ShadowAlertDialog.getLatestAlertDialog().getButton(DialogInterface.BUTTON_POSITIVE).performClick();
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        assertEquals("\033[200~draft A\033[201~\r", TestSessions.input(a));
        assertEquals("", TestSessions.input(b));
        panes.showSession(b);
        assertEquals("draft B", editor.getText().toString());
        dock.dispose();
    }

    @Test
    public void rejectedAtomicAdmissionPreservesDraftAndWritesNothing() {
        TermuxActivity activity = activities.build(TermuxActivity.class).get();
        activity.setTheme(R.style.Theme_TermuxActivity_DayNight_NoActionBar);
        activity.setContentView(R.layout.activity_termux);
        TerminalPaneLayout panes = activity.findViewById(R.id.terminal_panes);
        ReflectionHelpers.setField(activity, "mTerminalPanes", panes);
        for (TerminalView terminal : panes.getTerminals()) {
            terminal.setTerminalViewClient(new TermuxTerminalViewClientBase());
            panes.setFontSize(terminal, 16);
        }
        EvidenceDock dock = new EvidenceDock(activity);
        ReflectionHelpers.setField(activity, "mEvidenceDock", dock);
        panes.setOnActiveChanged(view -> ReflectionHelpers.callInstanceMethod(activity, "onTerminalPaneChanged", ClassParameter.from(TerminalView.class, view)));
        TerminalSession a = TestSessions.create("Agent");
        panes.showSession(a);
        byte[] enable = "\033[?2004h".getBytes(StandardCharsets.UTF_8);
        a.getEmulator().append(enable, enable.length);

        // Fill the 4 MiB input ring to 17 bytes remaining: paste alone (17B) would fit, but atomic paste+\r (18B) must fail cleanly.
        int targetFill = (4 * 1024 * 1024) - 17;
        byte[] chunk = new byte[65536];
        java.util.Arrays.fill(chunk, (byte) 'x');
        int written = 0;
        while (written < targetFill) {
            int step = Math.min(chunk.length, targetFill - written);
            assertTrue(a.tryWrite(chunk, 0, step));
            written += step;
        }

        EditText editor = activity.findViewById(R.id.terminal_toolbar_stacked_text_input);
        editor.setText("hello");
        activity.findViewById(R.id.evidence_send).performClick();
        ShadowAlertDialog.getLatestAlertDialog().getButton(DialogInterface.BUTTON_POSITIVE).performClick();
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();

        assertEquals("Rejected atomic Send must preserve draft", "hello", editor.getText().toString());
        Object queue = ReflectionHelpers.getField(a, "mTerminalToProcessIOQueue");
        byte[] drain = new byte[65536];
        int total = 0, read;
        while ((read = ReflectionHelpers.callInstanceMethod(queue, "read",
            ClassParameter.from(byte[].class, drain), ClassParameter.from(boolean.class, false))) > 0) {
            total += read;
        }
        assertEquals("Rejected atomic Send must write zero extra bytes", targetFill, total);
        dock.dispose();
    }

    @Test
    public void sendConfirmationUsesTheCurrentDraftAndRejectsUnsafeChanges() {
        TermuxActivity activity = startPicker(task -> {}).get();
        EvidenceStore store = ((TermuxApplication) activity.getApplication()).getEvidenceStore();
        TerminalSession target = activity.getCurrentSession();
        EditText editor = activity.findViewById(R.id.terminal_toolbar_stacked_text_input);
        android.view.View send = activity.findViewById(R.id.evidence_send);

        editor.setText("initial");
        send.performClick();
        editor.setText("edited\nbefore confirming");
        acceptEvidenceDialog(DialogInterface.BUTTON_POSITIVE);
        assertEquals("", TestSessions.input(target));
        assertEquals("edited\nbefore confirming", editor.getText().toString());
        assertEquals(activity.getString(R.string.evidence_no_bracketed_paste), ShadowToast.getTextOfLatestToast());

        editor.setText("another draft");
        send.performClick();
        editor.setText("");
        acceptEvidenceDialog(DialogInterface.BUTTON_POSITIVE);
        assertEquals("", TestSessions.input(target));
        assertEquals(activity.getString(R.string.evidence_empty), ShadowToast.getTextOfLatestToast());

        editor.setText("before");
        send.performClick();
        editor.setText("current");
        acceptEvidenceDialog(DialogInterface.BUTTON_POSITIVE);
        assertEquals("current\r", TestSessions.input(target));
        assertEquals("", editor.getText().toString());

        editor.setText("wait");
        send.performClick();
        store.importEvidence(target.mHandle, "Agent", "new evidence", new java.util.ArrayList<>());
        assertTrue(store.isImporting());
        acceptEvidenceDialog(DialogInterface.BUTTON_POSITIVE);
        assertEquals("", TestSessions.input(target));
        assertEquals("wait", editor.getText().toString());
        assertEquals(activity.getString(R.string.evidence_import_busy), ShadowToast.getTextOfLatestToast());
    }

    @Test
    public void removingAnAttachmentPersistsUncheckpointedTextAndDisposingClosesDialogs() {
        TermuxActivity activity = startPicker(Runnable::run).get();
        TerminalSession target = activity.getCurrentSession();
        EvidenceStore store = ((TermuxApplication) activity.getApplication()).getEvidenceStore();
        EvidenceDock dock = ReflectionHelpers.getField(activity, "mEvidenceDock");
        EditText editor = activity.findViewById(R.id.terminal_toolbar_stacked_text_input);
        store.get(target.mHandle).files.add("/private/evidence/screenshot.png");
        store.save(target.mHandle);
        ReflectionHelpers.callInstanceMethod(dock, "refreshAttachments");
        android.widget.LinearLayout attachments = activity.findViewById(R.id.evidence_attachments);
        editor.setText("uncheckpointed");
        attachments.getChildAt(0).performClick();
        acceptEvidenceDialog(DialogInterface.BUTTON_POSITIVE);
        EvidenceStore restored = new EvidenceStore(activity);
        assertEquals("uncheckpointed", restored.get(target.mHandle).text);
        assertTrue(restored.get(target.mHandle).files.isEmpty());

        store.get(target.mHandle).files.add("/private/evidence/new.png");
        ReflectionHelpers.callInstanceMethod(dock, "refreshAttachments");
        attachments.getChildAt(0).performClick();
        android.app.AlertDialog attachment = ShadowAlertDialog.getLatestAlertDialog();
        assertTrue(attachment.isShowing());
        byte[] enable = "\033[?2004h".getBytes(StandardCharsets.UTF_8);
        target.getEmulator().append(enable, enable.length);
        activity.findViewById(R.id.evidence_send).performClick();
        assertFalse(attachment.isShowing());
        android.app.AlertDialog send = ShadowAlertDialog.getLatestAlertDialog();
        assertTrue(send.isShowing());
        send.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
        dock.dispose();
        assertFalse(send.isShowing());
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals("", TestSessions.input(target));
        assertEquals("uncheckpointed", editor.getText().toString());
    }

    private static void acceptEvidenceDialog(int button) {
        ShadowAlertDialog.getLatestAlertDialog().getButton(button).performClick();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    @Test
    public void pendingShareOffersTheFirstLiveSessionWithoutRestarting() {
        Application app = RuntimeEnvironment.getApplication();
        TermuxAppSharedProperties.init(app);
        EvidenceStore store = new EvidenceStore(app, new File(app.getCacheDir(), "evidence"), Runnable::run, Runnable::run);
        ReflectionHelpers.setField(app, "mEvidenceStore", store);
        TermuxShellManager manager = new TermuxShellManager(app);
        TestSessions.markShell(TestSessions.register("Finished", manager), -1);
        TermuxService service = Robolectric.buildService(TermuxService.class).get();
        ReflectionHelpers.setField(service, "mShellManager", manager);
        Shadows.shadowOf(app).setComponentNameAndServiceForBindService(
            new ComponentName(app, TermuxService.class), service.onBind(new Intent(app, TermuxService.class)));
        TermuxActivity activity = activities.build(TermuxActivity.class).setup().get();
        EvidenceDock dock = ReflectionHelpers.getField(activity, "mEvidenceDock");
        dock.handleNewSharedIntent(new Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "waiting"));
        assertNull(ShadowAlertDialog.getLatestAlertDialog());

        TerminalSession target = TestSessions.register("New", manager);
        activity.termuxSessionListNotifyUpdated();
        android.app.AlertDialog chooser = ShadowAlertDialog.getLatestAlertDialog();
        assertNotNull(chooser);
        assertTrue(chooser.isShowing());
        chooser.getListView().performItemClick(null, 0, 0);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals("waiting", store.get(target.mHandle).text);
        activity.termuxSessionListNotifyUpdated();
        assertFalse(ShadowAlertDialog.getLatestAlertDialog().isShowing());
    }

    @Test
    public void pendingSharesSurviveRecreationButConsumedSharesAreNotReplayed() {
        TermuxActivity activity = activities.build(TermuxActivity.class).get();
        activity.setTheme(R.style.Theme_TermuxActivity_DayNight_NoActionBar);
        activity.setContentView(R.layout.activity_termux);
        EvidenceDock dock = new EvidenceDock(activity);
        android.content.Intent share = new android.content.Intent(android.content.Intent.ACTION_SEND)
            .putExtra(android.content.Intent.EXTRA_TEXT, "shared note");
        dock.handleNewSharedIntent(share);
        Bundle state = new Bundle();
        dock.saveState(state);
        assertNotNull(state.getParcelable("evidence_pending_share", Intent.class));
        EvidenceDock restored = new EvidenceDock(activity);
        restored.restoreState(state);
        Bundle restoredState = new Bundle();
        restored.saveState(restoredState);
        android.content.Intent pending = restoredState.getParcelable("evidence_pending_share", Intent.class);
        assertEquals("shared note", pending.getStringExtra(android.content.Intent.EXTRA_TEXT));
        // Keep the restored pending share for the stop/start checks below.
        ReflectionHelpers.callInstanceMethod(dock, "finishSharedIntent");
        dock.saveState(restoredState);
        EvidenceDock completed = new EvidenceDock(activity);
        completed.restoreState(restoredState);
        completed.handleSharedIntent(share);
        Bundle completedState = new Bundle();
        completed.saveState(completedState);
        assertTrue(completedState.getBoolean("evidence_share_handled"));
        assertNull(completedState.getParcelable("evidence_pending_share", Intent.class));

        TermuxService service = Robolectric.buildService(TermuxService.class).get();
        TermuxShellManager manager = new TermuxShellManager(activity);
        ReflectionHelpers.setField(service, "mShellManager", manager);
        ReflectionHelpers.setField(activity, "mTermuxService", service);
        for (String name : new String[]{"Short-lived", "Still running"}) {
            TerminalSession terminal = TestSessions.create(name);
            ExecutionCommand command = new ExecutionCommand();
            TermuxSession wrapper =
                ReflectionHelpers.callConstructor(TermuxSession.class,
                    ClassParameter.from(TerminalSession.class, terminal),
                    ClassParameter.from(ExecutionCommand.class, command),
                    ClassParameter.from(TermuxSession.TermuxSessionClient.class, null),
                    ClassParameter.from(boolean.class, false));
            manager.trackSession(wrapper);
        }
        restored.onStart();
        android.app.AlertDialog beforeStop = ShadowAlertDialog.getLatestAlertDialog();
        assertTrue(beforeStop.isShowing());
        restored.onStop();
        assertFalse(beforeStop.isShowing());
        restored.onStart();
        android.app.AlertDialog resumed = ShadowAlertDialog.getLatestAlertDialog();
        assertNotSame(beforeStop, resumed);
        assertTrue(resumed.isShowing());
        manager.untrackSession(manager.mTermuxSessions.get(0));
        resumed.getListView().performItemClick(null, 0, 0);
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        assertNull(activity.getCurrentSession());
        assertFalse(((TermuxApplication) activity.getApplication()).getEvidenceStore().isImporting());
        android.app.AlertDialog refreshed = ShadowAlertDialog.getLatestAlertDialog();
        assertNotSame(resumed, refreshed);
        assertEquals(1, refreshed.getListView().getAdapter().getCount());
        TestSessions.markShell(manager.mTermuxSessions.get(0).getTerminalSession(), -1);
        refreshed.getListView().performItemClick(null, 0, 0);
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        assertNull(activity.getCurrentSession());
        assertFalse(((TermuxApplication) activity.getApplication()).getEvidenceStore().isImporting());
        restored.saveState(restoredState);
        assertNotNull(restoredState.getParcelable("evidence_pending_share", Intent.class));
        dock.dispose();
        restored.dispose();
        completed.dispose();
    }

    @Test
    public void screenAwakeToggleAppliesToBothViews() {
        TermuxActivity activity = activities.build(TermuxActivity.class).get();
        assertTrue(activity.getSharedPreferences(
            TermuxConstants.TERMUX_DEFAULT_PREFERENCES_FILE_BASENAME_WITHOUT_EXTENSION,
            Context.MODE_PRIVATE).edit().putBoolean(
                TermuxPreferenceConstants.TERMUX_APP.KEY_KEEP_SCREEN_ON, true).commit());
        activity.setTheme(R.style.Theme_TermuxActivity_DayNight_NoActionBar);
        activity.setContentView(R.layout.activity_termux);
        TerminalPaneLayout panes = activity.findViewById(R.id.terminal_panes);
        ReflectionHelpers.setField(activity, "mTerminalPanes", panes);
        ReflectionHelpers.setField(activity, "mTerminalView", panes.getActiveTerminal());
        com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences preferences =
            com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences.build(activity);
        assertNotNull(preferences);
        assertTrue(preferences.shouldKeepScreenOn());
        ReflectionHelpers.setField(activity, "mPreferences", preferences);
        for (TerminalView terminal : panes.getTerminals()) terminal.setKeepScreenOn(true);
        ReflectionHelpers.callInstanceMethod(activity, "toggleKeepScreenOn");
        for (TerminalView terminal : panes.getTerminals()) assertFalse(terminal.getKeepScreenOn());
        assertFalse(preferences.shouldKeepScreenOn());
    }

    @Test
    public void otherPaneColorUpdatesCannotExposeAnUnfinishedSynchronizedFrame() {
        TermuxActivity activity = activities.build(TermuxActivity.class).get();
        activity.setTheme(R.style.Theme_TermuxActivity_DayNight_NoActionBar);
        activity.setContentView(R.layout.activity_termux);
        TerminalPaneLayout panes = activity.findViewById(R.id.terminal_panes);
        ReflectionHelpers.setField(activity, "mTerminalPanes", panes);
        TestActivities.markStarted(activity);
        for (TerminalView terminal : panes.getTerminals()) {
            terminal.setTerminalViewClient(new TermuxTerminalViewClientBase());
            panes.setFontSize(terminal, 16);
        }
        TerminalSession a = TestSessions.create("Agent"), b = TestSessions.create("Tests");
        panes.showSession(a);
        panes.openBeside(b);
        int background = com.termux.terminal.TextStyle.COLOR_INDEX_BACKGROUND;
        int original = a.getEmulator().mColors.mCurrentColors[background];
        byte[] unfinished = "\033[?2026h\033]11;#123456\007".getBytes(StandardCharsets.UTF_8);
        a.getEmulator().append(unfinished, unfinished.length);
        assertTrue(a.getEmulator().isSynchronizedOutputActive());
        assertNotEquals(original, a.getEmulator().mColors.mCurrentColors[background]);
        TermuxTerminalSessionActivityClient client = new TermuxTerminalSessionActivityClient(activity);
        client.onColorsChanged(b);
        assertEquals(original, ((android.graphics.drawable.ColorDrawable) panes.getTerminals()[0].getBackground()).getColor());
        byte[] complete = "\033[?2026l".getBytes(StandardCharsets.UTF_8);
        a.getEmulator().append(complete, complete.length);
        client.onColorsChanged(a);
        assertEquals(a.getEmulator().mColors.mCurrentColors[background], ((android.graphics.drawable.ColorDrawable) panes.getTerminals()[0].getBackground()).getColor());
    }

    @Test
    public void stopAndSavedStateEnqueueOneSnapshotPerEdit() throws Exception {
        TermuxApplication app = (TermuxApplication) RuntimeEnvironment.getApplication();
        java.util.ArrayDeque<Runnable> writes = new java.util.ArrayDeque<>();
        EvidenceStore store = new EvidenceStore(app, app.getCacheDir(), Runnable::run, writes::add);
        ReflectionHelpers.setField(app, "mEvidenceStore", store);
        TermuxActivity activity = activities.build(TermuxActivity.class).get();
        activity.setTheme(R.style.Theme_TermuxActivity_DayNight_NoActionBar);
        activity.setContentView(R.layout.activity_termux);
        EvidenceDock dock = new EvidenceDock(activity);
        TerminalSession target = TestSessions.create("Agent");
        dock.setSession(target);
        EditText editor = activity.findViewById(R.id.terminal_toolbar_stacked_text_input);
        editor.setText("first");
        dock.onStop();
        dock.saveState(new Bundle());
        assertEquals(1, writes.size());
        assertTrue(store.savedHandles().contains(target.mHandle));
        editor.setText("second");
        dock.saveDraft();
        assertEquals(2, writes.size());
        var prefs = app.getSharedPreferences("evidence-drafts", 0);
        writes.remove().run();
        assertEquals("first", EvidenceDraft.fromJson(prefs.getString("draft:" + target.mHandle, null)).text);
        writes.remove().run();
        assertEquals("second", EvidenceDraft.fromJson(prefs.getString("draft:" + target.mHandle, null)).text);
        editor.setText("");
        dock.saveDraft();
        dock.saveState(new Bundle());
        assertEquals(1, writes.size());
        writes.remove().run();
        assertFalse(prefs.contains("draft:" + target.mHandle));
    }

    @Test
    public void staleActivitySaveCannotOverwriteAnImportResult() {
        TermuxActivity activity = activities.build(TermuxActivity.class).get();
        activity.setTheme(R.style.Theme_TermuxActivity_DayNight_NoActionBar);
        activity.setContentView(R.layout.activity_termux);
        TerminalPaneLayout panes = activity.findViewById(R.id.terminal_panes);
        ReflectionHelpers.setField(activity, "mTerminalPanes", panes);
        for (TerminalView terminal : panes.getTerminals()) terminal.setTerminalViewClient(new TermuxTerminalViewClientBase());
        EvidenceDock dock = new EvidenceDock(activity);
        TerminalSession target = TestSessions.create("Agent");
        dock.setSession(target);
        EditText editor = activity.findViewById(R.id.terminal_toolbar_stacked_text_input);
        editor.setText("original");
        dock.onStop();
        EvidenceStore store = ((TermuxApplication) activity.getApplication()).getEvidenceStore();
        store.get(target.mHandle).text = "original\nimported evidence";
        store.save(target.mHandle);
        dock.saveState(new Bundle());
        store.flush();
        EvidenceStore reloaded = new EvidenceStore(activity);
        assertEquals("original\nimported evidence", reloaded.get(target.mHandle).text);
        dock.dispose();
    }

    @Test
    public void editorDefersDraftCopyUntilBoundariesAndReusesAttachmentButtonsByPath() {
        Application app = RuntimeEnvironment.getApplication();
        TermuxAppSharedProperties.init(app);
        TermuxShellManager manager = new TermuxShellManager(app);
        TermuxService service = Robolectric.buildService(TermuxService.class).get();
        ReflectionHelpers.setField(service, "mShellManager", manager);
        Shadows.shadowOf(app).setComponentNameAndServiceForBindService(
            new ComponentName(app, TermuxService.class), service.onBind(new Intent(app, TermuxService.class)));
        TermuxActivity activity = activities.build(TermuxActivity.class).setup().get();
        EvidenceDock dock = ReflectionHelpers.getField(activity, "mEvidenceDock");
        EvidenceStore store = ((TermuxApplication) activity.getApplication()).getEvidenceStore();
        TerminalSession a = TestSessions.create("Agent"), b = TestSessions.create("Tests");
        dock.setSession(a);
        EditText editor = activity.findViewById(R.id.terminal_toolbar_stacked_text_input);

        // Typing marks dirty without copying immediately into the backing draft.
        editor.setText("hello");
        assertEquals("", store.get(a.mHandle).text);

        // refreshFromStore preserves dirty editor text instead of reverting to stale draft text.
        ReflectionHelpers.callInstanceMethod(dock, "refreshFromStore");
        assertEquals("hello", editor.getText().toString());
        assertEquals("hello", store.get(a.mHandle).text);

        // Checkpoint flushes after 300ms.
        editor.setText("timed");
        assertEquals("hello", store.get(a.mHandle).text);
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(300));
        assertEquals("timed", store.get(a.mHandle).text);

        // stageSelection appends onto dirty editor text rather than stale draft text.
        editor.setText("typed");
        dock.stageSelection("staged");
        assertEquals("typed\n\nstaged", store.get(a.mHandle).text);

        // setSession flushes dirty editor text into the outgoing session before binding the next one.
        editor.setText("for A");
        dock.setSession(b);
        assertEquals("for A", store.get(a.mHandle).text);
        assertEquals("", editor.getText().toString());

        // Attachment buttons are reused in place by path within one session, and replaced on switch.
        android.widget.LinearLayout chips = activity.findViewById(R.id.evidence_attachments);
        String p1 = "/data/data/com.termux/files/home/one.txt";
        String p2 = "/data/data/com.termux/files/home/two.txt";
        store.get(b.mHandle).files.add(p1);
        ReflectionHelpers.callInstanceMethod(dock, "refreshAttachments");
        android.view.View firstButton = chips.getChildAt(0);
        store.get(b.mHandle).files.add(p2);
        ReflectionHelpers.callInstanceMethod(dock, "refreshAttachments");
        assertEquals(2, chips.getChildCount());
        assertSame(firstButton, chips.getChildAt(0));
        android.view.View secondButton = chips.getChildAt(1);
        store.get(b.mHandle).files.remove(0);
        ReflectionHelpers.callInstanceMethod(dock, "refreshAttachments");
        assertEquals(1, chips.getChildCount());
        assertSame(secondButton, chips.getChildAt(0));
        // Same path on a different session must create a fresh button bound to the new handle.
        store.get(a.mHandle).files.add(p2);
        dock.setSession(a);
        assertEquals(1, chips.getChildCount());
        assertNotSame(secondButton, chips.getChildAt(0));
        dock.dispose();
    }
}
