package com.termux.api.apis;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;

import androidx.core.util.Pair;

import com.termux.api.R;
import com.termux.api.TermuxAPIConstants;
import com.termux.api.TermuxApiReceiver;
import com.termux.api.util.ResultReturner;
import com.termux.shared.logger.Logger;
import com.termux.shared.shell.command.ExecutionCommand;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_SERVICE;

import java.io.PrintWriter;
import java.util.Objects;
import java.util.UUID;

public class NotificationAPI {

    private static final String LOG_TAG = "NotificationAPI";

    public static final String BIN_SH = TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/bin/sh";
    private static final String CHANNEL_ID = "termux-notification";
    private static final String CHANNEL_TITLE = "Termux API notification channel";
    private static final String KEY_TEXT_REPLY = "TERMUX_TEXT_REPLY";
    private static final String EXTRA_REPLY_ACTION = "reply_action";
    private static final String EXTRA_NOTIFICATION_BODY = "notification_body";
    private static final int MAX_NOTIFICATION_BODY_LENGTH = 1024; // Android 17's notification text limit.
    private static final int MAX_IMAGE_SIDE = 1024;

    /**
     * Show a notification. Driven by the termux-show-notification script.
     */
    public static void onReceiveShowNotification(TermuxApiReceiver apiReceiver, final Context context, final Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceiveShowNotification");

        ResultReturner.returnData(apiReceiver, context, intent, new ResultReturner.WithStringInput() {
            @Override
            public void writeResult(PrintWriter out) {
                NotificationManager manager = context.getSystemService(NotificationManager.class);
                String channel = resolveChannel(intent);
                if (!ensureChannel(manager, intent, channel)) {
                    out.println("Notification channel does not exist: " + channel);
                    return;
                }
                Pair<Notification.Builder, String> pair =
                        buildNotification(context, intent, channel, boundNotificationBody(inputString));
                manager.notify(pair.second, 0, pair.first.build());
            }
        });
    }

    private static String resolveChannel(Intent intent) {
        String channel = intent.getStringExtra("channel");
        return TextUtils.isEmpty(channel) ? CHANNEL_ID : channel;
    }

    private static boolean ensureChannel(NotificationManager manager, Intent intent, String channel) {
        if (manager.getNotificationChannel(channel) != null) return true;
        if (!CHANNEL_ID.equals(channel)) return false;
        manager.createNotificationChannel(new NotificationChannel(channel, CHANNEL_TITLE, priorityFromIntent(intent)));
        return true;
    }

    private static String boundNotificationBody(String body) {
        if (body == null || body.length() <= MAX_NOTIFICATION_BODY_LENGTH) return body;
        int end = MAX_NOTIFICATION_BODY_LENGTH;
        if (Character.isSurrogatePair(body.charAt(end - 1), body.charAt(end))) end--;
        return body.substring(0, end);
    }

    public static void onReceiveChannel(TermuxApiReceiver apiReceiver, final Context context, final Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceiveChannel");

        try {
            NotificationManager m = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            String channelId = intent.getStringExtra("id");
            String channelName = intent.getStringExtra("name");

            if (channelId == null || channelId.equals("")) {
                ResultReturner.returnData(apiReceiver, context, intent, out -> out.println("Channel id not specified."));
                return;
            }

            if (intent.getBooleanExtra("delete",false)) {
                m.deleteNotificationChannel(channelId);
                ResultReturner.returnData(apiReceiver, context, intent, out -> out.println("Deleted channel with id \""+channelId+"\"."));
                return;
            }

            if (channelName == null || channelName.equals("")) {
                ResultReturner.returnData(apiReceiver, context, intent, out -> out.println("Cannot create a channel without a name."));
                return;
            }

            NotificationChannel c = new NotificationChannel(channelId, channelName, priorityFromIntent(intent));
            m.createNotificationChannel(c);
            ResultReturner.returnData(apiReceiver, context, intent, out -> out.println("Created channel with id \""+channelId+"\" and name \""+channelName+"\"."));
        } catch (Exception e) {
            e.printStackTrace();
            ResultReturner.returnData(apiReceiver, context, intent, out -> out.println("Could not create/delete channel."));
        }
    }

    private static int priorityFromIntent(Intent intent) {
        String priorityExtra = intent.getStringExtra("priority");
        if (priorityExtra == null) priorityExtra = "default";
        int importance;
        switch (priorityExtra) {
            case "high":
            case "max":
                importance = NotificationManager.IMPORTANCE_HIGH;
                break;
            case "low":
                importance = NotificationManager.IMPORTANCE_LOW;
                break;
            case "min":
                importance = NotificationManager.IMPORTANCE_MIN;
                break;
            default:
                importance = NotificationManager.IMPORTANCE_DEFAULT;
        }
        return importance;
    }

    static Pair<Notification.Builder, String> buildNotification(final Context context, final Intent intent) {
        String channel = intent.getStringExtra("channel");
        return buildNotification(context, intent, channel == null ? CHANNEL_ID : channel, null);
    }

    // Legacy Notification.Builder priority setter preserves termux-notification --priority CLI behavior.
    @SuppressWarnings("deprecation")
    private static void applyLegacyPriority(Notification.Builder notification, Intent intent) {
        String priorityExtra = intent.getStringExtra("priority");
        if (priorityExtra == null) priorityExtra = "default";
        int priority = switch (priorityExtra) {
            case "high" -> Notification.PRIORITY_HIGH;
            case "low" -> Notification.PRIORITY_LOW;
            case "max" -> Notification.PRIORITY_MAX;
            case "min" -> Notification.PRIORITY_MIN;
            default -> Notification.PRIORITY_DEFAULT;
        };
        notification.setPriority(priority);
    }

    // Legacy Notification.Builder alert setters preserve termux-notification CLI fields and channel precedence.
    @SuppressWarnings("deprecation")
    private static void applyLegacyAlertOptions(Notification.Builder notification, String channel,
                                                int ledColor, int ledOnMs, int ledOffMs,
                                                long[] vibratePattern, boolean useSound) {
        if (ledColor != 0) {
            notification.setLights(ledColor, ledOnMs, ledOffMs);

            if (vibratePattern == null) {
                // Hack to make led work without vibrating.
                vibratePattern = new long[]{0};
            }
        }

        if (vibratePattern != null) {
            // Do not force the user to specify a delay first element, let it be 0.
            long[] vibrateArg = new long[vibratePattern.length + 1];
            System.arraycopy(vibratePattern, 0, vibrateArg, 1, vibratePattern.length);
            notification.setVibrate(vibrateArg);
        }

        if (useSound) notification.setSound(Settings.System.DEFAULT_NOTIFICATION_URI);

        // As in Compat, the channel takes precedence over legacy per-notification alert values.
        if (!channel.isEmpty()) {
            notification.setSound(null).setDefaults(0).setLights(0, 0, 0).setVibrate(null);
        }
    }

    private static Pair<Notification.Builder, String> buildNotification(Context context, Intent intent,
                                                                        String channel, String body) {
        String title = intent.getStringExtra("title");

        String lightsArgbExtra = intent.getStringExtra("led-color");

        int ledColor = 0;

        if (lightsArgbExtra != null) {
            try {
                ledColor = Integer.parseInt(lightsArgbExtra, 16) | 0xff000000;
            } catch (NumberFormatException e) {
                Logger.logError(LOG_TAG, "Invalid LED color format! Ignoring!");
            }
        }

        int ledOnMs = intent.getIntExtra("led-on", 800);
        int ledOffMs = intent.getIntExtra("led-off", 800);

        long[] vibratePattern = intent.getLongArrayExtra("vibrate");
        boolean useSound = intent.getBooleanExtra("sound", false);
        boolean ongoing = intent.getBooleanExtra("ongoing", false);
        boolean alertOnce = intent.getBooleanExtra("alert-once", false);

        String actionExtra = intent.getStringExtra("action");

        final String notificationId = getNotificationId(intent);

        String groupKey = intent.getStringExtra("group");

        final Notification.Builder notification = new Notification.Builder(context, channel);
        notification.setSmallIcon(R.drawable.ic_event_note_black_24dp);
        notification.setColor(0xFF000000);
        notification.setContentTitle(title);
        applyLegacyPriority(notification, intent);
        notification.setOngoing(ongoing);
        notification.setOnlyAlertOnce(alertOnce);
        notification.setWhen(System.currentTimeMillis());
        notification.setShowWhen(true);


        String smallIconName = intent.getStringExtra("icon");
        if (smallIconName != null) {
            // TODO: Add prefix to all icons used by `NotificationAPI` to force keep only those icons when providing termux-api-app as a library.
            // TODO: Add new icons from https://fonts.google.com/icons | https://github.com/google/material-design-icons
            // Use `String.format()` so that resource shrinker does not remove icons used by `NotificationAPI` for release builds.
            // - https://web.archive.org/web/20250516083801/https://developer.android.com/build/shrink-code#keep-resources
            String smallIconResourceName = String.format("ic_%1s_black_24dp", smallIconName);
            Integer smallIconResourceId = null;
            try {
                // Dynamic drawable lookup by CLI --icon name requires getIdentifier().
                //noinspection DiscouragedApi
                smallIconResourceId = context.getResources().getIdentifier(smallIconResourceName, "drawable", context.getPackageName());
                if (smallIconResourceId == 0) {
                    smallIconResourceId = null;
                    Logger.logError(LOG_TAG, "Failed to find \"" + smallIconResourceName + "\" icon");
                }
            } catch (Exception e) {
                Logger.logError(LOG_TAG, "Failed to find \"" + smallIconResourceName + "\" icon: " + e.getMessage());
            }

            if (smallIconResourceId != null) {
                notification.setSmallIcon(smallIconResourceId);
            }
        }


        String imagePath = intent.getStringExtra("image-path");
        if (imagePath != null) {
            Bitmap myBitmap = decodeNotificationImage(imagePath);
            if (myBitmap != null) {
                notification.setLargeIcon(myBitmap)
                        .setStyle(new Notification.BigPictureStyle()
                                .bigPicture(Icon.createWithBitmap(myBitmap)));
            }
        }

        String styleType = intent.getStringExtra("type");
        if (Objects.equals(styleType, "media")) {
            String mediaPrevious = intent.getStringExtra("media-previous");
            String mediaPause = intent.getStringExtra("media-pause");
            String mediaPlay = intent.getStringExtra("media-play");
            String mediaNext = intent.getStringExtra("media-next");

            if (mediaPrevious != null && mediaPause != null && mediaPlay != null && mediaNext != null) {
                if (smallIconName == null) {
                    notification.setSmallIcon(android.R.drawable.ic_media_play);
                }

                PendingIntent previousIntent = createAction(context, mediaPrevious);
                PendingIntent pauseIntent = createAction(context, mediaPause);
                PendingIntent playIntent = createAction(context, mediaPlay);
                PendingIntent nextIntent = createAction(context, mediaNext);

                notification.addAction(actionBuilder(android.R.drawable.ic_media_previous, "previous", previousIntent).build());
                notification.addAction(actionBuilder(android.R.drawable.ic_media_pause, "pause", pauseIntent).build());
                notification.addAction(actionBuilder(android.R.drawable.ic_media_play, "play", playIntent).build());
                notification.addAction(actionBuilder(android.R.drawable.ic_media_next, "next", nextIntent).build());

                notification.setStyle(new Notification.MediaStyle()
                        .setShowActionsInCompactView(0, 1, 3));
            }
        }

        if (groupKey != null) notification.setGroup(groupKey);

        if (!TextUtils.isEmpty(body)) {
            notification.setContentText(body);
            Notification.Style style = notification.getStyle();
            if (body.contains("\n") && !(style instanceof Notification.BigPictureStyle)
                    && !(style instanceof Notification.MediaStyle)) {
                notification.setStyle(new Notification.BigTextStyle().bigText(body));
            }
        }

        applyLegacyAlertOptions(notification, channel, ledColor, ledOnMs, ledOffMs, vibratePattern, useSound);

        notification.setAutoCancel(true);

        if (actionExtra != null) {
            PendingIntent pi = createAction(context, actionExtra);
            notification.setContentIntent(pi);
        }

        for (int button = 1; button <= 3; button++) {
            String buttonText = intent.getStringExtra("button_text_" + button);
            String buttonAction = intent.getStringExtra("button_action_" + button);

            if (buttonText != null && buttonAction != null) {
                if (buttonAction.contains("$REPLY")) {
                    Notification.Action action = createReplyAction(context, intent,
                            button, buttonText, buttonAction, notificationId, ongoing ? body : null);
                    notification.addAction(action);
                } else {
                    PendingIntent pi = createAction(context, buttonAction);
                    notification.addAction(actionBuilder(android.R.drawable.ic_input_add, buttonText, pi).build());
                }
            }
        }

        String onDeleteActionExtra = intent.getStringExtra("on_delete_action");
        if (onDeleteActionExtra != null) {
            PendingIntent pi = createAction(context, onDeleteActionExtra);
            notification.setDeleteIntent(pi);
        }

        return new Pair<>(notification, notificationId);
    }

    static Bitmap decodeNotificationImage(String path) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(path, options);
        if (options.outWidth <= 0 || options.outHeight <= 0) return null;

        int maxSide = Math.max(options.outWidth, options.outHeight);
        options.inSampleSize = 1;
        while ((maxSide - 1) / options.inSampleSize >= MAX_IMAGE_SIDE) options.inSampleSize *= 2;
        options.inJustDecodeBounds = false;
        return BitmapFactory.decodeFile(path, options);
    }

    private static String getNotificationId(Intent intent) {
        String id = intent.getStringExtra("id");
        if (id == null) id = UUID.randomUUID().toString();
        return id;
    }

    public static void onReceiveRemoveNotification(TermuxApiReceiver apiReceiver, final Context context, final Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceiveRemoveNotification");

        ResultReturner.noteDone(apiReceiver, context, intent);
        String notificationId = intent.getStringExtra("id");
        if (notificationId != null) {
            NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            manager.cancel(notificationId, 0);
        }
    }

    private static Notification.Action.Builder actionBuilder(int icon, String title, PendingIntent pendingIntent) {
        return new Notification.Action.Builder(Icon.createWithResource("", icon), title, pendingIntent);
    }

    private static Notification.Action createReplyAction(Context context, Intent intent, int buttonNum,
                                                         String buttonText, String buttonAction,
                                                         String notificationId, String body) {
        RemoteInput remoteInput = new RemoteInput.Builder(KEY_TEXT_REPLY)
                .setLabel(buttonText)
                .build();

        Intent replyIntent = getMessageReplyIntent(intent, buttonNum, buttonAction, notificationId, body);

        // Build a PendingIntent for the reply action to trigger.
        PendingIntent replyPendingIntent =
                PendingIntent.getBroadcast(context,
                        buttonNum,
                        replyIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);

        // Create the reply action and add the remote input.
        return actionBuilder(R.drawable.ic_event_note_black_24dp, buttonText, replyPendingIntent)
                        .addRemoteInput(remoteInput)
                        .build();
    }

    private static Intent getMessageReplyIntent(Intent oldIntent, int buttonNum,
                                                String buttonAction, String notificationId, String body) {
        Intent replyIntent = new Intent(oldIntent);
        Bundle extras = replyIntent.getExtras();
        if (extras != null) {
            for (String key : extras.keySet()) {
                if (key.startsWith("api_server_")) replyIntent.removeExtra(key);
            }
        }
        replyIntent.removeExtra("socket_output");
        replyIntent.removeExtra("socket_input");
        replyIntent.removeExtra("__return_data_called");
        replyIntent.setClipData(null);
        return replyIntent
                .setClassName(TermuxConstants.TERMUX_API_PACKAGE_NAME, TermuxAPIConstants.TERMUX_API_RECEIVER_NAME)
                .setIdentifier(notificationId + ":" + buttonNum)
                .putExtra("api_method", "NotificationReply")
                .putExtra("id", notificationId)
                .putExtra(EXTRA_REPLY_ACTION, buttonAction)
                .putExtra(EXTRA_NOTIFICATION_BODY, body);
    }


    static private CharSequence getMessageText(Intent intent) {
        Bundle remoteInput = RemoteInput.getResultsFromIntent(intent);
        if (remoteInput != null) {
            return remoteInput.getCharSequence(KEY_TEXT_REPLY);
        }
        return null;
    }

    /**
     * Executes a notification reply action with the reply text bound to shell parameter {@code REPLY}
     * via positional argv ({@code sh -c 'REPLY=$1; shift; <action>' _ <reply>}) instead of string
     * interpolation so reply text can never become shell syntax.
     *
     * <p>Breaking change from upstream string interpolation: unquoted {@code $REPLY} undergoes
     * standard POSIX word splitting and pathname expansion (globbing). Reply templates should quote
     * {@code "$REPLY"} (for example, {@code send-msg "$REPLY"}) to pass multiword replies and
     * wildcards as a single literal argument.
     */
    public static void onReceiveReplyToNotification(TermuxApiReceiver termuxApiReceiver,
                                                    Context context, Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceiveReplyToNotification");

        CharSequence reply = getMessageText(intent);

        String action = intent.getStringExtra(EXTRA_REPLY_ACTION);
        if (action == null) {
            action = intent.getStringExtra("action");
        }

        if (action != null) {
            try {
                PendingIntent pendingAction = reply != null
                        ? createAction(context, "REPLY=$1; shift; " + action, "_", reply.toString())
                        : createAction(context, action);
                pendingAction.send();
            } catch (PendingIntent.CanceledException e) {
                Logger.logError(LOG_TAG, "CanceledException when performing action: " + action);
            }
        }

        String notificationId = intent.getStringExtra("id");
        if (notificationId == null) return;

        boolean ongoing = intent.getBooleanExtra("ongoing", false);
        NotificationManager notificationManager = context.getSystemService(NotificationManager.class);
        if (ongoing) {
            // Re-issue the new notification to clear the spinner
            String channel = resolveChannel(intent);
            if (!ensureChannel(notificationManager, intent, channel)) {
                Logger.logError(LOG_TAG, "Notification channel does not exist: " + channel);
                return;
            }
            String body = boundNotificationBody(intent.getStringExtra(EXTRA_NOTIFICATION_BODY));
            Notification notification = buildNotification(context, intent, channel, body).first.build();
            notificationManager.notify(notificationId, 0, notification);
        } else {
            // Cancel the notification
            notificationManager.cancel(notificationId, 0);
        }
    }

    static Intent createExecuteIntent(String action, String... extraArguments) {
        ExecutionCommand executionCommand = new ExecutionCommand();
        executionCommand.executableUri = new Uri.Builder().scheme(TERMUX_SERVICE.URI_SCHEME_SERVICE_EXECUTE).path(BIN_SH).build();
        String[] arguments = new String[2 + extraArguments.length];
        arguments[0] = "-c";
        arguments[1] = action;
        System.arraycopy(extraArguments, 0, arguments, 2, extraArguments.length);
        executionCommand.arguments = arguments;
        executionCommand.runner = ExecutionCommand.Runner.APP_SHELL.getName();

        // Create execution intent with the action TERMUX_SERVICE#ACTION_SERVICE_EXECUTE to be sent to the TERMUX_SERVICE
        Intent executionIntent = new Intent(TERMUX_SERVICE.ACTION_SERVICE_EXECUTE, executionCommand.executableUri);
        executionIntent.setClassName(TermuxConstants.TERMUX_PACKAGE_NAME, TermuxConstants.TERMUX_APP.TERMUX_SERVICE_NAME);
        executionIntent.putExtra(TERMUX_SERVICE.EXTRA_ARGUMENTS, executionCommand.arguments);
        executionIntent.putExtra(TERMUX_SERVICE.EXTRA_RUNNER, executionCommand.runner);
        return executionIntent;
    }

    /**
     * Creates a service {@link PendingIntent} executing {@code action} with {@code sh -c} plus any
     * positional {@code extraArguments} passed out-of-band in argv (e.g. {@code "_", replyText} so
     * templates can safely reference {@code "$REPLY"} without shell interpolation).
     */
    static PendingIntent createAction(final Context context, String action, String... extraArguments) {
        Intent executeIntent = createExecuteIntent(action, extraArguments);
        // PendingIntent identity ignores extras, including the shell command.
        executeIntent.setIdentifier(UUID.randomUUID().toString());
        return PendingIntent.getService(context, 0, executeIntent, PendingIntent.FLAG_IMMUTABLE);
    }
}
