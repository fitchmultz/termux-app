package com.termux.api.apis;

import android.app.Notification;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.JsonWriter;

import androidx.annotation.NonNull;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;

import com.termux.api.TermuxApiReceiver;
import com.termux.api.util.ResultReturner;
import com.termux.api.util.ResultReturner.ResultJsonWriter;
import com.termux.shared.logger.Logger;


public class NotificationListAPI {

    private static final String LOG_TAG = "NotificationListAPI";

    public static void onReceive(TermuxApiReceiver apiReceiver, final Context context, Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceive");

        ResultReturner.returnData(apiReceiver, context, intent, new ResultJsonWriter() {
            @Override
            public void writeJson(JsonWriter out) throws Exception {
                listNotifications(context, out);
            }
        });
    }


    static void listNotifications(Context context, JsonWriter out) throws Exception {
        StatusBarNotification[] notifications = null;
        try {
            NotificationService notificationService = NotificationService.getNotificationListenerService(context);
            notifications = notificationService.getActiveNotifications();
        } catch (Throwable t) {
            Logger.logStackTraceWithMessage("Failed to get active notifications", t);
            out.beginObject().name("API_ERROR").value("Failed to get active notifications:\n" + Logger.getStackTraceString(t)).endObject();
            return;
        }

        notifications = notifications != null ? notifications : new StatusBarNotification[]{};
        SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT);

        out.beginArray();
        for (StatusBarNotification n : notifications) {
            Notification notification = n.getNotification();
            int id = n.getId();
            String key = "";
            String title = "";
            String text = "";
            CharSequence[] lines = null;
            String packageName = "";
            String tag = "";
            String group = "";
            String when = dateFormat.format(new Date(notification.when));

            Bundle extras = notification.extras;
            if (extras != null) {
                CharSequence extraTitle = extras.getCharSequence(Notification.EXTRA_TITLE);
                CharSequence extraText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT);
                if (extraText == null) extraText = extras.getCharSequence(Notification.EXTRA_TEXT);
                if (extraTitle != null) title = extraTitle.toString();
                if (extraText != null) text = extraText.toString();
                lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES);
            }
            if (n.getTag() != null) {
                tag = n.getTag();
            }
            if (notification.getGroup() != null) {
                group = notification.getGroup();
            }
            if (n.getKey() != null) {
                key = n.getKey();
            }
            if (n.getPackageName() != null) {
                packageName = n.getPackageName();
            }
            out.beginObject()
                    .name("id").value(id)
                    .name("tag").value(tag)
                    .name("key").value(key)
                    .name("group").value(group)
                    .name("packageName").value(packageName)
                    .name("title").value(title)
                    .name("content").value(text)
                    .name("when").value(when);
            if (lines != null) {
                out.name("lines").beginArray();
                for (CharSequence line : lines) {
                    if (line != null) out.value(line.toString());
                }
                out.endArray();
            }
            out.endObject();
        }
        out.endArray();
    }



    public static class NotificationService extends NotificationListenerService {
        private static final AtomicReference<NotificationService> instance = new AtomicReference<>();

        public static NotificationService get() {
            return instance.get();
        }

        @Override
        public void onListenerConnected() {
            instance.set(this);
        }

        @Override
        public void onListenerDisconnected() {
            instance.compareAndSet(this, null);
        }



        public static NotificationService getNotificationListenerService(@NonNull Context context) {
            NotificationService notificationService = NotificationService.get();
            if (notificationService != null) {
                return notificationService;
            }

            // Attempt to activate `NotificationListenerService` and then check every 1s for next 15s
            // to see if it became active.
            Logger.logDebug(LOG_TAG, "Waiting for NotificationListenerService");
            tryActivateNotificationListenerService(context);
            int maxAttempts = 15;
            for (int i = 0; i < maxAttempts; i++) {
                notificationService = NotificationService.get();
                if (notificationService != null) {
                    Logger.logDebug(LOG_TAG, "NotificationListenerService is active now");
                    return notificationService;
                }

                try {
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Thread interrupted while waiting for NotificationListenerService to become active", e);
                }
            }

            throw new IllegalStateException("The NotificationListenerService is still not active after 15s");
        }

        public static void tryActivateNotificationListenerService(@NonNull Context context) {
            // - https://stackoverflow.com/questions/45124673/notification-listener-service-does-not-work-after-app-is-crashed/47964645#47964645
            try {
                ComponentName componentName = new ComponentName(context, NotificationService.class);

                PackageManager packageManager = context.getPackageManager();
                packageManager.setComponentEnabledSetting(componentName,
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP);
                packageManager.setComponentEnabledSetting(componentName,
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP);

                requestRebind(componentName);
            } catch (Exception e) {
                throw new IllegalStateException("Failed to activate NotificationListenerService", e);
            }
        }
    }

}
