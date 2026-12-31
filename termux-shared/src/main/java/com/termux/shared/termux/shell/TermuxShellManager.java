package com.termux.shared.termux.shell;

import android.content.Context;
import android.content.Intent;
import android.widget.ArrayAdapter;

import androidx.annotation.NonNull;

import com.termux.shared.shell.command.runner.app.AppShell;
import com.termux.shared.shell.command.ExecutionCommand;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;

import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public class TermuxShellManager {

    private static volatile TermuxShellManager shellManager;

    private static int SHELL_ID = 0;

    protected final Context mContext;

    private final List<TermuxSession> sessions = new ArrayList<>();
    private final List<AppShell> tasks = new ArrayList<>();
    private final List<ExecutionCommand> pendingCommands = new ArrayList<>();

    /**
     * The foreground TermuxSessions which this service manages.
     * Note that this list is observed by an activity, like TermuxActivity.mTermuxSessionListViewController,
     * so any changes must be made on the UI thread and followed by a call to
     * {@link ArrayAdapter#notifyDataSetChanged()}.
     * Borrowers do not own membership or session cleanup. A list copy freezes membership only;
     * its entries remain live sessions. Copying and iteration use the same UI-thread discipline.
     */
    public final List<TermuxSession> mTermuxSessions = Collections.unmodifiableList(sessions);

    /**
     * The background TermuxTasks which this service manages.
     * This is a live service-owned list, not a snapshot or a caller-owned cleanup registry.
     * Track and untrack through this manager. A copy freezes membership only, not task state.
     */
    public final List<AppShell> mTermuxTasks = Collections.unmodifiableList(tasks);

    /**
     * The pending plugin ExecutionCommands that have yet to be processed by this service.
     * This is a live service-owned list. Callers must not independently change membership or
     * deliver results for its entries. Synchronization of a manager method does not protect a
     * caller's later traversal; traversal and updates need the same owner-thread or lock discipline.
     */
    public final List<ExecutionCommand> mPendingPluginExecutionCommands = Collections.unmodifiableList(pendingCommands);

    /**
     * Where an execution command currently lives. A command moves
     * {@code PENDING → SESSION} or {@code PENDING → TASK}, and leaves either place when it finishes.
     * Rejected or reused requests leave PENDING without starting a new shell; shutdown drains PENDING.
     * These are the only mutations this class performs on the lists above, so a command cannot be
     * pending and started at the same time.
     */
    public enum Placement { PENDING, SESSION, TASK }

    /** Track a command that has been accepted but has not started a session or task yet. */
    public synchronized void trackPending(@NonNull ExecutionCommand command) {
        if (!pendingCommands.contains(command)) {
            pendingCommands.add(command);
        }
    }

    /** Retire a request after dispatch, including rejection or reuse of an existing shell. */
    public synchronized boolean retirePending(@NonNull ExecutionCommand command) {
        return pendingCommands.remove(command);
    }

    /** Transfer pending requests to shutdown before delivering any cancellation results. */
    public synchronized List<ExecutionCommand> takePendingCommands() {
        List<ExecutionCommand> pending = new ArrayList<>(pendingCommands);
        pendingCommands.clear();
        return pending;
    }

    /** Track a started session, removing its command from the pending list. */
    public synchronized void trackSession(@NonNull TermuxSession session) {
        retirePending(session.getExecutionCommand());
        if (!sessions.contains(session)) {
            sessions.add(session);
        }
    }

    /** Track a started background task, removing its command from the pending list. */
    public synchronized void trackTask(@NonNull AppShell task) {
        retirePending(task.getExecutionCommand());
        if (!tasks.contains(task)) {
            tasks.add(task);
        }
    }

    public synchronized void untrackSession(@NonNull TermuxSession session) {
        sessions.remove(session);
    }

    public synchronized void untrackTask(@NonNull AppShell task) {
        tasks.remove(task);
    }

    /**
     * The {@link ExecutionCommand.Runner#APP_SHELL} number after app process was started/restarted.
     */
    public static int APP_SHELL_NUMBER_SINCE_APP_START;

    /**
     * The {@link ExecutionCommand.Runner#TERMINAL_SESSION} number after app process was started/restarted.
     */
    public static int TERMINAL_SESSION_NUMBER_SINCE_APP_START;



    public TermuxShellManager(@NonNull Context context) {
        mContext = context.getApplicationContext();
    }

    /**
     * Initialize the {@link #shellManager}.
     *
     * @param context The {@link Context} for operations.
     * @return Returns the {@link TermuxShellManager}.
     */
    public static synchronized TermuxShellManager init(@NonNull Context context) {
        if (shellManager == null)
            shellManager = new TermuxShellManager(context);

        return shellManager;
    }

    /**
     * Get the {@link #shellManager}.
     *
     * @return Returns the {@link TermuxShellManager}.
     */
    public static TermuxShellManager getShellManager() {
        return shellManager;
    }


    public synchronized static void onActionBootCompleted(@NonNull Context context, @NonNull Intent intent) {
        TermuxAppSharedPreferences preferences = TermuxAppSharedPreferences.build(context);
        if (preferences == null) return;

        // Ensure any shells started after boot have valid ENV_SHELL_CMD__APP_SHELL_NUMBER_SINCE_BOOT and
        // ENV_SHELL_CMD__TERMINAL_SESSION_NUMBER_SINCE_BOOT exported
        preferences.resetAppShellNumberSinceBoot();
        preferences.resetTerminalSessionNumberSinceBoot();
    }

    public static synchronized void onAppExit(@NonNull Context context) {
        // Ensure any shells started after boot have valid ENV_SHELL_CMD__APP_SHELL_NUMBER_SINCE_APP_START and
        // ENV_SHELL_CMD__TERMINAL_SESSION_NUMBER_SINCE_APP_START exported
        APP_SHELL_NUMBER_SINCE_APP_START = 0;
        TERMINAL_SESSION_NUMBER_SINCE_APP_START = 0;
    }

    public static synchronized int getNextShellId() {
        int id = SHELL_ID;
        if (id < 0) id = 0;
        SHELL_ID = (id == Integer.MAX_VALUE) ? 0 : id + 1;
        return id;
    }

    public static synchronized int getAndIncrementAppShellNumberSinceAppStart() {
        // Keep value at MAX_VALUE on integer overflow and not 0, since not first shell
        int curValue = APP_SHELL_NUMBER_SINCE_APP_START;
        if (curValue < 0) curValue = Integer.MAX_VALUE;

        APP_SHELL_NUMBER_SINCE_APP_START = curValue + 1;
        if (APP_SHELL_NUMBER_SINCE_APP_START < 0) APP_SHELL_NUMBER_SINCE_APP_START = Integer.MAX_VALUE;
        return curValue;
    }

    public static synchronized int getAndIncrementTerminalSessionNumberSinceAppStart() {
        // Keep value at MAX_VALUE on integer overflow and not 0, since not first shell
        int curValue = TERMINAL_SESSION_NUMBER_SINCE_APP_START;
        if (curValue < 0) curValue = Integer.MAX_VALUE;

        TERMINAL_SESSION_NUMBER_SINCE_APP_START = curValue + 1;
        if (TERMINAL_SESSION_NUMBER_SINCE_APP_START < 0) TERMINAL_SESSION_NUMBER_SINCE_APP_START = Integer.MAX_VALUE;
        return curValue;
    }

}
