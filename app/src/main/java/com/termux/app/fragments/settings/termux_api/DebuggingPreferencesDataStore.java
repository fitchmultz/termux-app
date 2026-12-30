package com.termux.app.fragments.settings.termux_api;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.preference.PreferenceDataStore;

import com.termux.app.TermuxExecutors;
import com.termux.shared.logger.Logger;
import com.termux.shared.settings.preferences.SharedPreferenceUtils;
import com.termux.shared.termux.settings.preferences.TermuxAPIAppSharedPreferences;
import com.termux.shared.termux.settings.preferences.TermuxPreferenceConstants;

import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

class DebuggingPreferencesDataStore extends PreferenceDataStore {

    private static final String LOG_TAG = "TermuxAPIDebuggingPrefs";
    private static final ExecutorService DEFAULT_WRITE_EXECUTOR =
        TermuxExecutors.newSingleDaemonExecutor("TermuxApiPrefsWrite");
    private static volatile Executor sWriteExecutor = DEFAULT_WRITE_EXECUTOR;

    final Context mContext;
    private final TermuxAPIAppSharedPreferences mPreferences;

    DebuggingPreferencesDataStore(Context context) {
        this(context, TermuxAPIAppSharedPreferences.build(
            context.getApplicationContext() != null ? context.getApplicationContext() : context));
    }

    DebuggingPreferencesDataStore(Context context, @Nullable TermuxAPIAppSharedPreferences preferences) {
        Context appContext = context.getApplicationContext();
        mContext = appContext != null ? appContext : context;
        mPreferences = preferences;
    }

    @VisibleForTesting
    static void setWriteExecutorForTesting(@Nullable Executor executor) {
        sWriteExecutor = executor != null ? executor : DEFAULT_WRITE_EXECUTOR;
    }

    @VisibleForTesting
    static void flushWriteExecutorForTesting() throws Exception {
        Executor executor = sWriteExecutor;
        if (executor instanceof ExecutorService service) {
            service.submit(() -> {}).get(5, TimeUnit.SECONDS);
        }
    }

    @Override
    @Nullable
    public String getString(String key, @Nullable String defValue) {
        if (mPreferences == null || key == null) return defValue;

        switch (key) {
            case "log_level":
                return String.valueOf(mPreferences.getLogLevel(true));
            default:
                return defValue;
        }
    }

    @Override
    public void putString(String key, @Nullable String value) {
        if (mPreferences == null || key == null) return;

        switch (key) {
            case "log_level":
                if (value != null) {
                    int parsed;
                    try {
                        parsed = Integer.parseInt(value);
                    } catch (NumberFormatException e) {
                        Logger.logWarn(LOG_TAG, "Ignoring invalid Termux:API log level value: " + value);
                        return;
                    }
                    if (!Logger.isLogLevelValid(parsed)) {
                        Logger.logWarn(LOG_TAG, "Ignoring out-of-range Termux:API log level value: " + parsed);
                        return;
                    }
                    final SharedPreferences prefs = mPreferences.getSharedPreferences();
                    sWriteExecutor.execute(() -> SharedPreferenceUtils.setInt(
                        prefs, TermuxPreferenceConstants.TERMUX_API_APP.KEY_LOG_LEVEL, parsed, true));
                }
                break;
            default:
                break;
        }
    }

}
