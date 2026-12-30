package com.termux.shared.termux.crash;

import android.app.Application;
import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;

import com.termux.shared.android.AndroidUtils;
import com.termux.shared.crash.CrashHandler;
import com.termux.shared.file.FilePublicationTest;
import com.termux.shared.termux.TermuxConstants;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowNotificationManager;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = {
    FilePublicationTest.HostStat.class,
    TermuxCrashUtilsTest.StubDeviceInfoShadow.class
})
public class TermuxCrashUtilsTest {

    /** Library unit tests do not merge AAR string resources used by PhantomProcessUtils. */
    @Implements(value = AndroidUtils.class, isInAndroidSdk = false)
    public static class StubDeviceInfoShadow {
        @Implementation
        protected static String getDeviceInfoMarkdownString(Context context) {
            return "## Device Info\n- Model: Fold 8";
        }
    }

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    private static Context termuxContext() {
        Application app = RuntimeEnvironment.getApplication();
        PackageInfo info = new PackageInfo();
        info.packageName = TermuxConstants.TERMUX_PACKAGE_NAME;
        Shadows.shadowOf(app.getPackageManager()).installPackage(info);
        return new ContextWrapper(app) {
            @Override
            public String getPackageName() {
                return TermuxConstants.TERMUX_PACKAGE_NAME;
            }

            @Override
            public Context createPackageContext(String packageName, int flags) throws PackageManager.NameNotFoundException {
                if (TermuxConstants.TERMUX_PACKAGE_NAME.equals(packageName)) return this;
                return super.createPackageContext(packageName, flags);
            }
        };
    }

    @Test
    public void secondCrashPreservesPriorUnnotifiedCrashReport() throws Exception {
        File crashLog = new File(tempFolder.getRoot(), "crash_log.md");
        File backupLog = new File(tempFolder.getRoot(), "crash_log_backup.md");
        Context context = termuxContext();

        TermuxCrashUtils client1 = new TermuxCrashUtils(
            TermuxCrashUtils.TYPE.UNCAUGHT_EXCEPTION, crashLog.getAbsolutePath(), backupLog.getAbsolutePath());
        CrashHandler.logCrash(context, client1, Thread.currentThread(), new IllegalStateException("FIRST_CRASH_MARKER"));

        assertTrue(crashLog.isFile());
        String afterFirst = Files.readString(crashLog.toPath(), StandardCharsets.UTF_8);
        assertTrue(afterFirst.contains("FIRST_CRASH_MARKER"));

        TermuxCrashUtils client2 = new TermuxCrashUtils(
            TermuxCrashUtils.TYPE.UNCAUGHT_EXCEPTION, crashLog.getAbsolutePath(), backupLog.getAbsolutePath());
        CrashHandler.logCrash(context, client2, Thread.currentThread(), new RuntimeException("SECOND_CRASH_MARKER"));

        String afterSecond = Files.readString(crashLog.toPath(), StandardCharsets.UTF_8);
        assertTrue("Expected prior unnotified crash to be preserved in crash_log.md",
            afterSecond.contains("FIRST_CRASH_MARKER"));
        assertTrue("Expected second crash to be present in crash_log.md",
            afterSecond.contains("SECOND_CRASH_MARKER"));

        assertTrue("Expected backup file to preserve prior crash during onPreLogCrash",
            backupLog.isFile());
        String backupContent = Files.readString(backupLog.toPath(), StandardCharsets.UTF_8);
        assertTrue(backupContent.contains("FIRST_CRASH_MARKER"));
    }

    @Test
    public void zeroByteCrashLogIsDeletedWithoutWipingGoodBackup() throws Exception {
        // Secure deletion rejects symlinked ancestors, including macOS's /var temp-directory alias.
        File directory = tempFolder.getRoot().getCanonicalFile();
        File crashLog = new File(directory, "crash_log.md");
        File backupLog = new File(directory, "crash_log_backup.md");
        Files.writeString(crashLog.toPath(), "", StandardCharsets.UTF_8);
        Files.writeString(backupLog.toPath(), "GOOD_PREVIOUS_CRASH_BACKUP", StandardCharsets.UTF_8);

        Context context = termuxContext();
        TermuxCrashUtils.notifyAppCrashFromCrashLogFileInner(
            context, "Test", crashLog.getAbsolutePath(), backupLog.getAbsolutePath());

        assertFalse("Zero-byte crash log should be deleted", crashLog.exists());
        assertTrue("Existing backup must still exist", backupLog.isFile());
        assertEquals("GOOD_PREVIOUS_CRASH_BACKUP",
            Files.readString(backupLog.toPath(), StandardCharsets.UTF_8));

        ShadowNotificationManager shadowNm = Shadows.shadowOf(
            (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE));
        assertTrue("Zero-byte crash log must not post a notification", shadowNm.getAllNotifications().isEmpty());
    }

    @Test
    public void sendCrashReportNotificationDerivesSummaryAndBigTextWhenNotificationTextIsNullOrEmpty() {
        Context context = termuxContext();
        String markdownCrash = "## Crash Details\n\n### Crash Thread\n`main`\n\n### Crash Message\n```\n"
            + "java.lang.IllegalStateException: Terminal buffer overflow\n```\n\n### Stacktrace\n```\n"
            + "at com.termux.Test.run(Test.java:1)\n```";

        assertEquals("java.lang.IllegalStateException: Terminal buffer overflow",
            TermuxCrashUtils.deriveNotificationSummary(markdownCrash, "Termux Crash Report"));

        String longLine = "X".repeat(400);
        String bounded = TermuxCrashUtils.deriveNotificationSummary(longLine, "Fallback");
        assertTrue(bounded.length() <= 240);
        assertTrue(bounded.endsWith("..."));

        TermuxCrashUtils.sendCrashReportNotification(
            context, "Test", null, null, markdownCrash, true, false, null, false);

        ShadowNotificationManager shadowNm = Shadows.shadowOf(
            (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE));
        List<Notification> posted = shadowNm.getAllNotifications();
        assertEquals(1, posted.size());

        Notification notification = posted.get(0);
        CharSequence contentText = notification.extras.getCharSequence(Notification.EXTRA_TEXT);
        CharSequence bigText = notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT);
        assertNotNull("Expected non-null notification content text", contentText);
        assertNotNull("Expected non-null BigTextStyle text", bigText);
        assertTrue("Expected derived summary in EXTRA_TEXT, got: " + contentText,
            contentText.toString().contains("Terminal buffer overflow"));
        assertTrue("Expected derived summary in EXTRA_BIG_TEXT, got: " + bigText,
            bigText.toString().contains("Terminal buffer overflow"));
    }

    @Test
    public void deriveNotificationSummaryUsesLatestCrashAndMatchesBoldCrashMessageFormat() throws Exception {
        File crashLog = new File(tempFolder.getRoot(), "multi_crash_log.md");
        File backupLog = new File(tempFolder.getRoot(), "multi_crash_log_backup.md");
        Context context = termuxContext();

        // Generate two real CrashHandler reports (which use **Crash Message**: bold inline format).
        TermuxCrashUtils client1 = new TermuxCrashUtils(
            TermuxCrashUtils.TYPE.UNCAUGHT_EXCEPTION, crashLog.getAbsolutePath(), backupLog.getAbsolutePath());
        CrashHandler.logCrash(context, client1, Thread.currentThread(), new IllegalStateException("CRASH_A_OLDEST_MESSAGE"));

        TermuxCrashUtils client2 = new TermuxCrashUtils(
            TermuxCrashUtils.TYPE.UNCAUGHT_EXCEPTION, crashLog.getAbsolutePath(), backupLog.getAbsolutePath());
        CrashHandler.logCrash(context, client2, Thread.currentThread(), new RuntimeException("CRASH_B_LATEST_MESSAGE"));

        String combinedReport = Files.readString(crashLog.toPath(), StandardCharsets.UTF_8);
        assertTrue(combinedReport.contains("**Crash Message**:"));
        assertTrue(combinedReport.contains("CRASH_A_OLDEST_MESSAGE"));
        assertTrue(combinedReport.contains("CRASH_B_LATEST_MESSAGE"));

        String summary = TermuxCrashUtils.deriveNotificationSummary(combinedReport, "Termux Crash Report");
        assertEquals("CRASH_B_LATEST_MESSAGE", summary);

        // When the latest crash has a null message (**Crash Message**: -), fall back to the latest
        // crash's Stacktrace (not the older crash's message or stacktrace).
        TermuxCrashUtils client3 = new TermuxCrashUtils(
            TermuxCrashUtils.TYPE.UNCAUGHT_EXCEPTION, crashLog.getAbsolutePath(), backupLog.getAbsolutePath());
        CrashHandler.logCrash(context, client3, Thread.currentThread(), new NullPointerException());

        String threeCrashReport = Files.readString(crashLog.toPath(), StandardCharsets.UTF_8);
        String nullMsgSummary = TermuxCrashUtils.deriveNotificationSummary(threeCrashReport, "Termux Crash Report");
        assertTrue("Expected latest crash stacktrace summary, got: " + nullMsgSummary,
            nullMsgSummary.contains("NullPointerException"));
        assertFalse("Must not report older crash message, got: " + nullMsgSummary,
            nullMsgSummary.contains("CRASH_B_LATEST_MESSAGE"));

        // Non-CrashHandler reports containing a Markdown horizontal rule must not jump to a trailer.
        assertEquals("Real error",
            TermuxCrashUtils.deriveNotificationSummary("## Setup Error\n\nReal error\n\n---\n\nTrailer", "Title"));
    }
}
