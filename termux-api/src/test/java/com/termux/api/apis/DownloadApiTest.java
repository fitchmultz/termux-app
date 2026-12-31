package com.termux.api.apis;

import android.app.Application;
import android.app.DownloadManager;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.net.Uri;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

import java.util.List;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = CapturingResultReturner.class)
public class DownloadApiTest {
    private final Application application = RuntimeEnvironment.getApplication();

    private record RejectedDownload(Intent intent, String expectedError) {}

    @Before
    public void setUp() {
        CapturingResultReturner.reset();
    }

    @After
    public void tearDown() {
        CapturingResultReturner.reset();
    }

    @Test
    public void rejectsInvalidRequestsBeforeEnqueue() {
        List<RejectedDownload> cases = List.of(
            new RejectedDownload(new Intent(), "No download URI"),
            new RejectedDownload(new Intent().setData(Uri.parse("file:///tmp/example")), "HTTP or HTTPS"),
            new RejectedDownload(download().putExtra("path", ""), "path")
        );
        for (RejectedDownload testCase : cases) {
            CapturingResultReturner.reset();
            DownloadAPI.onReceive(null, application, testCase.intent());
            String output = CapturingResultReturner.singleOutput();
            assertTrue(output, output.contains(testCase.expectedError()));
            assertEquals(0, shadowOf(application.getSystemService(DownloadManager.class)).getRequestCount());
        }
    }

    @Test
    public void queuesSilentlyWithoutExplicitPath() {
        DownloadAPI.onReceive(null, application, download());
        assertEquals("", CapturingResultReturner.singleOutput());
        assertEquals(1, shadowOf(application.getSystemService(DownloadManager.class)).getRequestCount());
    }

    @Test
    public void reportsUnavailableManager() {
        Context unavailable = new ContextWrapper(application) {
            @Override
            public Object getSystemService(String name) {
                return DOWNLOAD_SERVICE.equals(name) ? null : super.getSystemService(name);
            }
        };
        DownloadAPI.onReceive(null, unavailable, download());
        assertTrue(CapturingResultReturner.singleOutput().contains("Download manager is unavailable"));
    }

    @Test
    @Config(shadows = { CapturingResultReturner.class, RejectingDownloadManager.class })
    public void reportsRejectedDestination() {
        DownloadAPI.onReceive(null, application, download().putExtra("path", "/data/data/com.termux/files/file"));
        String output = CapturingResultReturner.singleOutput();
        assertTrue(output.contains("Cannot queue download"));
        assertTrue(output.contains("Destination denied"));
    }

    private static Intent download() {
        return new Intent().setData(Uri.parse("https://example.com/download"));
    }

    @Implements(DownloadManager.class)
    public static class RejectingDownloadManager {
        @Implementation
        protected long enqueue(DownloadManager.Request request) {
            throw new SecurityException("Destination denied");
        }
    }
}
