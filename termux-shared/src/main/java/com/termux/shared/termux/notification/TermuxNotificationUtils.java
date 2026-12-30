package com.termux.shared.termux.notification;

import android.app.Application;
import android.app.Notification;
import android.app.PendingIntent;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.drawable.Icon;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.R;
import com.termux.shared.android.PackageUtils;
import com.termux.shared.notification.NotificationUtils;
import com.termux.shared.settings.preferences.SharedPreferenceUtils;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;
import com.termux.shared.termux.settings.preferences.TermuxPreferenceConstants;
import com.termux.shared.termux.TermuxConstants;

public class TermuxNotificationUtils {

    /** Disjoint positive notification ID ranges so sharedUserId processes never collide. */
    public static final int TERMUX_APP_NOTIFICATION_ID_MIN = 1;
    public static final int TERMUX_APP_NOTIFICATION_ID_MAX = 999_999_999;
    public static final int TERMUX_API_NOTIFICATION_ID_MIN = 1_000_000_000;
    public static final int TERMUX_API_NOTIFICATION_ID_MAX = Integer.MAX_VALUE - 1;
    private static final String TERMUX_API_NOTIFICATION_PREFS_NAME = "termux_api_notification_ids";

    /**
     * Try to get the next unique notification id that isn't already being used by the app.
     *
     * Termux app and its plugin must use unique notification ids from the same pool due to usage of android:sharedUserId.
     * https://commonsware.com/blog/2017/06/07/jobscheduler-job-ids-libraries.html
     *
     * @param context The {@link Context} for operations.
     * @return Returns the notification id that should be safe to use.
     */
    public synchronized static int getNextNotificationId(final Context context) {
        if (context == null) return TermuxPreferenceConstants.TERMUX_APP.DEFAULT_VALUE_KEY_LAST_NOTIFICATION_ID;

        if (isTermuxApiCaller(context)) {
            Context apiContext = TermuxConstants.TERMUX_API_PACKAGE_NAME.equals(context.getPackageName())
                ? context
                : PackageUtils.getContextForPackage(context, TermuxConstants.TERMUX_API_PACKAGE_NAME);
            Context prefContext = apiContext != null ? apiContext : context;
            SharedPreferences apiPreferences = SharedPreferenceUtils.getPrivateSharedPreferences(
                prefContext, TERMUX_API_NOTIFICATION_PREFS_NAME);
            if (apiPreferences == null) return TERMUX_API_NOTIFICATION_ID_MIN;

            int lastNotificationId = SharedPreferenceUtils.getInt(
                apiPreferences, TermuxPreferenceConstants.TERMUX_APP.KEY_LAST_NOTIFICATION_ID,
                TERMUX_API_NOTIFICATION_ID_MIN - 1);
            int nextNotificationId = computeNextNotificationId(
                lastNotificationId, TERMUX_API_NOTIFICATION_ID_MIN, TERMUX_API_NOTIFICATION_ID_MAX);
            SharedPreferenceUtils.setInt(
                apiPreferences, TermuxPreferenceConstants.TERMUX_APP.KEY_LAST_NOTIFICATION_ID,
                nextNotificationId, true);
            return nextNotificationId;
        }

        TermuxAppSharedPreferences preferences = TermuxAppSharedPreferences.build(context);
        if (preferences == null) return TermuxPreferenceConstants.TERMUX_APP.DEFAULT_VALUE_KEY_LAST_NOTIFICATION_ID;

        int lastNotificationId = preferences.getLastNotificationId();
        int nextNotificationId = computeNextNotificationId(
            lastNotificationId, TERMUX_APP_NOTIFICATION_ID_MIN, TERMUX_APP_NOTIFICATION_ID_MAX);

        preferences.setLastNotificationId(nextNotificationId);
        return nextNotificationId;
    }

    static int computeNextNotificationId(int lastNotificationId, int rangeMin, int rangeMax) {
        int nextNotificationId;
        if (lastNotificationId < rangeMin - 1 || lastNotificationId >= rangeMax) {
            nextNotificationId = rangeMin;
        } else {
            nextNotificationId = lastNotificationId + 1;
        }

        while (isReservedNotificationId(nextNotificationId)) {
            if (nextNotificationId >= rangeMax) {
                nextNotificationId = rangeMin;
            } else {
                nextNotificationId++;
            }
        }

        return nextNotificationId;
    }

    private static boolean isReservedNotificationId(int notificationId) {
        return notificationId == TermuxConstants.TERMUX_APP_NOTIFICATION_ID
            || notificationId == TermuxConstants.TERMUX_RUN_COMMAND_NOTIFICATION_ID;
    }

    private static boolean isTermuxApiCaller(@NonNull Context context) {
        if (TermuxConstants.TERMUX_API_PACKAGE_NAME.equals(context.getPackageName())) {
            return true;
        }
        String processName = Application.getProcessName();
        return processName != null && (processName.equals(TermuxConstants.TERMUX_API_PACKAGE_NAME)
            || processName.startsWith(TermuxConstants.TERMUX_API_PACKAGE_NAME + ":"));
    }

    /**
     * Get {@link Notification.Builder} for termux app or its plugin.
     *
     * @param currentPackageContext The {@link Context} of current package.
     * @param termuxPackageContext The {@link Context} of termux package.
     * @param channelId The channel id for the notification.
     * @param title The title for the notification.
     * @param notificationText The second line text of the notification.
     * @param notificationBigText The full text of the notification that may optionally be styled.
     * @param contentIntent The {@link PendingIntent} which should be sent when notification is clicked.
     * @param deleteIntent The {@link PendingIntent} which should be sent when notification is deleted.
     * @return Returns the {@link Notification.Builder}.
     */
    @Nullable
    public static Notification.Builder getTermuxOrPluginAppNotificationBuilder(final Context currentPackageContext,
                                                                                 final Context termuxPackageContext,
                                                                                 final String channelId,
                                                                                 final CharSequence title,
                                                                                 final CharSequence notificationText,
                                                                                 final CharSequence notificationBigText,
                                                                                 final PendingIntent contentIntent,
                                                                                 final PendingIntent deleteIntent) {
        Notification.Builder builder = NotificationUtils.getNotificationBuilder(termuxPackageContext,
            channelId, title, notificationText, notificationBigText, contentIntent, deleteIntent);

        if (builder == null)  return null;

        // Enable timestamp
        builder.setShowWhen(true);

        // The icon belongs to the calling package, which may differ from the notification context.
        builder.setSmallIcon(Icon.createWithResource(currentPackageContext, R.drawable.ic_error_notification));

        // Set background color for small notification icon
        builder.setColor(0xFF607D8B);

        // Dismiss on click
        builder.setAutoCancel(true);

        return builder;
    }

}
