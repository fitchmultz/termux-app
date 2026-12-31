package com.termux.shared.shell;

import android.app.Application;

import com.termux.shared.errors.Errno;
import com.termux.shared.logger.Logger;
import com.termux.shared.shell.command.ExecutionCommand;
import com.termux.shared.shell.command.ExecutionCommand.ExecutionState;
import com.termux.shared.shell.command.environment.ShellCommandShellEnvironment;
import com.termux.shared.shell.command.environment.ShellEnvironmentUtils;
import com.termux.shared.shell.command.environment.ShellEnvironmentVariable;
import com.termux.shared.shell.command.result.ResultData;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class)
public class ShellCommandAndEnvTest {

    private int savedLogLevel;

    @Before
    public void setUp() {
        savedLogLevel = Logger.getLogLevel();
        Logger.setLogLevel(null, Logger.LOG_LEVEL_NORMAL);
    }

    @After
    public void tearDown() {
        Logger.setLogLevel(null, savedLogLevel);
    }

    @Test
    public void failedBeforeLaunchingStillLogsExecutionInputs() {
        var command = new ExecutionCommand(41, "/bin/sh", new String[]{"--input-marker"},
            "stdin-marker", "/", ExecutionCommand.Runner.APP_SHELL.getName(), false);

        command.setStateFailed(Errno.ERRNO_FAILED.getCode(), "could not start");

        assertTrue(command.toString().contains("--input-marker"));
        assertTrue(command.toString().contains("stdin-marker"));
        assertTrue(command.toString().contains("could not start"));
    }

    @Test
    public void executionCommandRejectsDirectFailedTransitionAndRequiresSetStateFailed() {
        ExecutionCommand cmd = new ExecutionCommand(11, "/bin/true", null, null, "/",
            ExecutionCommand.Runner.APP_SHELL.getName(), false);
        assertTrue(cmd.setState(ExecutionState.EXECUTING));

        assertFalse("Direct setState(FAILED) must be rejected", cmd.setState(ExecutionState.FAILED));
        assertFalse("Direct setState(null) must be rejected", cmd.setState(null));
        assertTrue("State must remain EXECUTING after rejected transition", cmd.isExecuting());
        assertFalse(cmd.isStateFailed());

        assertTrue("setStateFailed() must record error and transition to FAILED together",
            cmd.setStateFailed(Errno.ERRNO_FAILED.getCode(), "failure detail"));
        assertTrue(cmd.isStateFailed());
        assertEquals(Errno.ERRNO_FAILED.getCode(), cmd.resultData.getErrCode());
    }

    @Test
    public void reportsLastFailedErrorAndIgnoresNullOrSuccessfulEntries() {
        var data = new ResultData();
        data.errorsList.add(null);
        data.errorsList.add(Errno.ERRNO_SUCCESS.getError());
        assertFalse(data.isStateFailed());
        assertEquals(Errno.ERRNO_SUCCESS.getCode(), data.getErrCode());

        data.errorsList.add(Errno.ERRNO_FAILED.getError());
        data.errorsList.add(Errno.ERRNO_CANCELLED.getError());
        data.errorsList.add(null);
        data.errorsList.add(Errno.ERRNO_SUCCESS.getError());

        assertTrue(data.isStateFailed());
        assertEquals(Errno.ERRNO_CANCELLED.getCode(), data.getErrCode());
        assertTrue(ResultData.getErrorsListLogString(data).contains(Errno.ERRNO_CANCELLED.getMessage()));
    }

    @Test
    public void resultDataConcurrentFailureWritesAndReadsNeverSeeUninitializedErrorOrCme() throws Exception {
        ResultData data = new ResultData();
        AtomicBoolean done = new AtomicBoolean(false);
        CountDownLatch started = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> writer = pool.submit(() -> {
                started.countDown();
                for (int i = 0; i < 500; i++) {
                    assertTrue(data.setStateFailed(Errno.ERRNO_FAILED.getCode(), "err-" + i));
                }
                done.set(true);
            });
            Future<?> reader = pool.submit(() -> {
                try {
                    started.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                while (!done.get()) {
                    boolean failed = data.isStateFailed();
                    int code = data.getErrCode();
                    if (failed) {
                        assertEquals(Errno.ERRNO_FAILED.getCode(), code);
                    }
                    assertNotNull(ResultData.getErrorsListLogString(data));
                    assertNotNull(ResultData.getErrorsListMarkdownString(data));
                    assertNotNull(ResultData.getErrorsListMinimalString(data));
                }
            });
            writer.get(10, TimeUnit.SECONDS);
            reader.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertTrue(data.isStateFailed());
        assertEquals(500, data.errorsList.size());
    }

    @Test
    public void convertEnvironmentToDotEnvFileDoesNotMutateCallerListAndSkipsInvalidOrNullEntries() {
        // Unmodifiable List.of would throw UnsupportedOperationException if sorted in place.
        List<ShellEnvironmentVariable> unmodifiable = List.of(
            new ShellEnvironmentVariable("Z_VAR", "last"),
            new ShellEnvironmentVariable("A_VAR", "first")
        );
        String dotEnv = ShellEnvironmentUtils.convertEnvironmentToDotEnvFile(unmodifiable);
        assertEquals("export A_VAR=\"first\"\nexport Z_VAR=\"last\"\n", dotEnv);
        assertEquals("Z_VAR", unmodifiable.getFirst().name);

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
}
