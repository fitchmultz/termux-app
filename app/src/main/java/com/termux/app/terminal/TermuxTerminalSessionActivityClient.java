package com.termux.app.terminal;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Typeface;
import android.media.AudioAttributes;
import android.media.SoundPool;
import android.text.TextUtils;
import android.widget.ListView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.R;
import com.termux.shared.interact.ShareUtils;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;
import com.termux.shared.termux.interact.TextInputDialogUtils;
import com.termux.app.TermuxActivity;
import com.termux.shared.termux.terminal.TermuxTerminalSessionClientBase;
import com.termux.shared.termux.TermuxConstants;
import com.termux.app.TermuxService;
import com.termux.shared.termux.settings.properties.TermuxPropertyConstants;
import com.termux.shared.termux.terminal.io.BellHandler;
import com.termux.shared.logger.Logger;
import com.termux.shared.theme.ThemeUtils;
import com.termux.terminal.TerminalColors;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;
import com.termux.terminal.TextStyle;
import com.termux.view.TerminalView;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.Properties;

/** The {@link TerminalSessionClient} implementation that may require an {@link Activity} for its interface methods. */
public class TermuxTerminalSessionActivityClient extends TermuxTerminalSessionClientBase {

    private final TermuxActivity mActivity;

    private static final int MAX_SESSIONS = 8;

    private SoundPool mBellSoundPool;

    private int mBellSoundId;
    private Runnable mDrawerScroll;
    private AlertDialog mActiveDialog;
    private boolean mTitleRefreshPosted;
    private final Runnable mRefreshTitles = () -> {
        mTitleRefreshPosted = false;
        termuxSessionListNotifyUpdated();
    };

    private static final String LOG_TAG = "TermuxTerminalSessionActivityClient";

    public TermuxTerminalSessionActivityClient(TermuxActivity activity) {
        this.mActivity = activity;
    }

    /**
     * Should be called when mActivity.onCreate() is called
     */
    public void onCreate() {
        // Set terminal fonts and colors
        checkForFontAndColors(false);
    }

    /**
     * Should be called when mActivity.onStart() is called
     */
    public void onStart() {
        // The service has connected, but data may have changed since we were last in the foreground.
        // Get the session stored in shared preferences stored by {@link #onStop} if its valid,
        // otherwise get the last session currently running.
        if (mActivity.getTermuxService() != null) {
            setCurrentSession(getCurrentStoredSessionOrLast());
            termuxSessionListNotifyUpdated();
        }

        // Refresh the displayed terminals without treating foregrounding as new output.
        for (TerminalView view : mActivity.getTerminalViews()) view.onScreenUpdated(true);
    }

    /**
     * Should be called when mActivity.onResume() is called
     */
    public void onResume() {
        // Just initialize the mBellSoundPool and load the sound, otherwise bell might not run
        // the first time bell key is pressed and play() is called, since sound may not be loaded
        // quickly enough before the call to play(). https://stackoverflow.com/questions/35435625
        if (mActivity.getProperties().getBellBehaviour() == TermuxPropertyConstants.IVALUE_BELL_BEHAVIOUR_BEEP)
            loadBellSoundPool();
    }

    /**
     * Should be called when mActivity.onStop() is called
     */
    public void onStop() {
        // Store current session in shared preferences so that it can be restored later in
        // {@link #onStart} if needed.
        setCurrentStoredSession();

        // Release mBellSoundPool resources, specially to prevent exceptions like the following to be thrown
        // java.util.concurrent.TimeoutException: android.media.SoundPool.finalize() timed out after 10 seconds
        // Bell is not played in background anyways
        // Related: https://stackoverflow.com/a/28708351/14686958
        if (mBellSoundPool != null) releaseBellSoundPool();
        if (mTitleRefreshPosted) {
            mActivity.getTerminalPanes().removeCallbacks(mRefreshTitles);
            mTitleRefreshPosted = false;
        }
        if (mDrawerScroll != null) {
            mActivity.findViewById(R.id.terminal_sessions_list).removeCallbacks(mDrawerScroll);
            mDrawerScroll = null;
        }
        dismissActiveDialog();
    }

    public void onDestroy() {
        dismissActiveDialog();
    }

    private void dismissActiveDialog() {
        AlertDialog dialog = mActiveDialog;
        mActiveDialog = null;
        if (dialog != null && dialog.isShowing()) {
            dialog.dismiss();
        }
    }

    private void showTrackedDialog(AlertDialog dialog) {
        dismissActiveDialog();
        mActiveDialog = dialog;
        dialog.setOnDismissListener(d -> {
            if (mActiveDialog == d) mActiveDialog = null;
        });
        dialog.show();
        if (!dialog.isShowing() && mActiveDialog == dialog) {
            mActiveDialog = null;
        }
    }

    /**
     * Should be called when mActivity.reloadActivityStyling() is called
     */
    public void onReloadActivityStyling() {
        // Set terminal fonts and colors
        checkForFontAndColors(true);
        if (mActivity.getProperties().getBellBehaviour() == TermuxPropertyConstants.IVALUE_BELL_BEHAVIOUR_BEEP)
            loadBellSoundPool();
        else if (mBellSoundPool != null) releaseBellSoundPool();
    }

    public void onServiceConnected() {
        updateSessionColors(false);
    }



    @Override
    public void onTextChanged(@NonNull TerminalSession changedSession) {
        if (!mActivity.isVisible()) return;

        // Hidden panes still consume scroll counters. Only a drawn view builds accessibility text.
        for (TerminalView view : mActivity.getTerminalViews()) {
            if (view.getCurrentSession() == changedSession) view.onScreenUpdated();
        }
    }

    @Override
    public void onTitleChanged(@NonNull TerminalSession updatedSession) {
        if (!mActivity.isVisible()) return;

        if (!mTitleRefreshPosted) {
            mTitleRefreshPosted = true;
            mActivity.getTerminalPanes().postOnAnimation(mRefreshTitles);
        }
    }

    public boolean isSessionVisible(TerminalSession session) {
        return mActivity.isVisible() && mActivity.isSessionVisible(session);
    }

    @Override
    public void onSessionFinished(@NonNull TerminalSession finishedSession) {
        TermuxService service = mActivity.getTermuxService();

        if (service == null || service.wantsToStop()) {
            // The service wants to stop as soon as possible.
            if (service != null) service.onTerminalSessionFinished(finishedSession);
            mActivity.finishActivityIfNotFinishing();
            return;
        }

        int index = service.getIndexOfSession(finishedSession);

        if (mActivity.isVisible() && !mActivity.isSessionVisible(finishedSession)) {
            // Show toast for non-current sessions that exit.
            // Verify that session was not removed before we got told about it finishing:
            if (index >= 0)
                mActivity.showToast(toToastTitle(finishedSession) + " - exited", true);
        }

        service.onTerminalSessionFinished(finishedSession);
    }

    @Override
    public void onInputRejected(@NonNull TerminalSession session, @NonNull TerminalSession.InputRejectionReason reason) {
        super.onInputRejected(session, reason);
        if (!mActivity.isVisible()) return;

        int message = reason == TerminalSession.InputRejectionReason.FULL
            ? R.string.terminal_input_rejected_full : R.string.terminal_input_rejected_closed;
        String title = toToastTitle(session);
        mActivity.showToast((TextUtils.isEmpty(title) ? "" : title + "\n") + mActivity.getString(message), true);
    }

    @Override
    public void onCopyTextToClipboard(@NonNull TerminalSession session, String text) {
        if (!mActivity.isVisible()) return;

        ShareUtils.copyTextToClipboard(mActivity, text);
    }

    @Override
    public void onPasteTextFromClipboard(@Nullable TerminalSession session) {
        if (!mActivity.isVisible()) return;

        TermuxTerminalViewClient viewClient = mActivity.getTermuxTerminalViewClient();
        if (viewClient != null) viewClient.flushPendingCopy();
        String text = ShareUtils.getTextStringFromClipboardIfSet(mActivity, true);
        TerminalSession target = session == null ? mActivity.getCurrentSession() : session;
        if (text != null && target != null && target.isRunning() && target.getEmulator() != null)
            target.getEmulator().paste(text);
    }

    @Override
    public void onBell(@NonNull TerminalSession session) {
        if (!mActivity.isVisible()) return;

        switch (mActivity.getProperties().getBellBehaviour()) {
            case TermuxPropertyConstants.IVALUE_BELL_BEHAVIOUR_VIBRATE:
                BellHandler.getInstance(mActivity).doBell();
                break;
            case TermuxPropertyConstants.IVALUE_BELL_BEHAVIOUR_BEEP:
                loadBellSoundPool();
                if (mBellSoundPool != null)
                    mBellSoundPool.play(mBellSoundId, 1.f, 1.f, 1, 0, 1.f);
                break;
            case TermuxPropertyConstants.IVALUE_BELL_BEHAVIOUR_IGNORE:
                // Ignore the bell character.
                break;
        }
    }

    @Override
    public void onColorsChanged(@NonNull TerminalSession changedSession) {
        updateBackgroundColor();
    }

    @Override
    public void onTerminalCursorStateChange(boolean enabled) {
        // Do not start cursor blinking thread if activity is not visible
        if (enabled && !mActivity.isVisible()) {
            Logger.logVerbose(LOG_TAG, "Ignoring call to start cursor blinking since activity is not visible");
            return;
        }

        // If cursor is to enabled now, then start cursor blinking if blinking is enabled
        // otherwise stop cursor blinking
        // The emulator callback has no session parameter. Reconcile each view with its own emulator.
        mActivity.getTermuxTerminalViewClient().setTerminalCursorBlinkerState(mActivity.isVisible());
    }

    @Override
    public void setTerminalShellPid(@NonNull TerminalSession terminalSession, int pid) {
        TermuxService service = mActivity.getTermuxService();
        if (service == null) return;
        
        TermuxSession termuxSession = service.getTermuxSessionForTerminalSession(terminalSession);
        if (termuxSession != null)
            termuxSession.getExecutionCommand().mPid = pid;
    }


    /**
     * Should be called when mActivity.onResetTerminalSession() is called
     */
    public void onResetTerminalSession() {
        // Ensure blinker starts again after reset if cursor blinking was disabled before reset like
        // with "tput civis" which would have called onTerminalCursorStateChange()
        mActivity.getTerminalView().setTerminalCursorBlinkerState(true, true);
    }



    @Override
    public Integer getTerminalCursorStyle() {
        return mActivity.getProperties().getTerminalCursorStyle();
    }



    /** Load mBellSoundPool */
    private synchronized void loadBellSoundPool() {
        if (mBellSoundPool == null) {
            mBellSoundPool = new SoundPool.Builder().setMaxStreams(1).setAudioAttributes(
                new AudioAttributes.Builder().setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION).build()).build();

            try {
                mBellSoundId = mBellSoundPool.load(mActivity, com.termux.shared.R.raw.bell, 1);
            } catch (Exception e){
                // Catch java.lang.RuntimeException: Unable to resume activity {com.termux/com.termux.app.TermuxActivity}: android.content.res.Resources$NotFoundException: File res/raw/bell.ogg from drawable resource ID
                Logger.logStackTraceWithMessage(LOG_TAG, "Failed to load bell sound pool", e);
            }
        }
    }

    /** Release mBellSoundPool resources */
    private synchronized void releaseBellSoundPool() {
        if (mBellSoundPool != null) {
            mBellSoundPool.release();
            mBellSoundPool = null;
        }
    }



    /** Try switching to session. */
    public void setCurrentSession(TerminalSession session) {
        setCurrentSession(session, false);
    }

    private void setCurrentSession(TerminalSession session, boolean newSession) {
        if (session == null) return;

        TermuxTerminalViewClient viewClient = mActivity.getTermuxTerminalViewClient();
        if (!newSession && mActivity.getCurrentSession() != null && viewClient != null &&
            !mActivity.getProperties().shouldShowSoftKeyboardOnNavigation()) {
            viewClient.withoutAutomaticKeyboardShow(() -> showSession(session));
        } else {
            showSession(session);
        }
    }

    private void showSession(TerminalSession session) {
        boolean alreadyActive = session == mActivity.getCurrentSession();
        if (mActivity.getTerminalPanes().showSession(session)) {
            // notify about switched session if not already displaying the session
            notifyOfSessionChange();
        }

        // Pane changes refresh both via onTerminalPaneChanged. Foregrounding the
        // already-active session still needs to restore the drawer selection.
        if (alreadyActive) {
            checkAndScrollToSession(session);
            updateBackgroundColor();
        }
    }

    void notifyOfSessionChange() {
        if (!mActivity.isVisible()) return;

        if (!mActivity.getProperties().areTerminalSessionChangeToastsDisabled()) {
            TerminalSession session = mActivity.getCurrentSession();
            mActivity.showToast(toToastTitle(session), false);
        }
    }

    public void switchToSession(boolean forward) {
        TermuxService service = mActivity.getTermuxService();
        if (service == null) return;

        TerminalSession currentTerminalSession = mActivity.getCurrentSession();
        int index = service.getIndexOfSession(currentTerminalSession);
        int size = service.getTermuxSessionsSize();
        if (forward) {
            if (++index >= size) index = 0;
        } else {
            if (--index < 0) index = size - 1;
        }

        TermuxSession termuxSession = service.getTermuxSession(index);
        if (termuxSession != null)
            setCurrentSession(termuxSession.getTerminalSession());
    }

    public void switchToSession(int index) {
        TermuxService service = mActivity.getTermuxService();
        if (service == null) return;

        TermuxSession termuxSession = service.getTermuxSession(index);
        if (termuxSession != null)
            setCurrentSession(termuxSession.getTerminalSession());
    }

    public void confirmSessionExit(TerminalSession session) {
        confirmSessionExit(session, true);
    }

    public void confirmKillProcess(TerminalSession session) {
        confirmSessionExit(session, false);
    }

    private void confirmSessionExit(TerminalSession session, boolean removeAfterExit) {
        if (session == null || mActivity.isFinishing() || mActivity.isDestroyed()) return;

        AlertDialog dialog = new AlertDialog.Builder(mActivity)
            .setIcon(android.R.drawable.ic_dialog_alert)
            .setMessage(R.string.title_confirm_kill_process)
            .setPositiveButton(android.R.string.yes, (d, id) -> {
                if (removeAfterExit)
                    exitSession(session);
                else
                    session.finishIfRunning();
            })
            .setNegativeButton(android.R.string.no, null)
            .create();
        showTrackedDialog(dialog);
    }

    private void exitSession(TerminalSession session) {
        TermuxService service = mActivity.getTermuxService();
        if (service != null) service.requestSessionRemoval(session);
    }

    @SuppressLint("InflateParams")
    public void renameSession(final TerminalSession sessionToRename) {
        if (sessionToRename == null || mActivity.isFinishing() || mActivity.isDestroyed()) return;

        dismissActiveDialog();
        AlertDialog dialog = TextInputDialogUtils.textInputDialog(mActivity, R.string.title_rename_session,
            sessionToRename.mSessionName, R.string.action_rename_session_confirm, text -> {
                renameSession(sessionToRename, text);
                termuxSessionListNotifyUpdated();
            }, -1, null, -1, null, d -> {
                if (mActiveDialog == d) mActiveDialog = null;
            });
        if (dialog != null && dialog.isShowing()) mActiveDialog = dialog;
    }

    private void renameSession(TerminalSession sessionToRename, String text) {
        if (sessionToRename == null) return;
        sessionToRename.mSessionName = text;
        TermuxService service = mActivity.getTermuxService();
        if (service != null) {
            TermuxSession termuxSession = service.getTermuxSessionForTerminalSession(sessionToRename);
            if (termuxSession != null)
                termuxSession.getExecutionCommand().shellName = text;
        }
    }

    public void addNewSession(boolean isFailSafe, String sessionName) {
        addNewSession(isFailSafe, sessionName, false);
    }

    public void addNewSession(boolean isFailSafe, String sessionName, boolean split) {
        TermuxService service = mActivity.getTermuxService();
        if (service == null) return;

        if (service.getTermuxSessionsSize() >= MAX_SESSIONS) {
            if (mActivity.isFinishing() || mActivity.isDestroyed()) return;
            AlertDialog dialog = new AlertDialog.Builder(mActivity)
                .setTitle(R.string.title_max_terminals_reached)
                .setMessage(R.string.msg_max_terminals_reached)
                .setPositiveButton(android.R.string.ok, null)
                .create();
            showTrackedDialog(dialog);
        } else {
            TerminalSession currentSession = mActivity.getCurrentSession();

            String workingDirectory;
            if (currentSession == null) {
                workingDirectory = mActivity.getProperties().getDefaultWorkingDirectory();
            } else {
                workingDirectory = currentSession.getCwd();
            }

            TermuxSession newTermuxSession = service.createTermuxSession(null, null, null, workingDirectory, isFailSafe, sessionName);
            if (newTermuxSession == null) return;

            TerminalSession newTerminalSession = newTermuxSession.getTerminalSession();
            if (split) {
                mActivity.openSessionBeside(newTerminalSession);
                notifyOfSessionChange();
            } else {
                setCurrentSession(newTerminalSession, true);
                mActivity.getDrawer().closeDrawers();
            }
        }
    }

    public void setCurrentStoredSession() {
        TerminalSession currentSession = mActivity.getCurrentSession();
        if (currentSession != null)
            mActivity.getPreferences().setCurrentSession(currentSession.mHandle);
        else
            mActivity.getPreferences().setCurrentSession(null);
    }

    /** The current session as stored or the last one if that does not exist. */
    public TerminalSession getCurrentStoredSessionOrLast() {
        TerminalSession stored = getCurrentStoredSession();

        if (stored != null) {
            // If a stored session is in the list of currently running sessions, then return it
            return stored;
        } else {
            // Else return the last session currently running
            TermuxService service = mActivity.getTermuxService();
            if (service == null) return null;

            TermuxSession termuxSession = service.getLastTermuxSession();
            if (termuxSession != null)
                return termuxSession.getTerminalSession();
            else
                return null;
        }
    }

    private TerminalSession getCurrentStoredSession() {
        String sessionHandle = mActivity.getPreferences().getCurrentSession();

        // If no session is stored in shared preferences
        if (sessionHandle == null)
            return null;

        // Check if the session handle found matches one of the currently running sessions
        TermuxService service = mActivity.getTermuxService();
        if (service == null) return null;

        return service.getTerminalSessionForHandle(sessionHandle);
    }

    public void removeFinishedSession(TerminalSession finishedSession) {
        // Return pressed with finished session - remove it.
        TermuxService service = mActivity.getTermuxService();
        if (service == null) return;

        service.removeTermuxSession(finishedSession);
    }

    /** Update pane selection after the service has removed a session. */
    public void onSessionRemoved(TerminalSession finishedSession, int index) {
        TermuxService service = mActivity.getTermuxService();
        if (service == null) return;
        mActivity.getTerminalPanes().removeSession(finishedSession);

        int size = service.getTermuxSessionsSize();
        if (size == 0) {
            // There are no sessions to show, so finish the activity.
            mActivity.finishActivityIfNotFinishing();
        } else if (mActivity.getCurrentSession() == null) {
            if (index >= size || index < 0) {
                index = size - 1;
            }
            TermuxSession termuxSession = service.getTermuxSession(index);
            if (termuxSession != null)
                setCurrentSession(termuxSession.getTerminalSession());
        }
    }

    public void termuxSessionListNotifyUpdated() {
        mActivity.termuxSessionListNotifyUpdated();
    }

    public void checkAndScrollToSession(TerminalSession session) {
        if (!mActivity.isVisible()) return;
        TermuxService service = mActivity.getTermuxService();
        if (service == null) return;

        final int indexOfSession = service.getIndexOfSession(session);
        if (indexOfSession < 0) return;
        final ListView termuxSessionsListView = mActivity.findViewById(R.id.terminal_sessions_list);
        if (termuxSessionsListView == null) return;

        termuxSessionsListView.setItemChecked(indexOfSession, true);
        // Delay is necessary otherwise sometimes scroll to newly added session does not happen
        if (mDrawerScroll != null) termuxSessionsListView.removeCallbacks(mDrawerScroll);
        mDrawerScroll = () -> {
            mDrawerScroll = null;
            int index = service.getIndexOfSession(session);
            if (index >= 0) termuxSessionsListView.smoothScrollToPosition(index);
        };
        termuxSessionsListView.postDelayed(mDrawerScroll, 1000);
    }


    String toToastTitle(TerminalSession session) {
        TermuxService service = mActivity.getTermuxService();
        if (service == null) return null;

        final int indexOfSession = service.getIndexOfSession(session);
        if (indexOfSession < 0) return null;
        StringBuilder toastTitle = new StringBuilder("[" + (indexOfSession + 1) + "]");
        if (!TextUtils.isEmpty(session.mSessionName)) {
            toastTitle.append(" ").append(session.mSessionName);
        }
        String title = session.getTitle();
        if (!TextUtils.isEmpty(title)) {
            // Space to "[${NR}] or newline after session name:
            toastTitle.append(session.mSessionName == null ? " " : "\n");
            toastTitle.append(title);
        }
        return toastTitle.toString();
    }


    private void checkForFontAndColors(boolean resetColors) {
        try {
            File colorsFile = TermuxConstants.TERMUX_COLOR_PROPERTIES_FILE;
            File fontFile = TermuxConstants.TERMUX_FONT_FILE;

            final Properties props = new Properties();
            if (colorsFile.isFile()) {
                try (InputStream in = new FileInputStream(colorsFile)) {
                    props.load(in);
                }
            } else if (!ThemeUtils.shouldEnableDarkTheme(mActivity, mActivity.getProperties().getNightMode())) {
                try (InputStream in = mActivity.getResources().openRawResource(R.raw.fold_light_colors)) {
                    props.load(in);
                }
            }

            TerminalColors.COLOR_SCHEME.updateWith(props);
            final Typeface newTypeface = (fontFile.exists() && fontFile.length() > 0) ? Typeface.createFromFile(fontFile) : Typeface.MONOSPACE;
            for (TerminalView view : mActivity.getTerminalViews()) {
                view.setTypeface(newTypeface);
            }
            updateSessionColors(resetColors);
        } catch (Exception e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Error in checkForFontAndColors()", e);
        }
    }

    private void updateSessionColors(boolean resetColors) {
        TermuxService service = mActivity.getTermuxService();
        if (service != null) {
            for (TermuxSession session : service.getTermuxSessions()) {
                TerminalSession terminal = session.getTerminalSession();
                if (terminal != null && terminal.getEmulator() != null)
                    terminal.getEmulator().updateColorScheme(resetColors);
            }
        }
        updateBackgroundColor();
        for (TerminalView view : mActivity.getTerminalViews()) view.onScreenUpdated(true);
    }

    public void updateBackgroundColor() {
        if (!mActivity.isVisible()) return;
        for (TerminalView view : mActivity.getTerminalViews()) {
            TerminalSession session = view.getCurrentSession();
            if (session != null && session.getEmulator() != null) {
                int background = session.getEmulator().getRendererState().getPalette()[TextStyle.COLOR_INDEX_BACKGROUND];
                view.setBackgroundColor(background);
                if (view == mActivity.getTerminalView()) mActivity.getWindow().getDecorView().setBackgroundColor(background);
            }
        }
    }

}
