package com.termux.api;

import android.Manifest;
import android.app.AppOpsManager;
import android.app.Application;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.RemoteInput;
import android.content.BroadcastReceiver;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.ComponentInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Bundle;
import android.os.Looper;
import android.os.Process;
import android.provider.Settings;

import com.termux.api.activities.TermuxApiPermissionActivity;
import com.termux.api.apis.NotificationListAPI;
import com.termux.api.settings.activities.TermuxAPISettingsActivity;
import com.termux.api.util.ResultReturner;
import com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_SERVICE;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowToast;

import java.io.ByteArrayInputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = TermuxApiReceiverTest.CommandIO.class)
public class TermuxApiReceiverTest {
    private final Application app = RuntimeEnvironment.getApplication();

    @Test public void manifestSharesTermuxUidAndAllComponentsLoad() throws Exception {
        PackageManager pm = app.getPackageManager();
        PackageInfo info = pm.getPackageInfo("com.termux.api", PackageManager.GET_ACTIVITIES
            | PackageManager.GET_RECEIVERS | PackageManager.GET_SERVICES | PackageManager.GET_PROVIDERS);
        assertEquals("com.termux", info.sharedUserId);
        assertFalse(pm.getReceiverInfo(new ComponentName(app, TermuxApiReceiver.class), 0).exported);
        for (ComponentInfo[] components : new ComponentInfo[][] {
                info.activities, info.receivers, info.services, info.providers }) {
            for (ComponentInfo component : components) {
                String name = component instanceof ActivityInfo activity && activity.targetActivity != null
                    ? activity.targetActivity : component.name;
                Class.forName(name, false, app.getClassLoader()).getConstructor();
            }
        }
    }

    // Replace just the CLI socket transport. Run the receiver, handlers and result writers.
    @Implements(value = ResultReturner.class, isInAndroidSdk = false)
    public static class CommandIO {
        static Object lastOwner;
        static String stdin;
        static String stdout;
        static boolean deferOnFinished;
        static Runnable lastOnFinished;

        @Implementation protected static void returnData(BroadcastReceiver receiver, Context context, Intent intent,
                ResultReturner.ResultWriter writer, Runnable onFinished) throws Exception {
            lastOwner = receiver != null ? receiver : context;
            lastOnFinished = onFinished;
            if (writer instanceof ResultReturner.WithInput input) {
                input.setInput(new ByteArrayInputStream(stdin.getBytes(StandardCharsets.UTF_8)));
            }
            StringWriter output = new StringWriter();
            if (writer != null) writer.writeResult(new PrintWriter(output));
            stdout = output.toString();
            if (onFinished != null && !deferOnFinished) {
                onFinished.run();
            }
        }
    }

    private String dispatch(String method, Intent extras, String input) {
        CommandIO.stdin = input;
        CommandIO.stdout = null;
        new TermuxApiReceiver().onReceive(app, extras.putExtra("api_method", method));
        shadowOf(Looper.getMainLooper()).idle();
        assertNotNull(method, CommandIO.stdout);
        return CommandIO.stdout;
    }

    @Test public void clipboardRoundTripPreservesWhitespace() {
        String text = "  Fold\n";
        dispatch("Clipboard", new Intent().putExtra("api_version", "2").putExtra("set", true), text);
        assertTrue(app.getSystemService(ClipboardManager.class).hasPrimaryClip());
        assertEquals(text, dispatch("Clipboard", new Intent().putExtra("api_version", "2"), ""));
    }

    // Robolectric requires sendStickyBroadcast() to populate sticky ACTION_BATTERY_CHANGED broadcasts.
    @SuppressWarnings("deprecation")
    private void sendStickyBatteryBroadcast(Intent intent) {
        app.sendStickyBroadcast(intent);
    }

    @Test public void batteryStatusWritesJson() throws Exception {
        sendStickyBatteryBroadcast(new Intent(Intent.ACTION_BATTERY_CHANGED)
            .putExtra(BatteryManager.EXTRA_TEMPERATURE, 255)
            .putExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_CHARGING)
            .putExtra(BatteryManager.EXTRA_PLUGGED, BatteryManager.BATTERY_PLUGGED_USB));
        JSONObject battery = new JSONObject(dispatch("BatteryStatus", new Intent(), ""));
        assertEquals(25.5, battery.getDouble("temperature"), 0.0);
        assertEquals("CHARGING", battery.getString("status"));
        assertEquals("PLUGGED_USB", battery.getString("plugged"));
    }

    @Test public void toastDisplaysStdin() {
        dispatch("Toast", new Intent(), "From the terminal");
        assertEquals("From the terminal", ShadowToast.getTextOfLatestToast());
    }

    @Test public void brightnessOpensWriteSettingsInANewTaskWithoutAnActivityContext() throws Exception {
        shadowOf(app.getSystemService(AppOpsManager.class)).setMode(
            AppOpsManager.OPSTR_WRITE_SETTINGS, Process.myUid(), app.getPackageName(), AppOpsManager.MODE_IGNORED);
        assertFalse(Settings.System.canWrite(app));
        CommandIO.lastOwner = null;
        CommandIO.stdout = null;
        CommandIO.lastOnFinished = null;
        CommandIO.deferOnFinished = true;
        try {
            TermuxApiReceiver receiver = new TermuxApiReceiver();
            receiver.onReceive(app, new Intent().putExtra("api_method", "Brightness"));

            assertSame("Brightness denial must pass receiver as ResultReturner owner", receiver, CommandIO.lastOwner);
            assertNotNull(CommandIO.stdout);
            assertTrue(new JSONObject(CommandIO.stdout).getString("error").contains(Manifest.permission.WRITE_SETTINGS));
            assertNull("Settings must not launch before ResultReturner completion callback runs",
                shadowOf(app).getNextStartedActivity());
            assertNotNull("Brightness denial must supply an onFinished callback", CommandIO.lastOnFinished);

            CommandIO.lastOnFinished.run();
            shadowOf(Looper.getMainLooper()).idle();

            // Must NOT launch TermuxApiPermissionActivity; must launch ACTION_MANAGE_WRITE_SETTINGS with package URI directly.
            Intent settings = shadowOf(app).getNextStartedActivity();
            assertNotNull("WRITE_SETTINGS activity was not launched", settings);
            assertEquals(Settings.ACTION_MANAGE_WRITE_SETTINGS, settings.getAction());
            assertEquals(Uri.parse("package:" + app.getPackageName()), settings.getData());
            assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK, settings.getFlags() & Intent.FLAG_ACTIVITY_NEW_TASK);
            assertNull("Must not launch extra runtime permission activity for WRITE_SETTINGS",
                shadowOf(app).getNextStartedActivity());
        } finally {
            CommandIO.deferOnFinished = false;
        }
    }

    // R13-12: Null intent returns cleanly; missing/unknown api_method returns receiver-owned JSON error
    @Test public void r13_12_nullMissingAndUnknownApiMethodHandledWithoutHanging() throws Exception {
        CommandIO.lastOwner = null;
        CommandIO.stdout = null;
        TermuxApiReceiver receiver = new TermuxApiReceiver();
        receiver.onReceive(app, null);
        assertNull("Null intent must return cleanly without invoking ResultReturner", CommandIO.stdout);

        receiver.onReceive(app, new Intent());
        assertSame(receiver, CommandIO.lastOwner);
        assertTrue(new JSONObject(CommandIO.stdout).getString("error").contains("Missing 'api_method'"));

        CommandIO.lastOwner = null;
        CommandIO.stdout = null;
        receiver.onReceive(app, new Intent().putExtra("api_method", "NoSuchApiMethod"));
        assertSame(receiver, CommandIO.lastOwner);
        assertTrue(new JSONObject(CommandIO.stdout).getString("error").contains("NoSuchApiMethod"));
    }

    // R13-13: NotificationList checks NotificationManager.isNotificationListenerAccessGranted and returns JSON error before settings
    @Test public void r13_13_notificationListUsesNotificationManagerAndRepliesOnDenial() throws Exception {
        ComponentName cn = new ComponentName(app, NotificationListAPI.NotificationService.class);
        // Even with a forged Settings.Secure substring, NotificationManager access check is authoritative.
        Settings.Secure.putString(app.getContentResolver(), "enabled_notification_listeners", cn.flattenToString());
        NotificationManager nm = app.getSystemService(NotificationManager.class);
        shadowOf(nm).setNotificationListenerAccessGranted(cn, false);

        CommandIO.lastOwner = null;
        CommandIO.stdout = null;
        CommandIO.lastOnFinished = null;
        CommandIO.deferOnFinished = true;
        try {
            TermuxApiReceiver receiver = new TermuxApiReceiver();
            receiver.onReceive(app, new Intent().putExtra("api_method", "NotificationList"));

            assertSame(receiver, CommandIO.lastOwner);
            assertTrue(new JSONObject(CommandIO.stdout).getString("error").contains("Notification Access"));
            assertNull("Notification settings must not launch before ResultReturner completion callback runs",
                shadowOf(app).getNextStartedActivity());
            assertNotNull("NotificationList denial must supply an onFinished callback", CommandIO.lastOnFinished);

            CommandIO.lastOnFinished.run();
            shadowOf(Looper.getMainLooper()).idle();

            Intent settings = shadowOf(app).getNextStartedActivity();
            assertNotNull(settings);
            assertEquals(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS, settings.getAction());
            assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK, settings.getFlags() & Intent.FLAG_ACTIVITY_NEW_TASK);
        } finally {
            CommandIO.deferOnFinished = false;
        }
    }

    // R13-14: Runtime permission denial from TermuxApiReceiver passes receiver as resultOwner for goAsync()
    @Test public void r13_14_runtimePermissionDenialPassesReceiverAsResultOwner() throws Exception {
        shadowOf(app).denyPermissions(Manifest.permission.CAMERA);
        CommandIO.lastOwner = null;
        CommandIO.stdout = null;
        TermuxApiReceiver receiver = new TermuxApiReceiver();
        receiver.onReceive(app, new Intent().putExtra("api_method", "CameraPhoto"));

        assertSame("Permission denial must pass TermuxApiReceiver as ResultReturner owner", receiver, CommandIO.lastOwner);
        assertTrue(new JSONObject(CommandIO.stdout).getString("error").contains(Manifest.permission.CAMERA));
        Intent permActivity = shadowOf(app).getNextStartedActivity();
        assertNotNull(permActivity);
        assertEquals(TermuxApiPermissionActivity.class.getName(), permActivity.getComponent().getClassName());
    }

    // R13-16, R13-17, R13-20: Manifest hardening (allowBackup, exported, TransparentTheme/noHistory, KeepAliveService, dead permissions)
    @Test public void r13_16_17_20_manifestHardeningAndDeadComponentsRemoved() throws Exception {
        PackageManager pm = app.getPackageManager();
        PackageInfo info = pm.getPackageInfo("com.termux.api", PackageManager.GET_ACTIVITIES
            | PackageManager.GET_SERVICES | PackageManager.GET_PERMISSIONS);

        assertEquals("allowBackup must be false", 0, info.applicationInfo.flags & ApplicationInfo.FLAG_ALLOW_BACKUP);

        ActivityInfo settingsInfo = pm.getActivityInfo(new ComponentName(app, TermuxAPISettingsActivity.class), 0);
        assertFalse("TermuxAPISettingsActivity must not be exported", settingsInfo.exported);

        ActivityInfo permInfo = pm.getActivityInfo(new ComponentName(app, TermuxApiPermissionActivity.class), 0);
        assertEquals("TermuxApiPermissionActivity must not set noHistory", 0, permInfo.flags & ActivityInfo.FLAG_NO_HISTORY);
        assertEquals("TermuxApiPermissionActivity must use TransparentTheme", R.style.TransparentTheme, permInfo.theme);

        // R13-17: KeepAliveService deleted from code and manifest
        assertThrows(ClassNotFoundException.class, () -> Class.forName("com.termux.api.KeepAliveService"));
        for (var service : info.services) {
            assertFalse("KeepAliveService must not remain in manifest", service.name.endsWith("KeepAliveService"));
        }

        // R13-20: dead permissions remain removed; RECEIVE_BOOT_COMPLETED is required by JobSchedulerAPI.setPersisted().
        Set<String> requested = new HashSet<>(Arrays.asList(info.requestedPermissions));
        assertTrue("JobSchedulerAPI.setPersisted() requires RECEIVE_BOOT_COMPLETED",
            requested.contains("android.permission.RECEIVE_BOOT_COMPLETED"));
        for (String deadPerm : new String[]{
            "android.permission.READ_PRIVILEGED_PHONE_STATE",
            "android.permission.REQUEST_DELETE_PACKAGES",
            "android.permission.REQUEST_INSTALL_PACKAGES",
            "android.permission.DUMP",
            "android.permission.PACKAGE_USAGE_STATS"
        }) {
            assertFalse("Dead permission must be removed: " + deadPerm, requested.contains(deadPerm));
        }
    }

    @Test public void notificationUsesNamedIconAndStdin() {
        dispatch("Notification", new Intent().putExtra("icon", "alarm"), "Wake up");
        Notification notification = app.getSystemService(NotificationManager.class)
            .getActiveNotifications()[0].getNotification();
        assertEquals("Wake up", notification.extras.getString(Notification.EXTRA_TEXT));
        assertEquals(R.drawable.ic_alarm_black_24dp, notification.getSmallIcon().getResId());
    }

    @Test public void notificationUsesExpandedTextForMultilineStdin() {
        String body = "First line\nSecond line";
        dispatch("Notification", new Intent(), body);
        Notification notification = app.getSystemService(NotificationManager.class)
            .getActiveNotifications()[0].getNotification();
        assertEquals(Notification.BigTextStyle.class.getName(), notification.extras.getString(Notification.EXTRA_TEMPLATE));
        assertEquals(body, notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString());
    }

    @Test public void notificationReplyRunsTheActionAndOnlyKeepsOngoingNotifications() {
        NotificationManager manager = app.getSystemService(NotificationManager.class);
        for (boolean ongoing : new boolean[]{true, false}) {
            dispatch("Notification", new Intent().putExtra("id", "reply")
                .putExtra("ongoing", ongoing)
                .putExtra("button_text_1", "Reply")
                .putExtra("button_action_1", "say \"$REPLY\""), "");
            Notification notification = manager.getActiveNotifications()[0].getNotification();
            Notification.Action action = notification.actions[0];
            Intent reply = new Intent(shadowOf(action.actionIntent).getSavedIntent());
            Bundle results = new Bundle();
            results.putCharSequence(action.getRemoteInputs()[0].getResultKey(), "Hello");
            RemoteInput.addResultsToIntent(action.getRemoteInputs(), reply, results);

            new TermuxApiReceiver().onReceive(app, reply);
            Intent command = shadowOf(app).getNextStartedService();
            assertNotNull(command);
            assertArrayEquals(new String[]{"-c", "REPLY=$1; shift; say \"$REPLY\"", "_", "Hello"},
                command.getStringArrayExtra(TERMUX_SERVICE.EXTRA_ARGUMENTS));
            assertEquals(ongoing ? 1 : 0, manager.getActiveNotifications().length);
        }
    }
}
