package com.termux.api.settings.fragments.termux_api_app.debugging;

import android.app.Application;
import android.content.Context;

import androidx.annotation.Nullable;
import androidx.preference.PreferenceDataStore;

import com.termux.shared.logger.Logger;
import com.termux.shared.termux.settings.preferences.TermuxAPIAppSharedPreferences;

class DebuggingPreferencesDataStore extends PreferenceDataStore {

    private static final String LOG_TAG = "DebuggingPreferencesDataStore";

    private final Application mApplication;
    private final TermuxAPIAppSharedPreferences mPreferences;

    private static DebuggingPreferencesDataStore mInstance;

    private DebuggingPreferencesDataStore(Context context) {
        Context appContext = context.getApplicationContext();
        mApplication = appContext instanceof Application ? (Application) appContext : null;
        Context prefContext = mApplication != null ? mApplication : (appContext != null ? appContext : context);
        mPreferences = TermuxAPIAppSharedPreferences.build(prefContext, true);
    }

    public static synchronized DebuggingPreferencesDataStore getInstance(Context context) {
        if (mInstance == null) {
            mInstance = new DebuggingPreferencesDataStore(context);
        }
        return mInstance;
    }

    static synchronized void resetInstanceForTesting() {
        mInstance = null;
    }

    Context getStoredContextForTesting() {
        return mApplication;
    }

    @Override
    @Nullable
    public String getString(String key, @Nullable String defValue) {
        if (mPreferences == null) return null;
        if (key == null) return null;

        switch (key) {
            case "log_level":
                return String.valueOf(mPreferences.getLogLevel(true));
            default:
                return null;
        }
    }

    @Override
    public void putString(String key, @Nullable String value) {
        if (mPreferences == null) return;
        if (key == null) return;

        switch (key) {
            case "log_level":
                if (value != null && mApplication != null) {
                    try {
                        int logLevel = Integer.parseInt(value);
                        if (Logger.isLogLevelValid(logLevel)) {
                            mPreferences.setLogLevel(mApplication, logLevel, true);
                        } else {
                            Logger.logError(LOG_TAG, "Ignoring out-of-range log_level value: " + value);
                        }
                    } catch (NumberFormatException e) {
                        Logger.logError(LOG_TAG, "Ignoring malformed log_level value: " + value);
                    }
                }
                break;
            default:
                break;
        }
    }

}
