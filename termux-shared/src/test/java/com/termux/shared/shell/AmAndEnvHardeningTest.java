package com.termux.shared.shell;

import android.app.Application;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.system.ErrnoException;
import android.system.OsConstants;
import android.util.Log;

import com.termux.shared.android.PackageUtils;
import com.termux.shared.errors.Error;
import com.termux.shared.errors.FunctionErrno;
import com.termux.shared.logger.Logger;
import com.termux.shared.net.socket.local.LocalClientSocket;
import com.termux.shared.net.socket.local.LocalSocketManager;
import com.termux.shared.net.socket.local.LocalSocketManagerClientBase;
import com.termux.shared.net.socket.local.LocalSocketRunConfig;
import com.termux.shared.net.socket.local.PeerCred;
import com.termux.shared.shell.am.AmSocketServer;
import com.termux.shared.shell.am.AmSocketServerRunConfig;
import com.termux.shared.shell.command.ExecutionCommand;
import com.termux.shared.shell.command.environment.ShellCommandShellEnvironment;
import com.termux.shared.shell.command.environment.ShellEnvironmentUtils;
import com.termux.shared.shell.command.environment.ShellEnvironmentVariable;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.shell.am.TermuxAmSocketServer;
import com.termux.shared.termux.shell.command.environment.TermuxAppShellEnvironment;
import com.termux.shared.termux.shell.command.environment.TermuxShellEnvironment;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowLog;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = {
    AmAndEnvHardeningTest.FakeClientSocket.class
})
public class AmAndEnvHardeningTest {

    @Before
    public void setUp() {
        FakeClientSocket.input = "";
        FakeClientSocket.sendError = null;
        FakeClientSocket.responses.clear();
        ReflectionHelpers.setStaticField(TermuxAppShellEnvironment.class, "termuxAppEnvironment", null);
    }

    @Test
    public void invalidAmContextsAndRunConfigsReturnStructuredFailures() {
        Application app = RuntimeEnvironment.getApplication();
        var context = new ContextWrapper(app) {
            @Override public Context getApplicationContext() { return this; }
        };
        int[] exitCode = {0};
        Error error = AmSocketServer.runAmCommand(context, new String[]{"to-uri"}, new StringBuilder(),
            new StringBuilder(), false, exitCode);
        assertEquals(1, exitCode[0]);
        assertTrue(FunctionErrno.ERRNO_PARAMETER_NOT_INSTANCE_OF.equalsErrorTypeAndCode(error));
        assertTrue(error.getMessage().contains("Application"));

        var config = new LocalSocketRunConfig("test", "\0test", new LocalSocketManagerClientBase() {
            @Override protected String getLogTag() { return "AmAndEnvHardeningTest"; }
        });
        config.setFD(101);
        var manager = new LocalSocketManager(app, config);
        AmSocketServer.processAmClient(manager, createClientSocket(manager));

        String[] frame = FakeClientSocket.responses.getFirst().split("\0", -1);
        assertEquals("1", frame[0]);
        assertTrue(frame[2].contains("AmSocketServerRunConfig"));
    }

    @Test
    public void amBoundsBothOutputStreamsAndMarksTruncation() {
        Application app = RuntimeEnvironment.getApplication();
        String large = "X".repeat(2 * 1024 * 1024);
        StringBuilder stdout = new StringBuilder();
        StringBuilder stderr = new StringBuilder();

        assertNull(AmSocketServer.runAmCommand(app, new String[]{"to-uri", "-d", "https://example.com/" + large},
            stdout, stderr, false));
        assertTrue(stdout.toString().startsWith("https://example.com/XXX"));
        assertTrue(stdout.toString().endsWith("\n[am output truncated]\n"));
        assertTrue(stdout.length() < large.length());
        assertTrue(stderr.isEmpty());

        stdout.setLength(0);
        assertNull(AmSocketServer.runAmCommand(app, new String[]{large}, stdout, stderr, false));
        assertTrue(stderr.toString().contains("Error: unknown command 'XXX"));
        assertTrue(stderr.toString().endsWith("\n[am output truncated]\n"));
        assertTrue(stderr.length() < large.length());
        assertTrue(stdout.isEmpty());
    }

    @Test
    public void peerDisconnectsLogAtDebugButOtherWriteErrorsNotify() {
        Application app = RuntimeEnvironment.getApplication();
        var notifications = new ArrayList<Error>();
        var config = new AmSocketServerRunConfig("test", "\0test", new LocalSocketManagerClientBase() {
            @Override protected String getLogTag() { return "AmAndEnvHardeningTest"; }
            @Override public void onError(LocalSocketManager manager, LocalClientSocket socket, Error error) {
                notifications.add(error);
            }
        });
        config.setFD(101);
        var manager = new LocalSocketManager(app, config);
        var client = createClientSocket(manager);
        int savedLogLevel = Logger.getLogLevel();
        Logger.setLogLevel(null, Logger.LOG_LEVEL_DEBUG);
        try {
            FakeClientSocket.sendError = new Error("socket", 11, "send: bRoKeN pIpE");
            AmSocketServer.sendResultToClient(manager, client, 0, "out", "");
            assertTrue(ShadowLog.getLogsForTag(Logger.getFullTag(AmSocketServer.LOG_TAG)).stream()
                .anyMatch(item -> item.type == Log.DEBUG && item.msg.contains("bRoKeN pIpE")));
            FakeClientSocket.sendError = new Error("socket", 11, "send failed",
                List.of(new ErrnoException("send", OsConstants.ECONNRESET)));
            AmSocketServer.sendResultToClient(manager, client, 0, "out", "");
            assertTrue(notifications.isEmpty());

            FakeClientSocket.sendError = new Error("socket", 11, "bad file descriptor");
            AmSocketServer.sendResultToClient(manager, client, 0, "out", "");
            assertEquals(List.of(FakeClientSocket.sendError), notifications);
        } finally {
            Logger.setLogLevel(null, savedLogLevel);
        }
    }

    @Test
    public void failedAsyncPreparationDoesNotPoisonFutureShells() throws Exception {
        Context context = termuxContextWithPackage();
        TermuxShellEnvironment.prepareAsync(new ContextWrapper(context) {
            @Override public String getPackageName() { throw new SecurityException("package temporarily unavailable"); }
        }, false);
        startup().get(5, TimeUnit.SECONDS);
        assertTrue(ShadowLog.getLogsForTag(Logger.getFullTag("TermuxShellEnvironment")).stream()
            .anyMatch(item -> item.msg.contains("Failed to prepare the Termux shell environment")));

        TermuxShellEnvironment.prepareAsync(context, false);
        startup().get(5, TimeUnit.SECONDS);
        // Observe what the retry published without a synchronous getter rebuilding the cache.
        Map<String, String> environment = ReflectionHelpers.getStaticField(
            TermuxAppShellEnvironment.class, "termuxAppEnvironment");
        assertNotNull(environment);
        assertEquals("test-termux", environment.get(TermuxAppShellEnvironment.ENV_TERMUX_VERSION));
    }

    @Test
    public void repeatedAsyncPreparationsWaitForPredecessorAndRunInOrder() throws Exception {
        Context context = termuxContextWithPackage();
        var pending = new CompletableFuture<Void>();
        ReflectionHelpers.setStaticField(TermuxShellEnvironment.class, "startup", pending);
        var prepared = new ArrayList<Integer>();
        try {
            for (int i = 1; i <= 2; i++) {
                int call = i;
                TermuxShellEnvironment.prepareAsync(new ContextWrapper(context) {
                    @Override public String getPackageName() {
                        // getPackageName is also called during metadata collection for the first app startup.
                        if (!prepared.contains(call)) prepared.add(call);
                        return super.getPackageName();
                    }
                }, false);
            }
            // With an incomplete predecessor, completing the latest request within this interval is a bug.
            assertThrows(java.util.concurrent.TimeoutException.class, () -> startup().get(250, TimeUnit.MILLISECONDS));
        } finally {
            pending.complete(null);
        }
        startup().get(5, TimeUnit.SECONDS);
        assertEquals(List.of(1, 2), prepared);
    }

    @Test
    public void amFlagUpdatePublishesNewSnapshotWithoutChangingExistingReaders() {
        Context context = termuxContextWithPackage();
        String key = TermuxAppShellEnvironment.ENV_TERMUX_APP__AM_SOCKET_SERVER_ENABLED;
        setAmServerState("ENABLED");
        var before = TermuxAppShellEnvironment.getEnvironment(context);
        assertNotNull(before);
        assertEquals("true", before.get(key));
        assertThrows(UnsupportedOperationException.class, () -> before.remove(key));
        var iterator = before.entrySet().iterator();

        setAmServerState("DISABLED");
        TermuxAppShellEnvironment.updateTermuxAppAMSocketServerEnabled(context);

        var copied = new HashMap<String, String>();
        iterator.forEachRemaining(entry -> copied.put(entry.getKey(), entry.getValue()));
        assertEquals("true", copied.get(key));
        assertEquals("false", TermuxAppShellEnvironment.getEnvironment(context).get(key));
    }

    @Test
    @Config(shadows = MissingVersionCode.class)
    public void missingPackageMetadataDoesNotBecomeLiteralNullInEnvironment() {
        var environment = TermuxAppShellEnvironment.getEnvironment(termuxContextWithPackage());

        assertNotNull(environment);
        assertEquals("test-termux", environment.get(TermuxAppShellEnvironment.ENV_TERMUX_VERSION));
        assertFalse(environment.containsKey(TermuxAppShellEnvironment.ENV_TERMUX_APP__VERSION_CODE));
        assertFalse(environment.containsKey(TermuxAppShellEnvironment.ENV_TERMUX_APP__SE_INFO));
        assertFalse(environment.containsKey(TermuxAppShellEnvironment.ENV_TERMUX_APP__USER_ID));
    }

    private static Context termuxContextWithPackage() {
        Application app = RuntimeEnvironment.getApplication();
        var info = new PackageInfo();
        info.packageName = TermuxConstants.TERMUX_PACKAGE_NAME;
        info.versionName = "test-termux";
        info.applicationInfo = new ApplicationInfo();
        info.applicationInfo.packageName = info.packageName;
        info.applicationInfo.enabled = true;
        ReflectionHelpers.setField(info.applicationInfo, "seInfoUser", ":complete");
        Shadows.shadowOf(app.getPackageManager()).installPackage(info);
        return new ContextWrapper(app) {
            @Override public String getPackageName() { return info.packageName; }
            @Override public Context createPackageContext(String packageName, int flags) { return this; }
            @Override public Object getSystemService(String name) {
                return USER_SERVICE.equals(name) ? null : super.getSystemService(name);
            }
        };
    }

    private static CompletableFuture<Void> startup() {
        return ReflectionHelpers.getStaticField(TermuxShellEnvironment.class, "startup");
    }

    private static void setAmServerState(String name) {
        Enum<?> state = ReflectionHelpers.getStaticField(TermuxAmSocketServer.class, "TERMUX_APP_AM_SOCKET_SERVER_STATE");
        for (Enum<?> candidate : state.getDeclaringClass().getEnumConstants()) {
            if (candidate.name().equals(name)) {
                ReflectionHelpers.setStaticField(TermuxAmSocketServer.class, "TERMUX_APP_AM_SOCKET_SERVER_STATE", candidate);
                return;
            }
        }
        throw new AssertionError(name);
    }

    @Implements(value = PackageUtils.class, isInAndroidSdk = false)
    public static class MissingVersionCode {
        @Implementation
        protected static Long getVersionCodeForPackage(PackageInfo info) { return null; }
    }

    // --- S16-4: AmSocketServer.processAmClient propagates real Am.run() exit code (not hardcoded 0) ---

    @Test
    public void processAmClientSendsRealExitCodeFromAmRun() {
        Application app = RuntimeEnvironment.getApplication();
        AmSocketServerRunConfig config = new AmSocketServerRunConfig("am-test", "\0am-test",
            new LocalSocketManagerClientBase() {
                @Override protected String getLogTag() { return "AmAndEnvHardeningTest"; }
            });
        config.setFD(101);
        LocalSocketManager manager = new LocalSocketManager(app, config);

        // Empty command array makes com.termux.am.BaseCommand.run(new String[0]) print usage and return 1.
        FakeClientSocket.input = "";
        LocalClientSocket client = createClientSocket(manager);
        AmSocketServer.processAmClient(manager, client);

        assertEquals(1, FakeClientSocket.responses.size());
        String[] parts = FakeClientSocket.responses.get(0).split("\0", -1);
        assertEquals("Framed response must have exactly 3 NUL-delimited fields", 3, parts.length);
        assertEquals("Am.run(empty) returns exit code 1, not hardcoded 0", "1", parts[0]);
        assertTrue("Am usage text should be captured on stdout", parts[1].contains("usage:"));
    }

    // --- S16-10: AmSocketServer.sendResultToClient sanitizes embedded NUL bytes ---

    @Test
    public void sendResultToClientReplacesEmbeddedNulBytesToPreserveFraming() {
        Application app = RuntimeEnvironment.getApplication();
        AmSocketServerRunConfig config = new AmSocketServerRunConfig("am-nul", "\0am-nul",
            new LocalSocketManagerClientBase() {
                @Override protected String getLogTag() { return "AmAndEnvHardeningTest"; }
            });
        config.setFD(101);
        LocalSocketManager manager = new LocalSocketManager(app, config);
        LocalClientSocket client = createClientSocket(manager);

        AmSocketServer.sendResultToClient(manager, client, 0, "out\0injected", "err\0tail");

        assertEquals(1, FakeClientSocket.responses.size());
        String frame = FakeClientSocket.responses.get(0);
        String[] parts = frame.split("\0", -1);
        assertEquals("Embedded NULs must not add extra frame delimiters", 3, parts.length);
        assertEquals("0", parts[0]);
        assertEquals("out\uFFFDinjected", parts[1]);
        assertEquals("err\uFFFDtail", parts[2]);
    }

    // --- S16-14: convertEnvironmentToDotEnvFile does not mutate input & handles nulls; compareTo is null-safe ---

    @Test
    public void convertEnvironmentToDotEnvFileDoesNotMutateCallerListAndSkipsInvalidOrNullEntries() {
        // Unmodifiable List.of would throw UnsupportedOperationException if sorted in place.
        List<ShellEnvironmentVariable> unmodifiable = List.of(
            new ShellEnvironmentVariable("Z_VAR", "last"),
            new ShellEnvironmentVariable("A_VAR", "first")
        );
        String dotEnv = ShellEnvironmentUtils.convertEnvironmentToDotEnvFile(unmodifiable);
        assertEquals("export A_VAR=\"first\"\nexport Z_VAR=\"last\"\n", dotEnv);
        assertEquals("Z_VAR", unmodifiable.get(0).name);

        // Mutable list with null element, null name, and invalid name must not NPE or reorder caller's list.
        List<ShellEnvironmentVariable> withNulls = new ArrayList<>(Arrays.asList(
            new ShellEnvironmentVariable("B_VAR", "2"),
            null,
            new ShellEnvironmentVariable(null, "bad"),
            new ShellEnvironmentVariable("1INVALID", "bad"),
            new ShellEnvironmentVariable("A_VAR", "1")
        ));
        String filtered = ShellEnvironmentUtils.convertEnvironmentToDotEnvFile(withNulls);
        assertEquals("export A_VAR=\"1\"\nexport B_VAR=\"2\"\n", filtered);
        assertEquals("Caller list order must be unchanged", "B_VAR", withNulls.get(0).name);
        assertNull("Caller list null element must remain untouched", withNulls.get(1));
    }

    @Test
    public void shellEnvironmentVariableCompareToIsNullSafeAndConsistent() {
        ShellEnvironmentVariable nullName1 = new ShellEnvironmentVariable(null, "v1");
        ShellEnvironmentVariable nullName2 = new ShellEnvironmentVariable(null, "v2");
        ShellEnvironmentVariable alpha = new ShellEnvironmentVariable("ALPHA", "1");
        ShellEnvironmentVariable beta = new ShellEnvironmentVariable("BETA", "2");

        assertEquals(0, nullName1.compareTo(nullName2));
        assertTrue(nullName1.compareTo(alpha) < 0);
        assertTrue(alpha.compareTo(nullName1) > 0);
        assertTrue(alpha.compareTo(beta) < 0);
        assertTrue(beta.compareTo(alpha) > 0);
        assertTrue(alpha.compareTo(null) > 0);
        assertTrue(nullName1.compareTo(null) > 0);
    }

    // --- S16-15: ShellCommandShellEnvironment omits SHELL_CMD__SHELL_ID when id == null ---

    @Test
    public void shellCommandShellEnvironmentOmitsShellIdWhenNull() {
        Application app = RuntimeEnvironment.getApplication();
        ShellCommandShellEnvironment envBuilder = new ShellCommandShellEnvironment();

        ExecutionCommand withoutId = new ExecutionCommand(null, "/bin/sh", null, null, "/",
            ExecutionCommand.Runner.APP_SHELL.getName(), false);
        HashMap<String, String> envWithoutId = envBuilder.getEnvironment(app, withoutId);
        assertFalse("SHELL_CMD__SHELL_ID must be omitted when id is null",
            envWithoutId.containsKey(ShellCommandShellEnvironment.ENV_SHELL_CMD__SHELL_ID));

        ExecutionCommand withId = new ExecutionCommand(42, "/bin/sh", null, null, "/",
            ExecutionCommand.Runner.APP_SHELL.getName(), false);
        HashMap<String, String> envWithId = envBuilder.getEnvironment(app, withId);
        assertEquals("42", envWithId.get(ShellCommandShellEnvironment.ENV_SHELL_CMD__SHELL_ID));
    }

    private static LocalClientSocket createClientSocket(LocalSocketManager manager) {
        PeerCred peerCred = ReflectionHelpers.callConstructor(PeerCred.class);
        return ReflectionHelpers.callConstructor(LocalClientSocket.class,
            ClassParameter.from(LocalSocketManager.class, manager),
            ClassParameter.from(int.class, 202),
            ClassParameter.from(PeerCred.class, peerCred));
    }

    @Implements(value = LocalClientSocket.class, isInAndroidSdk = false)
    public static class FakeClientSocket {
        static String input = "";
        static Error sendError;
        static final List<String> responses = new ArrayList<>();

        @Implementation
        protected Error readDataOnInputStream(StringBuilder data, boolean closeStreamOnFinish) {
            data.append(input);
            return null;
        }

        @Implementation
        protected Error sendDataToOutputStream(String data, boolean closeStreamOnFinish) {
            responses.add(data);
            return sendError;
        }
    }
}
