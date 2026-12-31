package com.termux.shared.net.socket.local;

import android.app.Application;
import android.content.Context;

import com.termux.shared.errors.Error;
import com.termux.shared.shell.am.AmSocketServer;
import com.termux.shared.shell.am.AmSocketServerRunConfig;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, shadows = AmSocketWireTest.AmExecution.class)
public class AmSocketWireTest {
    private static final int CLIENT_FD = 202;
    private static final String COMMAND = "start -n 'example/.Main'";

    private LocalSocketManager manager;

    @Before
    public void setUp() {
        AmSocketServerRunConfig config = new AmSocketServerRunConfig("socket regression", "\0" + getClass().getSimpleName(),
            new LocalSocketManagerClientBase() {
                @Override
                protected String getLogTag() {
                    return "SocketTest";
                }
            });
        manager = new LocalSocketManager(RuntimeEnvironment.getApplication(), config);
    }

    private record CommandResult(int exit, String stdout, String stderr, String error) {}

    @Test
    public void sendsOneFramePerCommandWithExitStatusAndBothOutputStreams() {
        for (CommandResult result : List.of(
            new CommandResult(0, "command output\n", "non-fatal diagnostic\n", null),
            new CommandResult(7, "partial\n", "usage error\n", null),
            new CommandResult(0, "partial output\n", "original diagnostic\n", "execution failed"),
            new CommandResult(0, "", "", "execution failed without stderr")
        )) {
            AmExecution.result = result;
            AmExecution.calls = 0;
            RecordingClient client = new RecordingClient(manager);
            AmSocketServer.processAmClient(manager, client);

            String[] fields = onlyResponse(client).split("\0", -1);
            String scenario = result.toString();
            assertEquals(scenario, 3, fields.length);
            assertEquals(scenario, Integer.toString(result.error() == null ? result.exit() : 1), fields[0]);
            assertEquals(scenario, result.stdout(), fields[1]);
            if (result.error() == null) {
                assertEquals(scenario, result.stderr(), fields[2]);
            } else {
                assertTrue(scenario, fields[2].startsWith(result.stderr()));
                assertTrue(scenario, fields[2].contains(result.error()));
            }
            assertEquals(scenario, 1, AmExecution.calls);
            assertArrayEquals(new String[]{"start", "-n", "example/.Main"}, AmExecution.arguments);
            assertSame(manager.getContext(), AmExecution.context);
            assertTrue(AmExecution.checkDisplayPermission);
        }
    }

    @Test
    public void amReadFailureSendsOneFailureWithoutRunningCommand() {
        RecordingClient client = new RecordingClient(manager);
        client.readError = new Error(1, "input read failed");
        AmExecution.calls = 0;
        AmExecution.result = null;

        AmSocketServer.processAmClient(manager, client);

        String[] fields = onlyResponse(client).split("\0", -1);
        assertEquals(3, fields.length);
        assertEquals("1", fields[0]);
        assertEquals("", fields[1]);
        assertTrue(fields[2].contains("input read failed"));
        assertEquals(0, AmExecution.calls);
    }

    private String onlyResponse(RecordingClient client) {
        assertEquals(1, client.responses.size());
        assertEquals(List.of(true), client.closeOutputRequests);
        assertEquals(1, client.readCalls);
        assertTrue(client.closeInputRequested);
        return client.responses.getFirst();
    }

    private static class TestPeerCred extends PeerCred {
        @Override
        public void fillPeerCred(Context context) {
            // Identity lookup is unrelated to framing or FD selection; never inspect host users.
        }
    }

    private static class RecordingClient extends LocalClientSocket {
        final List<String> responses = new ArrayList<>();
        final List<Boolean> closeOutputRequests = new ArrayList<>();
        Error readError;
        int readCalls;
        boolean closeInputRequested;

        RecordingClient(LocalSocketManager manager) {
            super(manager, CLIENT_FD, new TestPeerCred());
        }

        @Override
        public Error readDataOnInputStream(StringBuilder data, boolean closeStreamOnFinish) {
            readCalls++;
            closeInputRequested = closeStreamOnFinish;
            if (readError == null) data.append(COMMAND);
            return readError;
        }

        @Override
        public Error sendDataToOutputStream(String data, boolean closeStreamOnFinish) {
            // Record every send, even after close, so a duplicate response cannot be hidden.
            responses.add(data);
            closeOutputRequests.add(closeStreamOnFinish);
            return null;
        }
    }

    /** Shadow only command execution; parsing, processAmClient and result framing stay real. */
    @Implements(value = AmSocketServer.class, isInAndroidSdk = false)
    public static class AmExecution {
        static int calls;
        static Context context;
        static String[] arguments;
        static boolean checkDisplayPermission;
        static CommandResult result;

        @Implementation
        protected static Error runAmCommand(Context commandContext, String[] commandArguments,
                                            StringBuilder commandStdout, StringBuilder commandStderr,
                                            boolean checkDisplayOverAppsPermission,
                                            int[] exitCodeOut) {
            calls++;
            context = commandContext;
            arguments = commandArguments.clone();
            checkDisplayPermission = checkDisplayOverAppsPermission;
            if (result == null) throw new AssertionError("AM ran after input read failed");
            commandStdout.append(result.stdout());
            commandStderr.append(result.stderr());
            exitCodeOut[0] = result.exit();
            return result.error() == null ? null : new Error(1, result.error());
        }
    }
}
