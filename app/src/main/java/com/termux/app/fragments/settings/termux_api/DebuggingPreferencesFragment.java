package com.termux.app.fragments.settings.termux_api;

import android.content.Context;
import android.os.Bundle;

import androidx.annotation.Keep;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.preference.ListPreference;
import androidx.preference.PreferenceCategory;
import androidx.preference.PreferenceFragmentCompat;
import androidx.preference.PreferenceManager;

import com.termux.R;
import com.termux.shared.termux.settings.preferences.TermuxAPIAppSharedPreferences;

@Keep
public class DebuggingPreferencesFragment extends PreferenceFragmentCompat {

    @Override
    public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
        Context context = getContext();
        if (context == null) return;

        Context appContext = context.getApplicationContext();
        Context storeContext = appContext != null ? appContext : context;
        TermuxAPIAppSharedPreferences preferences = TermuxAPIAppSharedPreferences.build(storeContext);

        PreferenceManager preferenceManager = getPreferenceManager();
        preferenceManager.setPreferenceDataStore(new DebuggingPreferencesDataStore(storeContext, preferences));

        setPreferencesFromResource(R.xml.termux_api_debugging_preferences, rootKey);

        configureLoggingPreferences(context, preferences);
    }

    private void configureLoggingPreferences(@NonNull Context context, @Nullable TermuxAPIAppSharedPreferences preferences) {
        PreferenceCategory loggingCategory = findPreference("logging");
        if (loggingCategory == null) return;

        ListPreference logLevelListPreference = findPreference("log_level");
        if (logLevelListPreference != null) {
            if (preferences == null) {
                logLevelListPreference.setEnabled(false);
                logLevelListPreference.setVisible(false);
                return;
            }
            com.termux.app.fragments.settings.termux.DebuggingPreferencesFragment
                .setLogLevelListPreferenceData(logLevelListPreference, context, preferences.getLogLevel(true));
        }
    }
}
