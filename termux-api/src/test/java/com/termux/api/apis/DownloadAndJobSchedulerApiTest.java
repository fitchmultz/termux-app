package com.termux.api.apis;

import android.app.Application;
import android.app.DownloadManager;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.net.Uri;
import android.os.PersistableBundle;

import com.termux.api.apis.TermuxApiLifecycleTest.SyncResultReturner;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.util.ReflectionHelpers;

import java.io.IOException;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = SyncResultReturner.class)
public class DownloadAndJobSchedulerApiTest {
    @Rule public final TemporaryFolder files = new TemporaryFolder();

    private final Application application = RuntimeEnvironment.getApplication();

    @After public void clearResults() {
        SyncResultReturner.reset();
    }

    @Test public void downloadRejectsNonHttpUriBeforeEnqueue() {
        DownloadAPI.onReceive(null, application, new Intent().setData(Uri.parse("file:///tmp/example")));
        assertTrue(output().contains("HTTP or HTTPS"));
        assertEquals(0, shadowOf(application.getSystemService(DownloadManager.class)).getRequestCount());
    }

    @Test public void downloadRejectsAnEmptyExplicitPath() {
        DownloadAPI.onReceive(null, application, download().putExtra("path", ""));
        assertTrue(output().contains("path"));
        assertEquals(0, shadowOf(application.getSystemService(DownloadManager.class)).getRequestCount());
    }

    @Test public void downloadWithoutExplicitPathQueuesSilently() {
        DownloadAPI.onReceive(null, application, download());
        assertEquals("", output());
        assertEquals(1, shadowOf(application.getSystemService(DownloadManager.class)).getRequestCount());
    }

    @Test public void downloadReportsUnavailableManager() {
        Context unavailable = new ContextWrapper(application) {
            @Override public Object getSystemService(String name) {
                return DOWNLOAD_SERVICE.equals(name) ? null : super.getSystemService(name);
            }
        };
        DownloadAPI.onReceive(null, unavailable, download());
        assertTrue(output().contains("Download manager is unavailable"));
    }

    @Test
    @Config(shadows = RejectingDownloadManager.class)
    public void downloadReportsRejectedDestination() {
        DownloadAPI.onReceive(null, application, download().putExtra("path", "/data/data/com.termux/files/file"));
        assertTrue(output().contains("Cannot queue download"));
        assertTrue(output().contains("Destination denied"));
    }

    @Test public void jobRejectsUnrecognizedNetworkInsteadOfDroppingConstraint() throws IOException {
        assertJobRejected(job().putExtra("network", "unmeteredd"), "Unknown network");
    }

    @Test public void jobRejectsNegativePeriodInsteadOfSchedulingOneShot() throws IOException {
        assertJobRejected(job().putExtra("period_ms", -1), "Period must be non-negative");
    }

    @Test public void jobDoesNotReportPendingAfterSchedulerRejectsRequest() throws IOException {
        JobScheduler scheduler = application.getSystemService(JobScheduler.class);
        shadowOf(scheduler).failOnJob(12);
        JobSchedulerAPI.onReceive(null, application, job().putExtra("job_id", 12));
        assertTrue(output().contains("Could not schedule job 12"));
        assertFalse(output().contains("No job 12 found"));
        assertNull(scheduler.getPendingJob(12));
    }

    @Test public void jobWithoutScriptDoesNotLaunchTermux() {
        var service = Robolectric.setupService(JobSchedulerAPI.JobSchedulerService.class);
        try {
            assertFalse(service.onStartJob(parameters(null)));
            assertFalse(service.onStartJob(parameters("")));
            assertNull(shadowOf(application).getNextStartedService());
        } finally {
            service.onDestroy();
        }
    }

    @Test
    @Config(application = ForegroundRestrictedApplication.class)
    public void jobFinishesWhenAndroidDisallowsForegroundServiceStart() {
        var service = Robolectric.setupService(JobSchedulerAPI.JobSchedulerService.class);
        try {
            assertFalse(service.onStartJob(parameters("/data/data/com.termux/files/task.sh")));
            assertEquals(1, ((ForegroundRestrictedApplication) application).attempts);
        } finally {
            service.onDestroy();
        }
    }

    private static Intent download() {
        return new Intent().setData(Uri.parse("https://example.com/download"));
    }

    private Intent job() throws IOException {
        var script = files.newFile("task.sh");
        assertTrue(script.setExecutable(true));
        return new Intent().putExtra("script", script.getAbsolutePath());
    }

    private void assertJobRejected(Intent job, String error) {
        JobSchedulerAPI.onReceive(null, application, job);
        assertTrue(output(), output().contains(error));
        assertEquals(0, application.getSystemService(JobScheduler.class).getAllPendingJobs().size());
    }

    private static JobParameters parameters(String path) {
        JobParameters parameters = ReflectionHelpers.callConstructor(JobParameters.class);
        PersistableBundle extras = new PersistableBundle();
        extras.putString(JobSchedulerAPI.JobSchedulerService.SCRIPT_FILE_PATH, path);
        ReflectionHelpers.setField(parameters, "extras", extras);
        return parameters;
    }

    private static String output() {
        assertEquals(1, SyncResultReturner.outputs.size());
        return SyncResultReturner.outputs.getFirst();
    }

    @Implements(DownloadManager.class)
    public static class RejectingDownloadManager {
        @Implementation protected long enqueue(DownloadManager.Request request) {
            throw new SecurityException("Destination denied");
        }
    }

    public static class ForegroundRestrictedApplication extends Application {
        int attempts;

        @Override public ComponentName startForegroundService(Intent intent) {
            attempts++;
            throw new IllegalStateException("Foreground service start not allowed");
        }
    }
}
