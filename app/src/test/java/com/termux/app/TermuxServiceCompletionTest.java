package com.termux.app;

import android.app.Application;
import android.app.PendingIntent;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.os.PowerManager;

import com.termux.app.terminal.TermuxTerminalSessionActivityClient;
import com.termux.shared.shell.command.ExecutionCommand;
import com.termux.shared.termux.shell.TermuxShellManager;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;
import com.termux.terminal.TerminalSession;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowPowerManager;
import org.robolectric.shadows.ShadowWifiManager;
import org.robolectric.util.ReflectionHelpers;

import java.lang.reflect.Constructor;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, shadows = { TermuxServiceCompletionTest.FailingWifiLockShadow.class })
public class TermuxServiceCompletionTest {
    private TermuxService service;
    private TermuxShellManager manager;
    private ExecutionCommand command;
    private TerminalSession terminal;
    private TermuxSession session;

    @Before public void setUp() throws Exception {
        service = Robolectric.buildService(TermuxService.class).get();
        manager = new TermuxShellManager(service);
        ReflectionHelpers.setField(service, "mShellManager", manager);
        trackSession();
    }

    private void trackSession() throws Exception {
        command = new ExecutionCommand(1);
        command.setState(ExecutionCommand.ExecutionState.EXECUTING);
        terminal = new TerminalSession("/unused", "/", new String[0], new String[0], 100,
            service.getTermuxTerminalSessionClient());
        // Build the real wrapper without starting a native Android PTY on the host.
        Constructor<TermuxSession> constructor = TermuxSession.class.getDeclaredConstructor(
            TerminalSession.class, ExecutionCommand.class, TermuxSession.TermuxSessionClient.class, boolean.class);
        constructor.setAccessible(true);
        session = constructor.newInstance(terminal, command, service, false);
        manager.trackSession(session);
    }

    private void exited(int status) {
        ReflectionHelpers.setField(terminal, "mShellState", TerminalSession.ShellState.EXITED);
        ReflectionHelpers.setField(terminal, "mShellExitStatus", status);
        service.getTermuxTerminalSessionClient().onSessionFinished(terminal);
    }

    @Test public void detachedPluginCompletionDeliversOneResultAndRemovesSession() {
        command.isPluginExecutionCommand = true;
        command.resultConfig.resultPendingIntent = PendingIntent.getBroadcast(service, 1,
            new Intent("test.plugin.result"), 0);
        service.unsetTermuxTerminalSessionClient();
        int before = Shadows.shadowOf((Application) service.getApplication()).getBroadcastIntents().size();
        exited(7);
        assertTrue(manager.mTermuxSessions.isEmpty());
        assertEquals(7, command.resultData.exitCode.intValue());
        assertEquals(before + 1, Shadows.shadowOf((Application) service.getApplication()).getBroadcastIntents().size());
        service.getTermuxTerminalSessionClient().onSessionFinished(terminal);
        service.onTermuxSessionExited(session);
        assertEquals(before + 1, Shadows.shadowOf((Application) service.getApplication()).getBroadcastIntents().size());
    }

    @Test public void requestedKillSurvivesActivityClientReplacement() {
        // STARTING has no PID to signal yet, so completion can arrive after rebinding.
        ReflectionHelpers.setField(terminal, "mShellState", TerminalSession.ShellState.STARTING);
        service.setTermuxTerminalSessionClient(new TermuxTerminalSessionActivityClient(new TermuxActivity()));
        service.requestSessionRemoval(terminal);
        service.unsetTermuxTerminalSessionClient();
        service.setTermuxTerminalSessionClient(new TermuxTerminalSessionActivityClient(new TermuxActivity()));
        service.unsetTermuxTerminalSessionClient();
        exited(-9);
        assertTrue(manager.mTermuxSessions.isEmpty());
    }

    @Test public void unexpectedFailureStaysUntilExplicitRemoval() {
        exited(-9);
        assertSame(session, service.getTermuxSession(0));
        service.requestSessionRemoval(terminal);
        assertTrue(manager.mTermuxSessions.isEmpty());
    }

    @Test public void normalAndInterruptedExitsRetireSessionsWithTheirRealStatus() throws Exception {
        exited(0);
        assertTrue(manager.mTermuxSessions.isEmpty());
        assertEquals(0, command.resultData.exitCode.intValue());

        trackSession();
        exited(130);
        assertTrue(manager.mTermuxSessions.isEmpty());
        assertEquals(130, command.resultData.exitCode.intValue());
    }

    @Test public void userShutdownRetiresRetainedUnexpectedExitWithItsRealStatus() throws Exception {
        assertRetainedExitRetiresOnShutdown(false);
        trackSession();
        assertRetainedExitRetiresOnShutdown(true);
    }

    private void assertRetainedExitRetiresOnShutdown(boolean userRequested) {
        exited(7);
        assertSame(session, service.getTermuxSession(0));
        if (userRequested) requestUserStop();
        shutdown();
        assertTrue(manager.mTermuxSessions.isEmpty());
        assertEquals(7, command.resultData.exitCode.intValue());
        assertFalse(command.isStateFailed());
        assertEquals(0, results());
        shutdown();
        assertEquals(7, command.resultData.exitCode.intValue());
    }

    private void shutdown() {
        ReflectionHelpers.callInstanceMethod(service, "killAllTermuxExecutionCommands");
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private void requestUserStop() {
        Class stopRequest = ReflectionHelpers.getField(service, "mStopRequest").getClass();
        ReflectionHelpers.setField(service, "mStopRequest", Enum.valueOf(stopRequest, "USER"));
    }

    private int results() {
        return Shadows.shadowOf((Application) service.getApplication()).getBroadcastIntents().size();
    }

    @Test public void userShutdownRetiresCancelledNonPluginOnlyAfterNativeExit() {
        ReflectionHelpers.setField(terminal, "mShellState", TerminalSession.ShellState.STARTING);
        requestUserStop();
        shutdown();
        assertTrue(service.wantsToStop());
        assertTrue(command.isStateFailed());
        assertSame(session, service.getTermuxSession(0));
        assertEquals(0, results());

        exited(-9);
        assertTrue(manager.mTermuxSessions.isEmpty());
        assertEquals(137, command.resultData.exitCode.intValue());
        assertEquals(0, results());
        service.getTermuxTerminalSessionClient().onSessionFinished(terminal);
        assertTrue(manager.mTermuxSessions.isEmpty());
    }

    @Test public void nonUserShutdownDefersPluginCancellationAndDeliversOnce() {
        ReflectionHelpers.setField(terminal, "mShellState", TerminalSession.ShellState.STARTING);
        command.isPluginExecutionCommand = true;
        command.resultConfig.resultPendingIntent = PendingIntent.getBroadcast(service, 1,
            new Intent("test.plugin.cancelled"), 0);
        assertFalse(service.wantsToStop());
        shutdown();
        // A service destruction without USER still owes a plugin its cancellation result.
        assertFalse(service.wantsToStop());
        assertSame(session, service.getTermuxSession(0));
        assertTrue(command.isStateFailed());
        assertEquals(0, results());

        exited(-9);
        assertTrue(manager.mTermuxSessions.isEmpty());
        assertEquals(137, command.resultData.exitCode.intValue());
        assertEquals(1, results());
        service.getTermuxTerminalSessionClient().onSessionFinished(terminal);
        service.onTermuxSessionExited(session);
        shutdown();
        assertEquals(1, results());
    }

    @Test public void nonUserShutdownWithoutResultRetiresWithoutWaitingOrDelivery() {
        ReflectionHelpers.setField(terminal, "mShellState", TerminalSession.ShellState.STARTING);
        assertFalse(service.wantsToStop());
        shutdown();
        assertTrue(command.isStateFailed());
        assertTrue(manager.mTermuxSessions.isEmpty());
        assertEquals(0, results());
        exited(-9);
        shutdown();
        assertTrue(manager.mTermuxSessions.isEmpty());
        assertEquals(0, results());
    }

    @Test public void unstartedRequestedExitCanCompleteReentrantly() {
        service.requestSessionRemoval(terminal);
        assertTrue(manager.mTermuxSessions.isEmpty());
        assertEquals(137, terminal.getExitStatus());
    }

    @Test public void wakeLockIsReleasedIfWifiLockAcquisitionThrowsAndPreservesHighPerfMode() {
        FailingWifiLockShadow.failNextCreate = true;
        FailingWifiLockShadow.lastLockType = -1;
        try {
            assertThrows(SecurityException.class,
                () -> ReflectionHelpers.callInstanceMethod(service, "actionAcquireWakeLock"));
            assertEquals("Must preserve WIFI_MODE_FULL_HIGH_PERF for background/screen-off sessions",
                WifiManager.WIFI_MODE_FULL_HIGH_PERF, FailingWifiLockShadow.lastLockType);
            PowerManager.WakeLock latest = ShadowPowerManager.getLatestWakeLock();
            assertNotNull(latest);
            assertFalse("Power wake lock must be released when Wi-Fi lock acquisition throws", latest.isHeld());
            assertNull("mWakeLocks must remain null after failed acquisition",
                ReflectionHelpers.getField(service, "mWakeLocks"));
        } finally {
            FailingWifiLockShadow.failNextCreate = false;
        }
    }

    @Implements(WifiManager.class)
    public static class FailingWifiLockShadow extends ShadowWifiManager {
        static boolean failNextCreate;
        static int lastLockType = -1;

        @Implementation
        @Override
        protected WifiManager.WifiLock createWifiLock(int lockType, String tag) {
            lastLockType = lockType;
            if (failNextCreate) {
                throw new SecurityException("simulated wifi lock failure");
            }
            return super.createWifiLock(lockType, tag);
        }
    }
}
