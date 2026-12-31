package com.termux.app.terminal;

import android.app.AlertDialog;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Looper;
import android.text.Spanned;
import android.text.style.StyleSpan;
import android.view.View;
import android.widget.ListView;
import android.widget.TextView;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.app.TermuxService;
import com.termux.app.TestApplication;
import com.termux.shared.termux.shell.TermuxShellManager;
import com.termux.terminal.TerminalSession;

import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;
import org.robolectric.util.ReflectionHelpers;

import java.util.ArrayList;
import java.util.Arrays;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = TestApplication.class, qualifiers = "night", shadows = TestSessions.NoPty.class)
public class TermuxSessionsListViewControllerTest {
    @Rule public final TestActivities activities = new TestActivities();

    private TermuxActivity activity() {
        TermuxActivity activity = activities.build(TermuxActivity.class).get();
        activity.setTheme(R.style.Theme_TermuxActivity_DayNight_NoActionBar);
        return activity;
    }

    @Test
    public void staleSessionRowsIgnoreGesturesAndClearTheRecycledExitStyle() {
        TermuxActivity activity = activity();
        TermuxShellManager manager = new TermuxShellManager(activity);
        TerminalSession failed = TestSessions.register("Failed", manager);
        TestSessions.markShell(failed, -1);
        ReflectionHelpers.setField(failed, "mShellExitStatus", 1);
        var rows = new ArrayList<>(manager.mTermuxSessions);
        rows.add(null);
        var adapter = new TermuxSessionsListViewController(activity, rows);
        var parent = new ListView(activity);
        View row = adapter.getView(0, null, parent);
        TextView title = row.findViewById(R.id.session_title);
        assertEquals(Color.RED, title.getCurrentTextColor());
        assertNotEquals(0, title.getPaintFlags() & Paint.STRIKE_THRU_TEXT_FLAG);

        for (int position : new int[]{1, 2, -1}) {
            assertSame(row, adapter.getView(position, row, parent));
            assertEquals("null session", title.getText().toString());
            assertEquals(Color.WHITE, title.getCurrentTextColor());
            assertEquals(0, title.getPaintFlags() & Paint.STRIKE_THRU_TEXT_FLAG);
            adapter.onItemClick(parent, row, position, 0);
            assertTrue(adapter.onItemLongClick(parent, row, position, 0));
        }
        assertNull(ShadowAlertDialog.getLatestAlertDialog());
    }

    @Test
    public void unchangedRowsReuseStyledTextAndBackgroundWhileTitleAndStatusStillUpdate() {
        TermuxActivity activity = activity();
        TermuxShellManager manager = new TermuxShellManager(activity);
        TerminalSession terminal = TestSessions.register("Agent", manager);
        var adapter = new TermuxSessionsListViewController(activity, manager.mTermuxSessions);
        var parent = new ListView(activity);
        View row = adapter.getView(0, null, parent);
        TextView title = row.findViewById(R.id.session_title);
        CharSequence firstLabel = title.getText();
        var background = title.getBackground();
        assertEquals("[1] Agent", firstLabel.toString());
        assertArrayEquals(new int[]{Typeface.BOLD}, styles((Spanned) firstLabel));
        adapter.getView(0, row, parent);
        assertSame(firstLabel, title.getText());
        assertSame(background, title.getBackground());

        byte[] oscTitle = "\033]2;tmux\007".getBytes(UTF_8);
        terminal.getEmulator().append(oscTitle, oscTitle.length);
        adapter.getView(0, row, parent);
        CharSequence withTitle = title.getText();
        assertEquals("[1] Agent\ntmux", withTitle.toString());
        assertArrayEquals(new int[]{Typeface.BOLD, Typeface.ITALIC}, styles((Spanned) withTitle));
        TestSessions.markShell(terminal, -1);
        ReflectionHelpers.setField(terminal, "mShellExitStatus", 1);
        adapter.getView(0, row, parent);
        assertSame(withTitle, title.getText());
        assertSame(background, title.getBackground());
        assertEquals(Color.RED, title.getCurrentTextColor());
        assertNotEquals(0, title.getPaintFlags() & Paint.STRIKE_THRU_TEXT_FLAG);
    }

    @Test
    public void sessionActionsReplaceThePreviousDialogAndRecheckItsSessionWhenClicked() {
        TermuxActivity activity = activity();
        TermuxShellManager manager = new TermuxShellManager(activity);
        TestSessions.register("Agent", manager);
        var registered = manager.mTermuxSessions.getFirst();
        TermuxService service = Robolectric.buildService(TermuxService.class).get();
        ReflectionHelpers.setField(service, "mShellManager", manager);
        ReflectionHelpers.setField(activity, "mTermuxService", service);
        ReflectionHelpers.setField(activity, "mTermuxTerminalSessionActivityClient",
            new TermuxTerminalSessionActivityClient(activity));
        var adapter = new TermuxSessionsListViewController(activity, service.getTermuxSessions());
        assertThrows(UnsupportedOperationException.class, adapter::clear);
        assertEquals(1, service.getTermuxSessionsSize());
        var parent = new ListView(activity);

        AlertDialog first = showActions(adapter, parent);
        AlertDialog replacement = showActions(adapter, parent);
        assertFalse(first.isShowing());
        assertTrue(replacement.isShowing());
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertSame(replacement, ReflectionHelpers.getField(adapter, "activeDialog"));

        // The removal can occur after the long press, while the old actions are still visible.
        manager.untrackSession(registered);
        assertEquals(0, adapter.getCount());
        Shadows.shadowOf(replacement).clickOnItem(1);
        assertSame(replacement, ShadowAlertDialog.getLatestAlertDialog());
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertNull(ReflectionHelpers.getField(adapter, "activeDialog"));

        manager.trackSession(registered);
        assertEquals(1, adapter.getCount());
        AlertDialog live = showActions(adapter, parent);
        Shadows.shadowOf(live).clickOnItem(1);
        AlertDialog confirmation = ShadowAlertDialog.getLatestAlertDialog();
        assertNotSame(live, confirmation);
        assertEquals(activity.getString(R.string.title_confirm_kill_process),
            Shadows.shadowOf(confirmation).getMessage().toString());
        confirmation.dismiss();

        AlertDialog unbound = showActions(adapter, parent);
        ReflectionHelpers.setField(activity, "mTermuxService", null);
        Shadows.shadowOf(unbound).clickOnItem(1);
        assertSame(unbound, ShadowAlertDialog.getLatestAlertDialog());

        ReflectionHelpers.setField(activity, "mTermuxService", service);
        AlertDialog finishing = showActions(adapter, parent);
        activity.finish();
        Shadows.shadowOf(finishing).clickOnItem(1);
        assertSame(finishing, ShadowAlertDialog.getLatestAlertDialog());
    }

    private static AlertDialog showActions(TermuxSessionsListViewController adapter, ListView parent) {
        assertTrue(adapter.onItemLongClick(parent, null, 0, 0));
        return ShadowAlertDialog.getLatestAlertDialog();
    }

    private static int[] styles(Spanned label) {
        return Arrays.stream(label.getSpans(0, label.length(), StyleSpan.class))
            .mapToInt(StyleSpan::getStyle).sorted().toArray();
    }
}
