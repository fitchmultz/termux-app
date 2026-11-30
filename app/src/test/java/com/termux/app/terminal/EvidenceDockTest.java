package com.termux.app.terminal;

import android.content.Context;
import android.content.DialogInterface;
import android.os.Bundle;
import android.widget.EditText;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.app.TermuxApplication;
import com.termux.app.TermuxService;
import com.termux.shared.shell.command.ExecutionCommand;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.shell.TermuxShellManager;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;
import com.termux.shared.termux.settings.preferences.TermuxPreferenceConstants;
import com.termux.shared.termux.terminal.TermuxTerminalSessionClientBase;
import com.termux.shared.termux.terminal.TermuxTerminalViewClientBase;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowAlertDialog;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

import java.nio.charset.StandardCharsets;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 28, application = EvidenceDockTest.TestApplication.class, shadows = TerminalPaneLayoutTest.NoPty.class)
public class EvidenceDockTest {
    public static class TestApplication extends TermuxApplication {
        @Override public void onCreate() { }
    }

    private TerminalSession session(String name) {
        TermuxTerminalSessionClientBase client = new TermuxTerminalSessionClientBase();
        TerminalSession session = new TerminalSession("/unused", "/", new String[0], new String[0], 100, client);
        ReflectionHelpers.setField(session, "mEmulator", new TerminalEmulator(session, 80, 24, 8, 16, 100, client));
        TestSessions.markShell(session, 1234);
        session.mSessionName = name;
        return session;
    }

    private String input(TerminalSession session) {
        Object queue = ReflectionHelpers.getField(session, "mTerminalToProcessIOQueue");
        byte[] bytes = new byte[4096];
        int count = ReflectionHelpers.callInstanceMethod(queue, "read", ClassParameter.from(byte[].class, bytes), ClassParameter.from(boolean.class, false));
        return new String(bytes, 0, count, StandardCharsets.UTF_8);
    }

    @Test
    public void draftsRoutePerSessionAndOnlyExplicitControlsWriteBracketedInput() throws Exception {
        // Attach real app views without starting Termux's process/service lifecycle.
        TermuxActivity activity = Robolectric.buildActivity(TermuxActivity.class).get();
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
        TerminalSession a = session("Agent"), b = session("Tests");
        panes.showSession(a);
        EditText editor = activity.findViewById(R.id.terminal_toolbar_stacked_text_input);
        editor.setText("line one\nline two");
        assertEquals("", input(a));
        activity.findViewById(R.id.evidence_insert).performClick();
        assertEquals("", input(a));
        assertEquals("line one\nline two", editor.getText().toString());
        byte[] enable = "\033[?2004h".getBytes(StandardCharsets.UTF_8);
        a.getEmulator().append(enable, enable.length);
        activity.findViewById(R.id.evidence_insert).performClick();
        assertEquals("\033[200~line one\rline two\033[201~", input(a));
        assertEquals("", editor.getText().toString());
        editor.setText("draft A");
        panes.openBeside(b);
        assertEquals("", editor.getText().toString());
        editor.setText("draft B");
        panes.showSession(a);
        assertEquals("draft A", editor.getText().toString());
        activity.findViewById(R.id.evidence_send).performClick();
        assertEquals("", input(a));
        android.app.AlertDialog staleConfirmation = ShadowAlertDialog.getLatestAlertDialog();
        panes.showSession(b);
        staleConfirmation.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        assertEquals("", input(a));
        assertEquals("", input(b));
        panes.showSession(a);
        activity.findViewById(R.id.evidence_send).performClick();
        ShadowAlertDialog.getLatestAlertDialog().getButton(DialogInterface.BUTTON_POSITIVE).performClick();
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        assertEquals("\033[200~draft A\033[201~\r", input(a));
        assertEquals("", input(b));
        panes.showSession(b);
        assertEquals("draft B", editor.getText().toString());
        activity.showEvidenceDock();
        panes.setSplitOrientation(android.widget.LinearLayout.HORIZONTAL);
        android.view.View root = activity.findViewById(R.id.activity_termux_root_view);
        TerminalPaneLayoutTest.size(root, 900, 1000);
        TerminalPaneLayoutTest.capture(root, "evidence-wide");
        TerminalPaneLayoutTest.size(root, 400, 900);
        TerminalPaneLayoutTest.capture(root, "evidence-cover");
        dock.dispose();
    }

    @Test
    public void rejectedAtomicAdmissionPreservesDraftAndWritesNothing() {
        TermuxActivity activity = Robolectric.buildActivity(TermuxActivity.class).get();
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
        TerminalSession a = session("Agent");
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
    public void pendingSharesSurviveRecreationButConsumedSharesAreNotReplayed() {
        TermuxActivity activity = Robolectric.buildActivity(TermuxActivity.class).get();
        activity.setTheme(R.style.Theme_TermuxActivity_DayNight_NoActionBar);
        activity.setContentView(R.layout.activity_termux);
        EvidenceDock dock = new EvidenceDock(activity);
        android.content.Intent share = new android.content.Intent(android.content.Intent.ACTION_SEND)
            .putExtra(android.content.Intent.EXTRA_TEXT, "shared note");
        dock.handleNewSharedIntent(share);
        Bundle state = new Bundle();
        dock.saveState(state);
        assertNotNull(state.getParcelable("evidence_pending_share"));
        EvidenceDock restored = new EvidenceDock(activity);
        restored.restoreState(state);
        Bundle restoredState = new Bundle();
        restored.saveState(restoredState);
        android.content.Intent pending = restoredState.getParcelable("evidence_pending_share");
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
        assertNull(completedState.getParcelable("evidence_pending_share"));

        TermuxService service = Robolectric.buildService(TermuxService.class).get();
        TermuxShellManager manager = new TermuxShellManager(activity);
        ReflectionHelpers.setField(service, "mShellManager", manager);
        ReflectionHelpers.setField(activity, "mTermuxService", service);
        for (String name : new String[]{"Short-lived", "Still running"}) {
            TerminalSession terminal = session(name);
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
        assertNotNull(restoredState.getParcelable("evidence_pending_share"));
        dock.dispose();
        restored.dispose();
        completed.dispose();
    }

    @Test
    public void screenAwakeToggleAppliesToBothViews() {
        TermuxActivity activity = Robolectric.buildActivity(TermuxActivity.class).get();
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
        TermuxActivity activity = Robolectric.buildActivity(TermuxActivity.class).get();
        activity.setTheme(R.style.Theme_TermuxActivity_DayNight_NoActionBar);
        activity.setContentView(R.layout.activity_termux);
        TerminalPaneLayout panes = activity.findViewById(R.id.terminal_panes);
        ReflectionHelpers.setField(activity, "mTerminalPanes", panes);
        TestActivities.markStarted(activity);
        for (TerminalView terminal : panes.getTerminals()) {
            terminal.setTerminalViewClient(new TermuxTerminalViewClientBase());
            panes.setFontSize(terminal, 16);
        }
        TerminalSession a = session("Agent"), b = session("Tests");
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
    public void staleActivitySaveCannotOverwriteAnImportResult() {
        TermuxActivity activity = Robolectric.buildActivity(TermuxActivity.class).get();
        activity.setTheme(R.style.Theme_TermuxActivity_DayNight_NoActionBar);
        activity.setContentView(R.layout.activity_termux);
        TerminalPaneLayout panes = activity.findViewById(R.id.terminal_panes);
        ReflectionHelpers.setField(activity, "mTerminalPanes", panes);
        for (TerminalView terminal : panes.getTerminals()) terminal.setTerminalViewClient(new TermuxTerminalViewClientBase());
        EvidenceDock dock = new EvidenceDock(activity);
        TerminalSession target = session("Agent");
        dock.setSession(target);
        EditText editor = activity.findViewById(R.id.terminal_toolbar_stacked_text_input);
        editor.setText("original");
        dock.onStop();
        EvidenceStore store = ((TermuxApplication) activity.getApplication()).getEvidenceStore();
        store.get(target.mHandle).text = "original\nimported evidence";
        store.save(target.mHandle);
        dock.saveState(new Bundle());
        EvidenceStore reloaded = new EvidenceStore(activity);
        assertEquals("original\nimported evidence", reloaded.get(target.mHandle).text);
        dock.dispose();
    }
}
