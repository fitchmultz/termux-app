package com.termux.app.terminal;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Application;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Looper;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.app.TermuxApplication;
import com.termux.app.TermuxService;
import com.termux.app.TestApplication;
import com.termux.shared.termux.settings.properties.TermuxAppSharedProperties;
import com.termux.shared.termux.shell.TermuxShellManager;
import com.termux.terminal.TerminalSession;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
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

import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.file.Files;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = TestApplication.class, shadows = TestSessions.NoPty.class)
public class EvidenceDockImportAndShareTest {
    @Rule public final TestActivities activities = new TestActivities();
    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    private ActivityController<TermuxActivity> startPicker(Executor imports) throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        TermuxAppSharedProperties.init(app);
        EvidenceStore store = new EvidenceStore(app, temp.newFolder("evidence"), imports, Runnable::run);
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
    public void pickerReportsImportFailureWhenTheWorkerCannotStart() throws Exception {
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

    @Test
    public void pendingShareOffersTheFirstLiveSessionWithoutRestarting() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        TermuxAppSharedProperties.init(app);
        EvidenceStore store = new EvidenceStore(app, temp.newFolder("pending-share"), Runnable::run, Runnable::run);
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
        AlertDialog chooser = ShadowAlertDialog.getLatestAlertDialog();
        assertNotNull(chooser);
        assertTrue(chooser.isShowing());
        chooser.getListView().performItemClick(null, 0, 0);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals("waiting", store.get(target.mHandle).text);
        activity.termuxSessionListNotifyUpdated();
        assertFalse(ShadowAlertDialog.getLatestAlertDialog().isShowing());
    }

    @Test
    public void pendingSharesSurviveRecreationButConsumedSharesAreNotReplayed() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        ReflectionHelpers.setField(app, "mEvidenceStore",
            new EvidenceStore(app, temp.newFolder("share-state"), Runnable::run, Runnable::run));
        TermuxActivity activity = activities.build(TermuxActivity.class).get();
        activity.setTheme(R.style.Theme_TermuxActivity_DayNight_NoActionBar);
        activity.setContentView(R.layout.activity_termux);
        EvidenceDock dock = new EvidenceDock(activity);
        Intent share = new Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "shared note");
        dock.handleNewSharedIntent(share);
        Bundle state = new Bundle();
        dock.saveState(state);
        assertNotNull(state.getParcelable("evidence_pending_share", Intent.class));
        EvidenceDock restored = new EvidenceDock(activity);
        restored.restoreState(state);
        Bundle restoredState = new Bundle();
        restored.saveState(restoredState);
        Intent pending = restoredState.getParcelable("evidence_pending_share", Intent.class);
        assertEquals("shared note", pending.getStringExtra(Intent.EXTRA_TEXT));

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
        TestSessions.register("Short-lived", manager);
        TestSessions.register("Still running", manager);
        restored.onStart();
        AlertDialog beforeStop = ShadowAlertDialog.getLatestAlertDialog();
        assertTrue(beforeStop.isShowing());
        restored.onStop();
        assertFalse(beforeStop.isShowing());
        restored.onStart();
        AlertDialog resumed = ShadowAlertDialog.getLatestAlertDialog();
        assertNotSame(beforeStop, resumed);
        assertTrue(resumed.isShowing());
        manager.untrackSession(manager.mTermuxSessions.get(0));
        resumed.getListView().performItemClick(null, 0, 0);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertNull(activity.getCurrentSession());
        assertFalse(((TermuxApplication) activity.getApplication()).getEvidenceStore().isImporting());
        AlertDialog refreshed = ShadowAlertDialog.getLatestAlertDialog();
        assertNotSame(resumed, refreshed);
        assertEquals(1, refreshed.getListView().getAdapter().getCount());
        TestSessions.markShell(manager.mTermuxSessions.get(0).getTerminalSession(), -1);
        refreshed.getListView().performItemClick(null, 0, 0);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertNull(activity.getCurrentSession());
        assertFalse(((TermuxApplication) activity.getApplication()).getEvidenceStore().isImporting());
        restored.saveState(restoredState);
        assertNotNull(restoredState.getParcelable("evidence_pending_share", Intent.class));
        dock.dispose();
        restored.dispose();
        completed.dispose();
    }

    @Test
    public void duplicateShareUrisAreNotImportedTwice() {
        Uri uri = Uri.parse("content://pictures/photo");
        Intent intent = new Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uri);
        intent.setClipData(ClipData.newRawUri("photo", uri));
        assertEquals(1, EvidenceDock.uris(intent).size());
    }
}
