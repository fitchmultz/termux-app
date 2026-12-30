package com.termux.app.terminal;

import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.res.ColorStateList;
import android.content.res.TypedArray;
import android.media.AudioManager;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.ListView;
import android.widget.TextView;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.app.TermuxExecutors;
import com.termux.shared.file.FileUtils;
import com.termux.shared.interact.ShareUtils;
import com.termux.shared.shell.ShellUtils;
import com.termux.shared.termux.terminal.TermuxTerminalViewClientBase;
import com.termux.shared.termux.extrakeys.SpecialButton;
import com.termux.shared.android.AndroidUtils;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.activities.ReportActivity;
import com.termux.shared.models.ReportInfo;
import com.termux.app.models.UserAction;
import com.termux.app.terminal.io.KeyboardShortcut;
import com.termux.shared.termux.settings.properties.TermuxPropertyConstants;
import com.termux.shared.data.DataUtils;
import com.termux.shared.logger.Logger;
import com.termux.shared.markdown.MarkdownUtils;
import com.termux.shared.termux.TermuxUtils;
import com.termux.shared.termux.data.TermuxUrlUtils;
import com.termux.shared.view.KeyboardUtils;
import com.termux.terminal.KeyHandler;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalRendererState;
import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalTextInputDetector;
import com.termux.view.TerminalView;
import com.termux.view.textselection.TerminalSelectionSnapshot;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;

import androidx.drawerlayout.widget.DrawerLayout;

public class TermuxTerminalViewClient extends TermuxTerminalViewClientBase {

    final TermuxActivity mActivity;

    final TermuxTerminalSessionActivityClient mTermuxTerminalSessionActivityClient;

    private PiSelectionResolver mPiSelectionResolver = new PiSelectionResolver();

    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final Object mBackgroundLock = new Object();
    private final Set<Future<?>> mPendingBackgroundTasks = new HashSet<>();
    private final AtomicLong mBackgroundGeneration = new AtomicLong();
    private final AtomicLong mUrlSelectionRequestId = new AtomicLong();
    private ExecutorService mBackgroundExecutor = TermuxExecutors.newSingleDaemonExecutor("TermuxViewClientWorker");
    private Future<?> mPendingUrlSelectionTask;
    private AlertDialog mActiveDialog;

    private Future<?> runBackground(Runnable task) {
        synchronized (mBackgroundLock) {
            if (mBackgroundExecutor.isShutdown()) return null;
            final Future<?>[] holder = new Future<?>[1];
            try {
                Future<?> future = mBackgroundExecutor.submit(() -> {
                    try {
                        task.run();
                    } finally {
                        synchronized (mBackgroundLock) {
                            if (holder[0] != null) {
                                mPendingBackgroundTasks.remove(holder[0]);
                                if (mPendingUrlSelectionTask == holder[0]) mPendingUrlSelectionTask = null;
                            }
                        }
                    }
                });
                holder[0] = future;
                if (!future.isDone()) mPendingBackgroundTasks.add(future);
                return future;
            } catch (RejectedExecutionException ignored) {
                // Activity client is already shutting down.
                return null;
            }
        }
    }

    private void cancelPendingUrlSelection() {
        mUrlSelectionRequestId.incrementAndGet();
        Future<?> task;
        synchronized (mBackgroundLock) {
            task = mPendingUrlSelectionTask;
            mPendingUrlSelectionTask = null;
        }
        if (task != null) task.cancel(true);
    }

    private void cancelPendingBackgroundTasks() {
        mBackgroundGeneration.incrementAndGet();
        mUrlSelectionRequestId.incrementAndGet();
        mMainHandler.removeCallbacksAndMessages(null);
        List<Future<?>> toCancel;
        synchronized (mBackgroundLock) {
            toCancel = new ArrayList<>(mPendingBackgroundTasks);
            mPendingBackgroundTasks.clear();
            mPendingUrlSelectionTask = null;
        }
        for (Future<?> future : toCancel) {
            future.cancel(true);
        }
    }

    private boolean canPresentForegroundUi(long generation) {
        return mBackgroundGeneration.get() == generation
            && mActivity.isVisible()
            && !mActivity.isFinishing()
            && !mActivity.isDestroyed();
    }

    private void dismissActiveDialog() {
        AlertDialog dialog = mActiveDialog;
        mActiveDialog = null;
        if (dialog != null && dialog.isShowing()) {
            dialog.dismiss();
        }
    }

    private void showTrackedDialog(AlertDialog dialog) {
        cancelPendingUrlSelection();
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

    void setBackgroundExecutorForTesting(ExecutorService executor) {
        cancelPendingBackgroundTasks();
        ExecutorService previous;
        synchronized (mBackgroundLock) {
            previous = mBackgroundExecutor;
            mBackgroundExecutor = executor;
        }
        if (previous != null) previous.shutdownNow();
    }

    /** Keeping track of the special keys acting as Ctrl and Fn for the soft keyboard and other hardware keys. */
    boolean mVirtualControlKeyDown, mVirtualFnKeyDown;

    /**
     * Soft-keyboard policy. Visibility is tracked separately from the reasons a show is withheld:
     * returning from another app suppresses the next automatic show, a programmatic focus change is
     * bracketed by {@link #withoutAutomaticKeyboardShow(Runnable)}, and a keyboard that starts
     * hidden consumes exactly one automatic show.
     */
    private final KeyboardPolicy mKeyboard = new KeyboardPolicy();

    private final class KeyboardPolicy {
        private Runnable showRunnable;
        private boolean visible;
        private boolean hideOnReturn;
        private boolean suppressFocusShow;
        private boolean ignoreNextShow;
        private boolean delayNextShow;

        boolean hasPendingShow() { return showRunnable != null; }

        /** One shared show request, so a pending post can be cancelled on every pane. */
        Runnable showRunnable() {
            if (showRunnable == null) {
                showRunnable = () -> KeyboardUtils.showSoftKeyboard(mActivity, mActivity.getTerminalInputView());
            }
            return showRunnable;
        }

        void cancelPendingShow() {
            if (showRunnable == null || mActivity.getTerminalPanes() == null) return;
            for (TerminalView terminal : mActivity.getTerminalViews()) terminal.removeCallbacks(showRunnable);
        }

        void notifyVisibility(boolean nowVisible) {
            if (visible && !nowVisible) cancelPendingShow();
            visible = nowVisible;
        }

        /** Leaving the app with the "show on navigation" property off hides and suppresses the keyboard. */
        void beginReturn() {
            hideOnReturn = true;
            cancelPendingShow();
        }

        /** A real window focus has arrived after a return; clear the suppression. */
        boolean finishReturn() {
            if (!hideOnReturn) return false;
            hideOnReturn = false;
            return true;
        }

        void suppressFocusShow(Runnable action) {
            boolean previous = suppressFocusShow;
            suppressFocusShow = true;
            try {
                action.run();
            } finally {
                suppressFocusShow = previous;
            }
        }

        boolean suppressesAutomaticShow() { return hideOnReturn || suppressFocusShow; }

        /** A keyboard that starts hidden must not be reopened by the focus change it caused. */
        boolean consumeIgnoreNextShow() {
            if (!ignoreNextShow) return false;
            ignoreNextShow = false;
            return true;
        }

        /** The next keyboard-toggle enable needs a delayed show so it survives an app switch. */
        boolean consumeDelayNextShow() {
            if (!delayNextShow) return false;
            delayNextShow = false;
            return true;
        }
    }

    private List<KeyboardShortcut> mSessionShortcuts;

    private static final String LOG_TAG = "TermuxTerminalViewClient";

    public TermuxTerminalViewClient(TermuxActivity activity, TermuxTerminalSessionActivityClient termuxTerminalSessionActivityClient) {
        this.mActivity = activity;
        this.mTermuxTerminalSessionActivityClient = termuxTerminalSessionActivityClient;
    }

    public TermuxActivity getActivity() {
        return mActivity;
    }

    /**
     * Should be called when mActivity.onCreate() is called
     */
    public void onCreate() {
        onReloadProperties();

        float fontSizeSp = mActivity.getPreferences().getFontSizeSp(mActivity);
        for (TerminalView terminal : mActivity.getTerminalViews()) {
            mActivity.getTerminalPanes().setFontSizeSp(terminal, fontSizeSp);
            terminal.setKeepScreenOn(mActivity.getPreferences().shouldKeepScreenOn());
        }
    }

    /**
     * Should be called when mActivity.onStart() is called
     */
    public void onStart() {
        // Set {@link TerminalView#TERMINAL_VIEW_KEY_LOGGING_ENABLED} value
        // Also required if user changed the preference from {@link TermuxSettings} activity and returns
        boolean isTerminalViewKeyLoggingEnabled = mActivity.getPreferences().isTerminalViewKeyLoggingEnabled();
        for (TerminalView terminal : mActivity.getTerminalViews()) terminal.setIsTerminalViewKeyLoggingEnabled(isTerminalViewKeyLoggingEnabled);
    }

    /**
     * Should be called when mActivity.onResume() is called
     */
    public void onResume() {
        // Show the soft keyboard if required
        setSoftKeyboardState(true, mActivity.isActivityRecreated());
        for (TerminalView terminal : mActivity.getTerminalViews()) terminal.refreshImeComposingPreference();

        if (mActivity.getTerminalView().mEmulator != null) {
            // Start terminal cursor blinking if enabled
            // If emulator is already set, then start blinker now, otherwise wait for onEmulatorSet()
            // event to start it. This is needed since onEmulatorSet() may not be called after
            // TermuxActivity is started after device display timeout with double tap and not power button.
            setTerminalCursorBlinkerState(true);
        }
    }

    private void clearVirtualKeys() {
        mVirtualControlKeyDown = false;
        mVirtualFnKeyDown = false;
    }

    /** Should be called when mActivity.onPause() is called. */
    public void onPause() {
        clearVirtualKeys();
        mKeyboard.cancelPendingShow();
        if (!mActivity.getProperties().shouldShowSoftKeyboardOnNavigation()) {
            mKeyboard.beginReturn();
            setKeyboardHiddenOnWindowFocus();
        }
    }

    /**
     * Should be called when mActivity.onStop() is called
     */
    public void onStop() {
        clearVirtualKeys();
        mKeyboard.cancelPendingShow();
        dismissActiveDialog();
        cancelPendingBackgroundTasks();
        mPiSelectionResolver.flushCopyAndCancelMore();
        // Stop terminal cursor blinking if enabled
        setTerminalCursorBlinkerState(false);
    }

    public void onDestroy() {
        mKeyboard.cancelPendingShow();
        dismissActiveDialog();
        cancelPendingBackgroundTasks();
        if (mTermuxTerminalSessionActivityClient != null) mTermuxTerminalSessionActivityClient.onDestroy();
        mPiSelectionResolver.shutdown();
        synchronized (mBackgroundLock) {
            mBackgroundExecutor.shutdownNow();
        }
    }

    public void cancelPendingMore() {
        mPiSelectionResolver.cancelPendingMore();
    }

    @Override
    public boolean hasPendingCopy() {
        return mPiSelectionResolver.hasPendingCopy();
    }

    public void flushPendingCopy() {
        mPiSelectionResolver.flushPendingCopy();
    }

    void setPiSelectionResolverForTesting(PiSelectionResolver resolver) {
        mPiSelectionResolver.shutdown();
        mPiSelectionResolver = resolver;
    }

    @Override
    public boolean onSelectionAction(TerminalView view, TerminalSelectionSnapshot snapshot) {
        return mPiSelectionResolver.resolveAsync(snapshot, resolved -> {
            if (mActivity.isFinishing() || mActivity.isDestroyed()) return;
            // Copy targets the captured session, even when its pane has since been retargeted.
            if (snapshot.action == TerminalSelectionSnapshot.Action.MORE
                && (!mActivity.isVisible() || mActivity.getTerminalView() != view || view.isSelectingText()
                    || view.getCurrentSession() != snapshot.session || !view.isAttachedToWindow())) return;
            view.completeSelectionAction(snapshot, resolved);
        });
    }

    public void onWindowFocusChanged(boolean hasFocus) {
        if (!hasFocus) {
            clearVirtualKeys();
            mKeyboard.cancelPendingShow();
            return;
        }
        if (!mKeyboard.hideOnReturn) return;
        // Clear a carried-over IME request after Android binds this window, then restore its normal mode.
        mActivity.getWindow().getDecorView().post(() -> {
            if (!mActivity.hasWindowFocus() || !mKeyboard.hideOnReturn) return;
            KeyboardUtils.hideSoftKeyboard(mActivity, mActivity.getTerminalInputView());
            mKeyboard.finishReturn();
            if (!mActivity.getProperties().shouldSoftKeyboardBeHiddenOnStartup())
                KeyboardUtils.setSoftInputModeAdjustResize(mActivity);
        });
    }

    private void setKeyboardHiddenOnWindowFocus() {
        mActivity.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE |
            WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
    }

    public void onSoftKeyboardVisibilityChanged(boolean visible) {
        mKeyboard.notifyVisibility(visible);
    }

    public void withoutAutomaticKeyboardShow(Runnable action) {
        mKeyboard.suppressFocusShow(action);
    }

    /**
     * Should be called when mActivity.reloadProperties() is called
     */
    public void onReloadProperties() {
        setSessionShortcuts();
    }

    /**
     * Should be called when mActivity.reloadActivityStyling() is called
     */
    public void onReloadActivityStyling() {
        // Show the soft keyboard if required
        setSoftKeyboardState(false, true);

        // Start terminal cursor blinking if enabled
        setTerminalCursorBlinkerState(true);
    }

    /**
     * Should be called when {@link com.termux.view.TerminalView#mEmulator} is set
     */
    @Override
    public void onEmulatorSet() {
        mTermuxTerminalSessionActivityClient.updateBackgroundColor();
        setTerminalCursorBlinkerState(mActivity.isVisible());
    }


    @Override
    public float onScale(float scale) {
        if (scale < 0.9f || scale > 1.1f) {
            boolean increase = scale > 1.f;
            changeFontSize(increase);
            return 1.0f;
        }
        return scale;
    }



    @Override
    public void onSingleTapUp(MotionEvent e) {
        cancelPendingMore();
        TerminalView terminal = mActivity.getTerminalView();
        TerminalEmulator term = terminal.mEmulator;
        if (term == null) return;

        if (mActivity.getProperties().shouldOpenTerminalTranscriptURLOnClick()) {
            TerminalBuffer screen = term.getRendererState().getScreen();
            int[] columnAndRow = terminal.getColumnAndRow(e, false);
            int tapCol = columnAndRow[0];
            int screenRow = columnAndRow[1] + Math.max(terminal.getTopRow(), -screen.getActiveTranscriptRows());
            String hyperlink = term.getHyperlinkAt(tapCol, screenRow);
            if (hyperlink != null) {
                ShareUtils.openUrl(mActivity, hyperlink);
                return;
            }
            String wordAtTap = screen.getWordAtLocation(tapCol, screenRow);
            LinkedHashSet<CharSequence> urlSet = TermuxUrlUtils.extractUrls(wordAtTap);

            if (!urlSet.isEmpty()) {
                String url = (String) urlSet.iterator().next();
                ShareUtils.openUrl(mActivity, url);
                return;
            }
        }

        if (!e.isFromSource(InputDevice.SOURCE_MOUSE)) showKeyboardAfterTap();
    }

    @Override
    public void onTrackedSingleTapUp(MotionEvent e) {
        cancelPendingMore();
        TerminalView terminal = mActivity.getTerminalView();
        if (terminal.mEmulator == null) return;
        TerminalRendererState state = terminal.mEmulator.getRendererState();
        int[] columnAndRow = terminal.getColumnAndRow(e, false);
        int tapCol = Math.max(0, Math.min(columnAndRow[0], state.getColumns() - 1));
        int tapRow = Math.max(0, Math.min(columnAndRow[1], state.getRows() - 1));
        TerminalTextInputDetector.TextInputRegion region = terminal.getPresentedTopRow() == 0
            ? TerminalTextInputDetector.detectActiveTextInputRegion(state) : null;
        if (TerminalTextInputDetector.shouldInterceptMouseTrackedTap(state, region, tapCol, tapRow)) {
            mKeyboard.cancelPendingShow();
            if (!TerminalTextInputDetector.isReplyActionTap(state, region, tapCol, tapRow)) {
                // Keep the keyboard open for autocomplete choices below the editor.
                if (mKeyboard.visible && (region == null || tapRow < region.topRow()))
                    KeyboardUtils.hideSoftKeyboard(mActivity, mActivity.getTerminalInputView());
                return;
            }
        }
        showKeyboardAfterTap();
    }

    private void showKeyboardAfterTap() {
        mKeyboard.cancelPendingShow();
        if (!KeyboardUtils.areDisableSoftKeyboardFlagsSet(mActivity))
            KeyboardUtils.showSoftKeyboard(mActivity, mActivity.getTerminalInputView());
        else
            Logger.logVerbose(LOG_TAG, "Not showing soft keyboard onSingleTapUp since its disabled");
    }

    @Override
    public boolean shouldBackButtonBeMappedToEscape() {
        return mActivity.getProperties().isBackKeyTheEscapeKey();
    }

    @Override
    public boolean shouldEnforceCharBasedInput() {
        return mActivity.getProperties().isEnforcingCharBasedInput();
    }

    @Override
    public boolean shouldEnableImeComposing() {
        return mActivity.getPreferences().isImeComposingEnabled();
    }

    @Override
    public boolean shouldUseCtrlSpaceWorkaround() {
        return mActivity.getProperties().isUsingCtrlSpaceWorkaround();
    }

    @Override
    public boolean isTerminalViewSelected() {
        return mActivity.getTerminalToolbarViewPager() == null || mActivity.isTerminalViewSelected() || mActivity.getTerminalView().hasFocus();
    }



    @Override
    public void copyModeChanged(boolean copyMode) {
        mActivity.updateBackCallback();
        // Disable drawer while copying.
        mActivity.getDrawer().setDrawerLockMode(copyMode ? DrawerLayout.LOCK_MODE_LOCKED_CLOSED : DrawerLayout.LOCK_MODE_UNLOCKED);
    }



    @Override
    public boolean onKeyDown(int keyCode, KeyEvent e, TerminalSession currentSession) {
        if (handleVirtualKeys(keyCode, e, true)) return true;

        if (keyCode == KeyEvent.KEYCODE_ENTER && !currentSession.isRunning()) {
            mTermuxTerminalSessionActivityClient.removeFinishedSession(currentSession);
            return true;
        } else if (!mActivity.getProperties().areHardwareKeyboardShortcutsDisabled() &&
            e.isCtrlPressed() && e.isAltPressed()) {
            // Get the unmodified code point:
            int unicodeChar = e.getUnicodeChar(0);
            boolean repeat = e.getRepeatCount() > 0;

            if (keyCode == KeyEvent.KEYCODE_TAB && mActivity.getTerminalPanes().isPaired()) {
                if (!repeat) mActivity.getTerminalPanes().focusPairedPane();
            } else if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN || unicodeChar == 'n'/* next */) {
                if (!repeat) mTermuxTerminalSessionActivityClient.switchToSession(true);
            } else if (keyCode == KeyEvent.KEYCODE_DPAD_UP || unicodeChar == 'p' /* previous */) {
                if (!repeat) mTermuxTerminalSessionActivityClient.switchToSession(false);
            } else if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                if (!repeat) mActivity.getDrawer().openDrawer(mActivity.getTerminalSessionDrawerGravity());
            } else if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                if (!repeat) mActivity.getDrawer().closeDrawers();
            } else if (unicodeChar == 'k'/* keyboard */) {
                if (!repeat) onToggleSoftKeyboardRequest();
            } else if (unicodeChar == 'm'/* menu */) {
                if (!repeat) mActivity.getTerminalView().showContextMenu();
            } else if (unicodeChar == 'r'/* rename */) {
                if (!repeat) mTermuxTerminalSessionActivityClient.renameSession(currentSession);
            } else if (unicodeChar == 'c'/* create */) {
                if (!repeat) mTermuxTerminalSessionActivityClient.addNewSession(false, null);
            } else if (unicodeChar == 'u' /* urls */) {
                if (!repeat) showUrlSelection();
            } else if (unicodeChar == 'v') {
                if (!repeat) doPaste();
            } else if (unicodeChar == '+' || e.getUnicodeChar(KeyEvent.META_SHIFT_ON) == '+') {
                // We also check for the shifted char here since shift may be required to produce '+',
                // see https://github.com/termux/termux-api/issues/2
                if (!repeat) changeFontSize(true);
            } else if (unicodeChar == '-') {
                if (!repeat) changeFontSize(false);
            } else if (unicodeChar >= '1' && unicodeChar <= '9') {
                if (!repeat) {
                    int index = unicodeChar - '1';
                    mTermuxTerminalSessionActivityClient.switchToSession(index);
                }
            } else {
                return false;
            }
            return true;
        }

        return false;

    }



    @Override
    public boolean onKeyUp(int keyCode, KeyEvent e) {
        // If emulator is not set, like if bootstrap installation failed and user dismissed the error
        // dialog, then just exit the activity, otherwise they will be stuck in a broken state.
        if (keyCode == KeyEvent.KEYCODE_BACK && mActivity.getTerminalView().mEmulator == null) {
            mActivity.finishActivityIfNotFinishing();
            return true;
        }

        return handleVirtualKeys(keyCode, e, false);
    }

    /** Handle dedicated volume buttons as virtual keys if applicable. */
    private boolean handleVirtualKeys(int keyCode, KeyEvent event, boolean down) {
        InputDevice inputDevice = event.getDevice();
        if (mActivity.getProperties().areVirtualVolumeKeysDisabled()) {
            return false;
        } else if (inputDevice != null && inputDevice.getKeyboardType() == InputDevice.KEYBOARD_TYPE_ALPHABETIC) {
            // Do not steal dedicated buttons from a full external keyboard.
            return false;
        } else if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            mVirtualControlKeyDown = down;
            return true;
        } else if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            mVirtualFnKeyDown = down;
            return true;
        }
        return false;
    }



    @Override
    public boolean readControlKey() {
        return readExtraKeysSpecialButton(SpecialButton.CTRL) || mVirtualControlKeyDown;
    }

    @Override
    public boolean readAltKey() {
        return readExtraKeysSpecialButton(SpecialButton.ALT);
    }

    @Override
    public boolean readShiftKey() {
        return readExtraKeysSpecialButton(SpecialButton.SHIFT);
    }

    @Override
    public boolean readFnKey() {
        return readExtraKeysSpecialButton(SpecialButton.FN);
    }

    public boolean readExtraKeysSpecialButton(SpecialButton specialButton) {
        if (mActivity.getExtraKeysView() == null) return false;
        Boolean state = mActivity.getExtraKeysView().readSpecialButton(specialButton, true);
        if (state == null) {
            Logger.logError(LOG_TAG,"Failed to read an unregistered " + specialButton + " special button value from extra keys.");
            return false;
        }
        return state;
    }

    @Override
    public boolean onLongPress(MotionEvent event) {
        return false;
    }



    @Override
    public boolean onCodePoint(final int codePoint, boolean ctrlDown, TerminalSession session) {
        if (session != null && !session.isRunning() && isFinishedSessionEnter(codePoint, ctrlDown)) {
            mTermuxTerminalSessionActivityClient.removeFinishedSession(session);
            return true;
        }
        if (mVirtualFnKeyDown) {
            int resultingKeyCode = -1;
            int resultingCodePoint = -1;
            boolean altDown = false;
            int lowerCase = Character.toLowerCase(codePoint);
            switch (lowerCase) {
                // Arrow keys.
                case 'w':
                    resultingKeyCode = KeyEvent.KEYCODE_DPAD_UP;
                    break;
                case 'a':
                    resultingKeyCode = KeyEvent.KEYCODE_DPAD_LEFT;
                    break;
                case 's':
                    resultingKeyCode = KeyEvent.KEYCODE_DPAD_DOWN;
                    break;
                case 'd':
                    resultingKeyCode = KeyEvent.KEYCODE_DPAD_RIGHT;
                    break;

                // Page up and down.
                case 'p':
                    resultingKeyCode = KeyEvent.KEYCODE_PAGE_UP;
                    break;
                case 'n':
                    resultingKeyCode = KeyEvent.KEYCODE_PAGE_DOWN;
                    break;

                // Some special keys:
                case 't':
                    resultingKeyCode = KeyEvent.KEYCODE_TAB;
                    break;
                case 'i':
                    resultingKeyCode = KeyEvent.KEYCODE_INSERT;
                    break;
                case 'h':
                    resultingCodePoint = '~';
                    break;

                // Special characters to input.
                case 'u':
                    resultingCodePoint = '_';
                    break;
                case 'l':
                    resultingCodePoint = '|';
                    break;

                // Function keys.
                case '1':
                case '2':
                case '3':
                case '4':
                case '5':
                case '6':
                case '7':
                case '8':
                case '9':
                    resultingKeyCode = (codePoint - '1') + KeyEvent.KEYCODE_F1;
                    break;
                case '0':
                    resultingKeyCode = KeyEvent.KEYCODE_F10;
                    break;

                // Other special keys.
                case 'e':
                    resultingKeyCode = KeyEvent.KEYCODE_ESCAPE;
                    break;
                case '.':
                    resultingCodePoint = /*^.*/ 28;
                    break;

                case 'b': // alt+b, jumping backward in readline.
                case 'f': // alf+f, jumping forward in readline.
                case 'x': // alt+x, common in emacs.
                    resultingCodePoint = lowerCase;
                    altDown = true;
                    break;

                // Volume control.
                case 'v':
                    resultingCodePoint = -1;
                    AudioManager audio = (AudioManager) mActivity.getSystemService(Context.AUDIO_SERVICE);
                    audio.adjustSuggestedStreamVolume(AudioManager.ADJUST_SAME, AudioManager.USE_DEFAULT_STREAM_TYPE, AudioManager.FLAG_SHOW_UI);
                    break;

                // Writing mode:
                case 'q':
                case 'k':
                    mActivity.toggleTerminalToolbar();
                    mVirtualFnKeyDown=false; // force disable fn key down to restore keyboard input into terminal view, fixes termux/termux-app#1420
                    break;
            }

            if (resultingKeyCode != -1 || resultingCodePoint != -1) {
                TerminalEmulator emulator = session == null ? null : session.getEmulator();
                if (emulator != null) {
                    if (resultingKeyCode != -1) {
                        session.write(KeyHandler.getCode(resultingKeyCode, 0, emulator.isCursorKeysApplicationMode(),
                            emulator.isKeypadApplicationMode(), emulator.getKittyKeyboardFlags(), KeyHandler.KEY_EVENT_PRESS));
                    } else {
                        String code = null;
                        if (emulator.isKittyKeyboardEnabled()) {
                            code = KeyHandler.getKittyCodePoint(resultingCodePoint, altDown ? KeyHandler.KEYMOD_ALT : 0,
                                emulator.getKittyKeyboardFlags(), KeyHandler.KEY_EVENT_PRESS);
                        }
                        if (code != null) session.write(code);
                        else session.writeCodePoint(altDown, resultingCodePoint);
                    }
                }
            }
            return true;
        } else if (ctrlDown) {
            List<KeyboardShortcut> shortcuts = mSessionShortcuts;
            if (shortcuts != null && !shortcuts.isEmpty()) {
                int codePointLowerCase = Character.toLowerCase(codePoint);
                for (int i = shortcuts.size() - 1; i >= 0; i--) {
                    KeyboardShortcut shortcut = shortcuts.get(i);
                    if (codePointLowerCase == shortcut.codePoint) {
                        switch (shortcut.shortcutAction) {
                            case TermuxPropertyConstants.ACTION_SHORTCUT_CREATE_SESSION:
                                mTermuxTerminalSessionActivityClient.addNewSession(false, null);
                                return true;
                            case TermuxPropertyConstants.ACTION_SHORTCUT_NEXT_SESSION:
                                mTermuxTerminalSessionActivityClient.switchToSession(true);
                                return true;
                            case TermuxPropertyConstants.ACTION_SHORTCUT_PREVIOUS_SESSION:
                                mTermuxTerminalSessionActivityClient.switchToSession(false);
                                return true;
                            case TermuxPropertyConstants.ACTION_SHORTCUT_RENAME_SESSION:
                                mTermuxTerminalSessionActivityClient.renameSession(mActivity.getCurrentSession());
                                return true;
                        }
                    }
                }
            }
        }

        return false;
    }

    private static boolean isFinishedSessionEnter(int codePoint, boolean ctrlDown) {
        if (codePoint == '\r' || codePoint == '\n') return true;
        if (!ctrlDown) return false;
        int lower = Character.toLowerCase(codePoint);
        return lower == 'j' || lower == 'm';
    }

    /**
     * Set the terminal sessions shortcuts.
     */
    private void setSessionShortcuts() {
        mSessionShortcuts = new ArrayList<>();

        // The {@link TermuxPropertyConstants#MAP_SESSION_SHORTCUTS} stores the session shortcut key and action pair
        for (Map.Entry<String, Integer> entry : TermuxPropertyConstants.MAP_SESSION_SHORTCUTS.entrySet()) {
            // The mMap stores the code points for the session shortcuts while loading properties
            Integer codePoint = (Integer) mActivity.getProperties().getInternalPropertyValue(entry.getKey(), true);
            // If codePoint is null, then session shortcut did not exist in properties or was invalid
            // as parsed by {@link #getCodePointForSessionShortcuts(String,String)}
            // If codePoint is not null, then get the action for the MAP_SESSION_SHORTCUTS key and
            // add the code point to sessionShortcuts
            if (codePoint != null)
                mSessionShortcuts.add(new KeyboardShortcut(codePoint, entry.getValue()));
        }
    }





    public void changeFontSize(boolean increase) {
        TerminalView terminal = mActivity.getTerminalView();
        float currentSp = mActivity.getTerminalPanes().getFontSizeSp(terminal);
        if (currentSp <= 0f) currentSp = mActivity.getPreferences().getFontSizeSp(mActivity);
        mActivity.getPreferences().setFontSizeSp(mActivity, currentSp);
        mActivity.getPreferences().changeFontSize(mActivity, increase);
        mActivity.getTerminalPanes().setFontSizeSp(terminal, mActivity.getPreferences().getFontSizeSp(mActivity));
    }



    /**
     * Called when user requests the soft keyboard to be toggled via "KEYBOARD" toggle button in
     * drawer or extra keys, or with ctrl+alt+k hardware keyboard shortcut.
     */
    public void onToggleSoftKeyboardRequest() {
        mKeyboard.cancelPendingShow();
        // If soft keyboard toggle behaviour is enable/disabled
        if (mActivity.getProperties().shouldEnableDisableSoftKeyboardOnToggle()) {
            // If soft keyboard is visible
            if (!KeyboardUtils.areDisableSoftKeyboardFlagsSet(mActivity)) {
                Logger.logVerbose(LOG_TAG, "Disabling soft keyboard on toggle");
                mActivity.getPreferences().setSoftKeyboardEnabled(false);
                KeyboardUtils.disableSoftKeyboard(mActivity, mActivity.getTerminalInputView());
            } else {
                // Show with a delay, otherwise pressing keyboard toggle won't show the keyboard after
                // switching back from another app if keyboard was previously disabled by user.
                // Also request focus, since it wouldn't have been requested at startup by
                // setSoftKeyboardState if keyboard was disabled. #2112
                Logger.logVerbose(LOG_TAG, "Enabling soft keyboard on toggle");
                mActivity.getPreferences().setSoftKeyboardEnabled(true);
                KeyboardUtils.clearDisableSoftKeyboardFlags(mActivity);
                if (mKeyboard.consumeDelayNextShow()) {
                    mActivity.getTerminalView().postDelayed(mKeyboard.showRunnable(), 500);
                    mActivity.getTerminalInputView().requestFocus();
                } else
                    KeyboardUtils.showSoftKeyboard(mActivity, mActivity.getTerminalInputView());
            }
        }
        // If soft keyboard toggle behaviour is show/hide
        else {
            // If soft keyboard is disabled by user for Termux
            if (!mActivity.getPreferences().isSoftKeyboardEnabled()) {
                Logger.logVerbose(LOG_TAG, "Maintaining disabled soft keyboard on toggle");
                KeyboardUtils.disableSoftKeyboard(mActivity, mActivity.getTerminalInputView());
            } else {
                Logger.logVerbose(LOG_TAG, "Showing/Hiding soft keyboard on toggle");
                KeyboardUtils.clearDisableSoftKeyboardFlags(mActivity);
                KeyboardUtils.toggleSoftKeyboard(mActivity, mActivity.getTerminalInputView());
            }
        }
    }

    public void setSoftKeyboardState(boolean isStartup, boolean isReloadTermuxProperties) {
        boolean noShowKeyboard = false;

        // Requesting terminal view focus is necessary regardless of if soft keyboard is to be
        // disabled or hidden at startup, otherwise if hardware keyboard is attached and user
        // starts typing on hardware keyboard without tapping on the terminal first, then a colour
        // tint will be added to the terminal as highlight for the focussed view. Test with a light
        // theme. For android 8.+, the "defaultFocusHighlightEnabled" attribute is also set to false
        // in TerminalView layout to fix the issue.

        // If soft keyboard is disabled by user for Termux (check function docs for Termux behaviour info)
        if (KeyboardUtils.shouldSoftKeyboardBeDisabled(mActivity,
            mActivity.getPreferences().isSoftKeyboardEnabled(),
            mActivity.getPreferences().isSoftKeyboardEnabledOnlyIfNoHardware())) {
            Logger.logVerbose(LOG_TAG, "Maintaining disabled soft keyboard");
            KeyboardUtils.disableSoftKeyboard(mActivity, mActivity.getTerminalInputView());
            mActivity.getTerminalView().requestFocus();
            noShowKeyboard = true;
            // Delay is only required if onCreate() is called like when Termux app is exited with
            // double back press, not when Termux app is switched back from another app and keyboard
            // toggle is pressed to enable keyboard
            if (isStartup && mActivity.isOnResumeAfterOnCreate())
                mKeyboard.delayNextShow = true;
        } else {
            // Set flag to automatically push up TerminalView when keyboard is opened instead of showing over it
            KeyboardUtils.setSoftInputModeAdjustResize(mActivity);

            // Clear any previous flags to disable soft keyboard in case setting updated
            KeyboardUtils.clearDisableSoftKeyboardFlags(mActivity);

            // If soft keyboard is to be hidden on startup
            if (isStartup && mActivity.getProperties().shouldSoftKeyboardBeHiddenOnStartup()) {
                Logger.logVerbose(LOG_TAG, "Hiding soft keyboard on startup");
                // Required to keep keyboard hidden when Termux app is switched back from another app
                KeyboardUtils.setSoftKeyboardAlwaysHiddenFlags(mActivity);

                KeyboardUtils.hideSoftKeyboard(mActivity, mActivity.getTerminalInputView());
                TerminalView terminal = mActivity.getTerminalView();
                boolean hadFocus = terminal.hasFocus();
                boolean hadListener = terminal.getOnFocusChangeListener() != null;
                boolean focused = terminal.requestFocus();
                noShowKeyboard = true;
                // Required to keep keyboard hidden on app startup only when this focus request triggers a listener;
                // clear it if the terminal already had focus so tapping Compose still opens the keyboard.
                mKeyboard.ignoreNextShow = !hadFocus && (!focused || hadListener);
            } else if (isStartup && !mActivity.isOnResumeAfterOnCreate() &&
                !mActivity.getProperties().shouldShowSoftKeyboardOnNavigation()) {
                if (mKeyboard.hideOnReturn) setKeyboardHiddenOnWindowFocus();
                withoutAutomaticKeyboardShow(() -> mActivity.getTerminalInputView().requestFocus());
                noShowKeyboard = true;
            }
        }

        for (TerminalView terminal : mActivity.getTerminalViews()) {
            terminal.setOnFocusChangeListener((view, hasFocus) -> {
                if (hasFocus) mActivity.getTerminalPanes().activate((TerminalView) view);
                else clearVirtualKeys();
                boolean suppressShow = mKeyboard.suppressesAutomaticShow();
                view.post(() -> {
                    boolean paneFocused = false;
                    for (TerminalView pane : mActivity.getTerminalViews()) paneFocused |= pane.hasFocus();
                    boolean inputFocused = paneFocused || mActivity.isTerminalToolbarTextInputViewSelected();
                    if (paneFocused && mKeyboard.consumeIgnoreNextShow()) return;
                    if (inputFocused && (suppressShow || mKeyboard.hideOnReturn)) return;
                    if (paneFocused && !mActivity.getProperties().shouldShowSoftKeyboardOnNavigation()) return;
                    KeyboardUtils.setSoftKeyboardVisibility(mKeyboard.showRunnable(), mActivity, mActivity.getTerminalView(), inputFocused);
                });
            });
        }

        // Do not force show soft keyboard if termux-reload-settings command was run with hardware keyboard
        // or soft keyboard is to be hidden or is disabled
        if (!isReloadTermuxProperties && !noShowKeyboard) {
            // Request focus and schedule one show: a focus change may not occur when the view
            // already has focus, and a second delayed show could undo a deliberate hide.
            Logger.logVerbose(LOG_TAG, "Requesting TerminalView focus and showing soft keyboard");
            withoutAutomaticKeyboardShow(() -> mActivity.getTerminalInputView().requestFocus());
            mActivity.getTerminalView().postDelayed(mKeyboard.showRunnable(), 300);
        }
    }



    public void setTerminalCursorBlinkerState(boolean start) {
        for (TerminalView terminal : mActivity.getTerminalViews()) {
            terminal.setTerminalCursorBlinkerRate(mActivity.getProperties().getTerminalCursorBlinkRate());
            terminal.setTerminalCursorBlinkerState(start && terminal.isShown(), true);
        }
    }


    public void shareSessionTranscript() {
        TerminalSession session = mActivity.getCurrentSession();
        if (session == null) return;

        // Snapshot the mutable TerminalBuffer on the main thread that owns it before processing off-UI.
        final String transcriptText = ShellUtils.getTerminalSessionTranscriptText(session, false, true);
        if (transcriptText == null) return;

        final long generation = mBackgroundGeneration.get();

        runBackground(() -> {
            if (mBackgroundGeneration.get() != generation || Thread.currentThread().isInterrupted()) return;
            // See https://github.com/termux/termux-app/issues/1166.
            String textToShare = DataUtils.getTruncatedCommandOutput(
                transcriptText, DataUtils.TRANSACTION_SIZE_LIMIT_IN_BYTES, false, true, false).trim();
            if (mBackgroundGeneration.get() != generation || Thread.currentThread().isInterrupted()) return;
            mMainHandler.post(() -> {
                if (!canPresentForegroundUi(generation)) return;
                ShareUtils.shareText(mActivity, mActivity.getString(R.string.title_share_transcript),
                    textToShare, mActivity.getString(R.string.title_share_transcript_with));
            });
        });
    }

    public void shareSelectedText() {
        String selectedText = mActivity.getTerminalView().getStoredSelectedText();
        if (DataUtils.isNullOrEmpty(selectedText)) return;
        ShareUtils.shareText(mActivity, mActivity.getString(R.string.title_share_selected_text),
            selectedText, mActivity.getString(R.string.title_share_selected_text_with));
    }

    public void showUrlSelection() {
        final TerminalSession session = mActivity.getCurrentSession();
        if (session == null) return;

        // Snapshot the mutable TerminalBuffer on the main thread that owns it before scanning URLs off-UI.
        final String text = ShellUtils.getTerminalSessionTranscriptText(session, true, true);
        if (text == null) return;

        cancelPendingUrlSelection();
        final long generation = mBackgroundGeneration.get();
        final long requestId = mUrlSelectionRequestId.get();

        Future<?> future = runBackground(() -> {
            if (mBackgroundGeneration.get() != generation || mUrlSelectionRequestId.get() != requestId
                || Thread.currentThread().isInterrupted()) return;
            LinkedHashSet<CharSequence> urlSet = TermuxUrlUtils.extractUrls(text);
            if (mBackgroundGeneration.get() != generation || mUrlSelectionRequestId.get() != requestId
                || Thread.currentThread().isInterrupted()) return;
            if (urlSet.isEmpty()) {
                mMainHandler.post(() -> {
                    if (!canPresentForegroundUi(generation)
                        || mUrlSelectionRequestId.get() != requestId
                        || mActivity.getCurrentSession() != session) return;
                    showTrackedDialog(new AlertDialog.Builder(mActivity)
                        .setMessage(R.string.title_select_url_none_found)
                        .create());
                });
                return;
            }

            final CharSequence[] urls = urlSet.toArray(new CharSequence[0]);
            Collections.reverse(Arrays.asList(urls)); // Latest first.

            mMainHandler.post(() -> {
                if (!canPresentForegroundUi(generation)
                    || mUrlSelectionRequestId.get() != requestId
                    || mActivity.getCurrentSession() != session) return;

                // Click to copy url to clipboard:
                final AlertDialog dialog = new AlertDialog.Builder(mActivity).setItems(urls, (di, which) -> {
                    String url = (String) urls[which];
                    ShareUtils.copyTextToClipboard(mActivity, url, mActivity.getString(R.string.msg_select_url_copied_to_clipboard));
                }).setTitle(R.string.title_select_url_dialog).create();

                // Long press to open URL:
                dialog.setOnShowListener(di -> {
                    ListView lv = dialog.getListView(); // this is a ListView with your "buds" in it
                    lv.setOnItemLongClickListener((parent, view, position, id) -> {
                        dialog.dismiss();
                        String url = (String) urls[position];
                        ShareUtils.openUrl(mActivity, url);
                        return true;
                    });
                });

                showTrackedDialog(dialog);
            });
        });
        synchronized (mBackgroundLock) {
            if (mUrlSelectionRequestId.get() == requestId && future != null && !future.isDone()) {
                mPendingUrlSelectionTask = future;
            }
        }
    }

    public void reportIssueFromTranscript() {
        TerminalSession session = mActivity.getCurrentSession();
        if (session == null || mActivity.isFinishing() || mActivity.isDestroyed()) return;

        final String transcriptText = ShellUtils.getTerminalSessionTranscriptText(session, false, true);
        if (transcriptText == null) return;

        AlertDialog dialog = createReportConfirmationDialog(
            TermuxConstants.TERMUX_APP_NAME + " Report Issue",
            mActivity.getString(R.string.msg_add_termux_debug_info),
            mActivity.getString(com.termux.shared.R.string.action_yes), (d, which) -> reportIssueFromTranscript(transcriptText, true),
            mActivity.getString(com.termux.shared.R.string.action_no), (d, which) -> reportIssueFromTranscript(transcriptText, false));
        showTrackedDialog(dialog);
    }

    private AlertDialog createReportConfirmationDialog(String titleText, String messageText,
                                                       String positiveText, DialogInterface.OnClickListener onPositive,
                                                       String negativeText, DialogInterface.OnClickListener onNegative) {
        AlertDialog.Builder builder = new AlertDialog.Builder(mActivity, com.termux.shared.R.style.Theme_MessageDialog_DayNight);
        View view = LayoutInflater.from(builder.getContext()).inflate(com.termux.shared.R.layout.dialog_show_message, null);
        if (view != null) {
            builder.setView(view);
            TextView titleView = view.findViewById(com.termux.shared.R.id.dialog_title);
            if (titleView != null) titleView.setText(titleText);
            TextView messageView = view.findViewById(com.termux.shared.R.id.dialog_message);
            if (messageView != null) messageView.setText(messageText);
        }
        builder.setPositiveButton(positiveText, onPositive);
        builder.setNegativeButton(negativeText, onNegative);

        AlertDialog dialog = builder.create();
        dialog.setOnShowListener(d -> applyDialogButtonTextColors(dialog));
        return dialog;
    }

    private static void applyDialogButtonTextColors(AlertDialog dialog) {
        TypedArray ta = dialog.getContext().obtainStyledAttributes(new int[]{android.R.attr.textColorPrimary});
        ColorStateList textColors = ta.getColorStateList(0);
        int fallbackColor = ta.getColor(0, 0xFF000000);
        ta.recycle();

        for (int which : new int[]{AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE}) {
            Button button = dialog.getButton(which);
            if (button == null) continue;
            if (textColors != null) button.setTextColor(textColors);
            else button.setTextColor(fallbackColor);
        }
    }

    private void reportIssueFromTranscript(String transcriptText, boolean addTermuxDebugInfo) {
        Logger.showToast(mActivity, mActivity.getString(R.string.msg_generating_report), true);

        final Context appContext = mActivity.getApplicationContext();
        final String title = TermuxConstants.TERMUX_APP_NAME + " Report Issue";
        final String userActionName = UserAction.REPORT_ISSUE_FROM_TRANSCRIPT.getName();
        final String savePath = Environment.getExternalStorageDirectory() + "/" +
            FileUtils.sanitizeFileName(TermuxConstants.TERMUX_APP_NAME + "-" + userActionName + ".log", true, true);
        final long generation = mBackgroundGeneration.get();

        runBackground(() -> {
            ReportInfo reportInfo = buildTranscriptReportInfo(appContext, transcriptText, addTermuxDebugInfo,
                title, userActionName, savePath, mBackgroundGeneration, generation);
            if (reportInfo == null) return;
            mMainHandler.post(() -> {
                if (!canPresentForegroundUi(generation)) return;
                ReportActivity.startReportActivity(mActivity, reportInfo);
            });
        });
    }

    private static ReportInfo buildTranscriptReportInfo(Context appContext, String transcriptText,
                                                        boolean addTermuxDebugInfo, String title,
                                                        String userActionName, String savePath,
                                                        AtomicLong generationCounter, long generation) {
        if (generationCounter.get() != generation || Thread.currentThread().isInterrupted()) return null;

        StringBuilder reportString = new StringBuilder();
        reportString.append("## Transcript\n");
        reportString.append("\n").append(MarkdownUtils.getMarkdownCodeForString(transcriptText, true));
        reportString.append("\n##\n");

        if (addTermuxDebugInfo) {
            reportString.append("\n\n").append(TermuxUtils.getAppInfoMarkdownString(appContext, TermuxUtils.AppInfoMode.TERMUX_AND_PLUGIN_PACKAGES));
        } else {
            reportString.append("\n\n").append(TermuxUtils.getAppInfoMarkdownString(appContext, TermuxUtils.AppInfoMode.TERMUX_PACKAGE));
        }

        if (generationCounter.get() != generation || Thread.currentThread().isInterrupted()) return null;

        reportString.append("\n\n").append(AndroidUtils.getDeviceInfoMarkdownString(appContext, true));

        String termuxAptInfo = TermuxUtils.geAPTInfoMarkdownString(appContext);
        if (termuxAptInfo != null)
            reportString.append("\n\n").append(termuxAptInfo);

        if (addTermuxDebugInfo) {
            if (generationCounter.get() != generation || Thread.currentThread().isInterrupted()) return null;
            String termuxDebugInfo = TermuxUtils.getTermuxDebugMarkdownString(appContext);
            if (termuxDebugInfo != null)
                reportString.append("\n\n").append(termuxDebugInfo);
        }

        if (generationCounter.get() != generation || Thread.currentThread().isInterrupted()) return null;

        ReportInfo reportInfo = new ReportInfo(userActionName,
            TermuxConstants.TERMUX_APP.TERMUX_ACTIVITY_NAME, title);
        reportInfo.setReportString(reportString.toString());
        reportInfo.setReportSaveFileLabelAndPath(userActionName, savePath);
        return reportInfo;
    }

    public void doPaste() {
        mTermuxTerminalSessionActivityClient.onPasteTextFromClipboard(null);
    }

}
