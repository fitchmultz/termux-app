package com.termux.app.terminal;

import android.content.Context;
import android.content.SharedPreferences;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;

import com.termux.app.TermuxActivity;
import com.termux.shared.shell.command.ExecutionCommand;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;
import com.termux.terminal.TerminalSession;

import org.junit.Test;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

import static org.junit.Assert.*;

public class KeyboardSessionTest extends KeyboardNavigationFixture {
    @Test @Config(shadows = {TestSessions.NoPty.class, TerminalImeComposingFixture.RecordingImm.class})
    public void composingConnectionRestartsAfterActualFinishedSessionRemoval() throws Exception {
        TerminalSession first = session("one"), second = session("two");
        // Complete the first PRIVATE load before build() opens the same file in both modes.
        Context packageContext = app.createPackageContext(TermuxConstants.TERMUX_PACKAGE_NAME,
            Context.CONTEXT_RESTRICTED);
        SharedPreferences primed = packageContext.getSharedPreferences(
            TermuxConstants.TERMUX_DEFAULT_PREFERENCES_FILE_BASENAME_WITHOUT_EXTENSION, Context.MODE_PRIVATE);
        assertTrue("The isolated preference fixture must start empty", primed.getAll().isEmpty());
        com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences preferences =
            com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences.build(app, true);
        assertNotNull(preferences);
        assertSame(primed, preferences.getSharedPreferences());
        preferences.setImeComposingEnabled(true);
        assertTrue(preferences.isImeComposingEnabled());
        try {
            TermuxActivity activity = start().get();
            assertTrue(activity.getPreferences().isImeComposingEnabled());
            TestActivities.size(activity.findViewById(com.termux.R.id.activity_termux_root_view), 900, 650);
            activity.getTermuxTerminalSessionClient().setCurrentSession(first);
            assertTrue(activity.getTerminalView().requestFocus());
            idle();
            InputConnection old = activity.getTerminalView().onCreateInputConnection(new EditorInfo());
            old.setComposingText("old preedit", 1);
            // Give the fake finished process the real service exit callback, without starting a PTY.
            TermuxSession existing = manager.mTermuxSessions.get(0);
            manager.mTermuxSessions.set(0, ReflectionHelpers.callConstructor(TermuxSession.class,
                ClassParameter.from(TerminalSession.class, first),
                ClassParameter.from(ExecutionCommand.class, existing.getExecutionCommand()),
                ClassParameter.from(TermuxSession.TermuxSessionClient.class, activity.getTermuxService()),
                ClassParameter.from(boolean.class, false)));
            TestSessions.markShell(first, -1);
            TerminalImeComposingFixture.RecordingImm.clear();
            activity.getTermuxTerminalSessionClient().removeFinishedSession(first);
            assertEquals(1, activity.getTermuxService().getTermuxSessionsSize());
            assertSame(second, activity.getCurrentSession());
            idle();
            assertTrue(TerminalImeComposingFixture.RecordingImm.restarts.contains(activity.getTerminalView()));
            assertFalse(old.commitText("late", 1));
            InputConnection current = activity.getTerminalView().onCreateInputConnection(new EditorInfo());
            current.commitText("new target", 1);
            assertEquals("new target", input(second));
            assertEquals("", input(first));
        } finally {
            TerminalImeComposingFixture.RecordingImm.clear();
            preferences.setImeComposingEnabled(false);
        }
    }

    @Test public void savedControlsApplyOnReturnWithoutReplacingTheSession() throws Exception {
        TerminalSession terminal = session("one");
        ActivityController<TermuxActivity> controller = start();
        TermuxActivity activity = controller.get();
        idle();
        controller.pause().stop();
        assertTrue(new com.termux.app.terminal.io.ExtraKeysLayout("[[ESC]]").save(app));
        controller.restart().start().resume().visible();
        TestActivities.size(activity.findViewById(com.termux.R.id.activity_termux_root_view), 400, 650);
        assertEquals(1, activity.getExtraKeysView().getChildCount());
        assertNotNull(key(activity, "ESC"));
        assertSame(terminal, activity.getCurrentSession());

        controller.pause().stop();
        assertTrue(com.termux.app.terminal.io.ExtraKeysLayout.useFile(app));
        controller.restart().start().resume().visible();
        TestActivities.size(activity.findViewById(com.termux.R.id.activity_termux_root_view), 400, 650);
        assertNotNull(key(activity, activity.getString(com.termux.shared.R.string.extra_keyboard)));
        int[] created = {0};
        TermuxTerminalSessionActivityClient client = new TermuxTerminalSessionActivityClient(activity) {
            @Override public void addNewSession(boolean failsafe, String name) {
                assertFalse(failsafe);
                assertNull(name);
                created[0]++;
            }
        };
        activity.getExtraKeysView().setExtraKeysViewClient(new com.termux.app.terminal.io.TermuxTerminalExtraKeys(
            activity, activity.getTerminalView(), activity.getTermuxTerminalViewClient(), client));
        key(activity, "New session").performClick();
        assertEquals(1, created[0]);
        assertSame(terminal, activity.getCurrentSession());
    }
}
