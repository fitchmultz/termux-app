package com.termux.app.terminal;

import android.database.DataSetObserver;
import android.widget.ListView;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.terminal.TerminalSession;

import org.junit.Test;
import org.robolectric.shadows.ShadowToast;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class TermuxTerminalSessionActivityClientTest extends KeyboardNavigationFixture {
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

    private static void changeTitle(TerminalSession session, String title) {
        byte[] osc = ("\033]2;" + title + "\007").getBytes(StandardCharsets.UTF_8);
        session.getEmulator().append(osc, osc.length);
    }
}
