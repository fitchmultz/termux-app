package com.termux.app.terminal;

import android.app.AlertDialog;
import android.app.Application;
import android.content.ComponentName;
import android.content.DialogInterface;
import android.content.Intent;
import android.os.Bundle;
import android.os.Looper;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.app.TermuxApplication;
import com.termux.app.TermuxService;
import com.termux.app.TestApplication;
import com.termux.shared.termux.settings.properties.TermuxAppSharedProperties;
import com.termux.shared.termux.shell.TermuxShellManager;
import com.termux.shared.termux.terminal.TermuxTerminalViewClientBase;
import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowAlertDialog;
import org.robolectric.shadows.ShadowToast;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.Executor;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = TestApplication.class, shadows = TestSessions.NoPty.class)
public class EvidenceDockTest {
    @Rule public final TestActivities activities = new TestActivities();
    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    private record DockBench(TermuxActivity activity, TerminalPaneLayout panes, EvidenceDock dock, File storeDir) {}

    private DockBench createDockBench() throws Exception {
        File dir = temp.newFolder("evidence");
        Application app = RuntimeEnvironment.getApplication();
        ReflectionHelpers.setField(app, "mEvidenceStore", new EvidenceStore(app, dir, Runnable::run, Runnable::run));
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
        panes.setOnActiveChanged(view -> ReflectionHelpers.callInstanceMethod(
            activity, "onTerminalPaneChanged", ClassParameter.from(TerminalView.class, view)));
        return new DockBench(activity, panes, dock, dir);
    }

    private TermuxActivity startActivity(File storeDir, Executor imports, boolean registerOriginal) {
        Application app = RuntimeEnvironment.getApplication();
        TermuxAppSharedProperties.init(app);
        ReflectionHelpers.setField(app, "mEvidenceStore", new EvidenceStore(app, storeDir, imports, Runnable::run));
        TermuxShellManager manager = new TermuxShellManager(app);
        if (registerOriginal) TestSessions.register("Original", manager);
        TermuxService service = Robolectric.buildService(TermuxService.class).get();
        ReflectionHelpers.setField(service, "mShellManager", manager);
        Shadows.shadowOf(app).setComponentNameAndServiceForBindService(
            new ComponentName(app, TermuxService.class), service.onBind(new Intent(app, TermuxService.class)));
        TermuxActivity activity = activities.build(TermuxActivity.class).setup().get();
        activity.showEvidenceDock();
        return activity;
    }

    private static void enableBracketedPaste(TerminalSession session) {
        byte[] enable = "\033[?2004h".getBytes(StandardCharsets.UTF_8);
        session.getEmulator().append(enable, enable.length);
    }

    private static void acceptEvidenceDialog(int button) {
        ShadowAlertDialog.getLatestAlertDialog().getButton(button).performClick();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    @Test
    public void draftsRoutePerSessionAndOnlyExplicitControlsWriteBracketedInput() throws Exception {
        DockBench bench = createDockBench();
        TermuxActivity activity = bench.activity();
        TerminalPaneLayout panes = bench.panes();
        TerminalSession a = TestSessions.create("Agent"), b = TestSessions.create("Tests");
        panes.showSession(a);
        EditText editor = activity.findViewById(R.id.terminal_toolbar_stacked_text_input);
        editor.setText("line one\nline two");
        assertEquals("", TestSessions.input(a));
        activity.findViewById(R.id.evidence_insert).performClick();
        assertEquals("", TestSessions.input(a));
        assertEquals("line one\nline two", editor.getText().toString());
        enableBracketedPaste(a);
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
        AlertDialog staleConfirmation = ShadowAlertDialog.getLatestAlertDialog();
        panes.showSession(b);
        staleConfirmation.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals("", TestSessions.input(a));
        assertEquals("", TestSessions.input(b));
        panes.showSession(a);
        activity.findViewById(R.id.evidence_send).performClick();
        acceptEvidenceDialog(DialogInterface.BUTTON_POSITIVE);
        assertEquals("\033[200~draft A\033[201~\r", TestSessions.input(a));
        assertEquals("", TestSessions.input(b));
        panes.showSession(b);
        assertEquals("draft B", editor.getText().toString());
        bench.dock().dispose();
    }

    @Test
    public void rejectedAtomicAdmissionPreservesDraftAndWritesNothing() throws Exception {
        DockBench bench = createDockBench();
        TermuxActivity activity = bench.activity();
        TerminalSession a = TestSessions.create("Agent");
        bench.panes().showSession(a);
        enableBracketedPaste(a);

        // Fill the 4 MiB input ring to 17 bytes remaining: paste alone (17B) would fit, but atomic paste+\r (18B) must fail cleanly.
        int targetFill = (4 * 1024 * 1024) - 17;
        byte[] chunk = new byte[65536];
        Arrays.fill(chunk, (byte) 'x');
        int written = 0;
        while (written < targetFill) {
            int step = Math.min(chunk.length, targetFill - written);
            assertTrue(a.tryWrite(chunk, 0, step));
            written += step;
        }

        EditText editor = activity.findViewById(R.id.terminal_toolbar_stacked_text_input);
        editor.setText("hello");
        activity.findViewById(R.id.evidence_send).performClick();
        acceptEvidenceDialog(DialogInterface.BUTTON_POSITIVE);

        assertEquals("Rejected atomic Send must preserve draft", "hello", editor.getText().toString());
        Object queue = ReflectionHelpers.getField(a, "mTerminalToProcessIOQueue");
        byte[] drain = new byte[65536];
        int total = 0, read;
        while ((read = ReflectionHelpers.callInstanceMethod(queue, "read",
            ClassParameter.from(byte[].class, drain), ClassParameter.from(boolean.class, false))) > 0) {
            total += read;
        }
        assertEquals("Rejected atomic Send must write zero extra bytes", targetFill, total);
        bench.dock().dispose();
    }

    @Test
    public void sendConfirmationUsesTheCurrentDraftAndRejectsUnsafeChanges() throws Exception {
        TermuxActivity activity = startActivity(temp.newFolder("send-confirm"), task -> {}, true);
        EvidenceStore store = ((TermuxApplication) activity.getApplication()).getEvidenceStore();
        TerminalSession target = activity.getCurrentSession();
        EditText editor = activity.findViewById(R.id.terminal_toolbar_stacked_text_input);
        View send = activity.findViewById(R.id.evidence_send);

        // Unsafe edits while the confirmation dialog is open reject without writing.
        Object[][] rejectedCases = {
            {"initial", "edited\nbefore confirming", R.string.evidence_no_bracketed_paste},
            {"another draft", "", R.string.evidence_empty},
        };
        for (Object[] c : rejectedCases) {
            editor.setText((String) c[0]);
            send.performClick();
            editor.setText((String) c[1]);
            acceptEvidenceDialog(DialogInterface.BUTTON_POSITIVE);
            assertEquals("", TestSessions.input(target));
            assertEquals(c[1], editor.getText().toString());
            assertEquals(activity.getString((int) c[2]), ShadowToast.getTextOfLatestToast());
        }

        // Safe single-line edit sends the latest draft text.
        editor.setText("before");
        send.performClick();
        editor.setText("current");
        acceptEvidenceDialog(DialogInterface.BUTTON_POSITIVE);
        assertEquals("current\r", TestSessions.input(target));
        assertEquals("", editor.getText().toString());

        // Starting an import while confirmation is open rejects Send until import finishes.
        editor.setText("wait");
        send.performClick();
        store.importEvidence(target.mHandle, "Agent", "new evidence", new ArrayList<>());
        assertTrue(store.isImporting());
        acceptEvidenceDialog(DialogInterface.BUTTON_POSITIVE);
        assertEquals("", TestSessions.input(target));
        assertEquals("wait", editor.getText().toString());
        assertEquals(activity.getString(R.string.evidence_import_busy), ShadowToast.getTextOfLatestToast());
    }

    @Test
    public void removingAnAttachmentPersistsUncheckpointedTextAndDisposingClosesDialogs() throws Exception {
        File storeDir = temp.newFolder("attachments");
        TermuxActivity activity = startActivity(storeDir, Runnable::run, true);
        TerminalSession target = activity.getCurrentSession();
        EvidenceStore store = ((TermuxApplication) activity.getApplication()).getEvidenceStore();
        EvidenceDock dock = ReflectionHelpers.getField(activity, "mEvidenceDock");
        EditText editor = activity.findViewById(R.id.terminal_toolbar_stacked_text_input);
        store.get(target.mHandle).files.add("/private/evidence/screenshot.png");
        store.save(target.mHandle);
        ReflectionHelpers.callInstanceMethod(dock, "refreshAttachments");
        LinearLayout attachments = activity.findViewById(R.id.evidence_attachments);
        editor.setText("uncheckpointed");
        attachments.getChildAt(0).performClick();
        acceptEvidenceDialog(DialogInterface.BUTTON_POSITIVE);
        EvidenceStore restored = new EvidenceStore(activity, storeDir, Runnable::run, Runnable::run);
        assertEquals("uncheckpointed", restored.get(target.mHandle).text);
        assertTrue(restored.get(target.mHandle).files.isEmpty());

        store.get(target.mHandle).files.add("/private/evidence/new.png");
        ReflectionHelpers.callInstanceMethod(dock, "refreshAttachments");
        attachments.getChildAt(0).performClick();
        AlertDialog attachment = ShadowAlertDialog.getLatestAlertDialog();
        assertTrue(attachment.isShowing());
        enableBracketedPaste(target);
        activity.findViewById(R.id.evidence_send).performClick();
        assertFalse(attachment.isShowing());
        AlertDialog send = ShadowAlertDialog.getLatestAlertDialog();
        assertTrue(send.isShowing());
        send.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
        dock.dispose();
        assertFalse(send.isShowing());
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals("", TestSessions.input(target));
        assertEquals("uncheckpointed", editor.getText().toString());
    }

    @Test
    public void stopAndSavedStateEnqueueOneSnapshotPerEdit() throws Exception {
        TermuxApplication app = (TermuxApplication) RuntimeEnvironment.getApplication();
        ArrayDeque<Runnable> writes = new ArrayDeque<>();
        EvidenceStore store = new EvidenceStore(app, temp.newFolder("snapshots"), Runnable::run, writes::add);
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
        dock.dispose();
    }

    @Test
    public void staleActivitySaveCannotOverwriteAnImportResult() throws Exception {
        DockBench bench = createDockBench();
        TermuxActivity activity = bench.activity();
        EvidenceDock dock = bench.dock();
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
        EvidenceStore reloaded = new EvidenceStore(activity, bench.storeDir(), Runnable::run, Runnable::run);
        assertEquals("original\nimported evidence", reloaded.get(target.mHandle).text);
        dock.dispose();
    }

    @Test
    public void editorDefersDraftCopyUntilBoundariesAndReusesAttachmentButtonsByPath() throws Exception {
        TermuxActivity activity = startActivity(temp.newFolder("lazy-copy"), Runnable::run, false);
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
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300));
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
        LinearLayout chips = activity.findViewById(R.id.evidence_attachments);
        String p1 = "/data/data/com.termux/files/home/one.txt";
        String p2 = "/data/data/com.termux/files/home/two.txt";
        store.get(b.mHandle).files.add(p1);
        ReflectionHelpers.callInstanceMethod(dock, "refreshAttachments");
        View firstButton = chips.getChildAt(0);
        store.get(b.mHandle).files.add(p2);
        ReflectionHelpers.callInstanceMethod(dock, "refreshAttachments");
        assertEquals(2, chips.getChildCount());
        assertSame(firstButton, chips.getChildAt(0));
        View secondButton = chips.getChildAt(1);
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
