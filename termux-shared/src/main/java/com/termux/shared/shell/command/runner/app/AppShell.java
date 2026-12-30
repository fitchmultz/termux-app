package com.termux.shared.shell.command.runner.app;

import android.content.Context;
import android.system.ErrnoException;
import android.system.OsConstants;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.common.base.Joiner;
import com.termux.shared.R;
import com.termux.shared.data.DataUtils;
import com.termux.shared.shell.command.ExecutionCommand;
import com.termux.shared.shell.command.environment.ShellEnvironmentUtils;
import com.termux.shared.shell.command.result.ResultData;
import com.termux.shared.errors.Errno;
import com.termux.shared.logger.Logger;
import com.termux.shared.shell.command.ExecutionCommand.ExecutionState;
import com.termux.shared.shell.command.environment.IShellEnvironment;
import com.termux.shared.shell.ShellUtils;
import com.termux.shared.shell.StreamGobbler;

import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * A class that maintains info for background app shells run with {@link Runtime#exec(String[], String[], File)}.
 * It also provides a way to link each {@link Process} with the {@link ExecutionCommand}
 * that started it. The shell is run in the app user context.
 */
public final class AppShell {

    private final Process mProcess;
    private final ExecutionCommand mExecutionCommand;
    private final AppShellClient mAppShellClient;
    /** A failed command may suppress delivery, but its worker still owns cleanup and output. */
    private boolean mProcessResultOnExit = true;
    /** Set under {@code synchronized (this)} immediately after {@link Process#waitFor()} returns. */
    private boolean mProcessReaped;

    private static final String LOG_TAG = "AppShell";

    private AppShell(@NonNull final Process process, @NonNull final ExecutionCommand executionCommand,
                     final AppShellClient appShellClient) {
        this.mProcess = process;
        this.mExecutionCommand = executionCommand;
        this.mAppShellClient = appShellClient;
        executionCommand.resultData.exitCode = null;
    }

    /**
     * Start execution of an {@link ExecutionCommand} with {@link Runtime#exec(String[], String[], File)}.
     *
     * The {@link ExecutionCommand#executable}, must be set.
     * The  {@link ExecutionCommand#commandLabel}, {@link ExecutionCommand#arguments} and
     * {@link ExecutionCommand#workingDirectory} may optionally be set.
     *
     * @param currentPackageContext The {@link Context} for operations. This must be the context for
     *                              the current package and not the context of a `sharedUserId` package,
     *                              since environment setup may be dependent on current package.
     * @param executionCommand The {@link ExecutionCommand} containing the information for execution command.
     * @param appShellClient The {@link AppShellClient} interface implementation.
     *                           The {@link AppShellClient#onAppShellExited(AppShell)} will
     *                           be called regardless of {@code isSynchronous} value but not if
     *                           {@code null} is returned by this method. This can
     *                           optionally be {@code null}.
     * @param shellEnvironmentClient The {@link IShellEnvironment} interface implementation.
     * @param additionalEnvironment The additional shell environment variables to export. Existing
     *                              variables will be overridden.
     * @param isSynchronous If set to {@code true}, then the command will be executed in the
     *                      caller thread and results returned synchronously in the {@link ExecutionCommand}
     *                      sub object of the {@link AppShell} returned.
     *                      If set to {@code false}, then a new thread is started run the commands
     *                      asynchronously in the background and control is returned to the caller thread.
     * @return Returns the {@link AppShell}. This will be {@code null} if failed to start the execution command.
     */
    public static AppShell execute(@NonNull final Context currentPackageContext, @NonNull ExecutionCommand executionCommand,
                                   final AppShellClient appShellClient,
                                   @NonNull final IShellEnvironment shellEnvironmentClient,
                                   @Nullable HashMap<String, String> additionalEnvironment,
                                   final boolean isSynchronous) {
        if (executionCommand.executable == null || executionCommand.executable.isEmpty()) {
            executionCommand.setStateFailed(Errno.ERRNO_FAILED.getCode(),
                currentPackageContext.getString(R.string.error_executable_unset, executionCommand.getCommandIdAndLabelLogString()));
            AppShell.processAppShellResult(null, executionCommand);
            return null;
        }

        if (executionCommand.workingDirectory == null || executionCommand.workingDirectory.isEmpty())
            executionCommand.workingDirectory = shellEnvironmentClient.getDefaultWorkingDirectoryPath();
        if (executionCommand.workingDirectory.isEmpty())
            executionCommand.workingDirectory = "/";

        // Transform executable path to shell/session name, e.g. "/bin/do-something.sh" => "do-something.sh".
        String executableBasename = ShellUtils.getExecutableBasename(executionCommand.executable);

        if (executionCommand.shellName == null)
            executionCommand.shellName = executableBasename;

        if (executionCommand.commandLabel == null)
            executionCommand.commandLabel = executableBasename;

        // Setup command args
        final String[] commandArray;
        try {
            ShellUtils.validateShellCommandArguments(executionCommand.arguments);
            commandArray = shellEnvironmentClient.setupShellCommandArguments(executionCommand.executable, executionCommand.arguments);
        } catch (SecurityException | IllegalArgumentException | NullPointerException e) {
            return failToStart(currentPackageContext, executionCommand, e);
        }

        // Setup command environment
        HashMap<String, String> environment = shellEnvironmentClient.setupShellCommandEnvironment(currentPackageContext,
            executionCommand);
        if (additionalEnvironment != null)
            environment.putAll(additionalEnvironment);
        List<String> environmentList = ShellEnvironmentUtils.convertEnvironmentToEnviron(environment);
        Collections.sort(environmentList);
        String[] environmentArray = environmentList.toArray(new String[0]);

        if (!executionCommand.setState(ExecutionState.EXECUTING)) {
            executionCommand.setStateFailed(Errno.ERRNO_FAILED.getCode(), currentPackageContext.getString(R.string.error_failed_to_execute_app_shell_command, executionCommand.getCommandIdAndLabelLogString()));
            AppShell.processAppShellResult(null, executionCommand);
            return null;
        }

        // No need to log stdin if logging is disabled, like for app internal scripts
        if (Logger.getLogLevel() >= Logger.LOG_LEVEL_DEBUG)
            Logger.logDebugExtended(LOG_TAG, ExecutionCommand.getExecutionInputLogString(executionCommand,
                true, Logger.shouldEnableLoggingForCustomLogLevel(executionCommand.backgroundCustomLogLevel)));
        if (Logger.getLogLevel() >= Logger.LOG_LEVEL_VERBOSE)
            Logger.logVerboseExtended(LOG_TAG, "\"" + executionCommand.getCommandIdAndLabelLogString() + "\" AppShell Environment:\n" +
                Joiner.on("\n").join(environmentArray));

        // Exec the process
        final Process process;
        try {
            process = Runtime.getRuntime().exec(commandArray, environmentArray, new File(executionCommand.workingDirectory));
        } catch (IOException | SecurityException | IllegalArgumentException | NullPointerException e) {
            return failToStart(currentPackageContext, executionCommand, e);
        }

        final AppShell appShell = new AppShell(process, executionCommand, appShellClient);
        if (isSynchronous) {
            appShell.executeInner(currentPackageContext, true, 0);
        } else {
            new Thread() {
                @Override
                public void run() {
                    boolean needsOutput = appShellClient != null && appShellClient.needsOutput();
                    boolean capture = executionCommand.resultConfig.isCommandWithPendingResult() || needsOutput;
                    int maxRetainedChars = (executionCommand.resultConfig.hasPendingIntentResult() &&
                        DataUtils.isNullOrEmpty(executionCommand.resultConfig.resultDirectoryPath) &&
                        !needsOutput)
                        ? DataUtils.TRANSACTION_SIZE_LIMIT_IN_BYTES / 2
                        : 0;
                    appShell.executeInner(currentPackageContext, capture, maxRetainedChars);
                }
            }.start();
        }

        return appShell;
    }

    private static AppShell failToStart(Context context, ExecutionCommand command, Exception exception) {
        command.setStateFailed(Errno.ERRNO_FAILED.getCode(), context.getString(
            R.string.error_failed_to_execute_app_shell_command, command.getCommandIdAndLabelLogString()), exception);
        AppShell.processAppShellResult(null, command);
        return null;
    }

    /**
     * Sets up stdout and stderr readers for the {@link #mProcess} and waits for the process to end.
     *
     * If the processes finishes, then sets {@link ResultData#stdout}, {@link ResultData#stderr}
     * and {@link ResultData#exitCode} for the {@link #mExecutionCommand} of the {@code appShell}
     * and then calls {@link #processAppShellResult(AppShell, ExecutionCommand) to process the result}.
     *
     * @param context The {@link Context} for operations.
     */
    private void executeInner(@NonNull final Context context, boolean capture, int maxRetainedChars) {
        mExecutionCommand.mPid = ShellUtils.getPid(mProcess);

        Logger.logDebug(LOG_TAG, "Running \"" + mExecutionCommand.getCommandIdAndLabelLogString() + "\" AppShell with pid " + mExecutionCommand.mPid);

        // setup stdin, and stdout and stderr gobblers
        DataOutputStream STDIN = new DataOutputStream(mProcess.getOutputStream());
        StreamGobbler STDOUT = new StreamGobbler(mExecutionCommand.mPid + "-stdout", mProcess.getInputStream(),
            capture ? new StringBuilder() : null, mExecutionCommand.backgroundCustomLogLevel, maxRetainedChars, null);
        StreamGobbler STDERR = new StreamGobbler(mExecutionCommand.mPid + "-stderr", mProcess.getErrorStream(),
            capture ? new StringBuilder() : null, mExecutionCommand.backgroundCustomLogLevel, maxRetainedChars, null);

        boolean interrupted = false;
        boolean deliverResult = false;
        try {
            // start gobbling
            STDOUT.start();
            STDERR.start();

            try {
                if (!DataUtils.isNullOrEmpty(mExecutionCommand.stdin)) {
                    STDIN.write((mExecutionCommand.stdin + "\n").getBytes(StandardCharsets.UTF_8));
                    STDIN.flush();
                }
                STDIN.close();
            } catch (IOException e) {
                // A child may legitimately exit or close its stdin before consuming all input.
                if (!isStdinClosed(e)) {
                    synchronized (this) {
                        if (!mExecutionCommand.isStateFailed()) {
                            mExecutionCommand.setStateFailed(Errno.ERRNO_FAILED.getCode(), context.getString(R.string.error_exception_received_while_executing_app_shell_command, mExecutionCommand.getCommandIdAndLabelLogString(), e.getMessage()), e);
                            mExecutionCommand.resultData.exitCode = 1;
                        }
                    }
                    kill();
                }
            }

            // wait for our process to finish, while we gobble away in the background
            int exitCode = mProcess.waitFor();
            synchronized (this) {
                mProcessReaped = true;
            }

            // make sure our threads are done gobbling
            // and the process is destroyed - while the latter shouldn't be
            // needed in theory, and may even produce warnings, in "normal" Java
            // they are required for guaranteed cleanup of resources, so lets be
            // safe and do this on Android as well
            try {
                STDIN.close();
            } catch (IOException e) {
                // might be closed already
            }
            synchronized (this) {
                if (mExecutionCommand.isStateFailed()) closeProcessOutputStreams();
            }
            STDOUT.join();
            STDERR.join();
            mProcess.destroy();

            // Process result
            if (exitCode == 0)
                Logger.logDebug(LOG_TAG, "The \"" + mExecutionCommand.getCommandIdAndLabelLogString() + "\" AppShell with pid " + mExecutionCommand.mPid + " exited normally");
            else
                Logger.logDebug(LOG_TAG, "The \"" + mExecutionCommand.getCommandIdAndLabelLogString() + "\" AppShell with pid " + mExecutionCommand.mPid + " exited with code: " + exitCode);

            synchronized (this) {
                if (mExecutionCommand.isStateFailed()) {
                    deliverResult = mProcessResultOnExit;
                } else {
                    mExecutionCommand.resultData.exitCode = exitCode;
                    deliverResult = mExecutionCommand.setState(ExecutionState.EXECUTED);
                }
            }
        } catch (InterruptedException e) {
            interrupted = true;
            try {
                synchronized (this) {
                    if (!mExecutionCommand.isStateFailed()) {
                        mExecutionCommand.setStateFailed(Errno.ERRNO_CANCELLED.getCode(),
                            context.getString(R.string.error_exception_received_while_executing_app_shell_command,
                                mExecutionCommand.getCommandIdAndLabelLogString(), e.getMessage()), e);
                        mExecutionCommand.resultData.exitCode = 137;
                    }
                    deliverResult = mProcessResultOnExit;
                }
            } finally {
                interrupted |= cleanupAfterAbnormalExit(STDIN, STDOUT, STDERR);
            }
        } catch (IllegalThreadStateException e) {
            try {
                synchronized (this) {
                    if (!mExecutionCommand.isStateFailed()) {
                        mExecutionCommand.setStateFailed(Errno.ERRNO_FAILED.getCode(),
                            context.getString(R.string.error_exception_received_while_executing_app_shell_command,
                                mExecutionCommand.getCommandIdAndLabelLogString(), e.getMessage()), e);
                        mExecutionCommand.resultData.exitCode = 137;
                    }
                    deliverResult = mProcessResultOnExit;
                }
            } finally {
                interrupted |= cleanupAfterAbnormalExit(STDIN, STDOUT, STDERR);
            }
        } finally {
            try {
                STDIN.close();
            } catch (IOException ignored) {
                // might be closed already
            }
            try {
                if (capture) {
                    // An abnormal exit can time out joining a reader. Only copy its current output.
                    ResultData result = mExecutionCommand.resultData;
                    long stdoutLength = STDOUT.copyCapturedOutputTo(result.stdout);
                    long stderrLength = STDERR.copyCapturedOutputTo(result.stderr);
                    if (maxRetainedChars > 0) {
                        result.stdoutOriginalLength = stdoutLength;
                        result.stderrOriginalLength = stderrLength;
                    }
                }
                if (deliverResult) {
                    AppShell.processAppShellResult(this, null);
                }
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private static boolean isStdinClosed(IOException exception) {
        for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
            if (cause instanceof ErrnoException && ((ErrnoException) cause).errno == OsConstants.EPIPE)
                return true;
            String message = cause.getMessage();
            if (message != null) {
                message = message.toLowerCase(Locale.ROOT);
                if (message.contains("epipe") || message.contains("broken pipe") || message.contains("stream closed"))
                    return true;
            }
        }
        return false;
    }

    private boolean cleanupAfterAbnormalExit(@NonNull DataOutputStream stdin,
                                             @NonNull StreamGobbler stdout,
                                             @NonNull StreamGobbler stderr) {
        boolean interrupted = false;
        kill();
        try {
            stdin.close();
        } catch (IOException ignored) {
            // might be closed already
        }
        closeProcessOutputStreams();
        if (stdout.getState() != Thread.State.NEW) stdout.interrupt();
        if (stderr.getState() != Thread.State.NEW) stderr.interrupt();
        interrupted |= joinGobblerUninterruptibly(stdout);
        interrupted |= joinGobblerUninterruptibly(stderr);

        boolean reaped;
        synchronized (this) {
            reaped = mProcessReaped;
        }
        if (!reaped) {
            mProcess.destroyForcibly();
            try {
                if (mProcess.waitFor(2, TimeUnit.SECONDS)) {
                    synchronized (this) {
                        mProcessReaped = true;
                    }
                }
            } catch (InterruptedException ignored) {
                interrupted = true;
            }
        }
        mProcess.destroy();
        return interrupted;
    }

    private static boolean joinGobblerUninterruptibly(@NonNull StreamGobbler gobbler) {
        if (gobbler.getState() == Thread.State.NEW) return false;
        boolean interrupted = false;
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (gobbler.isAlive()) {
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
            if (remainingMs <= 0) break;
            try {
                gobbler.join(remainingMs);
            } catch (InterruptedException ignored) {
                interrupted = true;
            }
        }
        return interrupted;
    }

    /**
     * Kill this {@link AppShell} by forcibly terminating {@link #mProcess} if it is still executing.
     *
     * @param context The {@link Context} for operations.
     * @param processResult If set to {@code true}, then the {@link #processAppShellResult(AppShell, ExecutionCommand)}
     *                      will be called to process the failure.
     */
    public synchronized void killIfExecuting(@NonNull final Context context, boolean processResult) {
        // If execution command has already finished executing, then no need to process results or send SIGKILL
        if (mProcessReaped || mExecutionCommand.hasCompletedExecution()) {
            Logger.logDebug(LOG_TAG, "Ignoring sending SIGKILL to \"" + mExecutionCommand.getCommandIdAndLabelLogString() + "\" AppShell since it has already finished executing");
            return;
        }

        Logger.logDebug(LOG_TAG, "Send SIGKILL to \"" + mExecutionCommand.getCommandIdAndLabelLogString() + "\" AppShell");

        if (!mExecutionCommand.isStateFailed() &&
            mExecutionCommand.setStateFailed(Errno.ERRNO_FAILED.getCode(), context.getString(R.string.error_sending_sigkill_to_process))) {
            mExecutionCommand.resultData.exitCode = 137; // SIGKILL
            mProcessResultOnExit = processResult;
        }

        kill();
        closeProcessOutputStreams();
    }

    /**
     * End failed-command output ownership without waiting for inherited writers to reach EOF.
     * Android's ProcessPipeInputStream owns its FileInputStream; unsynchronized close signals
     * blocked reads through IoBridge.closeAndSignalBlockedThreads.
     * https://android.googlesource.com/platform/libcore/+/android-7.0.0_r1/ojluni/src/main/java/java/lang/UNIXProcess.java#271
     * https://android.googlesource.com/platform/libcore/+/android-7.0.0_r1/luni/src/main/java/libcore/io/IoBridge.java#196
     */
    private void closeProcessOutputStreams() {
        try {
            mProcess.getInputStream().close();
        } catch (IOException ignored) {
            // Already closed by a reader or the process reaper.
        }
        try {
            mProcess.getErrorStream().close();
        } catch (IOException ignored) {
            // Still attempt both owned streams if the first close failed.
        }
    }

    /**
     * Kill this {@link AppShell} by forcibly terminating {@link #mProcess}.
     * Uses {@link Process#destroyForcibly()} instead of raw {@code Os.kill(pid, SIGKILL)} so the
     * runtime synchronizes against process reaping and cannot signal a recycled PID.
     */
    public synchronized void kill() {
        if (mProcessReaped || !mProcess.isAlive()) return;
        mProcess.destroyForcibly();
    }

    /**
     * Process the results of {@link AppShell} or {@link ExecutionCommand}.
     *
     * Only one of {@code appShell} and {@code executionCommand} must be set.
     *
     * If the {@code appShell} and its {@link #mAppShellClient} are not {@code null},
     * then the {@link AppShellClient#onAppShellExited(AppShell)} callback will be called.
     *
     * @param appShell The {@link AppShell}, which should be set if
     *                  {@link #execute(Context, ExecutionCommand, AppShellClient, IShellEnvironment, HashMap, boolean)}
     *                   successfully started the process.
     * @param executionCommand The {@link ExecutionCommand}, which should be set if
     *                          {@link #execute(Context, ExecutionCommand, AppShellClient, IShellEnvironment, HashMap, boolean)}
     *                          failed to start the process.
     */
    private static void processAppShellResult(final AppShell appShell, ExecutionCommand executionCommand) {
        if (appShell != null)
            executionCommand = appShell.mExecutionCommand;

        if (executionCommand == null) return;

        if (!executionCommand.claimResultDelivery()) {
            Logger.logDebug(LOG_TAG, "Ignoring duplicate call to process \"" + executionCommand.getCommandIdAndLabelLogString() + "\" AppShell result");
            return;
        }

        Logger.logDebug(LOG_TAG, "Processing \"" + executionCommand.getCommandIdAndLabelLogString() + "\" AppShell result");

        if (appShell != null && appShell.mAppShellClient != null) {
            appShell.mAppShellClient.onAppShellExited(appShell);
        } else {
            // If a callback is not set and execution command didn't fail, then we set success state now
            // Otherwise, the callback host can set it himself when its done with the appShell
            if (!executionCommand.isStateFailed())
                executionCommand.setState(ExecutionCommand.ExecutionState.SUCCESS);
        }
    }

    public Process getProcess() {
        return mProcess;
    }

    public ExecutionCommand getExecutionCommand() {
        return mExecutionCommand;
    }



    public interface AppShellClient {

        /** Lifecycle-only clients need no transcript beyond what the command's result requests. */
        default boolean needsOutput() { return true; }

        /**
         * Callback function for when {@link AppShell} exits.
         *
         * @param appShell The {@link AppShell} that exited.
         */
        void onAppShellExited(AppShell appShell);

    }

}
