package com.termux.shared.android;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Properties;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, manifest = Config.NONE)
public class AndroidUtilsTest {
    @Test public void crashReportSkipsPhantomDiagnosticsAndUsesPublicSecurityPatch() {
        AssertionError checkedDumpPermissions = new AssertionError("Checked dumpsys permissions");
        Context context = new ContextWrapper(RuntimeEnvironment.getApplication()) {
            @Override public PackageManager getPackageManager() {
                throw checkedDumpPermissions;
            }
        };
        String oldPatch = Build.VERSION.SECURITY_PATCH;
        ReflectionHelpers.setStaticField(Build.VERSION.class, "SECURITY_PATCH", "2026-12-05");
        try {
            String markdown = AndroidUtils.getDeviceInfoMarkdownString(context, false);
            assertTrue(markdown.contains(AndroidUtils.getPropertyMarkdown("SECURITY_PATCH", "2026-12-05")));
            assertFalse(markdown.contains("MAX_PHANTOM_PROCESSES"));
            assertFalse(markdown.contains("MONITOR_PHANTOM_PROCS"));
            assertFalse(markdown.contains("DEVICE_CONFIG_SYNC_DISABLED"));
            assertSame(checkedDumpPermissions, assertThrows(AssertionError.class,
                () -> AndroidUtils.getDeviceInfoMarkdownString(context, true)));
        } finally {
            ReflectionHelpers.setStaticField(Build.VERSION.class, "SECURITY_PATCH", oldPatch);
        }
    }

    @Test public void getpropReadsUtf8ClosesAndWaitsForTheChild() {
        GetpropProcess process = new GetpropProcess();
        Properties props = AndroidUtils.readSystemProperties(process);
        assertEquals("折りたたみ", props.getProperty("ro.product.model"));
        assertNull(props.getProperty("empty"));
        assertTrue(process.closed);
        assertTrue(process.waited);
        assertTrue(process.destroyed);
    }

    @Test public void getpropCleansUpWhenReadingFailsOrWaitingIsInterrupted() {
        GetpropProcess failedRead = new GetpropProcess();
        failedRead.readFails = true;
        assertTrue(AndroidUtils.readSystemProperties(failedRead).isEmpty());
        assertTrue(failedRead.closed);
        assertTrue(failedRead.destroyed);

        GetpropProcess interrupted = new GetpropProcess();
        interrupted.waitInterrupted = true;
        try {
            AndroidUtils.readSystemProperties(interrupted);
            assertTrue(interrupted.waited);
            assertTrue(Thread.currentThread().isInterrupted());
            assertTrue(interrupted.closed);
            assertTrue(interrupted.destroyed);
        } finally {
            Thread.interrupted();
        }
    }

    @Test public void foreignPackageDoesNotReportCurrentSelinuxContextsOrNullSeInfo() {
        Context context = RuntimeEnvironment.getApplication();
        PackageInfo other = new PackageInfo();
        other.packageName = "com.example.foreign";
        other.applicationInfo = new ApplicationInfo();
        other.applicationInfo.packageName = other.packageName;
        ReflectionHelpers.setField(other.applicationInfo, "seInfoUser", ":complete");
        shadowOf(context.getPackageManager()).installPackage(other);

        String markdown = AndroidUtils.getAppInfoMarkdownString(context, other.packageName);
        assertNotNull(markdown);
        assertTrue(markdown.contains(AndroidUtils.getPropertyMarkdown("SE_INFO", null)));
        assertFalse(markdown.contains("SE_PROCESS_CONTEXT"));
        assertFalse(markdown.contains("SE_FILE_CONTEXT"));

        String own = AndroidUtils.getAppInfoMarkdownString(context, context.getPackageName());
        assertTrue(own.contains("SE_PROCESS_CONTEXT"));
        assertTrue(own.contains("SE_FILE_CONTEXT"));
    }

    @Test public void allTimestampsStayAsciiUnderNonLatinDefaultLocale() {
        Locale original = Locale.getDefault(Locale.Category.FORMAT);
        Locale.setDefault(Locale.Category.FORMAT, Locale.forLanguageTag("ar-EG-u-nu-arab"));
        try {
            String date = "[0-9]{4}-[0-9]{2}-[0-9]{2}";
            assertTrue(AndroidUtils.getCurrentTimeStamp().matches(date + " [0-9]{2}:[0-9]{2}:[0-9]{2} UTC"));
            assertTrue(AndroidUtils.getCurrentMilliSecondUTCTimeStamp().matches(date + " [0-9]{2}:[0-9]{2}:[0-9]{2}\\.[0-9]{3} UTC"));
            assertTrue(AndroidUtils.getCurrentMilliSecondLocalTimeStamp().matches(date + "_[0-9]{2}\\.[0-9]{2}\\.[0-9]{2}\\.[0-9]{3}"));
        } finally {
            Locale.setDefault(Locale.Category.FORMAT, original);
        }
    }

    private static class GetpropProcess extends Process {
        boolean readFails, waitInterrupted, closed, waited, destroyed;

        @Override public InputStream getInputStream() {
            InputStream output = new ByteArrayInputStream("""
                [ro.product.model]: [折りたたみ]
                ignored
                [empty]: []
                """.getBytes(StandardCharsets.UTF_8));
            return new InputStream() {
                @Override public int read() throws IOException {
                    if (readFails) throw new IOException("interrupted pipe");
                    return output.read();
                }

                @Override public void close() throws IOException {
                    output.close();
                    closed = true;
                }
            };
        }

        @Override public int waitFor() throws InterruptedException {
            waited = true;
            if (waitInterrupted) throw new InterruptedException("interrupted wait");
            return 0;
        }

        @Override public void destroy() { destroyed = true; }
        @Override public int exitValue() { return 0; }
        @Override public InputStream getErrorStream() { return InputStream.nullInputStream(); }
        @Override public OutputStream getOutputStream() { return OutputStream.nullOutputStream(); }
    }
}
