package com.termux.app.terminal;

import com.termux.shared.shell.command.ExecutionCommand;
import com.termux.shared.termux.shell.TermuxShellManager;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;
import com.termux.shared.termux.terminal.TermuxTerminalSessionClientBase;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;

import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

import java.nio.charset.StandardCharsets;

/**
 * Helpers for tests that attach a {@link TerminalSession} to app views without starting a shell.
 *
 * <p>A session's shell lifecycle is one value, so a fixture that fakes a live or finished shell must
 * set the pid and the state together. Otherwise the session looks created-but-never-started and
 * rejects input that the test expects to be written.
 */
final class TestSessions {

    private TestSessions() { }

    @Implements(className = "com.termux.terminal.JNI", isInAndroidSdk = false)
    public static class NoPty {
        @Implementation protected static void __staticInitializer__() {}
        @Implementation protected static void setPtyWindowSize(int fd, int rows, int columns, int width, int height) {}
    }

    static TerminalSession create(String name) {
        return create(name, 1234);
    }

    private static TerminalSession create(String name, int pid) {
        TermuxTerminalSessionClientBase client = new TermuxTerminalSessionClientBase();
        TerminalSession result = new TerminalSession("/unused", "/", new String[0], new String[0], 100, client);
        ReflectionHelpers.setField(result, "mEmulator", new TerminalEmulator(result, 80, 24, 8, 16, 100, client));
        markShell(result, pid);
        result.mSessionName = name;
        return result;
    }

    static TerminalSession register(String name, TermuxShellManager manager) {
        TerminalSession terminal = create(name, Integer.MAX_VALUE);
        ExecutionCommand command = new ExecutionCommand(1, "/unused", new String[0], null, "/",
            ExecutionCommand.Runner.TERMINAL_SESSION.getName(), true);
        TermuxSession session = ReflectionHelpers.callConstructor(TermuxSession.class,
            ClassParameter.from(TerminalSession.class, terminal),
            ClassParameter.from(ExecutionCommand.class, command),
            ClassParameter.from(TermuxSession.TermuxSessionClient.class, null),
            ClassParameter.from(boolean.class, false));
        manager.mTermuxSessions.add(session);
        return terminal;
    }

    static String input(TerminalSession target) {
        Object queue = ReflectionHelpers.getField(target, "mTerminalToProcessIOQueue");
        byte[] bytes = new byte[4096];
        int count = ReflectionHelpers.callInstanceMethod(queue, "read",
            ClassParameter.from(byte[].class, bytes), ClassParameter.from(boolean.class, false));
        return new String(bytes, 0, count, StandardCharsets.UTF_8);
    }

    /** Mark the session as having a shell at {@code pid}; a negative pid means it already exited. */
    static void markShell(TerminalSession session, int pid) {
        ReflectionHelpers.setField(session, "mShellPid", pid);
        ReflectionHelpers.setField(session, "mShellState",
            pid > 0 ? TerminalSession.ShellState.RUNNING : TerminalSession.ShellState.EXITED);
    }
}
