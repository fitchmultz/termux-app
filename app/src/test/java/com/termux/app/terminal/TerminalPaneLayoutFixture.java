package com.termux.app.terminal;

import android.app.Activity;
import android.app.Application;
import android.os.Handler;
import android.os.Looper;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.app.terminal.io.TermuxTerminalExtraKeys;
import com.termux.shared.termux.settings.properties.TermuxAppSharedProperties;
import com.termux.shared.termux.terminal.TermuxTerminalViewClientBase;
import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;

import org.junit.Rule;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

import java.nio.charset.StandardCharsets;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application.class, qualifiers = "w900dp-h1000dp-mdpi", shadows = TestSessions.NoPty.class)
public abstract class TerminalPaneLayoutFixture {
    @Rule public final TestActivities activities = new TestActivities();

    TerminalPaneLayout layout(Activity activity) {
        TerminalPaneLayout panes = unmeasuredLayout(activity);
        TestActivities.size(panes, 900, 1000);
        return panes;
    }

    TerminalPaneLayout unmeasuredLayout(Activity activity) {
        TerminalPaneLayout panes = new TerminalPaneLayout(activity, null);
        for (TerminalView terminal : panes.getTerminals()) {
            terminal.setTerminalViewClient(new TermuxTerminalViewClientBase());
            panes.setFontSize(terminal, 16);
        }
        activity.setContentView(panes);
        return panes;
    }

    TerminalSession session(String name) {
        TerminalSession session = TestSessions.create(name);
        byte[] output = ("\033[1;36m" + name + "\033[0m\r\n\r\nIndependent terminal output\r\n$ npm test\r\nTests: 24 passed\r\n\r\nReady for your next command.\r\n").getBytes(StandardCharsets.UTF_8);
        session.getEmulator().append(output, output.length);
        return session;
    }

    String input(TerminalSession session) {
        return TestSessions.input(session);
    }

    void history(TerminalSession session) {
        byte[] bytes = lines(180).getBytes(StandardCharsets.UTF_8);
        session.getEmulator().append(bytes, bytes.length);
    }

    String lines(int count) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < count; i++) text.append("line ").append(i).append("\r\n");
        return text.toString();
    }

    /** Use the real session handler and activity client, replacing only native PTY I/O. */
    TermuxActivity notificationActivity() {
        return notificationActivity(activities.build(TermuxActivity.class));
    }

    TermuxActivity notificationActivity(ActivityController<TermuxActivity> controller) {
        TermuxActivity activity = controller.get();
        activity.setTheme(R.style.Theme_TermuxActivity_DayNight_NoActionBar);
        TerminalPaneLayout panes = layout(activity);
        ReflectionHelpers.setField(activity, "mTerminalPanes", panes);
        ReflectionHelpers.setField(activity, "mTerminalView", panes.getActiveTerminal());
        TestActivities.markStarted(activity);
        ReflectionHelpers.setField(activity, "mProperties", TermuxAppSharedProperties.init(activity));
        TermuxTerminalSessionActivityClient client = new TermuxTerminalSessionActivityClient(activity);
        ReflectionHelpers.setField(activity, "mTermuxTerminalSessionActivityClient", client);
        ReflectionHelpers.setField(activity, "mTermuxTerminalViewClient", new TermuxTerminalViewClient(activity, client));
        return activity;
    }

    void output(TerminalSession session, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        Object queue = ReflectionHelpers.getField(session, "mProcessToTerminalIOQueue");
        assertTrue(ReflectionHelpers.callInstanceMethod(queue, "write",
            ClassParameter.from(byte[].class, bytes), ClassParameter.from(int.class, 0), ClassParameter.from(int.class, bytes.length)));
        Handler handler = ReflectionHelpers.getField(session, "mMainThreadHandler");
        handler.sendEmptyMessage(ReflectionHelpers.getStaticField(TerminalSession.class, "MSG_NEW_INPUT"));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    TermuxTerminalExtraKeys scrollKey(TermuxActivity activity) {
        return new TermuxTerminalExtraKeys(activity, activity.getTerminalView(),
            activity.getTermuxTerminalViewClient(), activity.getTermuxTerminalSessionClient());
    }
}
