package com.termux.api.settings.activities;

import android.content.Context;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.preference.Preference;
import androidx.preference.PreferenceFragmentCompat;

import com.termux.api.R;
import com.termux.shared.activities.ReportActivity;
import com.termux.shared.activity.media.AppCompatActivityUtils;
import com.termux.shared.android.AndroidUtils;
import com.termux.shared.file.FileUtils;
import com.termux.shared.logger.Logger;
import com.termux.shared.models.ReportInfo;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.TermuxUtils;
import com.termux.shared.termux.settings.preferences.TermuxAPIAppSharedPreferences;
import com.termux.shared.theme.NightMode;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

public class TermuxAPISettingsActivity extends AppCompatActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        AppCompatActivityUtils.setNightMode(this, NightMode.getAppNightMode().getName(), true);

        setContentView(R.layout.activity_termux_api_settings);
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

        private static final String LOG_TAG = "RootPreferencesFragment";

        private final Handler mainHandler = new Handler(Looper.getMainLooper());
        private final AtomicBoolean aboutInFlight = new AtomicBoolean(false);
        @Nullable
        private ExecutorService backgroundExecutor;
        @Nullable
        private Future<?> initFuture;
        @Nullable
        private Future<?> aboutFuture;

        protected ExecutorService createBackgroundExecutor() {
            return Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "TermuxApiSettingsWorker");
                thread.setDaemon(true);
                return thread;
            });
        }

        private ExecutorService getBackgroundExecutor() {
            if (backgroundExecutor == null || backgroundExecutor.isShutdown()) {
                backgroundExecutor = createBackgroundExecutor();
            }
            return backgroundExecutor;
        }

        @Override
        public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
            Context context = getContext();
            if (context == null) return;

            setPreferencesFromResource(R.xml.sets__termux, rootKey);

            Context appContext = context.getApplicationContext();
            configureTermuxAPIPreference(appContext);
            configureAboutPreference(appContext);
        }

        @Override
        public void onDestroy() {
            if (initFuture != null) {
                initFuture.cancel(true);
                initFuture = null;
            }
            if (aboutFuture != null) {
                aboutFuture.cancel(true);
                aboutFuture = null;
            }
            aboutInFlight.set(false);
            mainHandler.removeCallbacksAndMessages(null);
            if (backgroundExecutor != null) {
                backgroundExecutor.shutdownNow();
                backgroundExecutor = null;
            }
            super.onDestroy();
        }

        protected boolean hasTermuxAPIPreferences(@NonNull Context appContext) {
            return TermuxAPIAppSharedPreferences.build(appContext, false) != null;
        }

        protected ReportInfo buildAboutReportInfo(@NonNull Context appContext) {
            String title = "About";

            StringBuilder aboutString = new StringBuilder();
            aboutString.append(TermuxUtils.getAppInfoMarkdownString(appContext, TermuxUtils.AppInfoMode.TERMUX_AND_PLUGIN_PACKAGE));
            aboutString.append("\n\n").append(AndroidUtils.getDeviceInfoMarkdownString(appContext, true));

            ReportInfo reportInfo = new ReportInfo(title,
                TermuxConstants.TERMUX_API_APP.TERMUX_API_MAIN_ACTIVITY_NAME, title);
            reportInfo.setReportString(aboutString.toString());
            reportInfo.setReportSaveFileLabelAndPath(title,
                Environment.getExternalStorageDirectory() + "/" +
                    FileUtils.sanitizeFileName(TermuxConstants.TERMUX_API_APP_NAME.replaceAll(":", "") +
                        "-" + title + ".log", true, true));
            return reportInfo;
        }

        protected void startAboutReportActivity(@NonNull Context context, @NonNull ReportInfo reportInfo) {
            ReportActivity.startReportActivity(context, reportInfo);
        }

        private void configureTermuxAPIPreference(@NonNull Context appContext) {
            Preference termuxAPIPreference = findPreference("sets__termux_api_app");
            if (termuxAPIPreference == null) return;

            if (initFuture != null) {
                initFuture.cancel(true);
            }
            try {
                initFuture = getBackgroundExecutor().submit(() -> {
                    boolean available = hasTermuxAPIPreferences(appContext);
                    if (Thread.currentThread().isInterrupted()) return;
                    mainHandler.post(() -> {
                        if (!isAdded()) return;
                        Preference preference = findPreference("sets__termux_api_app");
                        if (preference != null) {
                            // If failed to get app preferences, then likely app is not installed, so do not show its preference
                            preference.setVisible(available);
                        }
                    });
                });
            } catch (RejectedExecutionException e) {
                Logger.logStackTraceWithMessage(LOG_TAG, "Failed to schedule Termux:API preference check", e);
            }
        }

        private void configureAboutPreference(@NonNull Context appContext) {
            Preference aboutPreference = findPreference("link__termux_about");
            if (aboutPreference == null) return;

            aboutPreference.setOnPreferenceClickListener(preference -> {
                if (!aboutInFlight.compareAndSet(false, true)) {
                    return true;
                }
                try {
                    aboutFuture = getBackgroundExecutor().submit(() -> {
                        try {
                            ReportInfo reportInfo = buildAboutReportInfo(appContext);
                            if (Thread.currentThread().isInterrupted()) {
                                aboutInFlight.set(false);
                                return;
                            }
                            mainHandler.post(() -> {
                                aboutInFlight.set(false);
                                if (!isAdded()) return;
                                Context currentContext = getContext();
                                if (currentContext == null) return;
                                startAboutReportActivity(currentContext, reportInfo);
                            });
                        } catch (Throwable t) {
                            aboutInFlight.set(false);
                            Logger.logStackTraceWithMessage(LOG_TAG, "Failed to build About report", t);
                        }
                    });
                } catch (RejectedExecutionException e) {
                    aboutInFlight.set(false);
                    Logger.logStackTraceWithMessage(LOG_TAG, "Failed to schedule About report", e);
                }
                return true;
            });
        }
    }
}
