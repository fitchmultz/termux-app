package com.termux.app;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.view.ContextMenu;
import android.view.ContextMenu.ContextMenuInfo;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.WindowManager;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.Toast;

import com.termux.R;
import com.termux.app.api.file.FileReceiverActivity;
import com.termux.app.terminal.TermuxActivityRootView;
import com.termux.app.terminal.TerminalPaneLayout;
import com.termux.app.terminal.EvidenceDock;
import com.termux.app.terminal.TermuxTerminalSessionActivityClient;
import com.termux.app.terminal.io.TermuxTerminalExtraKeys;
import com.termux.shared.activities.ReportActivity;
import com.termux.shared.activity.ActivityUtils;
import com.termux.shared.android.PermissionUtils;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_ACTIVITY;
import com.termux.shared.termux.crash.TermuxCrashUtils;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;
import com.termux.app.terminal.TermuxSessionsListViewController;
import com.termux.app.terminal.TermuxTerminalViewClient;
import com.termux.shared.termux.extrakeys.ExtraKeysView;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxUtils;
import com.termux.shared.termux.settings.properties.TerminalSessionDrawerPosition;
import com.termux.shared.termux.settings.properties.TermuxAppSharedProperties;
import com.termux.shared.termux.theme.TermuxThemeUtils;
import com.termux.shared.theme.NightMode;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;
import com.termux.view.TerminalView;
import com.termux.view.TerminalViewClient;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.view.GravityCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.drawerlayout.widget.DrawerLayout;
import androidx.viewpager.widget.ViewPager;

import java.util.ArrayList;
import java.util.UUID;


/**
 * A terminal emulator activity.
 * <p/>
 * See
 * <ul>
 * <li>http://www.mongrel-phones.com.au/default/how_to_make_a_local_service_and_bind_to_it_in_android</li>
 * <li>https://code.google.com/p/android/issues/detail?id=6426</li>
 * </ul>
 * about memory leaks.
 */
public final class TermuxActivity extends AppCompatActivity implements ServiceConnection {

    /**
     * The connection to the {@link TermuxService}. Requested in {@link #onCreate(Bundle)} with a call to
     * {@link #bindService(Intent, ServiceConnection, int)}, and obtained and stored in
     * {@link #onServiceConnected(ComponentName, IBinder)}.
     */
    TermuxService mTermuxService;

    /**
     * The {@link TerminalView} shown in  {@link TermuxActivity} that displays the terminal.
     */
    TerminalView mTerminalView;
    private TerminalPaneLayout mTerminalPanes;
    private EvidenceDock mEvidenceDock;
    private Bundle mSavedWorkbench;

    /**
     *  The {@link TerminalViewClient} interface implementation to allow for communication between
     *  {@link TerminalView} and {@link TermuxActivity}.
     */
    TermuxTerminalViewClient mTermuxTerminalViewClient;

    /**
     *  The {@link TerminalSessionClient} interface implementation to allow for communication between
     *  {@link TerminalSession} and {@link TermuxActivity}.
     */
    TermuxTerminalSessionActivityClient mTermuxTerminalSessionActivityClient;

    /**
     * Termux app shared preferences manager.
     */
    private TermuxAppSharedPreferences mPreferences;

    /**
     * Termux app SharedProperties loaded from termux.properties
     */
    private TermuxAppSharedProperties mProperties;

    /**
     * The terminal extra keys view.
     */
    ExtraKeysView mExtraKeysView;

    /**
     * The client for the {@link #mExtraKeysView}.
     */
    TermuxTerminalExtraKeys mTermuxTerminalExtraKeys;

    /**
     * The termux sessions list controller.
     */
    TermuxSessionsListViewController mTermuxSessionListViewController;

    /**
     * The {@link TermuxActivity} broadcast receiver for various things like terminal style configuration changes.
     */
    private final BroadcastReceiver mTermuxActivityBroadcastReceiver = new TermuxActivityBroadcastReceiver();

    /**
     * The last toast shown, used cancel current toast before showing new in {@link #showToast(String, boolean)}.
     */
    Toast mLastToast;

    /**
     * Activity lifecycle as the terminal clients see it. INVALID means setup failed and no further
     * activity code may run; CREATED covers everything between onStop() and onStart(); STARTED is
     * between onStart() and onStop(). Only one session is in the foreground of the terminal view at
     * a time, so a change from a background session must not be presented as foreground.
     */
    private enum Lifecycle { INVALID, CREATED, STARTED }
    private Lifecycle mLifecycle = Lifecycle.CREATED;

    private boolean isInvalid() { return mLifecycle == Lifecycle.INVALID; }

    /**
     * If onResume() was called after onCreate().
     */
    private boolean mIsOnResumeAfterOnCreate = false;

    /**
     * If activity was restarted like due to call to {@link #recreate()} after receiving
     * {@link TERMUX_ACTIVITY#ACTION_RELOAD_STYLE}, system dark night mode was changed or activity
     * was killed by android.
     */
    private boolean mIsActivityRecreated = false;
    private String mConsumedLaunchIntent;
    private final ArrayList<Intent> mPendingSessionShortcuts = new ArrayList<>();
    private boolean mServiceBound;
    private final TermuxActivityContextMenu mContextMenu = new TermuxActivityContextMenu(this);
    private ViewTreeObserver mAutofillObserver;
    private ViewTreeObserver.OnPreDrawListener mAutofillListener;
    /** This activity's bootstrap completion; the application owns the installation itself. */
    private Runnable mBootstrapCompletion;
    private Uri mSelectedBootstrap;
    private final ActivityResultLauncher<Intent> mBootstrapPicker =
        registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
            Intent data = result.getData();
            mSelectedBootstrap = result.getResultCode() == RESULT_OK && data != null ? data.getData() : null;
            if (mBootstrapCompletion != null) setupBootstrap();
        });

    void selectBootstrap() {
        mBootstrapPicker.launch(new Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE).setType("application/zip"));
    }

    private void setupBootstrap() {
        TermuxInstaller.setupBootstrapIfNeeded(this, mBootstrapCompletion, mSelectedBootstrap);
        mSelectedBootstrap = null;
    }


    private int mNavBarHeight;

    private final TermuxActivityChrome mChrome = new TermuxActivityChrome(this);

    private static final String ARG_CONSUMED_LAUNCH_INTENT = "consumed_launch_intent";
    private static final String ARG_PENDING_SESSION_SHORTCUTS = "pending_session_shortcuts";
    static final String EXTRA_INSPECT_SESSION = "com.termux.INSPECT_SESSION";

    private static final String LOG_TAG = "TermuxActivity";

    @Override
    public void onCreate(Bundle savedInstanceState) {
        Logger.logDebug(LOG_TAG, "onCreate");
        mIsOnResumeAfterOnCreate = true;

        mIsActivityRecreated = savedInstanceState != null;
        if (savedInstanceState != null) {
            mConsumedLaunchIntent = savedInstanceState.getString(ARG_CONSUMED_LAUNCH_INTENT);
            var pending = savedInstanceState.getParcelableArrayList(ARG_PENDING_SESSION_SHORTCUTS, Intent.class);
            if (pending != null) mPendingSessionShortcuts.addAll(pending);
        }

        // Delete ReportInfo serialized object files from cache older than 14 days
        ReportActivity.deleteReportInfoFilesOlderThanXDays(this, 14, false);

        mProperties = ((TermuxApplication) getApplication()).takeStartupProperties();
        if (mProperties == null) {
            mProperties = TermuxAppSharedProperties.getProperties();
            reloadProperties();
        }

        mChrome.setActivityTheme();

        super.onCreate(savedInstanceState);

        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        setContentView(R.layout.activity_termux);
        mChrome.configureSystemBars();

        // Load termux shared preferences
        // This will also fail if TermuxConstants.TERMUX_PACKAGE_NAME does not equal applicationId
        mPreferences = TermuxAppSharedPreferences.build(this, true);
        if (mPreferences == null) {
            // An AlertDialog should have shown to kill the app, so we don't continue running activity code
            mLifecycle = Lifecycle.INVALID;
            return;
        }

        mChrome.setMargins();

        TermuxActivityRootView root = findViewById(R.id.activity_termux_root_view);
        root.setActivity(this);
        ViewCompat.setOnApplyWindowInsetsListener(root, new TermuxActivityRootView.WindowInsetsListener());
        ViewCompat.requestApplyInsets(root);

        mSavedWorkbench = savedInstanceState == null ? null : savedInstanceState.getBundle("workbench");
        setTermuxTerminalViewAndClients();

        mChrome.setTerminalToolbarView(savedInstanceState);
        getOnBackPressedDispatcher().addCallback(this, mBackCallback);
        getDrawer().addDrawerListener(new DrawerLayout.SimpleDrawerListener() {
            @Override public void onDrawerOpened(@NonNull View drawer) { updateBackCallback(); }
            @Override public void onDrawerClosed(@NonNull View drawer) { updateBackCallback(); }
        });
        updateBackCallback();

        mEvidenceDock = new EvidenceDock(this);
        if (mSavedWorkbench != null) mEvidenceDock.restoreState(mSavedWorkbench);
        findViewById(R.id.evidence_dock_toggle).setOnClickListener(v -> {
            getDrawer().closeDrawers();
            toggleTerminalToolbarTextInput();
        });
        findViewById(R.id.terminal_pane_options).setOnClickListener(v -> {
            getDrawer().closeDrawers();
            mTerminalPanes.showOptions(getTerminalToolbarContainer().isShown() ? getTerminalToolbarContainer() : mTerminalPanes,
                this::splitWithNewSession);
        });

        findViewById(R.id.customize_controls).setOnClickListener(v -> {
            getDrawer().closeDrawers();
            startActivity(new Intent(this, com.termux.app.activities.ExtraKeysActivity.class));
        });
        mChrome.bindDrawerButtons();

        for (TerminalView terminal : getTerminalViews()) registerForContextMenu(terminal);

        FileReceiverActivity.updateFileReceiverActivityComponentsState(this);

        Intent serviceIntent = new Intent(this, TermuxService.class).putExtra(TermuxService.EXTRA_ACTIVITY_START, true);
        boolean started = false;
        try {
            // Start the {@link TermuxService} and make it run regardless of who is bound to it
            started = startService(serviceIntent) != null;
            if (!started) throw new IllegalStateException("startService() failed");

            // Attempt to bind to the service, this will call the {@link #onServiceConnected(ComponentName, IBinder)}
            // callback if it succeeds.
            mServiceBound = bindService(serviceIntent, this, 0);
            if (!mServiceBound)
                throw new RuntimeException("bindService() failed");
        } catch (Exception e) {
            Logger.logStackTraceWithMessage(LOG_TAG,"TermuxActivity failed to start TermuxService", e);
            Logger.showToast(this,
                getString(e.getMessage() != null && e.getMessage().contains("app is in background") ?
                    R.string.error_termux_service_start_failed_bg : R.string.error_termux_service_start_failed_general),
                true);
            mLifecycle = Lifecycle.INVALID;
            try {
                if (mServiceBound) unbindService(this);
            } catch (RuntimeException cleanupError) {
                Logger.logStackTraceWithMessage(LOG_TAG, "Could not unbind TermuxService after startup failed", cleanupError);
            } finally {
                mServiceBound = false;
                if (started) reconcileIdleService();
                finish();
            }
            return;
        }

        // Send the {@link TermuxConstants#BROADCAST_TERMUX_OPENED} broadcast to notify apps that Termux
        // app has been opened.
        TermuxUtils.sendTermuxOpenedBroadcast(this);
    }

    private void reconcileIdleService() {
        try {
            startService(new Intent(this, TermuxService.class).setAction(TermuxService.ACTION_RECONCILE_IDLE));
        } catch (RuntimeException e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Could not reconcile an abandoned TermuxService start", e);
        }
    }

    @Override
    public void onStart() {
        super.onStart();

        Logger.logDebug(LOG_TAG, "onStart");

        if (isInvalid()) return;

        mLifecycle = Lifecycle.STARTED;
        if (mEvidenceDock != null) mEvidenceDock.onStart();
        if (mBootstrapCompletion != null)
            setupBootstrap();

        if (mTermuxTerminalSessionActivityClient != null)
            mTermuxTerminalSessionActivityClient.onStart();
        if (mTermuxService != null) mTermuxService.sessionInspected(getCurrentSession());

        if (mTermuxTerminalViewClient != null)
            mTermuxTerminalViewClient.onStart();

        registerTermuxActivityBroadcastReceiver();
    }

    @Override
    public void onResume() {
        super.onResume();

        Logger.logVerbose(LOG_TAG, "onResume");

        if (isInvalid()) return;

        if (mTermuxTerminalSessionActivityClient != null)
            mTermuxTerminalSessionActivityClient.onResume();

        if (mTermuxTerminalViewClient != null)
            mTermuxTerminalViewClient.onResume();

        if (mTermuxTerminalExtraKeys != null && !mTermuxTerminalExtraKeys.isLayoutCurrent()) mChrome.reloadExtraKeys();

        // Check if a crash happened on last run of the app or if a plugin crashed and show a
        // notification with the crash details if it did
        TermuxCrashUtils.notifyAppCrashFromCrashLogFile(this, LOG_TAG);

        mIsOnResumeAfterOnCreate = false;
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (mTermuxTerminalViewClient != null)
            mTermuxTerminalViewClient.onWindowFocusChanged(hasFocus);
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (!isInvalid() && mTermuxTerminalViewClient != null)
            mTermuxTerminalViewClient.onPause();
    }

    @Override
    protected void onStop() {
        super.onStop();

        Logger.logDebug(LOG_TAG, "onStop");

        if (isInvalid()) return;

        // Clipboard delivery checks isVisible(), so flush pending Copy before switching to CREATED.
        if (mTermuxTerminalViewClient != null) mTermuxTerminalViewClient.onStop();
        mLifecycle = Lifecycle.CREATED;
        TermuxInstaller.detachBootstrapObserver(this);
        if (mTermuxService != null) mTermuxService.saveWorkbench(mTermuxTerminalSessionActivityClient, saveWorkbench());
        if (mEvidenceDock != null) mEvidenceDock.onStop();

        if (mTermuxTerminalSessionActivityClient != null)
            mTermuxTerminalSessionActivityClient.onStop();

        unregisterTermuxActivityBroadcastReceiver();
        getDrawer().closeDrawers();
    }

    @Override
    public void onDestroy() {
        clearAutofillListener();
        super.onDestroy();

        Logger.logDebug(LOG_TAG, "onDestroy");
        setEscapeBackOverlayRegistered(false);
        if (mTermuxTerminalViewClient != null) mTermuxTerminalViewClient.onDestroy();

        if (mBootstrapCompletion != null) TermuxInstaller.detachBootstrapObserver(this);
        if (mEvidenceDock != null) mEvidenceDock.dispose();

        boolean bindingPending = mServiceBound && mTermuxService == null;
        if (mTermuxService != null) {
            // Do not leave service and session clients with references to activity.
            // Pass our own client so we don't clobber a newer activity's client if we are being
            // destroyed while a new instance has already bound.
            mTermuxService.unsetTermuxTerminalSessionClient(mTermuxTerminalSessionActivityClient);
            mTermuxService = null;
        }

        if (mServiceBound) {
            mServiceBound = false;
            try {
                unbindService(this);
            } finally {
                // A bind canceled before onBind() may never get a matching onUnbind().
                if (bindingPending) reconcileIdleService();
            }
        }
    }

    @Override
    public void onSaveInstanceState(@NonNull Bundle savedInstanceState) {
        Logger.logVerbose(LOG_TAG, "onSaveInstanceState");

        super.onSaveInstanceState(savedInstanceState);
        if (isInvalid()) return;
        mChrome.saveTerminalToolbarTextInput(savedInstanceState);
        savedInstanceState.putBundle("workbench", saveWorkbench());
        if (mEvidenceDock != null) ((TermuxApplication) getApplication()).getEvidenceStore().flush();
        savedInstanceState.putString(ARG_CONSUMED_LAUNCH_INTENT, mConsumedLaunchIntent);
        if (!mPendingSessionShortcuts.isEmpty())
            savedInstanceState.putParcelableArrayList(ARG_PENDING_SESSION_SHORTCUTS, new ArrayList<>(mPendingSessionShortcuts));
    }





    /**
     * Part of the {@link ServiceConnection} interface. The service is bound with
     * {@link #bindService(Intent, ServiceConnection, int)} in {@link #onCreate(Bundle)} which will cause a call to this
     * callback method.
     */
    @Override
    public void onServiceConnected(ComponentName componentName, IBinder service) {
        Logger.logDebug(LOG_TAG, "onServiceConnected");

        mTermuxService = ((TermuxService.LocalBinder) service).service;

        setTermuxSessionsListView();
        final Intent launchIntent = getIntent();
        setIntent(null);
        final String fingerprint = launchFingerprint(launchIntent);
        final Intent intent = fingerprint != null && fingerprint.equals(mConsumedLaunchIntent) ? null : launchIntent;
        TerminalSession requested = mTermuxService.takeRequestedSession();
        TerminalSession inspection = inspectionTarget(intent);
        if (inspection != null) requested = inspection;
        Bundle workspace = mSavedWorkbench != null ? mSavedWorkbench : mTermuxService.mWorkbenchState;
        if (workspace != null) {
            mTerminalPanes.restoreState(workspace.getBundle("panes"), mTermuxService::getTerminalSessionForHandle, requested);
            if (mSavedWorkbench == null) mEvidenceDock.restoreState(workspace);
        }
        mSavedWorkbench = null;

        if (mTermuxService.isTermuxSessionsEmpty()) {
            if (isVisible()) {
                mBootstrapCompletion = () -> {
                    mBootstrapCompletion = null;
                    if (mTermuxService == null) return; // Activity might have been destroyed.
                    try {
                        if (!handleSessionShortcut(intent)) {
                            if (mPendingSessionShortcuts.isEmpty())
                                mTermuxTerminalSessionActivityClient.addNewSession(intent != null &&
                                    intent.getBooleanExtra(TERMUX_ACTIVITY.EXTRA_FAILSAFE_SESSION, false), null);
                        }
                        drainSessionShortcuts();
                        handleEvidenceIntent(intent);
                        if (intent != null) mConsumedLaunchIntent = fingerprint;
                    } catch (WindowManager.BadTokenException e) {
                        // Activity finished - ignore.
                    }
                };
                setupBootstrap();
            } else {
                // The service connected while not in foreground - just bail out.
                finishActivityIfNotFinishing();
            }
        } else {
            if (!handleSessionShortcut(intent) && getCurrentSession() == null) {
                mTermuxTerminalSessionActivityClient.setCurrentSession(requested != null ? requested
                    : mTermuxTerminalSessionActivityClient.getCurrentStoredSessionOrLast());
            }
            drainSessionShortcuts();
            handleEvidenceIntent(intent);
            if (intent != null) mConsumedLaunchIntent = fingerprint;
        }
        mEvidenceDock.setSession(getCurrentSession());

        // Update the {@link TerminalSession} and {@link TerminalEmulator} clients.
        mTermuxService.setTermuxTerminalSessionClient(mTermuxTerminalSessionActivityClient);
        if (isVisible()) mTermuxService.sessionInspected(getCurrentSession());
        mTermuxTerminalSessionActivityClient.onServiceConnected();
    }

    @Override
    public void onServiceDisconnected(ComponentName name) {
        Logger.logDebug(LOG_TAG, "onServiceDisconnected");

        // Respect being stopped from the {@link TermuxService} notification action.
        finishActivityIfNotFinishing();
    }






    private void reloadProperties() {
        mProperties.loadTermuxPropertiesFromDisk();

        if (mTermuxTerminalViewClient != null)
            mTermuxTerminalViewClient.onReloadProperties();
    }



    private void setTermuxTerminalViewAndClients() {
        // Set termux terminal view and session clients
        mTermuxTerminalSessionActivityClient = new TermuxTerminalSessionActivityClient(this);
        mTermuxTerminalViewClient = new TermuxTerminalViewClient(this, mTermuxTerminalSessionActivityClient);

        // Set termux terminal view
        mTerminalPanes = findViewById(R.id.terminal_panes);
        View headerSessions = findViewById(R.id.terminal_header_sessions_button);
        if (headerSessions != null) {
            headerSessions.setOnClickListener(v -> {
                DrawerLayout drawer = getDrawer();
                if (drawer == null) return;
                int gravity = getTerminalSessionDrawerGravity();
                if (drawer.isDrawerOpen(gravity)) drawer.closeDrawer(gravity);
                else drawer.openDrawer(gravity);
            });
        }
        View headerRestoreSplit = findViewById(R.id.terminal_restore_split_button);
        if (headerRestoreSplit != null) {
            headerRestoreSplit.setOnClickListener(v -> mTerminalPanes.toggleMaximize());
        }
        mTerminalPanes.setSinglePaneChrome(
            findViewById(R.id.terminal_single_pane_header),
            findViewById(R.id.terminal_session_title),
            headerRestoreSplit);
        mTerminalView = mTerminalPanes.getActiveTerminal();
        for (TerminalView terminal : getTerminalViews()) terminal.setTerminalViewClient(mTermuxTerminalViewClient);
        mTerminalPanes.setOnActiveChanged(this::onTerminalPaneChanged);
        mTerminalPanes.setOnPaneVisibilityChanged(() -> {
            if (mTermuxTerminalViewClient != null) mTermuxTerminalViewClient.setTerminalCursorBlinkerState(isVisible());
        });

        if (mTermuxTerminalViewClient != null)
            mTermuxTerminalViewClient.onCreate();

        if (mTermuxTerminalSessionActivityClient != null)
            mTermuxTerminalSessionActivityClient.onCreate();
    }

    private void setTermuxSessionsListView() {
        View terminalSessionsDrawer = findViewById(R.id.terminal_sessions_drawer);
        DrawerLayout.LayoutParams drawerLayoutParams = (DrawerLayout.LayoutParams) terminalSessionsDrawer.getLayoutParams();
        drawerLayoutParams.gravity = getTerminalSessionDrawerGravity();
        terminalSessionsDrawer.setLayoutParams(drawerLayoutParams);

        ListView termuxSessionsListView = findViewById(R.id.terminal_sessions_list);
        mTermuxSessionListViewController = new TermuxSessionsListViewController(this, mTermuxService.getTermuxSessions());
        termuxSessionsListView.setAdapter(mTermuxSessionListViewController);
        termuxSessionsListView.setOnItemClickListener(mTermuxSessionListViewController);
        termuxSessionsListView.setOnItemLongClickListener(mTermuxSessionListViewController);
    }



    private enum BackAction { DRAWER, DOCK, SELECTION, AUTOFILL, ESCAPE, SYSTEM }

    private BackAction backAction() {
        if (getDrawer().isDrawerOpen(findViewById(R.id.terminal_sessions_drawer))) return BackAction.DRAWER;
        if (isEvidenceDockVisible()) return BackAction.DOCK;
        if (mTerminalView.isSelectingText()) return BackAction.SELECTION;
        if (mTerminalView.getAutofillType() != View.AUTOFILL_TYPE_NONE) return BackAction.AUTOFILL;
        if (mTerminalView.getCurrentSession() != null && mProperties.isBackKeyTheEscapeKey()) return BackAction.ESCAPE;
        return BackAction.SYSTEM;
    }

    private boolean mEscapeBackOverlayRegistered;
    private final OnBackInvokedCallback mEscapeBackOverlayCallback = () -> {
        if (backAction() == BackAction.ESCAPE) {
            mTerminalView.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE));
            mTerminalView.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ESCAPE));
        }
        updateBackCallback();
    };

    private void setEscapeBackOverlayRegistered(boolean register) {
        if (mEscapeBackOverlayRegistered == register) return;
        OnBackInvokedDispatcher dispatcher = getOnBackInvokedDispatcher();
        if (register) {
            dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_OVERLAY, mEscapeBackOverlayCallback);
        } else {
            dispatcher.unregisterOnBackInvokedCallback(mEscapeBackOverlayCallback);
        }
        mEscapeBackOverlayRegistered = register;
    }

    public void updateBackCallback() {
        if (mProperties != null && mTerminalView != null) {
            BackAction action = backAction();
            mBackCallback.setEnabled(action != BackAction.SYSTEM);
            // PRIORITY_OVERLAY beats the IME's default-priority back callback when back-key=escape.
            setEscapeBackOverlayRegistered(action == BackAction.ESCAPE);
        }
    }

    private void onAutofillRequested(TerminalView terminal) {
        clearAutofillListener();
        updateBackCallback();
        if (terminal.getAutofillType() == View.AUTOFILL_TYPE_NONE) return;

        // A successful fill resets the view without another menu or Back event. Stop observing
        // as soon as this request ends so the next gesture has native Back-to-home animation.
        mAutofillObserver = terminal.getViewTreeObserver();
        mAutofillListener = () -> {
            if (terminal.getAutofillType() == View.AUTOFILL_TYPE_NONE) {
                clearAutofillListener();
                updateBackCallback();
            }
            return true;
        };
        mAutofillObserver.addOnPreDrawListener(mAutofillListener);
    }

    private void clearAutofillListener() {
        if (mAutofillObserver != null && mAutofillObserver.isAlive())
            mAutofillObserver.removeOnPreDrawListener(mAutofillListener);
        mAutofillObserver = null;
        mAutofillListener = null;
    }

    private final OnBackPressedCallback mBackCallback = new OnBackPressedCallback(false) {
        @Override public void handleOnBackPressed() {
            switch (backAction()) {
                case DRAWER -> getDrawer().closeDrawers();
                case DOCK -> toggleTerminalToolbarTextInput();
                case SELECTION -> mTerminalView.stopTextSelectionMode();
                case AUTOFILL -> mTerminalView.cancelRequestAutoFill();
                case ESCAPE -> {
                    mTerminalView.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE));
                    mTerminalView.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ESCAPE));
                }
                case SYSTEM -> {
                    setEnabled(false);
                    getOnBackPressedDispatcher().onBackPressed();
                }
            }
            updateBackCallback();
        }
    };

    public void finishActivityIfNotFinishing() {
        // prevent duplicate calls to finish() if called from multiple places
        if (!TermuxActivity.this.isFinishing()) {
            finish();
        }
    }

    /** Show a toast and dismiss the last one if still visible. */
    public void showToast(String text, boolean longDuration) {
        if (text == null || text.isEmpty()) return;
        if (mLastToast != null) mLastToast.cancel();
        mLastToast = Toast.makeText(TermuxActivity.this, text, longDuration ? Toast.LENGTH_LONG : Toast.LENGTH_SHORT);
        mLastToast.setGravity(Gravity.TOP, 0, 0);
        mLastToast.show();
    }



    @Override
    public void onCreateContextMenu(ContextMenu menu, View v, ContextMenuInfo menuInfo) {
        mContextMenu.populate(menu, v, mTerminalPanes);
    }

    /** Hook system menu to show context menu instead. */
    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        mTerminalView.showContextMenu();
        return false;
    }

    @Override
    public boolean onContextItemSelected(MenuItem item) {
        return mContextMenu.select(item, mTerminalPanes, mEvidenceDock, this::onAutofillRequested,
            this::toggleKeepScreenOn) || super.onContextItemSelected(item);
    }

    @Override
    public void onContextMenuClosed(Menu menu) {
        super.onContextMenuClosed(menu);
        mContextMenu.close(menu);
    }

    private void toggleKeepScreenOn() {
        boolean keepScreenOn = !mPreferences.shouldKeepScreenOn();
        for (TerminalView terminal : getTerminalViews()) terminal.setKeepScreenOn(keepScreenOn);
        mPreferences.setKeepScreenOn(keepScreenOn);
    }



    private final ActivityResultLauncher<Intent> mStorageSettings =
        registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> requestStoragePermission(true));

    /** Settings does not return the grant in its result; recheck all-files access on return. */
    private void requestStoragePermission(boolean returning) {
        boolean granted = PermissionUtils.checkAndRequestStoragePermission(this, returning ? null : mStorageSettings);
        if (returning) {
            Logger.logInfoAndShowToast(this, LOG_TAG, getString(granted
                ? com.termux.shared.R.string.msg_storage_permission_granted_on_request
                : com.termux.shared.R.string.msg_storage_permission_not_granted_on_request));
        }
        if (granted) TermuxInstaller.setupStorageSymlinks(this);
    }


    @Override
    public void onConfigurationChanged(@NonNull Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (isInvalid()) return;
        if (mProperties != null) mChrome.setMargins();
        if (mExtraKeysView != null) {
            mExtraKeysView.refreshForConfiguration();
        }
        mChrome.setTerminalToolbarHeight();
        if (mTerminalPanes != null) {
            mTerminalPanes.refreshForConfiguration();
        }
    }

    public int getNavBarHeight() {
        return mNavBarHeight;
    }

    public void setNavBarHeight(int navBarHeight) {
        mNavBarHeight = navBarHeight;
    }

    public ExtraKeysView getExtraKeysView() {
        return mExtraKeysView;
    }

    public TermuxTerminalExtraKeys getTermuxTerminalExtraKeys() {
        return mTermuxTerminalExtraKeys;
    }

    public void setExtraKeysView(ExtraKeysView extraKeysView) {
        mExtraKeysView = extraKeysView;
    }

    public DrawerLayout getDrawer() {
        return (DrawerLayout) findViewById(R.id.drawer_layout);
    }

    public int getTerminalSessionDrawerGravity() {
        return mProperties.getTerminalSessionDrawerPosition() == TerminalSessionDrawerPosition.END
            ? GravityCompat.END : GravityCompat.START;
    }


    public View getTerminalToolbarContainer() {
        return mChrome.getTerminalToolbarContainer();
    }

    public ViewPager getTerminalToolbarViewPager() {
        return mChrome.getTerminalToolbarViewPager();
    }

    public float getTerminalToolbarDefaultHeight() {
        return mChrome.getTerminalToolbarDefaultHeight();
    }

    public void toggleTerminalToolbar() {
        mChrome.toggleTerminalToolbar(mEvidenceDock);
    }

    public void toggleTerminalToolbarTextInput() {
        mChrome.toggleTerminalToolbarTextInput(mEvidenceDock);
    }

    public boolean isEvidenceDockVisible() {
        return mChrome.isEvidenceDockVisible();
    }

    public boolean isTerminalViewSelected() {
        return mChrome.isTerminalViewSelected();
    }

    public boolean isTerminalToolbarTextInputViewSelected() {
        return mChrome.isTerminalToolbarTextInputViewSelected();
    }

    public EditText getFocusedComposeEditor() {
        return mEvidenceDock == null ? null : mEvidenceDock.focusedEditor();
    }

    public void termuxSessionListNotifyUpdated() {
        if (mTermuxSessionListViewController != null) mTermuxSessionListViewController.notifyDataSetChanged();
        if (mTerminalPanes != null) mTerminalPanes.refreshTitles();
        if (mEvidenceDock != null) mEvidenceDock.refreshTarget();
    }

    public boolean isVisible() {
        return mLifecycle == Lifecycle.STARTED;
    }

    /** Package-private for tests. */
    void markStartedForTest() {
        mLifecycle = Lifecycle.STARTED;
    }

    /** Package-private for tests. */
    void markCreatedForTest() {
        mLifecycle = Lifecycle.CREATED;
    }

    public boolean isOnResumeAfterOnCreate() {
        return mIsOnResumeAfterOnCreate;
    }

    public boolean isActivityRecreated() {
        return mIsActivityRecreated;
    }



    public TermuxService getTermuxService() {
        return mTermuxService;
    }

    public TerminalView getTerminalView() {
        return mTerminalPanes == null ? mTerminalView : mTerminalPanes.getActiveTerminal();
    }

    public TerminalView[] getTerminalViews() { return mTerminalPanes.getTerminals(); }

    public View getTerminalInputView() {
        EditText input = mChrome.getTerminalToolbarTextInputView();
        return input != null && input.hasFocus() ? input : getTerminalView();
    }

    public boolean isSessionVisible(TerminalSession session) {
        for (TerminalView view : getTerminalViews()) {
            if (view.isShown() && view.getCurrentSession() == session) return true;
        }
        return false;
    }
    public TerminalPaneLayout getTerminalPanes() { return mTerminalPanes; }

    public void showEvidenceDock() {
        getTerminalToolbarContainer().setVisibility(View.VISIBLE);
        findViewById(R.id.terminal_toolbar_stacked_text_input_row).setVisibility(View.VISIBLE);
        updateBackCallback();
    }

    private void onTerminalPaneChanged(TerminalView terminal) {
        if (mTermuxTerminalViewClient != null) mTermuxTerminalViewClient.cancelPendingMore();
        mTerminalView = terminal;
        updateBackCallback();
        if (mTermuxTerminalExtraKeys != null) mTermuxTerminalExtraKeys.setTerminalView(terminal);
        if (mEvidenceDock != null) mEvidenceDock.setSession(terminal.getCurrentSession());
        if (mTermuxService != null && isVisible()) mTermuxService.sessionInspected(terminal.getCurrentSession());
        if (mTermuxTerminalSessionActivityClient != null) {
            mTermuxTerminalSessionActivityClient.setCurrentStoredSession();
            mTermuxTerminalSessionActivityClient.updateBackgroundColor();
            mTermuxTerminalSessionActivityClient.checkAndScrollToSession(terminal.getCurrentSession());
        }
        if (mTermuxTerminalViewClient != null) mTermuxTerminalViewClient.setTerminalCursorBlinkerState(isVisible());
    }

    public void openSessionBeside(TerminalSession session) {
        mTerminalPanes.openBeside(session);
        getDrawer().closeDrawers();
    }

    private Bundle saveWorkbench() {
        Bundle state = new Bundle();
        if (mTerminalPanes != null) state.putBundle("panes", mTerminalPanes.saveState());
        if (mEvidenceDock != null) mEvidenceDock.saveState(state);
        return state;
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent.hasExtra(EXTRA_INSPECT_SESSION)) {
            if (mTermuxService == null) setIntent(intent);
            else {
                TerminalSession session = inspectionTarget(intent);
                if (session != null) {
                    mTermuxTerminalSessionActivityClient.setCurrentSession(session);
                    mTermuxService.sessionInspected(session);
                    getDrawer().closeDrawers();
                }
            }
            return;
        }
        if (handleSessionShortcut(intent)) return;
        if (mEvidenceDock != null) mEvidenceDock.handleNewSharedIntent(intent);
        else setIntent(intent);
    }

    private TerminalSession inspectionTarget(Intent intent) {
        if (intent == null || !intent.hasExtra(EXTRA_INSPECT_SESSION)) return null;
        TerminalSession session = mTermuxService.getTerminalSessionForHandle(intent.getStringExtra(EXTRA_INSPECT_SESSION));
        intent.removeExtra(EXTRA_INSPECT_SESSION);
        return session != null && !session.isRunning() ? session : null;
    }

    private boolean handleSessionShortcut(Intent intent) {
        if (intent == null || !Intent.ACTION_RUN.equals(intent.getAction())) return false;
        boolean failsafe = intent.getBooleanExtra(TERMUX_ACTIVITY.EXTRA_FAILSAFE_SESSION, false);
        if (mTermuxService == null || mBootstrapCompletion != null) {
            mPendingSessionShortcuts.add(new Intent(Intent.ACTION_RUN)
                .putExtra(TERMUX_ACTIVITY.EXTRA_FAILSAFE_SESSION, failsafe));
        } else {
            mTermuxTerminalSessionActivityClient.addNewSession(failsafe, null);
        }
        return true;
    }

    private void drainSessionShortcuts() {
        if (mBootstrapCompletion != null) return;
        for (Intent shortcut : mPendingSessionShortcuts) handleSessionShortcut(shortcut);
        mPendingSessionShortcuts.clear();
    }

    private static String launchFingerprint(Intent intent) {
        if (intent == null) return null;
        String action = intent.getAction();
        boolean shared = Intent.ACTION_SEND.equals(action) || Intent.ACTION_SEND_MULTIPLE.equals(action);
        if (!shared && !Intent.ACTION_RUN.equals(action) && !intent.hasExtra(EXTRA_INSPECT_SESSION)) return null;
        // Save only a fingerprint, not the share contents or URI grants. A live onNewIntent()
        // is a new delivery even when it contains the same payload or the same static shortcut.
        Parcel contents = Parcel.obtain();
        try {
            contents.writeString(action);
            contents.writeString(intent.getIdentifier());
            contents.writeString(intent.getDataString());
            contents.writeString(intent.getType());
            contents.writeString(intent.getStringExtra(EXTRA_INSPECT_SESSION));
            contents.writeBoolean(intent.getBooleanExtra(TERMUX_ACTIVITY.EXTRA_FAILSAFE_SESSION, false));
            if (shared) {
                CharSequence text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
                contents.writeString(text == null ? null : text.toString());
                contents.writeTypedList(EvidenceDock.uris(intent));
            }
            return UUID.nameUUIDFromBytes(contents.marshall()).toString();
        } catch (RuntimeException e) {
            // Malformed share extras are reported by the dock rather than crashing Activity startup.
            return null;
        } finally {
            contents.recycle();
        }
    }

    private void handleEvidenceIntent(Intent intent) {
        if (intent != null && (Intent.ACTION_SEND.equals(intent.getAction()) || Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction())))
            mEvidenceDock.handleNewSharedIntent(intent);
        else mEvidenceDock.handleSharedIntent(null);
    }

    private void splitWithNewSession() {
        mTermuxTerminalSessionActivityClient.addNewSession(false, null, true);
    }

    public TermuxTerminalViewClient getTermuxTerminalViewClient() {
        return mTermuxTerminalViewClient;
    }

    public TermuxTerminalSessionActivityClient getTermuxTerminalSessionClient() {
        return mTermuxTerminalSessionActivityClient;
    }

    @Nullable
    public TerminalSession getCurrentSession() {
        if (getTerminalView() != null)
            return getTerminalView().getCurrentSession();
        else
            return null;
    }

    public TermuxAppSharedPreferences getPreferences() {
        return mPreferences;
    }

    public TermuxAppSharedProperties getProperties() {
        return mProperties;
    }




    private void registerTermuxActivityBroadcastReceiver() {
        // termux-reload-settings and termux-setup-storage both send reload_style.
        ContextCompat.registerReceiver(this, mTermuxActivityBroadcastReceiver,
            new IntentFilter(TERMUX_ACTIVITY.ACTION_RELOAD_STYLE), ContextCompat.RECEIVER_EXPORTED);
        IntentFilter internal = new IntentFilter(TERMUX_ACTIVITY.ACTION_NOTIFY_APP_CRASH);
        internal.addAction(TERMUX_ACTIVITY.ACTION_REQUEST_PERMISSIONS);
        ContextCompat.registerReceiver(this, mTermuxActivityBroadcastReceiver, internal, ContextCompat.RECEIVER_NOT_EXPORTED);
    }

    private void unregisterTermuxActivityBroadcastReceiver() {
        unregisterReceiver(mTermuxActivityBroadcastReceiver);
    }

    // Old reload-style broadcasts can still request storage setup using this extra.
    @SuppressWarnings("deprecation")
    private void fixTermuxActivityBroadcastReceiverIntent(Intent intent) {
        if (intent == null) return;

        String extraReloadStyle = intent.getStringExtra(TERMUX_ACTIVITY.EXTRA_RELOAD_STYLE);
        if ("storage".equals(extraReloadStyle)) {
            intent.removeExtra(TERMUX_ACTIVITY.EXTRA_RELOAD_STYLE);
            intent.setAction(TERMUX_ACTIVITY.ACTION_REQUEST_PERMISSIONS);
        }
    }

    class TermuxActivityBroadcastReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;

            if (isVisible()) {
                fixTermuxActivityBroadcastReceiverIntent(intent);

                switch (intent.getAction()) {
                    case TERMUX_ACTIVITY.ACTION_NOTIFY_APP_CRASH:
                        Logger.logDebug(LOG_TAG, "Received intent to notify app crash");
                        TermuxCrashUtils.notifyAppCrashFromCrashLogFile(context, LOG_TAG);
                        return;
                    case TERMUX_ACTIVITY.ACTION_RELOAD_STYLE:
                        Logger.logDebug(LOG_TAG, "Received intent to reload styling");
                        reloadActivityStyling(intent.getBooleanExtra(TERMUX_ACTIVITY.EXTRA_RECREATE_ACTIVITY, true));
                        return;
                    case TERMUX_ACTIVITY.ACTION_REQUEST_PERMISSIONS:
                        Logger.logDebug(LOG_TAG, "Received intent to request storage permissions");
                        requestStoragePermission(false);
                        return;
                    default:
                }
            }
        }
    }

    private void reloadActivityStyling(boolean recreateActivity) {
        if (mProperties != null) {
            reloadProperties();
            mChrome.reloadToolbarInputMode(recreateActivity, mEvidenceDock);
            updateBackCallback();
            mChrome.configureSystemBars();
            mChrome.reloadExtraKeys();

            // Update NightMode.APP_NIGHT_MODE
            TermuxThemeUtils.setAppNightMode(mProperties.getNightMode());
        }

        mChrome.setMargins();
        mChrome.setTerminalToolbarHeight();

        FileReceiverActivity.updateFileReceiverActivityComponentsState(this);

        if (mTermuxTerminalSessionActivityClient != null)
            mTermuxTerminalSessionActivityClient.onReloadActivityStyling();

        if (mTermuxTerminalViewClient != null)
            mTermuxTerminalViewClient.onReloadActivityStyling();

        // To change the activity and drawer theme, activity needs to be recreated.
        // It will destroy the activity, including all stored variables and views, and onCreate()
        // will be called again. Extra keys input text, terminal sessions and transcripts will be preserved.
        if (recreateActivity) {
            Logger.logDebug(LOG_TAG, "Recreating activity");
            TermuxActivity.this.recreate();
        }
    }



    public static void startTermuxActivity(@NonNull final Context context) {
        ActivityUtils.startActivity(context, newInstance(context));
    }

    public static Intent newInstance(@NonNull final Context context) {
        Intent intent = new Intent(context, TermuxActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return intent;
    }

}
