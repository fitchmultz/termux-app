package com.termux.shared.shell;

import android.app.Application;
import android.content.Context;
import android.content.ContextWrapper;
import android.system.ErrnoException;
import android.system.OsConstants;
import android.util.Log;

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

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowLog;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = {
    AmSocketServerTest.FakeClientSocket.class
})
public class AmSocketServerTest {

    private int savedLogLevel;

    @Before
    public void setUp() {
        savedLogLevel = Logger.getLogLevel();
        FakeClientSocket.reset();
        ShadowLog.clear();
    }

    @After
    public void tearDown() {
        Logger.setLogLevel(null, savedLogLevel);
        FakeClientSocket.reset();
        ShadowLog.clear();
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

        var config = new LocalSocketRunConfig("test", "\0test", testClient(null));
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
        var notifications = new ArrayList<Error>();
        var manager = createAmManager("am-disconnect", notifications);
        var client = createClientSocket(manager);
        Logger.setLogLevel(null, Logger.LOG_LEVEL_DEBUG);

        List<Error> disconnectErrors = List.of(
            new Error("socket", 11, "send: bRoKeN pIpE"),
            new Error("socket", 11, "send failed", List.of(new ErrnoException("send", OsConstants.ECONNRESET)))
        );
        for (Error disconnectError : disconnectErrors) {
            FakeClientSocket.sendError = disconnectError;
            AmSocketServer.sendResultToClient(manager, client, 0, "out", "");
        }
        assertTrue(ShadowLog.getLogsForTag(Logger.getFullTag(AmSocketServer.LOG_TAG)).stream()
            .anyMatch(item -> item.type == Log.DEBUG && item.msg.contains("bRoKeN pIpE")));
        assertTrue(notifications.isEmpty());

        Error writeError = new Error("socket", 11, "bad file descriptor");
        FakeClientSocket.sendError = writeError;
        AmSocketServer.sendResultToClient(manager, client, 0, "out", "");
        assertEquals(List.of(writeError), notifications);
    }

    @Test
    public void processAmClientSendsRealExitCodeFromAmRun() {
        var manager = createAmManager("am-exit", null);
        // Empty command array makes com.termux.am.BaseCommand.run(new String[0]) print usage and return 1.
        FakeClientSocket.input = "";

        AmSocketServer.processAmClient(manager, createClientSocket(manager));

        assertEquals(1, FakeClientSocket.responses.size());
        String[] parts = FakeClientSocket.responses.getFirst().split("\0", -1);
        assertEquals("Framed response must have exactly 3 NUL-delimited fields", 3, parts.length);
        assertEquals("Am.run(empty) returns exit code 1, not hardcoded 0", "1", parts[0]);
        assertTrue("Am usage text should be captured on stdout", parts[1].contains("usage:"));
    }

    @Test
    public void sendResultToClientReplacesEmbeddedNulBytesToPreserveFraming() {
        var manager = createAmManager("am-nul", null);

        AmSocketServer.sendResultToClient(manager, createClientSocket(manager), 0, "out\0injected", "err\0tail");

        assertEquals(1, FakeClientSocket.responses.size());
        String[] parts = FakeClientSocket.responses.getFirst().split("\0", -1);
        assertEquals("Embedded NULs must not add extra frame delimiters", 3, parts.length);
        assertEquals("0", parts[0]);
        assertEquals("out\uFFFDinjected", parts[1]);
        assertEquals("err\uFFFDtail", parts[2]);
    }

    private static LocalSocketManager createAmManager(String name, List<Error> notifications) {
        Application app = RuntimeEnvironment.getApplication();
        var config = new AmSocketServerRunConfig(name, "\0" + name, testClient(notifications));
        config.setFD(101);
        return new LocalSocketManager(app, config);
    }

    private static LocalSocketManagerClientBase testClient(List<Error> notifications) {
        return new LocalSocketManagerClientBase() {
            @Override protected String getLogTag() { return "AmSocketServerTest"; }
            @Override public void onError(LocalSocketManager manager, LocalClientSocket socket, Error error) {
                if (notifications != null) notifications.add(error);
            }
        };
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

        static void reset() {
            input = "";
            sendError = null;
            responses.clear();
        }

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
