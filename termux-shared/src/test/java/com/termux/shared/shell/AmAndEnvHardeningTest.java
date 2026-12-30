package com.termux.shared.shell;

import android.app.Application;
import android.content.Context;

import com.termux.shared.errors.Error;
import com.termux.shared.net.socket.local.LocalClientSocket;
import com.termux.shared.net.socket.local.LocalSocketManager;
import com.termux.shared.net.socket.local.LocalSocketManagerClientBase;
import com.termux.shared.net.socket.local.PeerCred;
import com.termux.shared.shell.am.AmSocketServer;
import com.termux.shared.shell.am.AmSocketServerRunConfig;
import com.termux.shared.shell.command.ExecutionCommand;
import com.termux.shared.shell.command.environment.ShellCommandShellEnvironment;
import com.termux.shared.shell.command.environment.ShellEnvironmentUtils;
import com.termux.shared.shell.command.environment.ShellEnvironmentVariable;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = {
    AmAndEnvHardeningTest.FakeClientSocket.class
})
public class AmAndEnvHardeningTest {

    @Before
    public void setUp() {
        FakeClientSocket.input = "";
        FakeClientSocket.responses.clear();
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
        static final List<String> responses = new ArrayList<>();

        @Implementation
        protected Error readDataOnInputStream(StringBuilder data, boolean closeStreamOnFinish) {
            data.append(input);
            return null;
        }

        @Implementation
        protected Error sendDataToOutputStream(String data, boolean closeStreamOnFinish) {
            responses.add(data);
            return null;
        }
    }
}
