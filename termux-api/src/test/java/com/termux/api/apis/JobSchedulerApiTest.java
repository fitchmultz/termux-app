package com.termux.api.apis;

import android.app.Application;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Intent;
import android.net.Uri;
import android.os.PersistableBundle;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import java.io.IOException;
import java.util.List;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = CapturingResultReturner.class)
public class JobSchedulerApiTest {
    @Rule
    public final TemporaryFolder files = new TemporaryFolder();

    private final Application application = RuntimeEnvironment.getApplication();

    private record RejectedJob(Intent intent, String expectedError) {}

    @Before
    public void setUp() {
        CapturingResultReturner.reset();
    }

    @After
    public void tearDown() {
        CapturingResultReturner.reset();
    }

    @Test
    public void rejectsInvalidOptionsWithoutScheduling() throws IOException {
        Intent base = job();
        String validTrigger = "content://com.example.documents/items";
        List<RejectedJob> cases = List.of(
            new RejectedJob(new Intent(base).putExtra("network", "unmeteredd"), "Unknown network"),
            new RejectedJob(new Intent(base).putExtra("period_ms", -1), "Period must be non-negative"),
            new RejectedJob(new Intent(base).putExtra("trigger_content_uri", ""), "ERROR: Invalid content trigger URI"),
            new RejectedJob(new Intent(base).putExtra("trigger_content_uri", "file:///items"),
                "ERROR: Invalid content trigger URI"),
            new RejectedJob(new Intent(base).putExtra("trigger_content_uri", "content:/items"),
                "ERROR: Invalid content trigger URI"),
            new RejectedJob(new Intent(base).putExtra("trigger_content_uri", "content://docs/bad%zz"),
                "ERROR: Invalid content trigger URI"),
            new RejectedJob(new Intent(base).putExtra("trigger_content_uri", validTrigger)
                .putExtra("period_ms", 900000), "ERROR: Content triggers cannot be used with periodic jobs"),
            new RejectedJob(new Intent(base).putExtra("trigger_content_uri", validTrigger)
                .putExtra("persisted", true), "ERROR: Content triggers cannot be used with persisted jobs")
        );
        for (RejectedJob testCase : cases) {
            CapturingResultReturner.reset();
            JobSchedulerAPI.onReceive(null, application, testCase.intent());
            String output = CapturingResultReturner.singleOutput();
            assertTrue(output, output.contains(testCase.expectedError()));
            assertEquals(0, application.getSystemService(JobScheduler.class).getAllPendingJobs().size());
        }
    }

    @Test
    public void doesNotReportPendingAfterSchedulerRejectsRequest() throws IOException {
        JobScheduler scheduler = application.getSystemService(JobScheduler.class);
        shadowOf(scheduler).failOnJob(12);
        JobSchedulerAPI.onReceive(null, application, job().putExtra("job_id", 12));
        String output = CapturingResultReturner.singleOutput();
        assertTrue(output.contains("Could not schedule job 12"));
        assertFalse(output.contains("No job 12 found"));
        assertNull(scheduler.getPendingJob(12));
    }

    @Test
    public void schedulesAndDisplaysContentTriggerWithOptionalDescendants() throws IOException {
        String uri = "content://com.example.documents/items";
        int descendants = JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS;
        Intent request = job().putExtra("trigger_content_uri", uri);
        JobScheduler scheduler = application.getSystemService(JobScheduler.class);

        Intent[] enabledVariants = {
            new Intent(request).putExtra("job_id", 23).putExtra("trigger_content_flag", true),
            new Intent(request).putExtra("job_id", 24),
            new Intent(request).putExtra("job_id", 25).putExtra("trigger_content_flag", descendants)
        };
        for (Intent variant : enabledVariants) {
            CapturingResultReturner.reset();
            int jobId = variant.getIntExtra("job_id", 0);
            JobSchedulerAPI.onReceive(null, application, variant);
            String scheduled = CapturingResultReturner.singleOutput();
            assertTrue(scheduled, scheduled.contains("(trigger: " + uri + ", including descendants)"));
            JobInfo.TriggerContentUri[] triggers = scheduler.getPendingJob(jobId).getTriggerContentUris();
            assertNotNull(triggers);
            assertEquals(1, triggers.length);
            assertEquals(Uri.parse(uri), triggers[0].getUri());
            assertEquals(descendants, triggers[0].getFlags());
        }

        CapturingResultReturner.reset();
        JobSchedulerAPI.onReceive(null, application, new Intent().putExtra("pending", true));
        assertTrue(CapturingResultReturner.singleOutput().contains("(trigger: " + uri + ", including descendants)"));

        Intent[] disabledVariants = {
            new Intent(request).putExtra("trigger_content_flag", false),
            new Intent(request).putExtra("trigger_content_flag", 0)
        };
        for (Intent disabled : disabledVariants) {
            CapturingResultReturner.reset();
            JobSchedulerAPI.onReceive(null, application, disabled.putExtra("job_id", 26));
            assertEquals(0, scheduler.getPendingJob(26).getTriggerContentUris()[0].getFlags());
            assertTrue(CapturingResultReturner.singleOutput().contains("(trigger: " + uri + ")"));
        }
    }

    @Test
    public void jobWithoutScriptDoesNotLaunchTermux() {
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

    private Intent job() throws IOException {
        var script = files.newFile("task.sh");
        assertTrue(script.setExecutable(true));
        return new Intent().putExtra("script", script.getAbsolutePath());
    }

    private static JobParameters parameters(String path) {
        JobParameters parameters = ReflectionHelpers.callConstructor(JobParameters.class);
        PersistableBundle extras = new PersistableBundle();
        extras.putString(JobSchedulerAPI.JobSchedulerService.SCRIPT_FILE_PATH, path);
        ReflectionHelpers.setField(parameters, "extras", extras);
        return parameters;
    }

    public static class ForegroundRestrictedApplication extends Application {
        int attempts;

        @Override
        public ComponentName startForegroundService(Intent intent) {
            attempts++;
            throw new IllegalStateException("Foreground service start not allowed");
        }
    }
}
