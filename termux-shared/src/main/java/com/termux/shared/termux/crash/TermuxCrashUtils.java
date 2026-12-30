package com.termux.shared.termux.crash;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Environment;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.activities.ReportActivity;
import com.termux.shared.android.AndroidUtils;
import com.termux.shared.crash.CrashHandler;
import com.termux.shared.data.DataUtils;
import com.termux.shared.errors.Error;
import com.termux.shared.file.FileUtils;
import com.termux.shared.logger.Logger;
import com.termux.shared.markdown.MarkdownUtils;
import com.termux.shared.models.ReportInfo;
import com.termux.shared.notification.NotificationUtils;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.TermuxConstants.TERMUX_APP;
import com.termux.shared.termux.TermuxUtils;
import com.termux.shared.termux.models.UserAction;
import com.termux.shared.termux.notification.TermuxNotificationUtils;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;
import com.termux.shared.termux.settings.preferences.TermuxPreferenceConstants;

import java.nio.charset.Charset;

public class TermuxCrashUtils implements CrashHandler.CrashHandlerClient {

    public enum TYPE {
        UNCAUGHT_EXCEPTION,
        CAUGHT_EXCEPTION;
    }

    private static final String LOG_TAG = "TermuxCrashUtils";
    private static final String CRASH_REPORT_SEPARATOR = "\n\n---\n\n";
    private static final int MAX_PRESERVED_CRASH_LOG_CHARS = 256 * 1024;
    private static final int MAX_NOTIFICATION_SUMMARY_LENGTH = 240;
    private static final Object CRASH_LOG_LOCK = new Object();

    private final TYPE mType;
    private final String mCrashLogFilePath;
    private final String mCrashLogBackupFilePath;
    private String mPendingPriorCrashReport;

    TermuxCrashUtils(TYPE type) {
        this(type, TermuxConstants.TERMUX_CRASH_LOG_FILE_PATH, TermuxConstants.TERMUX_CRASH_LOG_BACKUP_FILE_PATH);
    }

    TermuxCrashUtils(TYPE type, @NonNull String crashLogFilePath, @NonNull String crashLogBackupFilePath) {
        mType = type;
        mCrashLogFilePath = crashLogFilePath;
        mCrashLogBackupFilePath = crashLogBackupFilePath;
    }

    /**
     * Set default uncaught crash handler of the app to {@link CrashHandler} for Termux app
     * and its plugins to log crashes at {@link TermuxConstants#TERMUX_CRASH_LOG_FILE_PATH}.
     */
    public static void setDefaultCrashHandler(@NonNull final Context context) {
        CrashHandler.setDefaultCrashHandler(context, new TermuxCrashUtils(TYPE.UNCAUGHT_EXCEPTION));
    }

    /**
     * Set uncaught crash handler of current non-main thread to {@link CrashHandler} for Termux app
     * and its plugins to log crashes at {@link TermuxConstants#TERMUX_CRASH_LOG_FILE_PATH}.
     */
    public static void setCrashHandler(@NonNull final Context context) {
        CrashHandler.setCrashHandler(context, new TermuxCrashUtils(TYPE.CAUGHT_EXCEPTION));
    }

    /**
     * Get {@link CrashHandler} for Termux app and its plugins that can be set as the uncaught
     * crash handler of a non-main thread to log crashes at {@link TermuxConstants#TERMUX_CRASH_LOG_FILE_PATH}.
     */
    public static CrashHandler getCrashHandler(@NonNull final Context context) {
        return CrashHandler.getCrashHandler(context, new TermuxCrashUtils(TYPE.CAUGHT_EXCEPTION));
    }

    /**
     * Log a crash to {@link TermuxConstants#TERMUX_CRASH_LOG_FILE_PATH} and notify termux app
     * by sending it the {@link TERMUX_APP.TERMUX_ACTIVITY#ACTION_NOTIFY_APP_CRASH} broadcast.
     *
     * @param context The {@link Context} for operations.
     * @param throwable The {@link Throwable} thrown for the crash.
     */
    public static void logCrash(@NonNull final Context context, final Throwable throwable) {
        if (throwable == null) return;
        CrashHandler.logCrash(context, new TermuxCrashUtils(TYPE.CAUGHT_EXCEPTION), Thread.currentThread(), throwable);
    }

    @Override
    public boolean onPreLogCrash(Context context, Thread thread, Throwable throwable) {
        synchronized (CRASH_LOG_LOCK) {
            mPendingPriorCrashReport = null;
            if (!FileUtils.regularFileExists(mCrashLogFilePath, false))
                return false;

            StringBuilder priorReportBuilder = new StringBuilder();
            Error readError = FileUtils.readTextFromFile("prior crash log", mCrashLogFilePath,
                Charset.defaultCharset(), priorReportBuilder, false);
            if (readError != null) {
                Logger.logErrorExtended(LOG_TAG, readError.toString());
                return false;
            }

            String priorReport = priorReportBuilder.toString();
            if (priorReport.trim().isEmpty())
                return false;

            mPendingPriorCrashReport = priorReport;
            preserveCrashReportToBackupLocked(priorReport);
        }
        return false;
    }

    @Override
    public void onPostLogCrash(final Context currentPackageContext, Thread thread, Throwable throwable) {
        mergePendingPriorCrashReport();

        if (currentPackageContext == null) return;
        String currentPackageName = currentPackageContext.getPackageName();

        // Do not notify if is a non-termux app
        final Context context = TermuxUtils.getTermuxPackageContext(currentPackageContext);
        if (context == null) {
            Logger.logWarn(LOG_TAG, "Ignoring call to onPostLogCrash() since failed to get \"" + TermuxConstants.TERMUX_PACKAGE_NAME + "\" package context from \"" + currentPackageName + "\" context");
            return;
        }

        // If an uncaught exception, then do not notify since the termux app itself would be crashing
        if (TYPE.UNCAUGHT_EXCEPTION.equals(mType) && TermuxConstants.TERMUX_PACKAGE_NAME.equals(currentPackageName))
            return;

        String message = TERMUX_APP.TERMUX_ACTIVITY_NAME + " that \"" + currentPackageName + "\" app crashed";

       try {
           Logger.logInfo(LOG_TAG, "Sending broadcast to notify " + message);
            Intent intent = new Intent(TERMUX_APP.TERMUX_ACTIVITY.ACTION_NOTIFY_APP_CRASH);
            intent.setPackage(TermuxConstants.TERMUX_PACKAGE_NAME);
            context.sendBroadcast(intent);
        } catch (Exception e) {
            Logger.logStackTraceWithMessage(LOG_TAG,"Failed to notify " + message, e);
        }
    }

    private void preserveCrashReportToBackupLocked(@NonNull String priorReport) {
        String existingBackup = "";
        if (FileUtils.regularFileExists(mCrashLogBackupFilePath, false)) {
            StringBuilder backupBuilder = new StringBuilder();
            Error backupReadError = FileUtils.readTextFromFile("crash log backup", mCrashLogBackupFilePath,
                Charset.defaultCharset(), backupBuilder, false);
            if (backupReadError == null) {
                existingBackup = backupBuilder.toString();
            }
        }
        String combinedBackup = existingBackup.trim().isEmpty()
            ? priorReport
            : combineCrashReports(existingBackup, priorReport);
        Error writeError = FileUtils.writeTextToFile("crash log backup", mCrashLogBackupFilePath,
            Charset.defaultCharset(), combinedBackup, false);
        if (writeError != null) {
            Logger.logErrorExtended(LOG_TAG, writeError.toString());
        }
    }

    private void mergePendingPriorCrashReport() {
        synchronized (CRASH_LOG_LOCK) {
            String priorReport = mPendingPriorCrashReport;
            mPendingPriorCrashReport = null;
            if (priorReport == null || priorReport.trim().isEmpty())
                return;

            if (!FileUtils.regularFileExists(mCrashLogFilePath, false))
                return;

            StringBuilder latestReportBuilder = new StringBuilder();
            Error readError = FileUtils.readTextFromFile("crash log", mCrashLogFilePath,
                Charset.defaultCharset(), latestReportBuilder, false);
            if (readError != null) {
                Logger.logErrorExtended(LOG_TAG, readError.toString());
                return;
            }

            String latestReport = latestReportBuilder.toString();
            String combined = latestReport.trim().isEmpty()
                ? priorReport
                : combineCrashReports(priorReport, latestReport);
            Error writeError = FileUtils.writeTextToFile("crash log", mCrashLogFilePath,
                Charset.defaultCharset(), combined, false);
            if (writeError != null) {
                Logger.logErrorExtended(LOG_TAG, writeError.toString());
            }
        }
    }

    private static String combineCrashReports(@NonNull String olderReport, @NonNull String newerReport) {
        String combined = olderReport + CRASH_REPORT_SEPARATOR + newerReport;
        if (combined.length() <= MAX_PRESERVED_CRASH_LOG_CHARS) {
            return combined;
        }
        if (newerReport.length() >= MAX_PRESERVED_CRASH_LOG_CHARS) {
            return newerReport.substring(0, MAX_PRESERVED_CRASH_LOG_CHARS);
        }
        int remaining = MAX_PRESERVED_CRASH_LOG_CHARS - newerReport.length() - CRASH_REPORT_SEPARATOR.length();
        if (remaining <= 0) {
            return newerReport;
        }
        int olderStart = Math.max(0, olderReport.length() - remaining);
        return olderReport.substring(olderStart) + CRASH_REPORT_SEPARATOR + newerReport;
    }

    @NonNull
    @Override
    public String getCrashLogFilePath(Context context) {
        return mCrashLogFilePath;
    }

    @Override
    public String getAppInfoMarkdownString(Context context) {
        return TermuxUtils.getAppInfoMarkdownString(context, true);
    }

    /**
     * Notify the user of an app crash by reading the crash info from the crash log file
     * at {@link TermuxConstants#TERMUX_CRASH_LOG_FILE_PATH}. The crash log file would have been
     * created by {@link com.termux.shared.crash.CrashHandler}.
     *
     * If the crash log file exists and is not empty and
     * {@link TermuxPreferenceConstants.TERMUX_APP#KEY_CRASH_REPORT_NOTIFICATIONS_ENABLED} is
     * enabled, then a notification will be shown for the crash on the
     * {@link TermuxConstants#TERMUX_CRASH_REPORTS_NOTIFICATION_CHANNEL_NAME} channel, otherwise nothing will be done.
     *
     * After reading from the crash log file, it will be moved to {@link TermuxConstants#TERMUX_CRASH_LOG_BACKUP_FILE_PATH}.
     *
     * @param currentPackageContext The {@link Context} of current package.
     * @param logTagParam The log tag to use for logging.
     */
    public static void notifyAppCrashFromCrashLogFile(final Context currentPackageContext, final String logTagParam) {
        if (currentPackageContext == null) return;
        String currentPackageName = currentPackageContext.getPackageName();

        final Context context = TermuxUtils.getTermuxPackageContext(currentPackageContext);
        if (context == null) {
            Logger.logWarn(LOG_TAG, "Ignoring call to notifyAppCrash() since failed to get \"" + TermuxConstants.TERMUX_PACKAGE_NAME + "\" package context from \"" + currentPackageName + "\" context");
            return;
        }

        TermuxAppSharedPreferences preferences = TermuxAppSharedPreferences.build(context);
        if (preferences == null) return;

        // If user has disabled notifications for crashes
        if (!preferences.areCrashReportNotificationsEnabled(false))
            return;

        new Thread() {
            @Override
            public void run() {
                notifyAppCrashFromCrashLogFileInner(context, logTagParam);
            }
        }.start();
    }

    private static void notifyAppCrashFromCrashLogFileInner(final Context context, final String logTagParam) {
        notifyAppCrashFromCrashLogFileInner(context, logTagParam,
            TermuxConstants.TERMUX_CRASH_LOG_FILE_PATH, TermuxConstants.TERMUX_CRASH_LOG_BACKUP_FILE_PATH);
    }

    static void notifyAppCrashFromCrashLogFileInner(final Context context, final String logTagParam,
                                                    @NonNull final String crashLogFilePath,
                                                    @NonNull final String crashLogBackupFilePath) {
        String logTag = DataUtils.getDefaultIfNull(logTagParam, LOG_TAG);
        String reportString;

        synchronized (CRASH_LOG_LOCK) {
            if (!FileUtils.regularFileExists(crashLogFilePath, false))
                return;

            StringBuilder reportStringBuilder = new StringBuilder();

            // Read report string from crash log file
            Error error = FileUtils.readTextFromFile("crash log", crashLogFilePath, Charset.defaultCharset(), reportStringBuilder, false);
            if (error != null) {
                Logger.logErrorExtended(logTag, error.toString());
                return;
            }

            reportString = reportStringBuilder.toString();

            if (reportString.trim().isEmpty()) {
                // Delete empty crash log without clobbering the previous valid backup.
                error = FileUtils.deleteRegularFile("empty crash log", crashLogFilePath, true);
                if (error != null) {
                    Logger.logErrorExtended(logTag, error.toString());
                }
                return;
            }

            // Move non-empty crash log file to backup location
            error = FileUtils.moveRegularFile("crash log", crashLogFilePath, crashLogBackupFilePath, true);
            if (error != null) {
                Logger.logErrorExtended(logTag, error.toString());
            }
        }

        Logger.logDebug(logTag, "A crash log file found at \"" + crashLogFilePath + "\".");

        sendCrashReportNotification(context, logTag, null, null, reportString, false, false, null, false);
    }




    /**
     * Send a crash report notification for {@link TermuxConstants#TERMUX_CRASH_REPORTS_NOTIFICATION_CHANNEL_ID}
     * and {@link TermuxConstants#TERMUX_CRASH_REPORTS_NOTIFICATION_CHANNEL_NAME}.
     *
     * @param currentPackageContext The {@link Context} of current package.
     * @param logTag The log tag to use for logging.
     * @param title The title for the crash report and notification.
     * @param message The message for the crash report.
     * @param throwable The {@link Throwable} for the crash report.
     */
    public static void sendCrashReportNotification(final Context currentPackageContext, String logTag,
                                                   CharSequence title, String message, Throwable throwable) {
        sendCrashReportNotification(currentPackageContext, logTag,
            title, message,
            MarkdownUtils.getMarkdownCodeForString(Logger.getMessageAndStackTraceString(message, throwable), true),
            false, false, true);
    }

    /**
     * Send a crash report notification for {@link TermuxConstants#TERMUX_CRASH_REPORTS_NOTIFICATION_CHANNEL_ID}
     * and {@link TermuxConstants#TERMUX_CRASH_REPORTS_NOTIFICATION_CHANNEL_NAME}.
     *
     * @param currentPackageContext The {@link Context} of current package.
     * @param logTag The log tag to use for logging.
     * @param title The title for the crash report and notification.
     * @param notificationTextString The text of the notification.
     * @param message The message for the crash report.
     */
    public static void sendCrashReportNotification(final Context currentPackageContext, String logTag,
                                                   CharSequence title, String notificationTextString,
                                                   String message) {
        sendCrashReportNotification(currentPackageContext, logTag,
            title, notificationTextString, message,
            false, false, true);
    }

    /**
     * Send a crash report notification for {@link TermuxConstants#TERMUX_CRASH_REPORTS_NOTIFICATION_CHANNEL_ID}
     * and {@link TermuxConstants#TERMUX_CRASH_REPORTS_NOTIFICATION_CHANNEL_NAME}.
     *
     * @param currentPackageContext The {@link Context} of current package.
     * @param logTag The log tag to use for logging.
     * @param title The title for the crash report and notification.
     * @param notificationTextString The text of the notification.
     * @param message The message for the crash report.
     * @param forceNotification If set to {@code true}, then a notification will be shown
     *                          regardless of if pending intent is {@code null} or
     *                          {@link TermuxPreferenceConstants.TERMUX_APP#KEY_CRASH_REPORT_NOTIFICATIONS_ENABLED}
     *                          is {@code false}.
     * @param showToast If set to {@code true}, then a toast will be shown for {@code notificationTextString}.
     * @param addDeviceInfo If set to {@code true}, then device info should be appended to the message.
     */
    public static void sendCrashReportNotification(final Context currentPackageContext, String logTag,
                                                   CharSequence title, String notificationTextString,
                                                   String message, boolean forceNotification,
                                                   boolean showToast,
                                                   boolean addDeviceInfo) {
        sendCrashReportNotification(currentPackageContext, logTag,
            title, notificationTextString, "## " + title + "\n\n" + message + "\n\n",
            forceNotification, showToast, TermuxUtils.AppInfoMode.TERMUX_AND_PLUGIN_PACKAGE, addDeviceInfo);
    }

    /**
     * Send a crash report notification for {@link TermuxConstants#TERMUX_CRASH_REPORTS_NOTIFICATION_CHANNEL_ID}
     * and {@link TermuxConstants#TERMUX_CRASH_REPORTS_NOTIFICATION_CHANNEL_NAME}.
     *
     * @param currentPackageContext The {@link Context} of current package.
     * @param logTag The log tag to use for logging.
     * @param title The title for the crash report and notification.
     * @param notificationTextString The text of the notification.
     * @param message The message for the crash report.
     * @param forceNotification If set to {@code true}, then a notification will be shown
     *                          regardless of if pending intent is {@code null} or
     *                          {@link TermuxPreferenceConstants.TERMUX_APP#KEY_CRASH_REPORT_NOTIFICATIONS_ENABLED}
     *                          is {@code false}.
     * @param showToast If set to {@code true}, then a toast will be shown for {@code notificationTextString}.
     * @param appInfoMode The {@link TermuxUtils.AppInfoMode} to use to add app info to the message.
     *                    Set to {@code null} if app info should not be appended to the message.
     * @param addDeviceInfo If set to {@code true}, then device info should be appended to the message.
     */
    public static void sendCrashReportNotification(final Context currentPackageContext, String logTag,
                                                   CharSequence title,
                                                   String notificationTextString,
                                                   String message, boolean forceNotification,
                                                   boolean showToast,
                                                   TermuxUtils.AppInfoMode appInfoMode,
                                                   boolean addDeviceInfo) {
        // Note: Do not change currentPackageContext or termuxPackageContext passed to functions or things will break

        if (currentPackageContext == null) return;
        String currentPackageName = currentPackageContext.getPackageName();

        final Context termuxPackageContext = TermuxUtils.getTermuxPackageContext(currentPackageContext);
        if (termuxPackageContext == null) {
            Logger.logWarn(LOG_TAG, "Ignoring call to sendCrashReportNotification() since failed to get \"" + TermuxConstants.TERMUX_PACKAGE_NAME + "\" package context from \"" + currentPackageName + "\" context");
            return;
        }

        TermuxAppSharedPreferences preferences = TermuxAppSharedPreferences.build(termuxPackageContext);
        if (preferences == null) return;

        // If user has disabled notifications for crashes
        if (!preferences.areCrashReportNotificationsEnabled(true) && !forceNotification)
            return;

        logTag = DataUtils.getDefaultIfNull(logTag, LOG_TAG);

        // Send a notification to show the crash log which when clicked will open the {@link ReportActivity}
        // to show the details of the crash
        if (title == null || title.toString().isEmpty())
            title = TermuxConstants.TERMUX_APP_NAME + " Crash Report";

        String effectiveNotificationText = (notificationTextString == null || notificationTextString.trim().isEmpty())
            ? deriveNotificationSummary(message, title)
            : notificationTextString;

        if (showToast)
            Logger.showToast(currentPackageContext, effectiveNotificationText, true);

        Logger.logDebug(logTag, "Sending \"" + title + "\" notification.");

        StringBuilder reportString = new StringBuilder(message == null ? "" : message);

        if (appInfoMode != null)
            reportString.append("\n\n").append(TermuxUtils.getAppInfoMarkdownString(currentPackageContext, appInfoMode, currentPackageName));

        if (addDeviceInfo)
            reportString.append("\n\n").append(AndroidUtils.getDeviceInfoMarkdownString(currentPackageContext, true));

        String userActionName = UserAction.CRASH_REPORT.getName();

        ReportInfo reportInfo = new ReportInfo(userActionName, logTag, title.toString());
        reportInfo.setReportString(reportString.toString());
        reportInfo.setAddReportInfoHeaderToMarkdown(true);
        reportInfo.setReportSaveFileLabelAndPath(userActionName,
            Environment.getExternalStorageDirectory() + "/" +
                FileUtils.sanitizeFileName(TermuxConstants.TERMUX_APP_NAME + "-" + userActionName + ".log", true, true));

        ReportActivity.NewInstanceResult result = ReportActivity.newInstance(termuxPackageContext, reportInfo);
        if (result.contentIntent == null) return;

        // Must ensure result code for PendingIntents and id for notification are unique otherwise will override previous
        int nextNotificationId = TermuxNotificationUtils.getNextNotificationId(termuxPackageContext);

        PendingIntent contentIntent = PendingIntent.getActivity(termuxPackageContext, nextNotificationId, result.contentIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        PendingIntent deleteIntent = null;
        if (result.deleteIntent != null)
            deleteIntent = PendingIntent.getBroadcast(termuxPackageContext, nextNotificationId, result.deleteIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        // Setup the notification channel if not already set up
        setupCrashReportsNotificationChannel(termuxPackageContext);

        // Use markdown in notification
        CharSequence notificationTextCharSequence = MarkdownUtils.getSpannedMarkdownText(termuxPackageContext, effectiveNotificationText);
        if (notificationTextCharSequence == null || notificationTextCharSequence.length() == 0) {
            notificationTextCharSequence = effectiveNotificationText;
        }

        // Build the notification
        Notification.Builder builder = TermuxNotificationUtils.getTermuxOrPluginAppNotificationBuilder(
            currentPackageContext, termuxPackageContext, TermuxConstants.TERMUX_CRASH_REPORTS_NOTIFICATION_CHANNEL_ID,
            title, notificationTextCharSequence, notificationTextCharSequence, contentIntent, deleteIntent);
        if (builder == null) return;

        // Send the notification
        NotificationManager notificationManager = NotificationUtils.getNotificationManager(termuxPackageContext);
        if (notificationManager != null)
            notificationManager.notify(nextNotificationId, builder.build());
    }

    /**
     * Setup the notification channel for {@link TermuxConstants#TERMUX_CRASH_REPORTS_NOTIFICATION_CHANNEL_ID} and
     * {@link TermuxConstants#TERMUX_CRASH_REPORTS_NOTIFICATION_CHANNEL_NAME}.
     *
     * @param context The {@link Context} for operations.
     */
    public static void setupCrashReportsNotificationChannel(final Context context) {
        NotificationUtils.setupNotificationChannel(context, TermuxConstants.TERMUX_CRASH_REPORTS_NOTIFICATION_CHANNEL_ID,
            TermuxConstants.TERMUX_CRASH_REPORTS_NOTIFICATION_CHANNEL_NAME, NotificationManager.IMPORTANCE_HIGH);
    }

    /**
     * Derive a bounded plain-text summary from a crash report body when the caller does not
     * provide explicit notification text. In preserved multi-crash logs, summarizes the latest
     * crash entry rather than the oldest one.
     */
    @NonNull
    static String deriveNotificationSummary(@Nullable String message, @Nullable CharSequence fallbackTitle) {
        if (message != null && !message.trim().isEmpty()) {
            String[] lines = message.split("\\r?\\n");
            int startIndex = findLatestCrashStartLine(lines);

            String crashMessageLine = extractSectionFirstLine(lines, startIndex, "Crash Message");
            if (crashMessageLine != null) {
                return boundSummary(crashMessageLine);
            }
            String stacktraceLine = extractSectionFirstLine(lines, startIndex, "Stacktrace");
            if (stacktraceLine != null) {
                return boundSummary(stacktraceLine);
            }

            String firstHeading = null;
            for (int i = startIndex; i < lines.length; i++) {
                String trimmed = lines[i].trim();
                if (trimmed.isEmpty() || isMarkdownDecorationLine(trimmed)) continue;
                if (trimmed.startsWith("#")) {
                    if (firstHeading == null) {
                        String cleanedHeading = cleanMarkdownLine(trimmed);
                        if (!cleanedHeading.isEmpty()) firstHeading = cleanedHeading;
                    }
                    continue;
                }
                String cleaned = cleanMarkdownLine(trimmed);
                if (!cleaned.isEmpty() && !"-".equals(cleaned)) {
                    return boundSummary(cleaned);
                }
            }
            if (firstHeading != null) {
                return boundSummary(firstHeading);
            }
        }
        String fallback = fallbackTitle == null ? "" : fallbackTitle.toString().trim();
        return fallback.isEmpty() ? TermuxConstants.TERMUX_APP_NAME + " Crash Report" : boundSummary(fallback);
    }

    private static int findLatestCrashStartLine(String[] lines) {
        int lastCrashDetailsHeading = -1;
        int lastHorizontalRule = -1;
        for (int i = 0; i < lines.length; i++) {
            String trimmed = lines[i].trim();
            if (trimmed.startsWith("#") && "Crash Details".equalsIgnoreCase(cleanMarkdownLine(trimmed))) {
                lastCrashDetailsHeading = i;
            } else if (trimmed.matches("^[-*_]{3,}$")) {
                lastHorizontalRule = i;
            }
        }
        if (lastCrashDetailsHeading >= 0) {
            return lastCrashDetailsHeading;
        }
        if (lastHorizontalRule >= 0) {
            for (int i = lastHorizontalRule + 1; i < lines.length; i++) {
                String trimmed = lines[i].trim();
                if (!trimmed.isEmpty() && !isMarkdownDecorationLine(trimmed)) {
                    return lastHorizontalRule + 1;
                }
            }
        }
        return 0;
    }

    @Nullable
    private static String extractSectionFirstLine(String[] lines, int startIndex, String sectionHeader) {
        boolean inSection = false;
        for (int i = startIndex; i < lines.length; i++) {
            String trimmed = lines[i].trim();
            if (trimmed.startsWith("#")) {
                String heading = cleanMarkdownLine(trimmed);
                if (inSection) return null;
                if (sectionHeader.equalsIgnoreCase(heading)) {
                    inSection = true;
                }
                continue;
            }
            if (trimmed.startsWith("**")) {
                int labelEnd = trimmed.indexOf("**:", 2);
                if (labelEnd > 2) {
                    if (inSection) return null;
                    String label = trimmed.substring(2, labelEnd).trim();
                    if (sectionHeader.equalsIgnoreCase(label)) {
                        String remainder = cleanMarkdownLine(trimmed.substring(labelEnd + 3));
                        if ("-".equals(remainder)) {
                            return null;
                        }
                        if (!remainder.isEmpty()) {
                            return remainder;
                        }
                        inSection = true;
                    }
                    continue;
                }
            }
            if (!inSection) continue;
            if (trimmed.isEmpty() || isMarkdownDecorationLine(trimmed)) continue;
            String cleaned = cleanMarkdownLine(trimmed);
            if (!cleaned.isEmpty() && !"-".equals(cleaned)) {
                return cleaned;
            }
        }
        return null;
    }

    private static boolean isMarkdownDecorationLine(String trimmed) {
        return trimmed.startsWith("```") || trimmed.startsWith("~~~")
            || trimmed.matches("^[-*_]{3,}$");
    }

    private static String cleanMarkdownLine(String trimmed) {
        String s = trimmed.replaceFirst("^#+\\s*", "");
        s = s.replace("`", "");
        s = s.replaceAll("\\s+", " ").trim();
        return s;
    }

    private static String boundSummary(String text) {
        String normalized = text.replaceAll("\\s+", " ").trim();
        if (normalized.length() <= MAX_NOTIFICATION_SUMMARY_LENGTH) {
            return normalized;
        }
        return normalized.substring(0, MAX_NOTIFICATION_SUMMARY_LENGTH - 3).trim() + "...";
    }

}
