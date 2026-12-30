package com.termux.app;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.res.Resources;
import android.graphics.drawable.Icon;

import com.termux.R;
import com.termux.shared.notification.NotificationUtils;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_SERVICE;
import com.termux.terminal.TerminalSession;

final class TermuxServiceNotificationBuilder {
    record State(int sessions, int tasks, boolean wakeLockHeld, TerminalSession failure) {}

    private TermuxServiceNotificationBuilder() {}

    static Notification build(TermuxService service, State state) {
        Resources res = service.getResources();

        Intent notificationIntent = TermuxActivity.newInstance(service);
        TerminalSession failure = state.failure();
        if (failure != null) notificationIntent.setIdentifier(failure.mHandle)
            .putExtra(TermuxActivity.EXTRA_INSPECT_SESSION, failure.mHandle);
        PendingIntent contentIntent = PendingIntent.getActivity(service, 0, notificationIntent, PendingIntent.FLAG_IMMUTABLE);

        int sessionCount = state.sessions();
        int taskCount = state.tasks();
        String notificationText = sessionCount + " session" + (sessionCount == 1 ? "" : "s");
        if (taskCount > 0) {
            notificationText += ", " + taskCount + " task" + (taskCount == 1 ? "" : "s");
        }

        final boolean wakeLockHeld = state.wakeLockHeld();
        if (wakeLockHeld) notificationText += " (wake lock held)";
        if (failure != null) notificationText = res.getString(R.string.notification_session_failed,
            String.valueOf(service.getIndexOfSession(failure) + 1), failure.getExitStatus()) + " · " + notificationText;

        Notification.Builder builder = NotificationUtils.getNotificationBuilder(service,
            TermuxConstants.TERMUX_APP_NOTIFICATION_CHANNEL_ID,
            TermuxConstants.TERMUX_APP_NAME, notificationText, null,
            contentIntent, null);
        if (builder == null) return null;

        builder.setShowWhen(false)
            .setOnlyAlertOnce(true)
            .setSmallIcon(R.drawable.ic_service_notification)
            .setColor(0xFF607D8B)
            .setOngoing(true);

        Intent exitIntent = new Intent(service, TermuxService.class).setAction(TERMUX_SERVICE.ACTION_STOP_SERVICE);
        builder.addAction(action(service, android.R.drawable.ic_delete, res.getString(R.string.notification_action_exit), exitIntent));

        String newWakeAction = wakeLockHeld ? TERMUX_SERVICE.ACTION_WAKE_UNLOCK : TERMUX_SERVICE.ACTION_WAKE_LOCK;
        Intent toggleWakeLockIntent = new Intent(service, TermuxService.class).setAction(newWakeAction);
        String actionTitle = res.getString(wakeLockHeld ? R.string.notification_action_wake_unlock : R.string.notification_action_wake_lock);
        int actionIcon = wakeLockHeld ? android.R.drawable.ic_lock_idle_lock : android.R.drawable.ic_lock_lock;
        builder.addAction(action(service, actionIcon, actionTitle, toggleWakeLockIntent));

        return builder.build();
    }

    static void setupChannel(TermuxService service) {
        NotificationUtils.setupNotificationChannel(service, TermuxConstants.TERMUX_APP_NOTIFICATION_CHANNEL_ID,
            TermuxConstants.TERMUX_APP_NOTIFICATION_CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW);
    }

    private static Notification.Action action(TermuxService service, int icon, String title, Intent intent) {
        return new Notification.Action.Builder(Icon.createWithResource("android", icon), title,
            PendingIntent.getService(service, 0, intent, PendingIntent.FLAG_IMMUTABLE)).build();
    }
}
