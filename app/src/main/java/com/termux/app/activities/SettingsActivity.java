package com.termux.app.activities;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Environment;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.preference.Preference;
import androidx.preference.PreferenceFragmentCompat;

import com.termux.R;
import com.termux.app.models.UserAction;
import com.termux.shared.activities.ReportActivity;
import com.termux.shared.activity.media.AppCompatActivityUtils;
import com.termux.shared.android.AndroidUtils;
import com.termux.shared.android.PackageUtils;
import com.termux.shared.file.FileUtils;
import com.termux.shared.logger.Logger;
import com.termux.shared.models.ReportInfo;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.TermuxUtils;
import com.termux.shared.theme.NightMode;

import java.lang.ref.WeakReference;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;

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
        private static final String LOG_TAG = "SettingsActivity";

        private CompletableFuture<Boolean> mApiLookupFuture;
        private CompletableFuture<Void> mApiUiFuture;
        private CompletableFuture<Intent> mAboutLookupFuture;
        private CompletableFuture<Void> mAboutUiFuture;
        private boolean mAboutInFlight;

        @Override
        public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
            setPreferencesFromResource(R.xml.root_preferences, rootKey);

            Context app = requireContext().getApplicationContext();
            WeakReference<RootPreferencesFragment> owner = new WeakReference<>(this);

            mApiLookupFuture = CompletableFuture.supplyAsync(
                () -> isTermuxApiInstalled(app), backgroundExecutor());
            mApiUiFuture = mApiLookupFuture.thenAcceptAsync(installed -> {
                RootPreferencesFragment fragment = owner.get();
                if (fragment == null || !fragment.isAdded() || fragment.getContext() == null) return;
                Preference api = fragment.findPreference("termux_api");
                if (api != null) api.setVisible(installed);
            }, app.getMainExecutor()).exceptionally(throwable -> {
                if (!isCancellation(throwable)) {
                    Logger.logStackTraceWithMessage(LOG_TAG, "Failed to check Termux:API availability", throwable);
                }
                return null;
            });

            Preference about = findPreference("about");
            if (about == null) return;
            about.setOnPreferenceClickListener(preference -> {
                if (mAboutInFlight) return true;
                mAboutInFlight = true;
                mAboutLookupFuture = CompletableFuture.supplyAsync(
                    () -> buildAboutReport(app), backgroundExecutor());
                mAboutUiFuture = mAboutLookupFuture.thenAcceptAsync(intent -> {
                    RootPreferencesFragment fragment = owner.get();
                    if (fragment == null) return;
                    fragment.mAboutInFlight = false;
                    if (!fragment.isAdded() || !fragment.isResumed()
                        || fragment.getParentFragmentManager().isStateSaved() || intent == null) {
                        return;
                    }
                    fragment.startActivity(intent);
                }, app.getMainExecutor()).exceptionally(throwable -> {
                    app.getMainExecutor().execute(() -> {
                        RootPreferencesFragment fragment = owner.get();
                        if (fragment != null) {
                            fragment.mAboutInFlight = false;
                        }
                        if (!isCancellation(throwable)) {
                            Logger.logStackTraceWithMessage(LOG_TAG, "Failed to build About report", throwable);
                            Throwable rootCause = unwrapCause(throwable);
                            String detail = rootCause != null && rootCause.getMessage() != null
                                ? rootCause.getMessage() : "Unable to open About report";
                            Toast.makeText(app, detail, Toast.LENGTH_LONG).show();
                        }
                    });
                    return null;
                });
                return true;
            });
        }

        @Override
        public void onDestroy() {
            cancelFuture(mApiLookupFuture);
            cancelFuture(mApiUiFuture);
            cancelFuture(mAboutLookupFuture);
            cancelFuture(mAboutUiFuture);
            mApiLookupFuture = null;
            mApiUiFuture = null;
            mAboutLookupFuture = null;
            mAboutUiFuture = null;
            mAboutInFlight = false;
            super.onDestroy();
        }

        protected Executor backgroundExecutor() {
            return ForkJoinPool.commonPool();
        }

        protected boolean isTermuxApiInstalled(@NonNull Context app) {
            return PackageUtils.getContextForPackage(app, TermuxConstants.TERMUX_API_PACKAGE_NAME) != null;
        }

        protected Intent buildAboutReport(@NonNull Context app) {
            String action = UserAction.ABOUT.getName();
            ReportInfo report = new ReportInfo(action, TermuxConstants.TERMUX_APP.TERMUX_SETTINGS_ACTIVITY_NAME,
                app.getString(R.string.about_preference_title));
            report.setReportString(TermuxUtils.getAppInfoMarkdownString(app, TermuxUtils.AppInfoMode.TERMUX_AND_PLUGIN_PACKAGES)
                + "\n\n" + AndroidUtils.getDeviceInfoMarkdownString(app, true));
            report.setReportSaveFileLabelAndPath(action, Environment.getExternalStorageDirectory() + "/" +
                FileUtils.sanitizeFileName(TermuxConstants.TERMUX_APP_NAME + "-" + action + ".log", true, true));
            return ReportActivity.newInstance(app, report).contentIntent;
        }

        private static void cancelFuture(CompletableFuture<?> future) {
            if (future != null) {
                future.cancel(true);
            }
        }

        private static boolean isCancellation(Throwable throwable) {
            Throwable cur = throwable;
            while (cur != null) {
                if (cur instanceof CancellationException) return true;
                cur = cur.getCause();
            }
            return false;
        }

        private static Throwable unwrapCause(Throwable throwable) {
            Throwable cur = throwable;
            while (cur != null && cur.getCause() != null) {
                cur = cur.getCause();
            }
            return cur;
        }
    }

}
