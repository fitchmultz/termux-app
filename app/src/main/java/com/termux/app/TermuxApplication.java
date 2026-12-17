package com.termux.app;

import android.app.Application;
import android.content.Context;

import com.termux.shared.errors.Error;
import com.termux.shared.logger.Logger;
import com.termux.shared.settings.properties.SharedProperties;
import com.termux.shared.termux.TermuxConstants;
import java.io.File;
import java.util.Objects;
import com.termux.shared.termux.crash.TermuxCrashUtils;
import com.termux.shared.termux.file.TermuxFileUtils;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;
import com.termux.shared.termux.settings.properties.TermuxAppSharedProperties;
import com.termux.shared.termux.shell.command.environment.TermuxShellEnvironment;
import com.termux.shared.termux.shell.am.TermuxAmSocketServer;
import com.termux.shared.termux.shell.TermuxShellManager;
import com.termux.shared.termux.theme.TermuxThemeUtils;

public class TermuxApplication extends Application {

    private static final String LOG_TAG = "TermuxApplication";
    private com.termux.app.terminal.EvidenceStore mEvidenceStore;
    private TermuxInstaller mBootstrapInstaller;
    private TermuxAppSharedProperties mStartupProperties;
    private String mStartupPropertiesPath;
    private long mStartupPropertiesLastModified;
    private long mStartupPropertiesLength;

    private static File currentPropertiesFile() {
        return SharedProperties.getPropertiesFileFromList(TermuxConstants.TERMUX_PROPERTIES_FILE_PATHS_LIST, LOG_TAG);
    }

    private void recordStartupPropertiesStamp() {
        File file = currentPropertiesFile();
        if (file != null && file.isFile()) {
            mStartupPropertiesPath = file.getPath();
            mStartupPropertiesLastModified = file.lastModified();
            mStartupPropertiesLength = file.length();
        } else {
            mStartupPropertiesPath = null;
            mStartupPropertiesLastModified = -1L;
            mStartupPropertiesLength = -1L;
        }
    }

    TermuxAppSharedProperties takeStartupProperties() {
        TermuxAppSharedProperties snapshot = mStartupProperties;
        mStartupProperties = null;
        if (snapshot == null) return null;
        File file = currentPropertiesFile();
        String path = (file != null && file.isFile()) ? file.getPath() : null;
        long lastModified = path != null ? file.lastModified() : -1L;
        long length = path != null ? file.length() : -1L;
        if (!Objects.equals(path, mStartupPropertiesPath)
            || lastModified != mStartupPropertiesLastModified
            || length != mStartupPropertiesLength) {
            return null;
        }
        return snapshot;
    }

    TermuxInstaller getBootstrapInstaller() {
        if (mBootstrapInstaller == null) mBootstrapInstaller = new TermuxInstaller(this);
        return mBootstrapInstaller;
    }

    public com.termux.app.terminal.EvidenceStore getEvidenceStore() {
        if (mEvidenceStore == null) mEvidenceStore = new com.termux.app.terminal.EvidenceStore(this);
        return mEvidenceStore;
    }

    public void onCreate() {
        super.onCreate();

        Context context = getApplicationContext();

        // Set crash handler for the app
        TermuxCrashUtils.setDefaultCrashHandler(this);

        // Set log config for the app
        setLogConfig(context);

        Logger.logDebug("Starting Application");

        // Init app wide SharedProperties loaded from termux.properties
        recordStartupPropertiesStamp();
        mStartupProperties = TermuxAppSharedProperties.init(context);

        // Init app wide shell manager
        TermuxShellManager.init(context);

        // Set NightMode.APP_NIGHT_MODE
        TermuxThemeUtils.setAppNightMode(mStartupProperties.getNightMode());

        // Check and create termux files directory. If failed to access it like in case of secondary
        // user or external sd card installation, then don't run files directory related code
        Error error = TermuxFileUtils.isTermuxFilesDirectoryAccessible(this, true, true);
        boolean isTermuxFilesDirectoryAccessible = error == null;
        if (isTermuxFilesDirectoryAccessible) {
            Logger.logInfo(LOG_TAG, "Termux files directory is accessible");

            error = TermuxFileUtils.isAppsTermuxAppDirectoryAccessible(true, true);
            if (error != null) {
                Logger.logErrorExtended(LOG_TAG, "Create apps/termux-app directory failed\n" + error);
                return;
            }

            // Setup termux-am-socket server
            TermuxAmSocketServer.setupTermuxAmSocketServer(context);
        } else {
            Logger.logErrorExtended(LOG_TAG, "Termux files directory is not accessible\n" + error);
        }

        // Always prepare socket state, but only the installer may populate a fresh prefix.
        TermuxShellEnvironment.prepareAsync(this, isTermuxFilesDirectoryAccessible && TermuxInstaller.isBootstrapInstalled());
    }

    public static void setLogConfig(Context context) {
        Logger.setDefaultLogTag(TermuxConstants.TERMUX_APP_NAME);

        // Load the log level from shared preferences and set it to the {@link Logger.CURRENT_LOG_LEVEL}
        TermuxAppSharedPreferences preferences = TermuxAppSharedPreferences.build(context);
        if (preferences == null) return;
        preferences.setLogLevel(null, preferences.getLogLevel());
    }

}
