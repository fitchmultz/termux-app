package com.termux.app.terminal;

import android.database.DataSetObserver;
import android.graphics.drawable.ColorDrawable;
import android.widget.ListView;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.shared.termux.terminal.TermuxTerminalViewClientBase;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TextStyle;
import com.termux.view.TerminalView;

import org.junit.Rule;
import org.junit.Test;
import org.robolectric.shadows.ShadowToast;
import org.robolectric.util.ReflectionHelpers;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class TermuxTerminalSessionActivityClientTest extends KeyboardNavigationFixture {
    @Rule public final TestActivities activities = new TestActivities();

    @Test public void hiddenSessionTitleChangesRefreshDrawerOnceWithoutShowingToasts() {
        TerminalSession hidden = session("hidden");
        TerminalSession shown = session("shown");
        TermuxActivity activity = start().visible().get();
        TermuxTerminalSessionActivityClient client = activity.getTermuxTerminalSessionClient();
        client.setCurrentSession(shown);
        hidden.updateTerminalSessionClient(client);
        idle();
        assertTrue(activity.isSessionVisible(shown));
        assertFalse(activity.isSessionVisible(hidden));

        AtomicInteger refreshes = new AtomicInteger();
        ListView list = activity.findViewById(R.id.terminal_sessions_list);
        list.getAdapter().registerDataSetObserver(new DataSetObserver() {
            @Override public void onChanged() { refreshes.incrementAndGet(); }
        });
        ShadowToast.reset();
        changeTitle(hidden, "first");
        changeTitle(hidden, "latest");
        assertEquals("latest", hidden.getTitle());
        assertEquals(0, refreshes.get());
        idle();
        assertEquals(1, refreshes.get());
        assertEquals(0, ShadowToast.shownToastCount());

        TestActivities.markCreated(activity);
        changeTitle(hidden, "activity stopped");
        idle();
        assertEquals(1, refreshes.get());
        assertEquals(0, ShadowToast.shownToastCount());
        TestActivities.markStarted(activity);
    }

    @Test public void otherPaneColorUpdatesCannotExposeAnUnfinishedSynchronizedFrame() {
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
        int background = TextStyle.COLOR_INDEX_BACKGROUND;
        int original = a.getEmulator().mColors.mCurrentColors[background];
        byte[] unfinished = "\033[?2026h\033]11;#123456\007".getBytes(StandardCharsets.UTF_8);
        a.getEmulator().append(unfinished, unfinished.length);
        assertTrue(a.getEmulator().isSynchronizedOutputActive());
        assertNotEquals(original, a.getEmulator().mColors.mCurrentColors[background]);
        TermuxTerminalSessionActivityClient client = new TermuxTerminalSessionActivityClient(activity);
        client.onColorsChanged(b);
        assertEquals(original, ((ColorDrawable) panes.getTerminals()[0].getBackground()).getColor());
        byte[] complete = "\033[?2026l".getBytes(StandardCharsets.UTF_8);
        a.getEmulator().append(complete, complete.length);
        client.onColorsChanged(a);
        assertEquals(a.getEmulator().mColors.mCurrentColors[background],
            ((ColorDrawable) panes.getTerminals()[0].getBackground()).getColor());
    }

    private static void changeTitle(TerminalSession session, String title) {
        byte[] osc = ("\033]2;" + title + "\007").getBytes(StandardCharsets.UTF_8);
        session.getEmulator().append(osc, osc.length);
    }
}
