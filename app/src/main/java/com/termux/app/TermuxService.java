package com.termux.app;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.res.Resources;
import android.net.wifi.WifiManager;
import android.os.Binder;
import android.os.Handler;
import android.os.Looper;
import android.os.IBinder;
import android.os.PowerManager;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.R;
import com.termux.app.event.SystemEventReceiver;
import com.termux.app.terminal.TermuxTerminalSessionActivityClient;
import com.termux.app.terminal.TermuxTerminalSessionServiceClient;
import com.termux.shared.termux.plugins.TermuxPluginUtils;
import com.termux.shared.data.IntentUtils;
import com.termux.shared.net.uri.UriUtils;
import com.termux.shared.errors.Errno;
import com.termux.shared.shell.ShellUtils;
import com.termux.shared.shell.command.runner.app.AppShell;
import com.termux.shared.termux.settings.properties.TermuxAppSharedProperties;
import com.termux.shared.termux.shell.command.environment.TermuxShellEnvironment;
import com.termux.shared.termux.shell.TermuxShellUtils;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_ACTIVITY;
import com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_SERVICE;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;
import com.termux.shared.termux.shell.TermuxShellManager;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;
import com.termux.shared.termux.terminal.TermuxTerminalSessionClientBase;
import com.termux.shared.logger.Logger;
import com.termux.shared.notification.NotificationUtils;
import com.termux.shared.android.PermissionUtils;
import com.termux.shared.data.DataUtils;
import com.termux.shared.shell.command.ExecutionCommand;
import com.termux.shared.shell.command.ExecutionCommand.Runner;
import com.termux.shared.shell.command.ExecutionCommand.ShellCreateMode;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A service holding a list of {@link TermuxSession} in {@link TermuxShellManager#mTermuxSessions} and background {@link AppShell}
 * in {@link TermuxShellManager#mTermuxTasks}, showing a foreground notification while running so that it is not terminated.
 * The user interacts with the session through {@link TermuxActivity}, but this service may outlive
 * the activity when the user or the system disposes of the activity. In that case the user may
 * restart {@link TermuxActivity} later to yet again access the sessions.
 * <p/>
 * In order to keep both terminal sessions and spawned processes (who may outlive the terminal sessions) alive as long
 * as wanted by the user this service is a foreground service, {@link Service#startForeground(int, Notification)}.
 * <p/>
 * Optionally may hold a wake and a wifi lock, in which case that is shown in the notification - see
 * {@link #buildNotification(NotificationState)}.
 */
public final class TermuxService extends Service implements AppShell.AppShellClient, TermuxSession.TermuxSessionClient {

    /** Workbench layout saved by a stopped activity and consumed by the next bind. */
    android.os.Bundle mWorkbenchState;
    private String mRequestedSession;
    private final LinkedHashSet<TerminalSession> mUnseenFailures = new LinkedHashSet<>();

    void saveWorkbench(TermuxTerminalSessionActivityClient client, android.os.Bundle state) {
        if (client != mTermuxTerminalSessionActivityClient) return;
        mWorkbenchState = state;
        mRequestedSession = null;
    }

    TerminalSession takeRequestedSession() {
        TerminalSession requested = getTerminalSessionForHandle(mRequestedSession);
        mRequestedSession = null;
        return requested;
    }

    /** This service is only bound from inside the same process and never uses IPC. */
    class LocalBinder extends Binder {
        public final TermuxService service = TermuxService.this;
    }

    private final IBinder mBinder = new LocalBinder();

    private final Handler mHandler = new Handler(Looper.getMainLooper());


    /** The full implementation of the {@link TerminalSessionClient} interface to be used by {@link TerminalSession}
     * that holds activity references for activity related functions.
     * Note that the service may often outlive the activity, so need to clear this reference.
     *
     * <p>The client has two states: {@code null} while only the service is bound, in which case
     * sessions use {@link #mTermuxTerminalSessionServiceClient}, and set while an activity is bound.
     * Every set/unset updates all existing sessions in the same step.
     */
    private TermuxTerminalSessionActivityClient mTermuxTerminalSessionActivityClient;

    /** The basic implementation of the {@link TerminalSessionClient} interface to be used by {@link TerminalSession}
     * that does not hold activity references and only a service reference.
     */
    private final TermuxTerminalSessionServiceClient mTermuxTerminalSessionServiceClient = new TermuxTerminalSessionServiceClient(this);

    /**
     * Termux app shared properties manager, loaded from termux.properties
     */
    private TermuxAppSharedProperties mProperties;

    /**
     * Termux app shell manager
     */
    private TermuxShellManager mShellManager;

    // Owned by the service so an Activity replacement cannot lose a requested exit.
    private final java.util.Set<TerminalSession> mRemoveOnExit = new java.util.HashSet<>();

    /**
     * The service's wake locks. They are always acquired and released together, so they are held as
     * one value instead of two nullable fields that callers must keep in step.
     */
    private static final class WakeLocks {
        final PowerManager.WakeLock power;
        final WifiManager.WifiLock wifi;

        WakeLocks(PowerManager.WakeLock power, WifiManager.WifiLock wifi) {
            this.power = power;
            this.wifi = wifi;
        }
    }

    private WakeLocks mWakeLocks;

    /** A self-stop can be reversed while bound. Destruction is final. */
    private enum StopRequest { NONE, USER, NOTHING_LEFT, DESTROYED }
    private StopRequest mStopRequest = StopRequest.NONE;
    private int mLatestStartId = -1;
    private boolean mActivityBound;

    // The Activity starts us before binding so we survive when it leaves. Do not idle-stop
    // this start in the interval before its bind arrives. A failed or abandoned bind reconciles it.
    static final String EXTRA_ACTIVITY_START = "com.termux.ACTIVITY_START";
    static final String ACTION_RECONCILE_IDLE = "com.termux.action.RECONCILE_IDLE";

    private static final String LOG_TAG = "TermuxService";

    @Override
    public void onCreate() {
        Logger.logVerbose(LOG_TAG, "onCreate");
        TMPDIR_CLEANUP_GENERATION.incrementAndGet();

        // Get Termux app SharedProperties without loading from disk since TermuxApplication handles
        // load and TermuxActivity handles reloads
        mProperties = TermuxAppSharedProperties.getProperties();

        mShellManager = TermuxShellManager.getShellManager();

        runStartForeground();

        SystemEventReceiver.registerPackageUpdateEvents(this);
    }

    @SuppressLint("Wakelock")
    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Logger.logDebug(LOG_TAG, "onStartCommand");
        mLatestStartId = startId;

        if (intent != null && Logger.getLogLevel() >= Logger.LOG_LEVEL_VERBOSE)
            Logger.logVerboseExtended(LOG_TAG, "Intent Received:\n" + IntentUtils.getIntentString(intent));
        String action = intent == null ? null : intent.getAction();
        if (ACTION_RECONCILE_IDLE.equals(action)) {
            stopIfUnboundAndIdle();
            return Service.START_NOT_STICKY;
        }

        // A stopped service may still be bound when a new start arrives.
        runStartForeground();
        if (!TERMUX_SERVICE.ACTION_STOP_SERVICE.equals(action)) cancelUserStop();

        if (action == null) {
            if (!mActivityBound && (intent == null || !intent.getBooleanExtra(EXTRA_ACTIVITY_START, false))) {
                mHandler.post(() -> {
                    if (mLatestStartId == startId) stopIfUnboundAndIdle();
                });
            }
        } else {
            switch (action) {
                case TERMUX_SERVICE.ACTION_STOP_SERVICE:
                    Logger.logDebug(LOG_TAG, "ACTION_STOP_SERVICE intent received");
                    actionStopService();
                    break;
                case TERMUX_SERVICE.ACTION_WAKE_LOCK:
                    Logger.logDebug(LOG_TAG, "ACTION_WAKE_LOCK intent received");
                    actionAcquireWakeLock();
                    break;
                case TERMUX_SERVICE.ACTION_WAKE_UNLOCK:
                    Logger.logDebug(LOG_TAG, "ACTION_WAKE_UNLOCK intent received");
                    actionReleaseWakeLock(true);
                    break;
                case TERMUX_SERVICE.ACTION_SERVICE_EXECUTE:
                    Logger.logDebug(LOG_TAG, "ACTION_SERVICE_EXECUTE intent received");
                    actionServiceExecute(intent);
                    updateNotification();
                    break;
                default:
                    Logger.logError(LOG_TAG, "Invalid action: \"" + action + "\"");
                    updateNotification();
                    break;
            }
        }

        // If this service really do get killed, there is no point restarting it automatically - let the user do on next
        // start of {@link Term):
        return Service.START_NOT_STICKY;
    }

    private static final ExecutorService TMPDIR_CLEANUP = TermuxExecutors.newSingleDaemonExecutor("TermuxTmpdirCleanup");
    private static final AtomicLong TMPDIR_CLEANUP_GENERATION = new AtomicLong();

    @Override
    public void onDestroy() {
        Logger.logVerbose(LOG_TAG, "onDestroy");

        actionReleaseWakeLock(false);
        if (mStopRequest != StopRequest.USER)
            killAllTermuxExecutionCommands();

        TermuxShellManager.onAppExit(this);

        int days = mProperties.getDeleteTMPDIRFilesOlderThanXDaysOnExit();
        Instant exit = Instant.now();
        long generation = TMPDIR_CLEANUP_GENERATION.incrementAndGet();
        TMPDIR_CLEANUP.execute(() -> TermuxShellUtils.clearTermuxTMPDIR(
            days, exit, () -> TMPDIR_CLEANUP_GENERATION.get() != generation));

        SystemEventReceiver.unregisterPackageUpdateEvents(this);

        mStopRequest = StopRequest.DESTROYED;
        runStopForeground();
    }

    @Override
    public IBinder onBind(Intent intent) {
        Logger.logVerbose(LOG_TAG, "onBind");
        mActivityBound = true;
        return mBinder;
    }

    @Override
    public void onRebind(Intent intent) {
        mActivityBound = true;
    }

    @Override
    public boolean onUnbind(Intent intent) {
        Logger.logVerbose(LOG_TAG, "onUnbind");

        // Since we cannot rely on {@link TermuxActivity.onDestroy()} to always complete,
        // we unset clients here as well if it failed, so that we do not leave service and session
        // clients with references to the activity.
        if (mTermuxTerminalSessionActivityClient != null)
            unsetTermuxTerminalSessionClient();
        mActivityBound = false;
        stopIfUnboundAndIdle();
        return true;
    }

    private void stopIfUnboundAndIdle() {
        if (mStopRequest == StopRequest.DESTROYED || mActivityBound || mWakeLocks != null || mPendingFileResults != 0 ||
            !mShellManager.mTermuxSessions.isEmpty() || !mShellManager.mTermuxTasks.isEmpty() ||
            !mShellManager.mPendingPluginExecutionCommands.isEmpty()) return;

        // Even with no foreground notification left, a reconcile intent is a new service start.
        if (requestStopService(false) && mStopRequest != StopRequest.USER) mStopRequest = StopRequest.NOTHING_LEFT;
    }

    /** Make service run in foreground mode. */
    private void runStartForeground() {
        if (mForegroundState != null) return;
        setupNotificationChannel();
        NotificationState state = notificationState();
        startForeground(TermuxConstants.TERMUX_APP_NOTIFICATION_ID, buildNotification(state));
        mForegroundState = state;
        mStopRequest = StopRequest.NONE;
    }

    /** Make service leave foreground mode. */
    private void runStopForeground() {
        mForegroundState = null;
        stopForeground(STOP_FOREGROUND_REMOVE);
    }

    /** Request to stop service. Returns false if an automatic stop was deferred for a queued start. */
    private boolean requestStopService(boolean explicitExit) {
        Logger.logDebug(LOG_TAG, "Requesting to stop service");
        if (!explicitExit && mLatestStartId >= 0) {
            if (!stopSelfResult(mLatestStartId)) {
                Logger.logDebug(LOG_TAG, "Deferring service stop because a newer start is queued after startId=" + mLatestStartId);
                return false;
            }
            runStopForeground();
            return true;
        }
        runStopForeground();
        stopSelf();
        return true;
    }

    /** Process action to stop service. */
    private void actionStopService() {
        mStopRequest = StopRequest.USER;
        actionReleaseWakeLock(false);
        killAllTermuxExecutionCommands();
        updateNotification();
    }

    private void cancelUserStop() {
        if (mStopRequest == StopRequest.USER) mStopRequest = StopRequest.NONE;
    }

    /** Kill all TermuxSessions and TermuxTasks by sending SIGKILL to their processes.
     *
     * For TermuxSessions, all sessions will be killed, whether user manually exited Termux or if
     * onDestroy() was directly called because of unintended shutdown. The processing of results
     * will only be done if user manually exited termux or if the session was started by a plugin
     * which **expects** the result back via a pending intent. These result-owning sessions stay
     * tracked until native exit and the readable PTY tail drain; signalling alone does not complete
     * their output. Sessions without a required result may be untracked immediately.
     *
     * For TermuxTasks, only tasks that were started by a plugin which **expects** the result
     * back via a pending intent will be killed, whether user manually exited Termux or if
     * onDestroy() was directly called because of unintended shutdown. The processing of results
     * will always be done for the tasks that are killed. The remaining processes will keep on
     * running until the termux app process is killed by android, like by OOM, so we let them run
     * as long as they can.
     *
     * Some plugin execution commands may not have been processed and added to mTermuxSessions and
     * mTermuxTasks lists before the service is killed, so we maintain a separate
     * mPendingPluginExecutionCommands list for those, so that we can notify the pending intent
     * creators that execution was cancelled.
     *
     * Note that if user didn't manually exit Termux and if onDestroy() was directly called because
     * of unintended shutdown, like android deciding to kill the service, then there will be no
     * guarantee that onDestroy() will be allowed to finish and termux app process may be killed before
     * it has finished. This means that in those cases some results may not be sent back to their
     * creators for plugin commands but we still try to process whatever results can be processed
     * despite the unreliable behaviour of onDestroy().
     *
     * Note that if don't kill the processes started by plugins which **expect** the result back
     * and notify their creators that they have been killed, then they may get stuck waiting for
     * the results forever like in case of commands started by Termux:Tasker or RUN_COMMAND intent,
     * since once TermuxService has been killed, no result will be sent back. They may still get
     * stuck if termux app process gets killed, so for this case reasonable timeout values should
     * be used, like in Tasker for the Termux:Tasker actions.
     *
     * We make copies of each list since items are removed inside the loop.
     */
    private synchronized void killAllTermuxExecutionCommands() {
        boolean processResult;

        Logger.logDebug(LOG_TAG, "Killing TermuxSessions=" + mShellManager.mTermuxSessions.size() +
            ", TermuxTasks=" + mShellManager.mTermuxTasks.size() +
            ", PendingPluginExecutionCommands=" + mShellManager.mPendingPluginExecutionCommands.size());

        List<TermuxSession> termuxSessions = new ArrayList<>(mShellManager.mTermuxSessions);
        List<AppShell> termuxTasks = new ArrayList<>(mShellManager.mTermuxTasks);
        // Queue these before killing sessions: an unstarted shell can finish synchronously.
        for (ExecutionCommand command : mShellManager.takePendingCommands()) {
            if (command.claimResultDelivery() && command.isPluginExecutionCommandWithPendingResult() &&
                command.setStateFailed(Errno.ERRNO_CANCELLED.getCode(), getString(com.termux.shared.R.string.error_execution_cancelled))) {
                deliverResult(command);
            }
        }

        for (int i = 0; i < termuxSessions.size(); i++) {
            ExecutionCommand executionCommand = termuxSessions.get(i).getExecutionCommand();
            processResult = mStopRequest == StopRequest.USER || executionCommand.isPluginExecutionCommandWithPendingResult();
            termuxSessions.get(i).killIfExecuting(this, processResult);
            // No result is owed in this shutdown path; do not retain the session for delivery.
            if (!processResult)
                mShellManager.untrackSession(termuxSessions.get(i));
        }


        for (int i = 0; i < termuxTasks.size(); i++) {
            ExecutionCommand executionCommand = termuxTasks.get(i).getExecutionCommand();
            if (executionCommand.isPluginExecutionCommandWithPendingResult())
                termuxTasks.get(i).killIfExecuting(this, true);
            else
                mShellManager.untrackTask(termuxTasks.get(i));
        }
    }



    /** Process action to acquire Power and Wi-Fi WakeLocks. */
    @SuppressLint({"WakelockTimeout", "BatteryLife"})
    private void actionAcquireWakeLock() {
        if (mWakeLocks != null) {
            Logger.logDebug(LOG_TAG, "Ignoring acquiring WakeLocks since they are already held");
            return;
        }

        Logger.logDebug(LOG_TAG, "Acquiring WakeLocks");

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        PowerManager.WakeLock wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TermuxConstants.TERMUX_APP_NAME.toLowerCase(Locale.ROOT) + ":service-wakelock");
        wakeLock.acquire();

        WifiManager.WifiLock wifiLock = null;
        try {
            // http://tools.android.com/tech-docs/lint-in-studio-2-3#TOC-WifiManager-Leak
            // WIFI_MODE_FULL_HIGH_PERF was deprecated in API 34 and is mapped by Android 14+ to
            // WIFI_MODE_FULL_LOW_LATENCY; keep the existing lock mode here for compatibility.
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, TermuxConstants.TERMUX_APP_NAME.toLowerCase(Locale.ROOT));
            wifiLock.acquire();
            mWakeLocks = new WakeLocks(wakeLock, wifiLock);
        } catch (Throwable t) {
            try {
                if (wifiLock != null && wifiLock.isHeld()) {
                    wifiLock.release();
                }
            } finally {
                if (wakeLock.isHeld()) {
                    wakeLock.release();
                }
            }
            throw t;
        }

        if (!PermissionUtils.checkIfBatteryOptimizationsDisabled(this)) {
            PermissionUtils.requestDisableBatteryOptimizations(this);
        }

        updateNotification();

        Logger.logDebug(LOG_TAG, "WakeLocks acquired successfully");

    }

    /** Process action to release Power and Wi-Fi WakeLocks. */
    private void actionReleaseWakeLock(boolean updateNotification) {
        WakeLocks wakeLocks = mWakeLocks;
        if (wakeLocks == null) {
            Logger.logDebug(LOG_TAG, "Ignoring releasing WakeLocks since none are already held");
            if (updateNotification)
                updateNotification();
            return;
        }

        Logger.logDebug(LOG_TAG, "Releasing WakeLocks");

        mWakeLocks = null;
        try {
            if (wakeLocks.power.isHeld()) wakeLocks.power.release();
        } finally {
            if (wakeLocks.wifi.isHeld()) wakeLocks.wifi.release();
        }

        if (updateNotification)
            updateNotification();

        Logger.logDebug(LOG_TAG, "WakeLocks released successfully");
    }

    /** Process {@link TERMUX_SERVICE#ACTION_SERVICE_EXECUTE} intent to execute a shell command in
     * a foreground TermuxSession or in a background TermuxTask. */
    private void actionServiceExecute(Intent intent) {
        if (intent == null) {
            Logger.logError(LOG_TAG, "Ignoring null intent to actionServiceExecute");
            return;
        }

        ExecutionCommand executionCommand = new ExecutionCommand(TermuxShellManager.getNextShellId());

        executionCommand.executableUri = intent.getData();
        executionCommand.isPluginExecutionCommand = true;

        executionCommand.runner = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_RUNNER,
            Runner.TERMINAL_SESSION.getName());
        if (executionCommand.executableUri != null) {
            Logger.logVerbose(LOG_TAG, "uri: \"" + executionCommand.executableUri + "\", path: \"" + executionCommand.executableUri.getPath() + "\", fragment: \"" + executionCommand.executableUri.getFragment() + "\"");

            // Get full path including fragment (anything after last "#")
            executionCommand.executable = UriUtils.getUriFilePathWithFragment(executionCommand.executableUri);
            executionCommand.arguments = IntentUtils.getStringArrayExtraIfSet(intent, TERMUX_SERVICE.EXTRA_ARGUMENTS, null);
            if (Runner.APP_SHELL.equalsRunner(executionCommand.runner))
                executionCommand.stdin = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_STDIN, null);
            executionCommand.backgroundCustomLogLevel = IntentUtils.getIntegerExtraIfSet(intent, TERMUX_SERVICE.EXTRA_BACKGROUND_CUSTOM_LOG_LEVEL, null);
        }

        executionCommand.workingDirectory = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_WORKDIR, null);
        executionCommand.isFailsafe = intent.getBooleanExtra(TERMUX_ACTIVITY.EXTRA_FAILSAFE_SESSION, false);
        executionCommand.sessionAction = intent.getStringExtra(TERMUX_SERVICE.EXTRA_SESSION_ACTION);
        executionCommand.shellName = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_SHELL_NAME, null);
        executionCommand.shellCreateMode = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_SHELL_CREATE_MODE, null);
        executionCommand.commandLabel = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_COMMAND_LABEL, "Execution Intent Command");
        executionCommand.commandDescription = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_COMMAND_DESCRIPTION, null);
        executionCommand.commandHelp = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_COMMAND_HELP, null);
        executionCommand.pluginAPIHelp = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_PLUGIN_API_HELP, null);
        executionCommand.resultConfig.resultPendingIntent = intent.getParcelableExtra(TERMUX_SERVICE.EXTRA_PENDING_INTENT, PendingIntent.class);
        executionCommand.resultConfig.resultDirectoryPath = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_RESULT_DIRECTORY, null);
        if (executionCommand.resultConfig.resultDirectoryPath != null) {
            executionCommand.resultConfig.resultSingleFile = intent.getBooleanExtra(TERMUX_SERVICE.EXTRA_RESULT_SINGLE_FILE, false);
            executionCommand.resultConfig.resultFileBasename = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_RESULT_FILE_BASENAME, null);
            executionCommand.resultConfig.resultFileOutputFormat = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_RESULT_FILE_OUTPUT_FORMAT, null);
            executionCommand.resultConfig.resultFileErrorFormat = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_RESULT_FILE_ERROR_FORMAT, null);
            executionCommand.resultConfig.resultFilesSuffix = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_RESULT_FILES_SUFFIX, null);

            // Enforce admission before accepting a file-result command so an accepted command's
            // completion can never overflow RESULT_WRITER and silently lose its result.
            if (countActiveFileResultCommands() >= MAX_PENDING_FILE_RESULTS) {
                executionCommand.resultConfig.resultDirectoryPath = null;
                executionCommand.setStateFailed(Errno.ERRNO_FAILED.getCode(),
                    "File result writer queue is full; retry after pending file results finish");
                deliverPluginError(executionCommand);
                return;
            }
        }

        if (Runner.runnerOf(executionCommand.runner) == null) {
            String errmsg = getString(R.string.error_termux_service_invalid_execution_command_runner, executionCommand.runner);
            executionCommand.setStateFailed(Errno.ERRNO_FAILED.getCode(), errmsg);
            deliverPluginError(executionCommand);
            return;
        }
        if (executionCommand.shellCreateMode == null)
            executionCommand.shellCreateMode = ShellCreateMode.ALWAYS.getMode();

        // Track the command as pending until it starts a session or task.
        mShellManager.trackPending(executionCommand);

        try {
            if (Runner.APP_SHELL.equalsRunner(executionCommand.runner))
                executeTermuxTaskCommand(executionCommand);
            else if (Runner.TERMINAL_SESSION.equalsRunner(executionCommand.runner))
                executeTermuxSessionCommand(executionCommand);
            else {
                mShellManager.retirePending(executionCommand);
                String errmsg = getString(R.string.error_termux_service_unsupported_execution_command_runner, executionCommand.runner);
                executionCommand.setStateFailed(Errno.ERRNO_FAILED.getCode(), errmsg);
                deliverPluginError(executionCommand);
            }
        } finally {
            // A started shell already took ownership. Rejected and reused requests have no shell
            // to retire them later and must not be cancelled again during service shutdown.
            mShellManager.retirePending(executionCommand);
        }
    }





    /** Execute a shell command in background TermuxTask. */
    private void executeTermuxTaskCommand(ExecutionCommand executionCommand) {
        if (executionCommand == null) return;

        Logger.logDebug(LOG_TAG, "Executing background \"" + executionCommand.getCommandIdAndLabelLogString() + "\" TermuxTask command");

        // Transform executable path to shell/session name, e.g. "/bin/do-something.sh" => "do-something.sh".
        if (executionCommand.shellName == null && executionCommand.executable != null)
            executionCommand.shellName = ShellUtils.getExecutableBasename(executionCommand.executable);

        AppShell newTermuxTask = null;
        ShellCreateMode shellCreateMode = processShellCreateMode(executionCommand);
        if (shellCreateMode == null) return;
        if (ShellCreateMode.NO_SHELL_WITH_NAME.equals(shellCreateMode)) {
            newTermuxTask = getTermuxTaskForShellName(executionCommand.shellName);
            if (newTermuxTask != null) mShellManager.retirePending(executionCommand);
            if (newTermuxTask != null)
                Logger.logVerbose(LOG_TAG, "Existing TermuxTask with \"" + executionCommand.shellName + "\" shell name found for shell create mode \"" + shellCreateMode.getMode() + "\"");
            else
                Logger.logVerbose(LOG_TAG, "No existing TermuxTask with \"" + executionCommand.shellName + "\" shell name found for shell create mode \"" + shellCreateMode.getMode() + "\"");
        }

        if (newTermuxTask == null)
            newTermuxTask = createTermuxTask(executionCommand);
    }

    /** Create a TermuxTask. */
    @Nullable
    public AppShell createTermuxTask(String executablePath, String[] arguments, String stdin, String workingDirectory) {
        return createTermuxTask(new ExecutionCommand(TermuxShellManager.getNextShellId(), executablePath,
            arguments, stdin, workingDirectory, Runner.APP_SHELL.getName(), false));
    }

    /** Create a TermuxTask. */
    @Nullable
    public synchronized AppShell createTermuxTask(ExecutionCommand executionCommand) {
        if (executionCommand == null) return null;

        Logger.logDebug(LOG_TAG, "Creating \"" + executionCommand.getCommandIdAndLabelLogString() + "\" TermuxTask");

        if (!Runner.APP_SHELL.equalsRunner(executionCommand.runner)) {
            Logger.logDebug(LOG_TAG, "Ignoring wrong runner \"" + executionCommand.runner + "\" command passed to createTermuxTask()");
            return null;
        }

        executionCommand.setShellCommandShellEnvironment = true;

        if (Logger.getLogLevel() >= Logger.LOG_LEVEL_VERBOSE)
            Logger.logVerboseExtended(LOG_TAG, executionCommand.toString());

        AppShell newTermuxTask = AppShell.execute(this, executionCommand, this,
            new TermuxShellEnvironment(), null,false);
        if (newTermuxTask == null) {
            mShellManager.retirePending(executionCommand);
            Logger.logError(LOG_TAG, "Failed to execute new TermuxTask command for:\n" + executionCommand.getCommandIdAndLabelLogString());
            // If the execution command was started for a plugin, then process the error
            if (executionCommand.isPluginExecutionCommand)
                deliverPluginError(executionCommand);
            else {
                Logger.logError(LOG_TAG, "Set log level to debug or higher to see error in logs");
                if (Logger.getLogLevel() >= Logger.LOG_LEVEL_DEBUG)
                    Logger.logErrorPrivateExtended(LOG_TAG, executionCommand.toString());
            }
            return null;
        }

        // The task now owns the command; it leaves the pending list in the same step.
        mShellManager.trackTask(newTermuxTask);
        cancelUserStop();

        updateNotification();

        return newTermuxTask;
    }

    @Override
    public boolean needsOutput() {
        // AppShell separately handles result intents, files and logging.
        return false;
    }

    private static final int MAX_PENDING_FILE_RESULTS = 256;
    private static final ExecutorService RESULT_WRITER = TermuxExecutors.newSingleDaemonExecutor("TermuxResultWriter", MAX_PENDING_FILE_RESULTS);
    private int mPendingFileResults;

    private int countActiveFileResultCommands() {
        int count = mPendingFileResults;
        for (AppShell task : mShellManager.mTermuxTasks) {
            ExecutionCommand cmd = task.getExecutionCommand();
            if (cmd != null && cmd.resultConfig.resultDirectoryPath != null) count++;
        }
        for (TermuxSession session : mShellManager.mTermuxSessions) {
            ExecutionCommand cmd = session.getExecutionCommand();
            if (cmd != null && cmd.resultConfig.resultDirectoryPath != null) count++;
        }
        for (ExecutionCommand cmd : mShellManager.mPendingPluginExecutionCommands) {
            if (cmd != null && cmd.resultConfig.resultDirectoryPath != null) count++;
        }
        return count;
    }

    // Called on main after the runner claims delivery and finishes producing output.
    private void deliverResult(ExecutionCommand command) {
        if (command.isPluginExecutionCommand)
            deliver(command, () -> TermuxPluginUtils.processPluginExecutionCommandResult(this, LOG_TAG, command));
    }

    private void deliverPluginError(ExecutionCommand command) {
        if (command.isPluginExecutionCommand)
            deliver(command, () -> TermuxPluginUtils.processPluginExecutionCommandError(this, LOG_TAG, command, false));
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
                    mHandler.post(() -> {
                        mPendingFileResults--;
                        updateNotification();
                    });
                }
            });
        } catch (RejectedExecutionException e) {
            mPendingFileResults--;
            Logger.logStackTraceWithMessage(LOG_TAG, "File result writer rejected " + command.getCommandIdAndLabelLogString(), e);
            if (command.isPluginExecutionCommand) {
                command.resultConfig.resultDirectoryPath = null;
                command.setStateFailed(com.termux.shared.errors.Errno.ERRNO_FAILED.getCode(),
                    "File result writer queue is full; result could not be written to directory");
                runDelivery(command, () -> TermuxPluginUtils.processPluginExecutionCommandError(this, LOG_TAG, command, true));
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

    /** Callback received when a TermuxTask finishes. */
    @Override
    public void onAppShellExited(final AppShell termuxTask) {
        mHandler.post(() -> {
            mShellManager.untrackTask(termuxTask);
            deliverResult(termuxTask.getExecutionCommand());
            updateNotification();
        });
    }





    /** Execute a shell command in a foreground {@link TermuxSession}. */
    private void executeTermuxSessionCommand(ExecutionCommand executionCommand) {
        if (executionCommand == null) return;

        Logger.logDebug(LOG_TAG, "Executing foreground \"" + executionCommand.getCommandIdAndLabelLogString() + "\" TermuxSession command");

        // Transform executable path to shell/session name, e.g. "/bin/do-something.sh" => "do-something.sh".
        if (executionCommand.shellName == null && executionCommand.executable != null)
            executionCommand.shellName = ShellUtils.getExecutableBasename(executionCommand.executable);

        TermuxSession newTermuxSession = null;
        ShellCreateMode shellCreateMode = processShellCreateMode(executionCommand);
        if (shellCreateMode == null) return;
        if (ShellCreateMode.NO_SHELL_WITH_NAME.equals(shellCreateMode)) {
            newTermuxSession = getTermuxSessionForShellName(executionCommand.shellName);
            if (newTermuxSession != null) mShellManager.retirePending(executionCommand);
            if (newTermuxSession != null)
                Logger.logVerbose(LOG_TAG, "Existing TermuxSession with \"" + executionCommand.shellName + "\" shell name found for shell create mode \"" + shellCreateMode.getMode() + "\"");
            else
                Logger.logVerbose(LOG_TAG, "No existing TermuxSession with \"" + executionCommand.shellName + "\" shell name found for shell create mode \"" + shellCreateMode.getMode() + "\"");
        }

        if (newTermuxSession == null)
            newTermuxSession = createTermuxSession(executionCommand);
        if (newTermuxSession == null) return;

        handleSessionAction(DataUtils.getIntFromString(executionCommand.sessionAction,
            TERMUX_SERVICE.VALUE_EXTRA_SESSION_ACTION_SWITCH_TO_NEW_SESSION_AND_OPEN_ACTIVITY),
            newTermuxSession.getTerminalSession());
    }

    /**
     * Create a {@link TermuxSession}.
     * Currently called by {@link TermuxTerminalSessionActivityClient#addNewSession(boolean, String)} to add a new {@link TermuxSession}.
     */
    @Nullable
    public TermuxSession createTermuxSession(String executablePath, String[] arguments, String stdin,
                                             String workingDirectory, boolean isFailSafe, String sessionName) {
        ExecutionCommand executionCommand = new ExecutionCommand(TermuxShellManager.getNextShellId(),
            executablePath, arguments, stdin, workingDirectory, Runner.TERMINAL_SESSION.getName(), isFailSafe);
        executionCommand.shellName = sessionName;
        return createTermuxSession(executionCommand);
    }

    /** Create a {@link TermuxSession}. */
    @Nullable
    public synchronized TermuxSession createTermuxSession(ExecutionCommand executionCommand) {
        if (executionCommand == null) return null;

        Logger.logDebug(LOG_TAG, "Creating \"" + executionCommand.getCommandIdAndLabelLogString() + "\" TermuxSession");

        if (!Runner.TERMINAL_SESSION.equalsRunner(executionCommand.runner)) {
            Logger.logDebug(LOG_TAG, "Ignoring wrong runner \"" + executionCommand.runner + "\" command passed to createTermuxSession()");
            return null;
        }

        executionCommand.setShellCommandShellEnvironment = true;
        executionCommand.terminalTranscriptRows = mProperties.getTerminalTranscriptRows();

        if (Logger.getLogLevel() >= Logger.LOG_LEVEL_VERBOSE)
            Logger.logVerboseExtended(LOG_TAG, executionCommand.toString());

        // If the execution command was started for a plugin, only then will the stdout be set
        // Otherwise if command was manually started by the user like by adding a new terminal session,
        // then no need to set stdout
        TermuxSession newTermuxSession = TermuxSession.execute(this, executionCommand, getTermuxTerminalSessionClient(),
            this, new TermuxShellEnvironment(), null, executionCommand.isPluginExecutionCommand);
        if (newTermuxSession == null) {
            mShellManager.retirePending(executionCommand);
            Logger.logError(LOG_TAG, "Failed to execute new TermuxSession command for:\n" + executionCommand.getCommandIdAndLabelLogString());
            // If the execution command was started for a plugin, then process the error
            if (executionCommand.isPluginExecutionCommand)
                deliverPluginError(executionCommand);
            else {
                Logger.logError(LOG_TAG, "Set log level to debug or higher to see error in logs");
                if (Logger.getLogLevel() >= Logger.LOG_LEVEL_DEBUG)
                    Logger.logErrorPrivateExtended(LOG_TAG, executionCommand.toString());
            }
            return null;
        }

        // The session now owns the command; it leaves the pending list in the same step.
        mShellManager.trackSession(newTermuxSession);
        cancelUserStop();

        // Notify {@link TermuxSessionsListViewController} that sessions list has been updated if
        // activity in is foreground
        if (mTermuxTerminalSessionActivityClient != null)
            mTermuxTerminalSessionActivityClient.termuxSessionListNotifyUpdated();

        updateNotification();

        return newTermuxSession;
    }

    public synchronized void requestSessionRemoval(TerminalSession session) {
        if (getIndexOfSession(session) < 0) return;
        if (session.isRunning()) {
            // finishIfRunning can synchronously deliver completion for an unstarted session.
            mRemoveOnExit.add(session);
            session.finishIfRunning();
        } else {
            removeTermuxSession(session);
        }
    }

    /** Completion policy is independent of the currently attached Activity. */
    public synchronized void onTerminalSessionFinished(TerminalSession session) {
        boolean requested = mRemoveOnExit.remove(session);
        TermuxSession termuxSession = getTermuxSessionForTerminalSession(session);
        if (termuxSession == null) return;
        // Cancellation records FAILED before signalling the process. Its wrapper must finish
        // after native exit/tail drain even when the exit status would normally stay for inspection.
        // An ordinary nonzero shell exit does not mark the execution command FAILED.
        if (termuxSession.getExecutionCommand().isStateFailed() || shouldRemoveFinishedSession(requested,
            getPackageManager().hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK),
            getTermuxSessionsSize(), session.getExitStatus(),
            termuxSession.getExecutionCommand().isPluginExecutionCommandWithPendingResult())) {
            removeTermuxSession(session);
        } else if (session.getExitStatus() != 0 && (mTermuxTerminalSessionActivityClient == null ||
            !mTermuxTerminalSessionActivityClient.isSessionVisible(session))) {
            mUnseenFailures.add(session);
            updateNotification();
        }
    }

    static boolean shouldRemoveFinishedSession(boolean requested, boolean leanback,
                                                       int count, int exitStatus, boolean pluginResultPending) {
        if (requested || pluginResultPending) return true;
        if (leanback) return count > 1;
        return exitStatus == 0 || exitStatus == 130;
    }

    /** Remove a TermuxSession. */
    public synchronized int removeTermuxSession(TerminalSession sessionToRemove) {
        int index = getIndexOfSession(sessionToRemove);

        if (index >= 0)
            mShellManager.mTermuxSessions.get(index).finish();

        return index;
    }

    /** Callback received when a {@link TermuxSession} finishes. */
    @Override
    public void onTermuxSessionExited(final TermuxSession termuxSession) {
        if (termuxSession != null && mShellManager.mTermuxSessions.contains(termuxSession)) {
            int index = getIndexOfSession(termuxSession.getTerminalSession());
            mRemoveOnExit.remove(termuxSession.getTerminalSession());
            mUnseenFailures.remove(termuxSession.getTerminalSession());
            mShellManager.untrackSession(termuxSession);
            ExecutionCommand executionCommand = termuxSession.getExecutionCommand();

            Logger.logVerbose(LOG_TAG, "The onTermuxSessionExited() callback called for \"" + executionCommand.getCommandIdAndLabelLogString() + "\" TermuxSession command");

            if (mTermuxTerminalSessionActivityClient != null)
                mTermuxTerminalSessionActivityClient.onSessionRemoved(termuxSession.getTerminalSession(), index);

            // Notify {@link TermuxSessionsListViewController} that sessions list has been updated if
            // activity in is foreground
            if (mTermuxTerminalSessionActivityClient != null)
                mTermuxTerminalSessionActivityClient.termuxSessionListNotifyUpdated();

            deliverResult(executionCommand);
        }
        updateNotification();
    }





    private ShellCreateMode processShellCreateMode(@NonNull ExecutionCommand executionCommand) {
        if (ShellCreateMode.ALWAYS.equalsMode(executionCommand.shellCreateMode))
            return ShellCreateMode.ALWAYS; // Default
        boolean named = ShellCreateMode.NO_SHELL_WITH_NAME.equalsMode(executionCommand.shellCreateMode);
        if (named && !DataUtils.isNullOrEmpty(executionCommand.shellName)) return ShellCreateMode.NO_SHELL_WITH_NAME;
        mShellManager.retirePending(executionCommand);
        int message = named ? R.string.error_termux_service_execution_command_shell_name_unset
            : R.string.error_termux_service_unsupported_execution_command_shell_create_mode;
        executionCommand.setStateFailed(Errno.ERRNO_FAILED.getCode(), getString(message, executionCommand.shellCreateMode));
        deliverPluginError(executionCommand);
        return null;
    }

    /** Process session action for new session. */
    private void handleSessionAction(int sessionAction, TerminalSession newTerminalSession) {
        Logger.logDebug(LOG_TAG, "Processing sessionAction \"" + sessionAction + "\" for session \"" + newTerminalSession.mSessionName + "\"");

        switch (sessionAction) {
            case TERMUX_SERVICE.VALUE_EXTRA_SESSION_ACTION_SWITCH_TO_NEW_SESSION_AND_OPEN_ACTIVITY:
            case TERMUX_SERVICE.VALUE_EXTRA_SESSION_ACTION_SWITCH_TO_NEW_SESSION_AND_DONT_OPEN_ACTIVITY:
                mRequestedSession = newTerminalSession.mHandle;
                setCurrentStoredTerminalSession(newTerminalSession);
                if (mTermuxTerminalSessionActivityClient != null)
                    mTermuxTerminalSessionActivityClient.setCurrentSession(newTerminalSession);
                if (sessionAction == TERMUX_SERVICE.VALUE_EXTRA_SESSION_ACTION_SWITCH_TO_NEW_SESSION_AND_OPEN_ACTIVITY)
                    startTermuxActivity();
                break;
            case TERMUX_SERVICE.VALUE_EXTRA_SESSION_ACTION_KEEP_CURRENT_SESSION_AND_OPEN_ACTIVITY:
                if (getTermuxSessionsSize() == 1)
                    setCurrentStoredTerminalSession(newTerminalSession);
                startTermuxActivity();
                break;
            case TERMUX_SERVICE.VALUE_EXTRA_SESSION_ACTION_KEEP_CURRENT_SESSION_AND_DONT_OPEN_ACTIVITY:
                if (getTermuxSessionsSize() == 1)
                    setCurrentStoredTerminalSession(newTerminalSession);
                break;
            default:
                Logger.logError(LOG_TAG, "Invalid sessionAction: \"" + sessionAction + "\". Force using default sessionAction.");
                handleSessionAction(TERMUX_SERVICE.VALUE_EXTRA_SESSION_ACTION_SWITCH_TO_NEW_SESSION_AND_OPEN_ACTIVITY, newTerminalSession);
                break;
        }
    }

    /** Launch the {@link }TermuxActivity} to bring it to foreground. */
    private void startTermuxActivity() {
        // For android >= 10, apps require Display over other apps permission to start foreground activities
        // from background (services). If it is not granted, then TermuxSessions that are started will
        // show in Termux notification but will not run until user manually clicks the notification.
        if (PermissionUtils.validateDisplayOverOtherAppsPermissionForPostAndroid10(this, true)) {
            TermuxActivity.startTermuxActivity(this);
        } else {
            TermuxAppSharedPreferences preferences = TermuxAppSharedPreferences.build(this);
            if (preferences == null) return;
            if (preferences.arePluginErrorNotificationsEnabled(false))
                Logger.showToast(this, this.getString(R.string.error_display_over_other_apps_permission_not_granted_to_start_terminal), true);
        }
    }





    /** If {@link TermuxActivity} has not bound to the {@link TermuxService} yet or is destroyed, then
     * interface functions requiring the activity should not be available to the terminal sessions,
     * so we just return the {@link #mTermuxTerminalSessionServiceClient}. Once {@link TermuxActivity} bind
     * callback is received, it should call {@link #setTermuxTerminalSessionClient} to set the
     * {@link TermuxService#mTermuxTerminalSessionActivityClient} so that further terminal sessions are directly
     * passed the {@link TermuxTerminalSessionActivityClient} object which fully implements the
     * {@link TerminalSessionClient} interface.
     *
     * @return Returns the {@link TermuxTerminalSessionActivityClient} if {@link TermuxActivity} has bound with
     * {@link TermuxService}, otherwise {@link TermuxTerminalSessionServiceClient}.
     */
    public synchronized TermuxTerminalSessionClientBase getTermuxTerminalSessionClient() {
        if (mTermuxTerminalSessionActivityClient != null)
            return mTermuxTerminalSessionActivityClient;
        else
            return mTermuxTerminalSessionServiceClient;
    }

    /** This should be called when {@link TermuxActivity#onServiceConnected} is called to set the
     * {@link TermuxService#mTermuxTerminalSessionActivityClient} variable and update the {@link TerminalSession}
     * and {@link TerminalEmulator} clients in case they were passed {@link TermuxTerminalSessionServiceClient}
     * earlier.
     *
     * @param termuxTerminalSessionActivityClient The {@link TermuxTerminalSessionActivityClient} object that fully
     * implements the {@link TerminalSessionClient} interface.
     */
    public synchronized void setTermuxTerminalSessionClient(TermuxTerminalSessionActivityClient termuxTerminalSessionActivityClient) {
        mTermuxTerminalSessionActivityClient = termuxTerminalSessionActivityClient;

        for (int i = 0; i < mShellManager.mTermuxSessions.size(); i++)
            mShellManager.mTermuxSessions.get(i).getTerminalSession().updateTerminalSessionClient(mTermuxTerminalSessionActivityClient);
    }

    /** This should be called when {@link TermuxActivity} has been destroyed and in {@link #onUnbind(Intent)}
     * so that the {@link TermuxService} and {@link TerminalSession} and {@link TerminalEmulator}
     * clients do not hold an activity references.
     */
    public synchronized void unsetTermuxTerminalSessionClient() {
        for (int i = 0; i < mShellManager.mTermuxSessions.size(); i++)
            mShellManager.mTermuxSessions.get(i).getTerminalSession().updateTerminalSessionClient(mTermuxTerminalSessionServiceClient);

        mTermuxTerminalSessionActivityClient = null;
    }

    /**
     * Only unsets the client if it matches {@code client}, so a newly bound activity's client is
     * not clobbered by a previous activity's {@code onDestroy()}.
     */
    public synchronized void unsetTermuxTerminalSessionClient(TermuxTerminalSessionActivityClient client) {
        if (mTermuxTerminalSessionActivityClient == client)
            unsetTermuxTerminalSessionClient();
    }





    void sessionInspected(TerminalSession session) {
        if (mUnseenFailures.remove(session)) updateNotification();
    }

    private record NotificationState(int sessions, int tasks, boolean wakeLockHeld, TerminalSession failure) {}
    private NotificationState mForegroundState;

    private NotificationState notificationState() {
        return new NotificationState(getTermuxSessionsSize(), mShellManager.mTermuxTasks.size(), mWakeLocks != null,
            mUnseenFailures.isEmpty() ? null : mUnseenFailures.getLast());
    }

    private Notification buildNotification(NotificationState state) {
        Resources res = getResources();

        // Set pending intent to be launched when notification is clicked
        Intent notificationIntent = TermuxActivity.newInstance(this);
        TerminalSession failure = state.failure();
        if (failure != null) notificationIntent.setIdentifier(failure.mHandle)
            .putExtra(TermuxActivity.EXTRA_INSPECT_SESSION, failure.mHandle);
        PendingIntent contentIntent = PendingIntent.getActivity(this, 0, notificationIntent, PendingIntent.FLAG_IMMUTABLE);


        // Set notification text
        int sessionCount = state.sessions();
        int taskCount = state.tasks();
        String notificationText = sessionCount + " session" + (sessionCount == 1 ? "" : "s");
        if (taskCount > 0) {
            notificationText += ", " + taskCount + " task" + (taskCount == 1 ? "" : "s");
        }

        final boolean wakeLockHeld = state.wakeLockHeld();
        if (wakeLockHeld) notificationText += " (wake lock held)";
        if (failure != null) notificationText = res.getString(R.string.notification_session_failed,
            getIndexOfSession(failure) + 1, failure.getExitStatus()) + " · " + notificationText;

        // Build the notification
        Notification.Builder builder = NotificationUtils.getNotificationBuilder(this,
            TermuxConstants.TERMUX_APP_NOTIFICATION_CHANNEL_ID,
            TermuxConstants.TERMUX_APP_NAME, notificationText, null,
            contentIntent, null);
        if (builder == null)  return null;

        // No need to show a timestamp:
        builder.setShowWhen(false).setOnlyAlertOnce(true);

        // Set notification icon
        builder.setSmallIcon(R.drawable.ic_service_notification);

        // Set background color for small notification icon
        builder.setColor(0xFF607D8B);

        // TermuxSessions are always ongoing
        builder.setOngoing(true);


        // Set Exit button action
        Intent exitIntent = new Intent(this, TermuxService.class).setAction(TERMUX_SERVICE.ACTION_STOP_SERVICE);
        builder.addAction(android.R.drawable.ic_delete, res.getString(R.string.notification_action_exit), PendingIntent.getService(this, 0, exitIntent, PendingIntent.FLAG_IMMUTABLE));


        // Set Wakelock button actions
        String newWakeAction = wakeLockHeld ? TERMUX_SERVICE.ACTION_WAKE_UNLOCK : TERMUX_SERVICE.ACTION_WAKE_LOCK;
        Intent toggleWakeLockIntent = new Intent(this, TermuxService.class).setAction(newWakeAction);
        String actionTitle = res.getString(wakeLockHeld ? R.string.notification_action_wake_unlock : R.string.notification_action_wake_lock);
        int actionIcon = wakeLockHeld ? android.R.drawable.ic_lock_idle_lock : android.R.drawable.ic_lock_lock;
        builder.addAction(actionIcon, actionTitle, PendingIntent.getService(this, 0, toggleWakeLockIntent, PendingIntent.FLAG_IMMUTABLE));


        return builder.build();
    }

    private void setupNotificationChannel() {
        NotificationUtils.setupNotificationChannel(this, TermuxConstants.TERMUX_APP_NOTIFICATION_CHANNEL_ID,
            TermuxConstants.TERMUX_APP_NOTIFICATION_CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW);
    }

    /** Update the shown foreground service notification after making any changes that affect it. */
    private synchronized void updateNotification() {
        if (mStopRequest == StopRequest.DESTROYED) return;
        boolean exiting = mStopRequest == StopRequest.USER;
        if ((exiting || mWakeLocks == null) && mShellManager.mTermuxSessions.isEmpty() && mShellManager.mTermuxTasks.isEmpty()) {
            if (mPendingFileResults != 0) return;
            if (exiting) {
                if (mForegroundState != null) requestStopService(true);
            } else if (mForegroundState != null) {
                if (requestStopService(false)) {
                    mStopRequest = StopRequest.NOTHING_LEFT;
                }
            } else {
                mStopRequest = StopRequest.NOTHING_LEFT;
            }
        } else if (mForegroundState == null) {
            // Undo stopSelf() as well as stopForeground(), so the last unbind won't end this session.
            startForegroundService(new Intent(this, TermuxService.class));
            runStartForeground();
        } else {
            NotificationState state = notificationState();
            if (state.equals(mForegroundState)) return;
            getSystemService(NotificationManager.class).notify(TermuxConstants.TERMUX_APP_NOTIFICATION_ID, buildNotification(state));
            mForegroundState = state;
        }
    }





    private void setCurrentStoredTerminalSession(TerminalSession terminalSession) {
        if (terminalSession == null) return;
        // Make the newly created session the current one to be displayed
        TermuxAppSharedPreferences preferences = TermuxAppSharedPreferences.build(this);
        if (preferences == null) return;
        preferences.setCurrentSession(terminalSession.mHandle);
    }

    public synchronized boolean isTermuxSessionsEmpty() {
        return mShellManager.mTermuxSessions.isEmpty();
    }

    public synchronized int getTermuxSessionsSize() {
        return mShellManager.mTermuxSessions.size();
    }

    /**
     * Borrows the manager's live session list, also observed by the activity's list adapter.
     * This is not a snapshot and callers do not own membership or session cleanup.
     * UI observation and membership changes belong on the main thread through the service.
     * The method's lock protects only this call, not later iteration. Copy the list on its owning
     * thread if stable membership is needed; copied entries remain live service-owned sessions.
     */
    public synchronized List<TermuxSession> getTermuxSessions() {
        return mShellManager.mTermuxSessions;
    }

    @Nullable
    public synchronized TermuxSession getTermuxSession(int index) {
        if (index >= 0 && index < mShellManager.mTermuxSessions.size())
            return mShellManager.mTermuxSessions.get(index);
        else
            return null;
    }

    @Nullable
    public synchronized TermuxSession getTermuxSessionForTerminalSession(TerminalSession terminalSession) {
        if (terminalSession == null) return null;

        for (int i = 0; i < mShellManager.mTermuxSessions.size(); i++) {
            if (mShellManager.mTermuxSessions.get(i).getTerminalSession().equals(terminalSession))
                return mShellManager.mTermuxSessions.get(i);
        }

        return null;
    }

    public synchronized TermuxSession getLastTermuxSession() {
        return mShellManager.mTermuxSessions.isEmpty() ? null : mShellManager.mTermuxSessions.get(mShellManager.mTermuxSessions.size() - 1);
    }

    public synchronized int getIndexOfSession(TerminalSession terminalSession) {
        if (terminalSession == null) return -1;

        for (int i = 0; i < mShellManager.mTermuxSessions.size(); i++) {
            if (mShellManager.mTermuxSessions.get(i).getTerminalSession().equals(terminalSession))
                return i;
        }
        return -1;
    }

    public synchronized TerminalSession getTerminalSessionForHandle(String sessionHandle) {
        TerminalSession terminalSession;
        for (int i = 0, len = mShellManager.mTermuxSessions.size(); i < len; i++) {
            terminalSession = mShellManager.mTermuxSessions.get(i).getTerminalSession();
            if (terminalSession.mHandle.equals(sessionHandle))
                return terminalSession;
        }
        return null;
    }

    public synchronized AppShell getTermuxTaskForShellName(String name) {
        if (DataUtils.isNullOrEmpty(name)) return null;
        AppShell appShell;
        for (int i = 0, len = mShellManager.mTermuxTasks.size(); i < len; i++) {
            appShell = mShellManager.mTermuxTasks.get(i);
            String shellName = appShell.getExecutionCommand().shellName;
            if (shellName != null && shellName.equals(name))
                return appShell;
        }
        return null;
    }

    public synchronized TermuxSession getTermuxSessionForShellName(String name) {
        if (DataUtils.isNullOrEmpty(name)) return null;
        TermuxSession termuxSession;
        for (int i = 0, len = mShellManager.mTermuxSessions.size(); i < len; i++) {
            termuxSession = mShellManager.mTermuxSessions.get(i);
            String shellName = termuxSession.getExecutionCommand().shellName;
            if (shellName != null && shellName.equals(name))
                return termuxSession;
        }
        return null;
    }



    public boolean wantsToStop() {
        return mStopRequest != StopRequest.NONE;
    }

}
