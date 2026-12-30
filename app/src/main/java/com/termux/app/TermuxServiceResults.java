package com.termux.app;

import android.os.Handler;

import com.termux.shared.errors.Errno;
import com.termux.shared.logger.Logger;
import com.termux.shared.shell.command.ExecutionCommand;
import com.termux.shared.shell.command.runner.app.AppShell;
import com.termux.shared.termux.plugins.TermuxPluginUtils;
import com.termux.shared.termux.shell.TermuxShellManager;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;

/** Delivers plugin results, serializing filesystem writes off the service thread. */
final class TermuxServiceResults {
    private static final String LOG_TAG = "TermuxService";
    private static final int MAX_PENDING_FILE_RESULTS = 256;
    private static final ExecutorService RESULT_WRITER = TermuxExecutors.newSingleDaemonExecutor("TermuxResultWriter", MAX_PENDING_FILE_RESULTS);

    private final TermuxService service;
    private final Handler handler;
    private final Runnable onFileResultDelivered;
    private int mPendingFileResults;

    TermuxServiceResults(TermuxService service, Handler handler, Runnable onFileResultDelivered) {
        this.service = service;
        this.handler = handler;
        this.onFileResultDelivered = onFileResultDelivered;
    }

    int pendingFileResults() {
        return mPendingFileResults;
    }

    boolean canAcceptFileResult(TermuxShellManager shellManager) {
        int count = mPendingFileResults;
        for (AppShell task : shellManager.mTermuxTasks) {
            ExecutionCommand cmd = task.getExecutionCommand();
            if (cmd != null && cmd.resultConfig.resultDirectoryPath != null) count++;
        }
        for (TermuxSession session : shellManager.mTermuxSessions) {
            ExecutionCommand cmd = session.getExecutionCommand();
            if (cmd != null && cmd.resultConfig.resultDirectoryPath != null) count++;
        }
        for (ExecutionCommand cmd : shellManager.mPendingPluginExecutionCommands) {
            if (cmd != null && cmd.resultConfig.resultDirectoryPath != null) count++;
        }
        return count < MAX_PENDING_FILE_RESULTS;
    }

    // Called on main after the runner claims delivery and finishes producing output.
    void deliverResult(ExecutionCommand command) {
        if (command.isPluginExecutionCommand)
            deliver(command, () -> TermuxPluginUtils.processPluginExecutionCommandResult(service, LOG_TAG, command));
    }

    void deliverPluginError(ExecutionCommand command) {
        if (command.isPluginExecutionCommand)
            deliver(command, () -> TermuxPluginUtils.processPluginExecutionCommandError(service, LOG_TAG, command, false));
    }

    // All file deliveries, including rejection and cancellation, share one ordering and lifetime.
    private void deliver(ExecutionCommand command, Runnable delivery) {
        if (command.resultConfig.resultDirectoryPath == null) {
            runDelivery(command, delivery);
            return;
        }
        mPendingFileResults++;
        try {
            RESULT_WRITER.execute(() -> {
                try {
                    runDelivery(command, delivery);
                } finally {
                    handler.post(() -> {
                        mPendingFileResults--;
                        onFileResultDelivered.run();
                    });
                }
            });
        } catch (RejectedExecutionException e) {
            mPendingFileResults--;
            Logger.logStackTraceWithMessage(LOG_TAG, "File result writer rejected " + command.getCommandIdAndLabelLogString(), e);
            if (command.isPluginExecutionCommand) {
                command.resultConfig.resultDirectoryPath = null;
                command.setStateFailed(Errno.ERRNO_FAILED.getCode(),
                    "File result writer queue is full; result could not be written to directory");
                runDelivery(command, () -> TermuxPluginUtils.processPluginExecutionCommandError(service, LOG_TAG, command, true));
            }
        }
    }

    private void runDelivery(ExecutionCommand command, Runnable delivery) {
        try {
            delivery.run();
        } catch (RuntimeException e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Result delivery failed for " + command.getCommandIdAndLabelLogString(), e);
        }
    }
}
