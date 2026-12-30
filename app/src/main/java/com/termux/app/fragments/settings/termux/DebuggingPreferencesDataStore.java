package com.termux.app.fragments.settings.termux;

import android.content.Context;

import androidx.annotation.Nullable;
import androidx.preference.PreferenceDataStore;

import com.termux.shared.logger.Logger;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;

class DebuggingPreferencesDataStore extends PreferenceDataStore {

    private static final String LOG_TAG = "TermuxDebuggingPrefs";

    final Context mContext;
    private final TermuxAppSharedPreferences mPreferences;

    DebuggingPreferencesDataStore(Context context) {
        this(context, TermuxAppSharedPreferences.build(
            context.getApplicationContext() != null ? context.getApplicationContext() : context));
    }

    DebuggingPreferencesDataStore(Context context, @Nullable TermuxAppSharedPreferences preferences) {
        Context appContext = context.getApplicationContext();
        mContext = appContext != null ? appContext : context;
        mPreferences = preferences;
    }

    @Override
    @Nullable
    public String getString(String key, @Nullable String defValue) {
        if (mPreferences == null || key == null) return defValue;

        switch (key) {
            case "log_level":
                return String.valueOf(mPreferences.getLogLevel());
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
                    try {
                        mPreferences.setLogLevel(mContext, Integer.parseInt(value));
                    } catch (NumberFormatException e) {
                        Logger.logWarn(LOG_TAG, "Ignoring invalid log level value: " + value);
                    }
                }
                break;
            default:
                break;
        }
    }

    @Override
    public void putBoolean(String key, boolean value) {
        if (mPreferences == null || key == null) return;

        switch (key) {
            case "terminal_view_key_logging_enabled":
                mPreferences.setTerminalViewKeyLoggingEnabled(value);
                break;
            case "plugin_error_notifications_enabled":
                mPreferences.setPluginErrorNotificationsEnabled(value);
                break;
            case "crash_report_notifications_enabled":
                mPreferences.setCrashReportNotificationsEnabled(value);
                break;
            default:
                break;
        }
    }

    @Override
    public boolean getBoolean(String key, boolean defValue) {
        if (mPreferences == null || key == null) return defValue;
        switch (key) {
            case "terminal_view_key_logging_enabled":
                return mPreferences.isTerminalViewKeyLoggingEnabled();
            case "plugin_error_notifications_enabled":
                return mPreferences.arePluginErrorNotificationsEnabled(false);
            case "crash_report_notifications_enabled":
                return mPreferences.areCrashReportNotificationsEnabled(false);
            default:
                return defValue;
        }
    }

}
