package com.termux.shared.termux.settings.properties;

import android.app.Application;
import android.content.Context;

import com.termux.shared.settings.properties.SharedPropertiesParser;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import java.io.File;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class)
public class TermuxPropertiesReloadTest {
    @Rule public final TemporaryFolder tempFolder = TemporaryFolder.builder().assureDeletion().build();

    @Test public void readersSeeThePreviousGenerationUntilParsingCompletes() throws Exception {
        String horizontal = TermuxPropertyConstants.KEY_TERMINAL_MARGIN_HORIZONTAL;
        String vertical = TermuxPropertyConstants.KEY_TERMINAL_MARGIN_VERTICAL;
        File file = tempFolder.newFile("termux.properties");
        Files.writeString(file.toPath(), horizontal + "=12\n" + vertical + "=16\n");

        CountDownLatch parsing = new CountDownLatch(1);
        CountDownLatch finishParsing = new CountDownLatch(1);
        var parser = new TermuxSharedProperties.SharedPropertiesParserClient() {
            @Override public Object getInternalPropertyValueFromValue(Context context, String key, String value) {
                if (key.equals(vertical) && "20".equals(value)) {
                    parsing.countDown();
                    try {
                        assertTrue("Reader did not release the parser", finishParsing.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(e);
                    }
                }
                return super.getInternalPropertyValueFromValue(context, key, value);
            }
        };
        var props = new TestProperties(RuntimeEnvironment.getApplication(), file, Set.of(horizontal, vertical), parser);
        Files.writeString(file.toPath(), horizontal + "=24\n" + vertical + "=20\n");
        try (var worker = Executors.newSingleThreadExecutor()) {
            var reload = worker.submit(props::loadTermuxPropertiesFromDisk);
            try {
                assertTrue("Reload did not reach the parser", parsing.await(5, TimeUnit.SECONDS));
                assertEquals("12", props.getProperties(true).getProperty(horizontal));
                assertEquals(Map.of(horizontal, 12, vertical, 16), props.getInternalProperties());
            } finally {
                finishParsing.countDown();
            }
            reload.get(5, TimeUnit.SECONDS);
        }
        assertEquals("24", props.getProperties(true).getProperty(horizontal));
        assertEquals(Map.of(horizontal, 24, vertical, 20), props.getInternalProperties());
    }

    @Test public void overlappingInitializationReturnsOneInstance() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        var original = ReflectionHelpers.getStaticField(TermuxAppSharedProperties.class, "properties");
        ReflectionHelpers.setStaticField(TermuxAppSharedProperties.class, "properties", null);
        CyclicBarrier start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var left = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return TermuxAppSharedProperties.init(app);
            });
            var right = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return TermuxAppSharedProperties.init(app);
            });
            var first = left.get(5, TimeUnit.SECONDS);
            assertNotNull(first);
            assertSame(first, right.get(5, TimeUnit.SECONDS));
        } finally {
            ReflectionHelpers.setStaticField(TermuxAppSharedProperties.class, "properties", original);
        }
    }

    private static final class TestProperties extends TermuxSharedProperties {
        TestProperties(Context context, File file, Set<String> keys, SharedPropertiesParser parser) {
            super(context, "Test", List.of(file.getAbsolutePath()), keys, parser);
        }
    }
}
