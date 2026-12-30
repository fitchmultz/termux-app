package com.termux.shared.settings.properties;

import android.content.Context;
import android.os.Looper;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowToast;

import java.io.File;
import java.nio.file.Files;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, manifest = Config.NONE)
public class SharedPropertiesTest {
    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    @Test public void malformedFileOnWorkerNotifiesOnMainLooper() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        File file = temp.newFile("malformed.properties");
        Files.writeString(file.toPath(), "bad=\\u12ZZ\n");
        var load = new FutureTask<>(() -> {
            assertNull(Looper.myLooper());
            return SharedProperties.getPropertiesFromFile(context, file);
        });
        Thread worker = new Thread(load, "properties loader");
        worker.start();
        assertNull(load.get(10, TimeUnit.SECONDS));
        assertEquals(0, ShadowToast.shownToastCount());
        shadowOf(Looper.getMainLooper()).idle();
        assertTrue(ShadowToast.getTextOfLatestToast().contains("malformed.properties"));
    }

    @Test public void nullKeysAndFailedUncachedReadsAreTreatedAsMissingValues() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        File file = temp.newFile();
        Files.writeString(file.toPath(), "count=42\n");
        SharedPropertiesParser parser = (c, key, value) -> {
            if (key == null) {
                assertNull(value);
                return 7;
            }
            return value == null ? 0 : Integer.parseInt(value);
        };
        SharedProperties properties = new SharedProperties(context, file, null, parser);
        properties.loadPropertiesFromDisk();
        assertEquals("42", properties.getProperty("count", false));
        assertNull(properties.getProperty(null, false));
        assertNull(properties.getProperty(null, true));
        assertNull(properties.getInternalProperty(null));
        assertEquals(7, SharedProperties.getInternalProperty(context, file, null, parser));

        Files.delete(file.toPath());
        assertNull(properties.getProperty("count", false));
        assertEquals("42", properties.getProperty("count", true));
        assertEquals(0, SharedProperties.getInternalProperty(null, file, "count", parser));
    }

    @Test public void floatingPointRangesRejectNonFiniteValues() {
        for (float value : new float[]{Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY}) {
            assertEquals(0.5f, SharedProperties.getDefaultIfNotInRange(null, value, 0.5f,
                Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY, false, false, null), 0f);
        }
        assertEquals(1f, SharedProperties.getDefaultIfNotInRange(null, 1f, 0.5f, 0f, 1f, false, false, null), 0f);
    }
}
