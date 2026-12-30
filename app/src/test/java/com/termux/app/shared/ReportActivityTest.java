package com.termux.app.shared;

import android.Manifest;
import android.app.Activity;
import android.app.AppOpsManager;
import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.os.Environment;
import android.provider.Settings;

import androidx.recyclerview.widget.RecyclerView;

import com.termux.shared.R;
import com.termux.shared.activities.ReportActivity;
import com.termux.shared.data.DataUtils;
import com.termux.shared.models.ReportInfo;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.fakes.RoboMenuItem;
import org.robolectric.shadows.ShadowEnvironment;
import org.robolectric.shadows.ShadowLog;

import java.io.File;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.nio.file.Files;
import java.util.Arrays;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class)
public class ReportActivityTest {
    private static final String REPORT_PATH = ReportActivity.class.getCanonicalName() + ".EXTRA_REPORT_INFO_OBJECT_FILE_PATH";

    @Implements(Environment.class)
    public static class ExternalStorage extends ShadowEnvironment {
        @Implementation
        protected static boolean isExternalStorageManager() {
            // Robolectric's primary volume list is empty; use the platform's path-specific check.
            return Environment.isExternalStorageManager(Environment.getExternalStorageDirectory());
        }
    }

    @Test
    @Config(shadows = ExternalStorage.class)
    public void externalSaveRechecksAllFilesAccessWhenReturningFromSettings() throws IOException {
        Context app = RuntimeEnvironment.getApplication();
        File storage = Environment.getExternalStorageDirectory().getCanonicalFile();
        ShadowEnvironment.setExternalStorageDirectory(storage.toPath());
        AppOpsManager ops = app.getSystemService(AppOpsManager.class);
        String op = AppOpsManager.permissionToOp(Manifest.permission.MANAGE_EXTERNAL_STORAGE);
        int uid = app.getApplicationInfo().uid;
        shadowOf(ops).setMode(op, uid, app.getPackageName(), AppOpsManager.MODE_IGNORED);
        File destination = new File(storage, "report.md");
        Files.writeString(destination.toPath(), "Before");
        ReportInfo report = new ReportInfo("test", "ReportActivityTest", "Export");
        report.setReportString("After");
        report.setReportSaveFileLabelAndPath("Report", destination.getAbsolutePath());
        Intent intent = ReportActivity.newInstance(app, report).contentIntent;
        try (ActivityController<ReportActivity> controller = Robolectric.buildActivity(ReportActivity.class, intent).setup()) {
            ReportActivity activity = controller.get();
            activity.onOptionsItemSelected(new RoboMenuItem(R.id.menu_item_save_report_to_file));
            Intent settings = shadowOf(activity).getNextStartedActivityForResult().intent;
            assertEquals(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, settings.getAction());
            shadowOf(activity).receiveResult(settings, Activity.RESULT_CANCELED, null);
            assertEquals("Before", Files.readString(destination.toPath()));
            assertNull(shadowOf(activity).getNextStartedActivityForResult());

            activity.onOptionsItemSelected(new RoboMenuItem(R.id.menu_item_save_report_to_file));
            settings = shadowOf(activity).getNextStartedActivityForResult().intent;
            shadowOf(ops).setMode(op, uid, app.getPackageName(), AppOpsManager.MODE_ALLOWED);
            shadowOf(activity).receiveResult(settings, Activity.RESULT_CANCELED, null);
            assertEquals("After", Files.readString(destination.toPath()));
        } finally {
            Files.deleteIfExists(destination.toPath());
        }
    }

    @Test
    public void fileBackedReportSurvivesRecreationAndIsDeletedOnFinalDismissal() throws IOException {
        Context context = RuntimeEnvironment.getApplication();
        char[] payload = new char[DataUtils.TRANSACTION_SIZE_LIMIT_IN_BYTES + 1];
        Arrays.fill(payload, 'x');
        String contents = "Report start\n\n" + new String(payload) + "\n\nReport end";
        ReportInfo report = new ReportInfo("test", "ReportActivityTest", "Large report");
        report.setReportString(contents);
        File savedReport = new File(context.getCacheDir(), "saved-report.md");
        report.setReportSaveFileLabelAndPath("Report", savedReport.getAbsolutePath());

        ReportActivity.NewInstanceResult intents = ReportActivity.newInstance(context, report);
        assertNotNull("Report creation failed: " + ShadowLog.getLogs(), intents.contentIntent);
        assertNotNull("Large reports must use file transport", intents.deleteIntent);
        File backingFile = new File(intents.contentIntent.getStringExtra(REPORT_PATH));
        assertTrue(backingFile.isFile());

        ActivityController<ReportActivity> controller =
            Robolectric.buildActivity(ReportActivity.class, intents.contentIntent).setup();
        try {
            ReportActivity original = controller.get();
            assertReportContents(original, contents, savedReport);

            controller.recreate();

            ReportActivity replacement = controller.get();
            assertNotSame(original, replacement);
            assertTrue("Recreation must retain the report for its replacement", backingFile.isFile());
            assertReportContents(replacement, contents, savedReport);
            replacement.getOnBackPressedDispatcher().onBackPressed();
            assertTrue(replacement.isFinishing());
        } finally {
            controller.pause().stop().destroy();
            Files.deleteIfExists(savedReport.toPath());
        }

        assertFalse("Final dismissal must delete the backing file", backingFile.exists());
    }

    @Test
    public void fileBackedReportsWithTheSameTimestampHaveIndependentContentsAndCleanup() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        ReportInfo report = new ReportInfo("test", "ReportActivityTest", "Same timestamp");
        String body = "x".repeat(DataUtils.TRANSACTION_SIZE_LIMIT_IN_BYTES);
        report.setReportString("first\n" + body);
        ReportActivity.NewInstanceResult first = ReportActivity.newInstance(context, report);
        report.setReportString("second\n" + body);
        ReportActivity.NewInstanceResult second = ReportActivity.newInstance(context, report);
        assertNotNull(first.contentIntent);
        assertNotNull(second.contentIntent);
        File firstFile = new File(first.contentIntent.getStringExtra(REPORT_PATH));
        File secondFile = new File(second.contentIntent.getStringExtra(REPORT_PATH));
        var receiver = new ReportActivity.ReportActivityBroadcastReceiver();
        try {
            assertNotEquals(firstFile, secondFile);
            assertTrue(firstFile.getName().matches("[A-Za-z0-9._-]+"));
            assertTrue(secondFile.getName().matches("[A-Za-z0-9._-]+"));
            assertTrue(readBody(firstFile).startsWith("first\n"));
            receiver.onReceive(context, first.deleteIntent);
            assertFalse(firstFile.exists());
            assertEquals("second\n" + body, readBody(secondFile));
        } finally {
            receiver.onReceive(context, second.deleteIntent);
            Files.deleteIfExists(firstFile.toPath());
            Files.deleteIfExists(secondFile.toPath());
        }
    }

    private static String readBody(File file) throws IOException, ClassNotFoundException {
        try (ObjectInputStream input = new ObjectInputStream(Files.newInputStream(file.toPath()))) {
            return ((ReportInfo) input.readObject()).reportString;
        }
    }

    private static void assertReportContents(ReportActivity activity, String contents, File savedReport)
        throws IOException {
        assertFalse("The report must open successfully", activity.isFinishing());
        assertEquals("Large report", activity.getSupportActionBar().getTitle());
        RecyclerView view = activity.findViewById(R.id.recycler_view);
        assertNotNull(view.getAdapter());
        assertTrue(view.getAdapter().getItemCount() > 0);

        Files.writeString(savedReport.toPath(), "Previous export");
        activity.onOptionsItemSelected(new RoboMenuItem(R.id.menu_item_save_report_to_file));
        assertEquals(contents, Files.readString(savedReport.toPath()));
    }
}
