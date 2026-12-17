package com.termux.app.activities;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Environment;

import androidx.appcompat.app.AppCompatActivity;
import androidx.preference.Preference;
import androidx.preference.PreferenceFragmentCompat;

import com.termux.R;
import com.termux.app.models.UserAction;
import com.termux.shared.activities.ReportActivity;
import com.termux.shared.activity.media.AppCompatActivityUtils;
import com.termux.shared.android.AndroidUtils;
import com.termux.shared.file.FileUtils;
import com.termux.shared.models.ReportInfo;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.TermuxUtils;
import com.termux.shared.termux.settings.preferences.TermuxAPIAppSharedPreferences;
import com.termux.shared.theme.NightMode;

import java.lang.ref.WeakReference;
import java.util.concurrent.CompletableFuture;

public class SettingsActivity extends AppCompatActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        AppCompatActivityUtils.setNightMode(this, NightMode.getAppNightMode().getName(), true);

        setContentView(R.layout.activity_settings);
        if (savedInstanceState == null) {
            getSupportFragmentManager()
                .beginTransaction()
                .replace(R.id.settings, new RootPreferencesFragment())
                .commit();
        }

        AppCompatActivityUtils.setToolbar(this, com.termux.shared.R.id.toolbar);
        AppCompatActivityUtils.setShowBackButtonInActionBar(this, true);
    }

    @Override
    public boolean onSupportNavigateUp() {
        getOnBackPressedDispatcher().onBackPressed();
        return true;
    }

    public static class RootPreferencesFragment extends PreferenceFragmentCompat {
        @Override
        public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
            setPreferencesFromResource(R.xml.root_preferences, rootKey);

            Context app = requireContext().getApplicationContext();
            WeakReference<RootPreferencesFragment> owner = new WeakReference<>(this);
            CompletableFuture.supplyAsync(() -> TermuxAPIAppSharedPreferences.build(app) != null).thenAcceptAsync(installed -> {
                RootPreferencesFragment fragment = owner.get();
                if (fragment == null || !fragment.isAdded() || fragment.getContext() == null) return;
                Preference api = fragment.findPreference("termux_api");
                if (api != null) api.setVisible(installed);
            }, app.getMainExecutor());

            Preference about = findPreference("about");
            if (about == null) return;
            about.setOnPreferenceClickListener(preference -> {
                CompletableFuture.supplyAsync(() -> buildAboutReport(app)).thenAcceptAsync(intent -> {
                    RootPreferencesFragment fragment = owner.get();
                    if (fragment == null || !fragment.isAdded() || !fragment.isResumed() || intent == null) return;
                    fragment.startActivity(intent);
                }, app.getMainExecutor());
                return true;
            });
        }

        private static Intent buildAboutReport(Context app) {
            String action = UserAction.ABOUT.getName();
            ReportInfo report = new ReportInfo(action, TermuxConstants.TERMUX_APP.TERMUX_SETTINGS_ACTIVITY_NAME,
                app.getString(R.string.about_preference_title));
            report.setReportString(TermuxUtils.getAppInfoMarkdownString(app, TermuxUtils.AppInfoMode.TERMUX_AND_PLUGIN_PACKAGES)
                + "\n\n" + AndroidUtils.getDeviceInfoMarkdownString(app, true));
            report.setReportSaveFileLabelAndPath(action, Environment.getExternalStorageDirectory() + "/" +
                FileUtils.sanitizeFileName(TermuxConstants.TERMUX_APP_NAME + "-" + action + ".log", true, true));
            return ReportActivity.newInstance(app, report).contentIntent;
        }
    }

}
