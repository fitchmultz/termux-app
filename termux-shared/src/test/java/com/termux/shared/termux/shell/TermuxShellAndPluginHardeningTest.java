package com.termux.shared.termux.shell;

import android.app.Application;
import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Resources;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.errors.Error;
import com.termux.shared.errors.Errno;
import com.termux.shared.net.socket.local.LocalClientSocket;
import com.termux.shared.net.socket.local.LocalSocketManager;
import com.termux.shared.net.socket.local.LocalSocketRunConfig;
import com.termux.shared.shell.am.AmSocketServerRunConfig;
import com.termux.shared.shell.command.ExecutionCommand;
import com.termux.shared.shell.command.environment.AndroidShellEnvironment;
import com.termux.shared.shell.command.result.ResultConfig;
import com.termux.shared.shell.command.result.ResultData;
import com.termux.shared.shell.command.result.ResultSender;
import com.termux.shared.shell.command.runner.app.AppShell;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.notification.TermuxNotificationUtils;
import com.termux.shared.termux.plugins.TermuxPluginUtils;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;
import com.termux.shared.termux.settings.properties.TermuxAppSharedProperties;
import com.termux.shared.termux.shell.am.TermuxAmSocketServer;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;
import com.termux.shared.termux.terminal.TermuxTerminalSessionClientBase;
import com.termux.terminal.TerminalSession;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowNotificationManager;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = {
    TermuxShellAndPluginHardeningTest.ShadowResultSender.class,
    TermuxShellAndPluginHardeningTest.ShadowPluginNotificationRecorder.class
})
public class TermuxShellAndPluginHardeningTest {

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    @Before
    public void setUp() {
        ShadowResultSender.errorToReturn = null;
        ShadowPluginNotificationRecorder.reset();
        ReflectionHelpers.setStaticField(TermuxShellManager.class, "shellManager", null);
        ReflectionHelpers.setStaticField(TermuxShellManager.class, "SHELL_ID", 0);
        ReflectionHelpers.setStaticField(TermuxAppSharedProperties.class, "properties", null);
        ReflectionHelpers.setStaticField(TermuxAmSocketServer.class, "termuxAmSocketServer", null);
        TermuxAmSocketServer.setStateForTesting(TermuxAmSocketServer.State.SETUP_NOT_RUN);
    }

    @After
    public void tearDown() {
        ReflectionHelpers.setStaticField(TermuxAmSocketServer.class, "termuxAmSocketServer", null);
        ReflectionHelpers.setStaticField(TermuxAppSharedProperties.class, "properties", null);
        ShadowPluginNotificationRecorder.reset();
    }

    // --- R12-9 & R12-10: TermuxShellManager volatile/sync, deduplication, onAppExit, SHELL_ID wrap ---

    @Test
    public void r12_9_and_r12_10_shellManagerDeduplicatesAndWrapsShellIdSafely() throws Exception {
        Field mgrField = TermuxShellManager.class.getDeclaredField("shellManager");
        assertTrue("shellManager must be volatile", Modifier.isVolatile(mgrField.getModifiers()));
        Method initMethod = TermuxShellManager.class.getDeclaredMethod("init", Context.class);
        assertTrue("init must be synchronized", Modifier.isSynchronized(initMethod.getModifiers()));
        Method onAppExit = TermuxShellManager.class.getDeclaredMethod("onAppExit", Context.class);
        assertTrue("onAppExit must be synchronized", Modifier.isSynchronized(onAppExit.getModifiers()));

        Application app = RuntimeEnvironment.getApplication();
        TermuxShellManager manager = TermuxShellManager.init(app);
        assertSame(manager, TermuxShellManager.init(app));

        // Duplicate tracking must not leak entries on untrack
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

        // SHELL_ID wraps cleanly to 0 at Integer.MAX_VALUE instead of wrapping negative into -1
        ReflectionHelpers.setStaticField(TermuxShellManager.class, "SHELL_ID", Integer.MAX_VALUE - 1);
        assertEquals(Integer.MAX_VALUE - 1, TermuxShellManager.getNextShellId());
        assertEquals(Integer.MAX_VALUE, TermuxShellManager.getNextShellId());
        assertEquals(0, TermuxShellManager.getNextShellId());
        assertEquals(1, TermuxShellManager.getNextShellId());
    }

    // --- R12-11, R12-12, R12-13: TermuxShellUtils.setupShellCommandArguments ---

    @Test
    public void r12_11_shortZeroToFourByteScriptsFallbackToTermuxShWhileElfDoesNot() throws IOException {
        String sh = TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/sh";

        File empty = tempFolder.newFile("empty.sh");
        assertArrayEquals(new String[]{sh, empty.getAbsolutePath()},
            TermuxShellUtils.setupShellCommandArguments(empty.getAbsolutePath(), null));

        File idScript = tempFolder.newFile("id.sh");
        Files.writeString(idScript.toPath(), "id\n", StandardCharsets.UTF_8);
        assertArrayEquals(new String[]{sh, idScript.getAbsolutePath(), "-a"},
            TermuxShellUtils.setupShellCommandArguments(idScript.getAbsolutePath(), new String[]{"-a"}));

        File pwdScript = tempFolder.newFile("pwd.sh");
        Files.writeString(pwdScript.toPath(), "pwd\n", StandardCharsets.UTF_8);
        assertArrayEquals(new String[]{sh, pwdScript.getAbsolutePath()},
            TermuxShellUtils.setupShellCommandArguments(pwdScript.getAbsolutePath(), null));

        File elf = tempFolder.newFile("tiny.elf");
        Files.write(elf.toPath(), new byte[]{0x7F, 'E', 'L', 'F'});
        assertArrayEquals(new String[]{elf.getAbsolutePath()},
            TermuxShellUtils.setupShellCommandArguments(elf.getAbsolutePath(), null));
    }

    @Test
    public void r12_12_longAndUtf8ShebangsAreReadCompletelyAndDecodedAsUtf8() throws IOException {
        File longShebang = tempFolder.newFile("long.sh");
        String padding = "--flag=" + "x".repeat(320);
        String utf8Arg = "--label=café-日本語";
        Files.writeString(longShebang.toPath(),
            "#!/usr/bin/env -S " + padding + " " + utf8Arg + " python3\nprint('hi')\n",
            StandardCharsets.UTF_8);

        String[] result = TermuxShellUtils.setupShellCommandArguments(longShebang.getAbsolutePath(), new String[]{"arg1"});
        assertArrayEquals(new String[]{
            TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/env",
            "-S",
            padding,
            utf8Arg,
            "python3",
            longShebang.getAbsolutePath(),
            "arg1"
        }, result);
    }

    @Test
    public void r12_13_shebangRewriteRequiresPathBoundaryAndValidBasename() throws IOException {
        // Valid /bin/ and /usr/ shebangs rewrite to $PREFIX/bin/<basename>
        File validBin = tempFolder.newFile("valid_bin.sh");
        Files.writeString(validBin.toPath(), "#!/bin/sh -e\necho ok\n", StandardCharsets.UTF_8);
        assertArrayEquals(new String[]{
            TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/sh", "-e", validBin.getAbsolutePath()
        }, TermuxShellUtils.setupShellCommandArguments(validBin.getAbsolutePath(), null));

        // Invalid prefix boundaries, trailing slashes, and dot basenames must NOT rewrite
        String[] invalidShebangs = {
            "#!/usr2/bin/python\n",
            "#!/binary/tool\n",
            "#!/bin/\n",
            "#!/usr/bin/\n",
            "#!/bin/.\n",
            "#!/usr/bin/..\n",
            "#!/bin\n",
            "#!/usr\n"
        };
        for (int i = 0; i < invalidShebangs.length; i++) {
            File f = tempFolder.newFile("invalid_" + i + ".sh");
            Files.writeString(f.toPath(), invalidShebangs[i], StandardCharsets.UTF_8);
            assertArrayEquals("Shebang should not be rewritten: " + invalidShebangs[i].trim(),
                new String[]{f.getAbsolutePath()},
                TermuxShellUtils.setupShellCommandArguments(f.getAbsolutePath(), null));
        }
    }

    // --- R12-14 & R12-15: TermuxSession synchronization and pre-EXECUTING purity ---

    @Test
    public void r12_14_finishAndKillIfExecutingNeverClobberCleanExitOrDeadlock() throws Exception {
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
                awaitUninterruptibly(start);
                session.finish();
            });
            Thread tKill = new Thread(() -> {
                awaitUninterruptibly(start);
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
    public void r12_15_executeLeavesCommandUnmutatedAndUnclaimedWhenSetStateExecutingFails() {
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
        // Pre-fail so setState(EXECUTING) fails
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

    // --- R12-16: TermuxAmSocketServer volatile state, null-safe setup, unlocked notifications, stop errors, updateState ---

    @Test
    public void r12_16_amSocketServerConcurrencyStopErrorsAndUpdateState() throws Exception {
        Field stateField = TermuxAmSocketServer.class.getDeclaredField("TERMUX_APP_AM_SOCKET_SERVER_STATE");
        assertTrue("TERMUX_APP_AM_SOCKET_SERVER_STATE must be volatile",
            Modifier.isVolatile(stateField.getModifiers()));

        Method showMethod = TermuxAmSocketServer.class.getDeclaredMethod(
            "showErrorNotification", Context.class, Error.class, LocalSocketRunConfig.class, LocalClientSocket.class);
        assertFalse("showErrorNotification must not hold TermuxAmSocketServer.class monitor",
            Modifier.isSynchronized(showMethod.getModifiers()));

        Application app = RuntimeEnvironment.getApplication();
        Context termuxContext = createPackageContextWrapper(app, TermuxConstants.TERMUX_PACKAGE_NAME);

        // setupTermuxAmSocketServer handles null properties cleanly and updates state + env
        TermuxAmSocketServer.setupTermuxAmSocketServer(termuxContext);
        assertEquals(Boolean.FALSE, TermuxAmSocketServer.getTermuxAppAMSocketServerEnabled(termuxContext));

        // stop() reports errors even when LocalSocketManager.stop() flips isClosed() == true,
        // and does NOT hold TermuxAmSocketServer.class when sending the notification.
        AmSocketServerRunConfig runConfig = new AmSocketServerRunConfig(
            TermuxAmSocketServer.TITLE, "\0test-am", new TermuxAmSocketServer.TermuxAmSocketServerClient());
        Error stopError = Errno.ERRNO_FAILED.getError("Simulated stop failure");
        LocalSocketManager fakeManager = new LocalSocketManager(termuxContext, runConfig) {
            private boolean closed = false;

            @Override
            public synchronized Error stop() {
                closed = true;
                return stopError;
            }

            @Override
            public boolean isClosed() {
                return closed;
            }

            @Override
            public boolean isRunning() {
                return !closed;
            }
        };
        ReflectionHelpers.setStaticField(TermuxAmSocketServer.class, "termuxAmSocketServer", fakeManager);

        ShadowPluginNotificationRecorder.reset();
        ShadowPluginNotificationRecorder.recordLockHeldOnAmServer = true;
        TermuxAmSocketServer.stop();

        assertEquals("Stop error must still trigger notification after isClosed() flips true",
            1, ShadowPluginNotificationRecorder.eightArgCalls);
        assertFalse("TermuxAmSocketServer.class lock must NOT be held during showErrorNotification",
            ShadowPluginNotificationRecorder.amServerLockWasHeld);
        assertNull(TermuxAmSocketServer.getTermuxAmSocketServer());

        // updateState() keeps TERMUX_APP_AM_SOCKET_SERVER_STATE and environment in sync
        TermuxAmSocketServer.setStateForTesting(TermuxAmSocketServer.State.ENABLED);
        ReflectionHelpers.setStaticField(TermuxAmSocketServer.class, "termuxAmSocketServer", fakeManager);
        TermuxAmSocketServer.updateState(termuxContext);
        assertNull("updateState with null/disabled properties stops server",
            TermuxAmSocketServer.getTermuxAmSocketServer());
        assertEquals("updateState must synchronize exported state to DISABLED",
            Boolean.FALSE, TermuxAmSocketServer.getTermuxAppAMSocketServerEnabled(termuxContext));
    }

    // --- R12-17: TermuxPluginUtils null guards, forceNotification on ResultSender error, title/message defaults ---

    @Test
    public void r12_17_pluginUtilsGuardsNullsForcesNotificationOnResultErrorAndAppliesDefaultTitle() {
        Application app = RuntimeEnvironment.getApplication();

        // Null guards must not throw NPE
        TermuxPluginUtils.processPluginExecutionCommandResult(null, "Test", null);
        TermuxPluginUtils.processPluginExecutionCommandResult(app, "Test", null);
        ExecutionCommand cmd = new ExecutionCommand(1, "/bin/sh", null, null, "/",
            ExecutionCommand.Runner.APP_SHELL.getName(), false);
        TermuxPluginUtils.processPluginExecutionCommandResult(null, "Test", cmd);
        TermuxPluginUtils.setAndProcessPluginExecutionCommandError(null, "Test", cmd, false, "err");
        TermuxPluginUtils.setAndProcessPluginExecutionCommandError(app, "Test", null, false, "err");
        assertFalse("setAndProcessPluginExecutionCommandError with null context must return early", cmd.isStateFailed());

        // ResultSender failure in processPluginExecutionCommandResult passes forceNotification = true
        ExecutionCommand pluginCmd = new ExecutionCommand(2, "/bin/sh", null, null, "/",
            ExecutionCommand.Runner.APP_SHELL.getName(), false);
        pluginCmd.isPluginExecutionCommand = true;
        pluginCmd.resultConfig.resultDirectoryPath = tempFolder.getRoot().getAbsolutePath();
        pluginCmd.setState(ExecutionCommand.ExecutionState.EXECUTING);
        pluginCmd.setState(ExecutionCommand.ExecutionState.EXECUTED);

        ShadowResultSender.errorToReturn = Errno.ERRNO_FAILED.getError("delivery failed");
        ShadowPluginNotificationRecorder.reset();
        TermuxPluginUtils.processPluginExecutionCommandResult(app, "Test", pluginCmd);
        assertEquals(1, ShadowPluginNotificationRecorder.tenArgCalls);
        assertTrue("ResultSender failure must pass forceNotification = true",
            ShadowPluginNotificationRecorder.lastForceNotification);

        // 8-arg sendPluginCommandErrorNotification applies default title BEFORE "## " and guards null message
        ShadowPluginNotificationRecorder.reset();
        TermuxPluginUtils.sendPluginCommandErrorNotification(app, "Test", null, "short", (String) null, true, false, false);
        assertEquals(1, ShadowPluginNotificationRecorder.tenArgCalls);
        assertNotNull(ShadowPluginNotificationRecorder.lastMessage);
        assertFalse("Formatted header must not contain '## null'",
            ShadowPluginNotificationRecorder.lastMessage.contains("## null"));
        assertTrue("Formatted header must use default title",
            ShadowPluginNotificationRecorder.lastMessage.startsWith("## Termux Plugin Execution Command Error\n\n"));
        assertFalse("Null message must not render literal 'null'",
            ShadowPluginNotificationRecorder.lastMessage.contains("\nnull\n"));

        // 10-arg overload with real com.termux package context and message == null must NOT NPE
        // and must actually post the notification with the default title and safe text.
        Context termuxCtx = createPackageContextWrapper(app, TermuxConstants.TERMUX_PACKAGE_NAME);
        NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
        assertNotNull(nm);
        ShadowNotificationManager shadowNm = Shadows.shadowOf(nm);
        nm.cancelAll();

        ShadowPluginNotificationRecorder.reset();
        ShadowPluginNotificationRecorder.delegateTenArgToReal = true;
        TermuxPluginUtils.sendPluginCommandErrorNotification(
            termuxCtx, "Test", null, "short error text", null, true, false, null, false, null);

        List<Notification> posted = shadowNm.getAllNotifications();
        assertEquals("10-arg sendPluginCommandErrorNotification with null message must post notification",
            1, posted.size());
        Notification notification = posted.get(0);
        assertEquals(TermuxConstants.TERMUX_APP_NAME + " Plugin Execution Command Error",
            notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString());
        assertNotNull("Notification text must be non-null",
            notification.extras.getCharSequence(Notification.EXTRA_TEXT));
        assertEquals("short error text",
            notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString());
    }

    // --- R12-19: TermuxNotificationUtils wraparound, reserved ID skip, sync commit, per-package partitioning ---

    @Test
    public void r12_19_notificationIdWraparoundReservedSkipSyncCommitAndPackagePartitioning() {
        Application app = RuntimeEnvironment.getApplication();
        CommitTrackingContext termuxCtx = new CommitTrackingContext(app, TermuxConstants.TERMUX_PACKAGE_NAME);
        CommitTrackingContext apiCtx = new CommitTrackingContext(app, TermuxConstants.TERMUX_API_PACKAGE_NAME);

        // First allocation starts at 1 for com.termux and commits synchronously
        int firstTermux = TermuxNotificationUtils.getNextNotificationId(termuxCtx);
        assertEquals(1, firstTermux);
        assertTrue("Termux notification ID must be committed synchronously", termuxCtx.commitCount.get() >= 1);
        assertEquals("apply() must not be used for notification ID persistence", 0, termuxCtx.applyCount.get());

        // Reserved IDs 1337 and 1338 are skipped
        TermuxAppSharedPreferences prefs = TermuxAppSharedPreferences.build(termuxCtx);
        assertNotNull(prefs);
        prefs.setLastNotificationId(TermuxConstants.TERMUX_APP_NOTIFICATION_ID - 1);
        assertEquals(1339, TermuxNotificationUtils.getNextNotificationId(termuxCtx));

        // Wraparound resets to 1 (never 0)
        prefs.setLastNotificationId(TermuxNotificationUtils.TERMUX_APP_NOTIFICATION_ID_MAX);
        assertEquals(1, TermuxNotificationUtils.getNextNotificationId(termuxCtx));
        prefs.setLastNotificationId(Integer.MAX_VALUE);
        assertEquals(1, TermuxNotificationUtils.getNextNotificationId(termuxCtx));
        prefs.setLastNotificationId(-10);
        assertEquals(1, TermuxNotificationUtils.getNextNotificationId(termuxCtx));

        // Reserved IDs are also skipped after wraparound when range starts at a reserved ID
        int wrappedSkippingReserved = ReflectionHelpers.callStaticMethod(
            TermuxNotificationUtils.class,
            "computeNextNotificationId",
            ClassParameter.from(int.class, 1340),
            ClassParameter.from(int.class, 1337),
            ClassParameter.from(int.class, 1340));
        assertEquals(1339, wrappedSkippingReserved);

        // com.termux.api allocates from a completely disjoint range and commits synchronously
        int firstApi = TermuxNotificationUtils.getNextNotificationId(apiCtx);
        int secondApi = TermuxNotificationUtils.getNextNotificationId(apiCtx);
        assertEquals(TermuxNotificationUtils.TERMUX_API_NOTIFICATION_ID_MIN, firstApi);
        assertEquals(TermuxNotificationUtils.TERMUX_API_NOTIFICATION_ID_MIN + 1, secondApi);
        assertTrue("com.termux.api IDs must not overlap com.termux ID range",
            firstApi > TermuxNotificationUtils.TERMUX_APP_NOTIFICATION_ID_MAX);
        assertTrue("Termux:API notification ID must be committed synchronously", apiCtx.commitCount.get() >= 2);
        assertEquals(0, apiCtx.applyCount.get());
    }

    // --- R12-20: TermuxAppSharedPreferences boot counters synchronized on shared static lock ---

    @Test
    public void r12_20_bootCountersSerializeAcrossDistinctPreferenceInstances() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        Context termuxCtx = createPackageContextWrapper(app, TermuxConstants.TERMUX_PACKAGE_NAME);

        TermuxAppSharedPreferences resetter = TermuxAppSharedPreferences.build(termuxCtx);
        assertNotNull(resetter);
        resetter.resetAppShellNumberSinceBoot();
        resetter.resetTerminalSessionNumberSinceBoot();

        int threads = 8;
        int incrementsPerThread = 25;
        int total = threads * incrementsPerThread;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<List<Integer>>> appShellFutures = new ArrayList<>();
            List<Future<List<Integer>>> sessionFutures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                appShellFutures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    List<Integer> vals = new ArrayList<>(incrementsPerThread);
                    for (int i = 0; i < incrementsPerThread; i++) {
                        // Build a brand-new TermuxAppSharedPreferences instance each time
                        TermuxAppSharedPreferences p = TermuxAppSharedPreferences.build(termuxCtx);
                        assertNotNull(p);
                        vals.add(p.getAndIncrementAppShellNumberSinceBoot());
                    }
                    return vals;
                }));
            }
            ready.await();
            start.countDown();

            Set<Integer> seen = new HashSet<>();
            for (Future<List<Integer>> f : appShellFutures) {
                for (int v : f.get()) {
                    assertTrue("Duplicate boot app shell counter value: " + v, seen.add(v));
                }
            }
            assertEquals("Every increment across distinct instances must be unique", total, seen.size());

            // Also verify terminal session boot counter across distinct instances
            TermuxAppSharedPreferences p1 = TermuxAppSharedPreferences.build(termuxCtx);
            TermuxAppSharedPreferences p2 = TermuxAppSharedPreferences.build(termuxCtx);
            assertNotNull(p1);
            assertNotNull(p2);
            assertEquals(0, p1.getAndIncrementTerminalSessionNumberSinceBoot());
            assertEquals(1, p2.getAndIncrementTerminalSessionNumberSinceBoot());
            p1.resetTerminalSessionNumberSinceBoot();
            assertEquals(0, p2.getAndIncrementTerminalSessionNumberSinceBoot());
        } finally {
            pool.shutdownNow();
        }
    }

    private static void awaitUninterruptibly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static Context createPackageContextWrapper(Application base, String packageName) {
        return new ContextWrapper(base) {
            @Override
            public String getPackageName() {
                return packageName;
            }

            @Override
            public Context createPackageContext(String pkgName, int flags) throws PackageManager.NameNotFoundException {
                if (TermuxConstants.TERMUX_PACKAGE_NAME.equals(pkgName)
                    || TermuxConstants.TERMUX_API_PACKAGE_NAME.equals(pkgName)) {
                    return createPackageContextWrapper(base, pkgName);
                }
                throw new PackageManager.NameNotFoundException(pkgName);
            }
        };
    }

    private static final class CommitTrackingContext extends ContextWrapper {
        private final Application base;
        private final String packageName;
        final AtomicInteger commitCount = new AtomicInteger();
        final AtomicInteger applyCount = new AtomicInteger();

        CommitTrackingContext(Application base, String packageName) {
            super(base);
            this.base = base;
            this.packageName = packageName;
        }

        @Override
        public String getPackageName() {
            return packageName;
        }

        @Override
        public Context createPackageContext(String pkgName, int flags) throws PackageManager.NameNotFoundException {
            if (packageName.equals(pkgName)) {
                return this;
            }
            if (TermuxConstants.TERMUX_PACKAGE_NAME.equals(pkgName)
                || TermuxConstants.TERMUX_API_PACKAGE_NAME.equals(pkgName)) {
                return new CommitTrackingContext(base, pkgName);
            }
            throw new PackageManager.NameNotFoundException(pkgName);
        }

        @Override
        public SharedPreferences getSharedPreferences(String name, int mode) {
            SharedPreferences delegate = super.getSharedPreferences(name, mode);
            return new TrackingSharedPreferences(delegate, commitCount, applyCount);
        }
    }

    private static final class TrackingSharedPreferences implements SharedPreferences {
        private final SharedPreferences delegate;
        private final AtomicInteger commitCount;
        private final AtomicInteger applyCount;

        TrackingSharedPreferences(SharedPreferences delegate, AtomicInteger commitCount, AtomicInteger applyCount) {
            this.delegate = delegate;
            this.commitCount = commitCount;
            this.applyCount = applyCount;
        }

        @Override public Map<String, ?> getAll() { return delegate.getAll(); }
        @Nullable @Override public String getString(String key, @Nullable String defValue) { return delegate.getString(key, defValue); }
        @Nullable @Override public Set<String> getStringSet(String key, @Nullable Set<String> defValues) { return delegate.getStringSet(key, defValues); }
        @Override public int getInt(String key, int defValue) { return delegate.getInt(key, defValue); }
        @Override public long getLong(String key, long defValue) { return delegate.getLong(key, defValue); }
        @Override public float getFloat(String key, float defValue) { return delegate.getFloat(key, defValue); }
        @Override public boolean getBoolean(String key, boolean defValue) { return delegate.getBoolean(key, defValue); }
        @Override public boolean contains(String key) { return delegate.contains(key); }
        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { delegate.registerOnSharedPreferenceChangeListener(l); }
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { delegate.unregisterOnSharedPreferenceChangeListener(l); }

        @Override
        public Editor edit() {
            Editor editorDelegate = delegate.edit();
            return new Editor() {
                @Override public Editor putString(String key, @Nullable String value) { editorDelegate.putString(key, value); return this; }
                @Override public Editor putStringSet(String key, @Nullable Set<String> values) { editorDelegate.putStringSet(key, values); return this; }
                @Override public Editor putInt(String key, int value) { editorDelegate.putInt(key, value); return this; }
                @Override public Editor putLong(String key, long value) { editorDelegate.putLong(key, value); return this; }
                @Override public Editor putFloat(String key, float value) { editorDelegate.putFloat(key, value); return this; }
                @Override public Editor putBoolean(String key, boolean value) { editorDelegate.putBoolean(key, value); return this; }
                @Override public Editor remove(String key) { editorDelegate.remove(key); return this; }
                @Override public Editor clear() { editorDelegate.clear(); return this; }
                @Override public boolean commit() { commitCount.incrementAndGet(); return editorDelegate.commit(); }
                @Override public void apply() { applyCount.incrementAndGet(); editorDelegate.apply(); }
            };
        }
    }

    @Implements(value = ResultSender.class, isInAndroidSdk = false)
    public static class ShadowResultSender {
        static Error errorToReturn;

        @Implementation
        protected static Error sendCommandResultData(Context context, String logTag, String label,
                                                     ResultConfig resultConfig, ResultData resultData,
                                                     boolean logResultData) {
            return errorToReturn;
        }
    }

    @Implements(value = TermuxPluginUtils.class, isInAndroidSdk = false)
    public static class ShadowPluginNotificationRecorder {
        static int eightArgCalls;
        static int tenArgCalls;
        static boolean lastForceNotification;
        static String lastMessage;
        static boolean recordLockHeldOnAmServer;
        static boolean amServerLockWasHeld;
        static boolean delegateTenArgToReal;

        static void reset() {
            eightArgCalls = 0;
            tenArgCalls = 0;
            lastForceNotification = false;
            lastMessage = null;
            recordLockHeldOnAmServer = false;
            amServerLockWasHeld = false;
            delegateTenArgToReal = false;
        }

        @Implementation
        protected static void sendPluginCommandErrorNotification(final Context currentPackageContext, String logTag,
                                                                 CharSequence title, String notificationTextString,
                                                                 String message, boolean forceNotification,
                                                                 boolean showToast,
                                                                 boolean addDeviceInfo) {
            eightArgCalls++;
            if (recordLockHeldOnAmServer && Thread.holdsLock(TermuxAmSocketServer.class)) {
                amServerLockWasHeld = true;
            }
            org.robolectric.shadow.api.Shadow.directlyOn(
                TermuxPluginUtils.class,
                "sendPluginCommandErrorNotification",
                ClassParameter.from(Context.class, currentPackageContext),
                ClassParameter.from(String.class, logTag),
                ClassParameter.from(CharSequence.class, title),
                ClassParameter.from(String.class, notificationTextString),
                ClassParameter.from(String.class, message),
                ClassParameter.from(boolean.class, forceNotification),
                ClassParameter.from(boolean.class, showToast),
                ClassParameter.from(boolean.class, addDeviceInfo));
        }

        @Implementation
        protected static void sendPluginCommandErrorNotification(Context currentPackageContext, String logTag,
                                                                 CharSequence title, String notificationTextString,
                                                                 String message, boolean forceNotification,
                                                                 boolean showToast,
                                                                 com.termux.shared.termux.TermuxUtils.AppInfoMode appInfoMode,
                                                                 boolean addDeviceInfo,
                                                                 String callingPackageName) {
            tenArgCalls++;
            lastForceNotification = forceNotification;
            lastMessage = message;
            if (delegateTenArgToReal) {
                org.robolectric.shadow.api.Shadow.directlyOn(
                    TermuxPluginUtils.class,
                    "sendPluginCommandErrorNotification",
                    ClassParameter.from(Context.class, currentPackageContext),
                    ClassParameter.from(String.class, logTag),
                    ClassParameter.from(CharSequence.class, title),
                    ClassParameter.from(String.class, notificationTextString),
                    ClassParameter.from(String.class, message),
                    ClassParameter.from(boolean.class, forceNotification),
                    ClassParameter.from(boolean.class, showToast),
                    ClassParameter.from(com.termux.shared.termux.TermuxUtils.AppInfoMode.class, appInfoMode),
                    ClassParameter.from(boolean.class, addDeviceInfo),
                    ClassParameter.from(String.class, callingPackageName));
            }
        }
    }
}
