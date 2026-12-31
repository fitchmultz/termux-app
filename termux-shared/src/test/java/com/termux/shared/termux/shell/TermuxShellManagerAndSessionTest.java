package com.termux.shared.termux.shell;

import android.app.Application;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.res.Resources;

import androidx.annotation.NonNull;

import com.termux.shared.errors.Errno;
import com.termux.shared.shell.command.ExecutionCommand;
import com.termux.shared.shell.command.environment.AndroidShellEnvironment;
import com.termux.shared.shell.command.runner.app.AppShell;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;
import com.termux.shared.termux.terminal.TermuxTerminalSessionClientBase;
import com.termux.terminal.TerminalSession;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class)
public class TermuxShellManagerAndSessionTest {

    @Before
    public void setUp() {
        resetShellManagerState();
    }

    @After
    public void tearDown() {
        resetShellManagerState();
    }

    private static void resetShellManagerState() {
        ReflectionHelpers.setStaticField(TermuxShellManager.class, "shellManager", null);
        ReflectionHelpers.setStaticField(TermuxShellManager.class, "SHELL_ID", 0);
        TermuxShellManager.APP_SHELL_NUMBER_SINCE_APP_START = 0;
        TermuxShellManager.TERMINAL_SESSION_NUMBER_SINCE_APP_START = 0;
    }

    @Test
    public void shellManagerDeduplicatesTrackedEntriesEnforcesReadOnlyViewsAndWrapsShellId() {
        Application app = RuntimeEnvironment.getApplication();
        TermuxShellManager manager = TermuxShellManager.init(app);
        assertSame(manager, TermuxShellManager.init(app));

        ExecutionCommand cmd = new ExecutionCommand(1, "/bin/sh", null, null, "/",
            ExecutionCommand.Runner.TERMINAL_SESSION.getName(), false);
        var pending = manager.mPendingPluginExecutionCommands;
        var sessions = manager.mTermuxSessions;
        var tasks = manager.mTermuxTasks;
        manager.trackPending(cmd);
        manager.trackPending(cmd);
        assertEquals(List.of(cmd), pending);
        assertThrows(UnsupportedOperationException.class, pending::clear);

        TerminalSession terminal = new TerminalSession("/unused", "/", new String[0],
            new String[0], 100, new TermuxTerminalSessionClientBase());
        TermuxSession session = ReflectionHelpers.callConstructor(TermuxSession.class,
            ClassParameter.from(TerminalSession.class, terminal),
            ClassParameter.from(ExecutionCommand.class, cmd),
            ClassParameter.from(TermuxSession.TermuxSessionClient.class, null),
            ClassParameter.from(boolean.class, false));
        manager.trackSession(session);
        manager.trackSession(session);
        assertEquals(List.of(session), sessions);
        assertTrue(pending.isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> sessions.remove(session));
        manager.untrackSession(session);
        assertTrue(sessions.isEmpty());

        AppShell task = ReflectionHelpers.callConstructor(AppShell.class,
            ClassParameter.from(Process.class, null),
            ClassParameter.from(ExecutionCommand.class, cmd),
            ClassParameter.from(AppShell.AppShellClient.class, null));
        manager.trackPending(cmd);
        manager.trackTask(task);
        manager.trackTask(task);
        assertEquals(List.of(task), tasks);
        assertTrue(pending.isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> tasks.set(0, null));
        manager.untrackTask(task);
        assertTrue(tasks.isEmpty());
        manager.trackPending(cmd);
        assertTrue(manager.retirePending(cmd));
        assertTrue(pending.isEmpty());

        // App-start counters reset cleanly on onAppExit.
        assertEquals(0, TermuxShellManager.getAndIncrementAppShellNumberSinceAppStart());
        assertEquals(0, TermuxShellManager.getAndIncrementTerminalSessionNumberSinceAppStart());
        TermuxShellManager.onAppExit(app);
        assertEquals(0, TermuxShellManager.getAndIncrementAppShellNumberSinceAppStart());
        assertEquals(0, TermuxShellManager.getAndIncrementTerminalSessionNumberSinceAppStart());

        // SHELL_ID wraps cleanly to 0 at Integer.MAX_VALUE instead of wrapping negative into -1.
        ReflectionHelpers.setStaticField(TermuxShellManager.class, "SHELL_ID", Integer.MAX_VALUE - 1);
        assertEquals(Integer.MAX_VALUE - 1, TermuxShellManager.getNextShellId());
        assertEquals(Integer.MAX_VALUE, TermuxShellManager.getNextShellId());
        assertEquals(0, TermuxShellManager.getNextShellId());
        assertEquals(1, TermuxShellManager.getNextShellId());
    }

    @Test
    public void finishAndKillIfExecutingNeverClobberCleanExitOrDeadlock() throws Exception {
        Application app = RuntimeEnvironment.getApplication();

        for (int iter = 0; iter < 50; iter++) {
            AtomicInteger callbacks = new AtomicInteger();
            ExecutionCommand cmd = new ExecutionCommand(iter, "/unused", new String[0], null,
                "/", ExecutionCommand.Runner.TERMINAL_SESSION.getName(), false);
            cmd.setState(ExecutionCommand.ExecutionState.EXECUTING);

            TermuxTerminalSessionClientBase client = new TermuxTerminalSessionClientBase();
            TerminalSession terminal = new TerminalSession("/unused", "/", new String[0],
                new String[0], 100, client);
            ReflectionHelpers.setField(terminal, "mShellState", TerminalSession.ShellState.EXITED);
            ReflectionHelpers.setField(terminal, "mShellExitStatus", 0);

            TermuxSession session = ReflectionHelpers.callConstructor(TermuxSession.class,
                ClassParameter.from(TerminalSession.class, terminal),
                ClassParameter.from(ExecutionCommand.class, cmd),
                ClassParameter.from(TermuxSession.TermuxSessionClient.class, s -> callbacks.incrementAndGet()),
                ClassParameter.from(boolean.class, false));

            CountDownLatch start = new CountDownLatch(1);
            Thread tFinish = new Thread(() -> {
                awaitLatch(start);
                session.finish();
            });
            Thread tKill = new Thread(() -> {
                awaitLatch(start);
                session.killIfExecuting(app, false);
            });
            tFinish.start();
            tKill.start();
            start.countDown();
            tFinish.join(5000);
            tKill.join(5000);

            assertFalse("finish thread must not deadlock", tFinish.isAlive());
            assertFalse("killIfExecuting thread must not deadlock", tKill.isAlive());
            assertEquals("Clean exit status must never be clobbered to 137",
                Integer.valueOf(0), cmd.resultData.exitCode);
            assertFalse("Clean exit must never transition to FAILED", cmd.isStateFailed());
            assertTrue("Callback count must be 0 or 1", callbacks.get() <= 1);
            assertFalse("Result delivery must have been claimed", cmd.claimResultDelivery());
        }
    }

    @Test
    public void executeLeavesCommandUnmutatedAndUnclaimedWhenSetStateExecutingFails() {
        Application app = RuntimeEnvironment.getApplication();
        // A Resources subclass supplies the formatted error without loading app resources.
        @SuppressWarnings("deprecation")
        Resources customResources = new Resources(
            app.getAssets(), app.getResources().getDisplayMetrics(), app.getResources().getConfiguration()) {
            @NonNull
            @Override
            public String getString(int id, Object... formatArgs) {
                return "Failed to execute " + (formatArgs.length > 0 ? formatArgs[0] : "");
            }
        };
        Context ctx = new ContextWrapper(app) {
            @Override
            public Resources getResources() {
                return customResources;
            }
        };
        String[] origArgs = new String[]{"--flag"};
        ExecutionCommand cmd = new ExecutionCommand(7, "/bin/orig", origArgs, null,
            "/tmp/orig", ExecutionCommand.Runner.TERMINAL_SESSION.getName(), false);
        cmd.commandLabel = "orig-label";
        cmd.setStateFailed(Errno.ERRNO_FAILED.getCode(), "pre-failed");

        AtomicBoolean envSetupCalled = new AtomicBoolean(false);
        AndroidShellEnvironment envClient = new AndroidShellEnvironment() {
            @NonNull
            @Override
            public HashMap<String, String> setupShellCommandEnvironment(@NonNull Context c, @NonNull ExecutionCommand ec) {
                envSetupCalled.set(true);
                return super.setupShellCommandEnvironment(c, ec);
            }
        };

        TermuxSession result = TermuxSession.execute(
            ctx, cmd, new TermuxTerminalSessionClientBase(), null, envClient, null, false);

        assertNull("execute must return null when setState(EXECUTING) fails", result);
        assertFalse("setupShellCommandEnvironment must not run when setState(EXECUTING) fails", envSetupCalled.get());
        assertEquals("/bin/orig", cmd.executable);
        assertSame(origArgs, cmd.arguments);
        assertEquals("/tmp/orig", cmd.workingDirectory);
        assertEquals("orig-label", cmd.commandLabel);
        assertTrue("Result delivery must remain unclaimed so caller can deliver failure once",
            cmd.claimResultDelivery());
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
