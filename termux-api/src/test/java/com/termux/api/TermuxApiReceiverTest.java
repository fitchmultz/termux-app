package com.termux.api;

import android.app.AppOpsManager;
import android.app.Application;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.RemoteInput;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ComponentInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.BatteryManager;
import android.os.Bundle;
import android.os.Looper;
import android.os.Process;
import android.provider.Settings;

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
        static String stdin;
        static String stdout;

        @Implementation protected static void returnData(Object context, Intent intent,
                ResultReturner.ResultWriter writer) throws Exception {
            if (writer instanceof ResultReturner.WithInput input) {
                input.setInput(new ByteArrayInputStream(stdin.getBytes(StandardCharsets.UTF_8)));
            }
            StringWriter output = new StringWriter();
            if (writer != null) writer.writeResult(new PrintWriter(output));
            stdout = output.toString();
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

    @Test public void batteryStatusWritesJson() throws Exception {
        app.sendStickyBroadcast(new Intent(Intent.ACTION_BATTERY_CHANGED)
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

    @Test public void brightnessOpensWriteSettingsInANewTaskWithoutAnActivityContext() {
        shadowOf(app.getSystemService(AppOpsManager.class)).setMode(
            AppOpsManager.OPSTR_WRITE_SETTINGS, Process.myUid(), app.getPackageName(), AppOpsManager.MODE_IGNORED);
        assertFalse(Settings.System.canWrite(app));
        new TermuxApiReceiver().onReceive(app, new Intent().putExtra("api_method", "Brightness"));

        Intent settings = shadowOf(app).getNextStartedActivity();
        while (settings != null && !Settings.ACTION_MANAGE_WRITE_SETTINGS.equals(settings.getAction())) {
            settings = shadowOf(app).getNextStartedActivity();
        }
        assertNotNull("WRITE_SETTINGS activity was not launched", settings);
        assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK, settings.getFlags() & Intent.FLAG_ACTIVITY_NEW_TASK);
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
