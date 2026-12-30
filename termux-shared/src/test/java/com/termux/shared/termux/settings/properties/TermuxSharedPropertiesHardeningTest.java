package com.termux.shared.termux.settings.properties;

import android.app.Application;
import android.content.Context;
import android.util.Log;

import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;
import org.robolectric.util.ReflectionHelpers;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class)
public class TermuxSharedPropertiesHardeningTest {

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    @Before
    public void setUp() {
        Logger.setLogLevel(null, Logger.LOG_LEVEL_NORMAL);
        ShadowLog.clear();
        ReflectionHelpers.setStaticField(TermuxAppSharedProperties.class, "properties", null);
    }

    @After
    public void tearDown() {
        Logger.setLogLevel(null, Logger.DEFAULT_LOG_LEVEL);
        ReflectionHelpers.setStaticField(TermuxAppSharedProperties.class, "properties", null);
    }

    // --- R12-1: Atomic volatile publication on reload + synchronized singleton init ---

    @Test
    public void r12_1_sharedPropertiesAndSingletonHaveVolatileAndSynchronizedPublication() throws Exception {
        Field sharedField = TermuxSharedProperties.class.getDeclaredField("mSharedProperties");
        assertTrue("mSharedProperties must be volatile", Modifier.isVolatile(sharedField.getModifiers()));

        Field singletonField = TermuxAppSharedProperties.class.getDeclaredField("properties");
        assertTrue("TermuxAppSharedProperties.properties must be volatile",
            Modifier.isVolatile(singletonField.getModifiers()));

        Method initMethod = TermuxAppSharedProperties.class.getDeclaredMethod("init", Context.class);
        assertTrue("TermuxAppSharedProperties.init must be synchronized",
            Modifier.isSynchronized(initMethod.getModifiers()));
    }

    @Test
    public void r12_1_concurrentReloadsNeverExposeNullOrPartialSharedProperties() throws Exception {
        File propFile = tempFolder.newFile("termux.properties");
        Files.writeString(propFile.toPath(),
            TermuxPropertyConstants.KEY_TERMINAL_MARGIN_HORIZONTAL + "=12\n",
            StandardCharsets.UTF_8);

        Application app = RuntimeEnvironment.getApplication();
        TestTermuxSharedProperties props = new TestTermuxSharedProperties(
            app,
            Collections.singletonList(propFile.getAbsolutePath()),
            Set.of(TermuxPropertyConstants.KEY_TERMINAL_MARGIN_HORIZONTAL));

        AtomicBoolean stop = new AtomicBoolean(false);
        AtomicReference<Throwable> failure = new AtomicReference<>();

        Thread reloader = new Thread(() -> {
            try {
                for (int i = 0; i < 60 && !stop.get(); i++) {
                    int val = (i % 2 == 0) ? 12 : 24;
                    Files.writeString(propFile.toPath(),
                        TermuxPropertyConstants.KEY_TERMINAL_MARGIN_HORIZONTAL + "=" + val + "\n",
                        StandardCharsets.UTF_8);
                    props.loadTermuxPropertiesFromDisk();
                }
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
            } finally {
                stop.set(true);
            }
        });

        Thread reader = new Thread(() -> {
            try {
                while (!stop.get()) {
                    assertNotNull(props.getProperties(true));
                    assertNotNull(props.getInternalProperties());
                    Object val = props.getInternalPropertyValue(
                        TermuxPropertyConstants.KEY_TERMINAL_MARGIN_HORIZONTAL, true);
                    assertTrue("Expected integer value during reload, got " + val, val instanceof Integer);
                    props.getPropertyValue(TermuxPropertyConstants.KEY_TERMINAL_MARGIN_HORIZONTAL, "3", true);
                }
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
                stop.set(true);
            }
        });

        reader.start();
        reloader.start();
        reloader.join(10_000);
        reader.join(10_000);

        assertNull("Concurrent reload must not fail: " + failure.get(), failure.get());
    }

    @Test
    public void r12_1_concurrentAppSharedPropertiesInitReturnsSingleInstance() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        int threads = 8;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Callable<TermuxAppSharedProperties>> tasks = Collections.nCopies(threads, () -> {
                ready.countDown();
                start.await();
                return TermuxAppSharedProperties.init(app);
            });
            List<Future<TermuxAppSharedProperties>> futures = new java.util.ArrayList<>();
            for (Callable<TermuxAppSharedProperties> task : tasks) {
                futures.add(pool.submit(task));
            }
            ready.await();
            start.countDown();
            TermuxAppSharedProperties first = futures.get(0).get();
            assertNotNull(first);
            for (Future<TermuxAppSharedProperties> f : futures) {
                assertSame(first, f.get());
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // --- R12-2: Session shortcut parsing, surrogate pairs, and ctrl++ ---

    @Test
    public void r12_2_sessionShortcutParsingHandlesPlusSurrogatePairsAndRejectsInvalid() {
        assertEquals(Integer.valueOf('t'),
            TermuxSharedProperties.getCodePointForSessionShortcuts("shortcut.create-session", "ctrl+t"));
        assertEquals(Integer.valueOf('n'),
            TermuxSharedProperties.getCodePointForSessionShortcuts("shortcut.next-session", "CTRL + N"));
        assertEquals(Integer.valueOf('+'),
            TermuxSharedProperties.getCodePointForSessionShortcuts("shortcut.create-session", "ctrl++"));
        assertEquals(Integer.valueOf('+'),
            TermuxSharedProperties.getCodePointForSessionShortcuts("shortcut.create-session", "ctrl+ +"));

        // Valid UTF-16 surrogate pair: U+1F600 (GRINNING FACE)
        String emoji = "\uD83D\uDE00";
        assertEquals(Integer.valueOf(0x1F600),
            TermuxSharedProperties.getCodePointForSessionShortcuts("shortcut.create-session", "ctrl+" + emoji));

        // 2-char non-surrogate strings must be rejected
        assertNull(TermuxSharedProperties.getCodePointForSessionShortcuts("shortcut.create-session", "ctrl+ab"));
        assertNull(TermuxSharedProperties.getCodePointForSessionShortcuts("shortcut.create-session", "ctrl+++"));

        // Lone surrogates and inverted surrogate pairs must be rejected
        assertNull(TermuxSharedProperties.getCodePointForSessionShortcuts("shortcut.create-session", "ctrl+\uD83D"));
        assertNull(TermuxSharedProperties.getCodePointForSessionShortcuts("shortcut.create-session", "ctrl+\uDE00"));
        assertNull(TermuxSharedProperties.getCodePointForSessionShortcuts("shortcut.create-session", "ctrl+\uDE00\uD83D"));
        assertNull(TermuxSharedProperties.getCodePointForSessionShortcuts("shortcut.create-session", "ctrl+\uD83Da"));

        // Missing or non-ctrl shortcuts rejected
        assertNull(TermuxSharedProperties.getCodePointForSessionShortcuts("shortcut.create-session", "alt+t"));
        assertNull(TermuxSharedProperties.getCodePointForSessionShortcuts("shortcut.create-session", "ctrl+"));
        assertNull(TermuxSharedProperties.getCodePointForSessionShortcuts(null, "ctrl+t"));
        assertNull(TermuxSharedProperties.getCodePointForSessionShortcuts("shortcut.create-session", null));
    }

    // --- R12-4: Numeric parsers log malformed/non-finite inputs and zero where invalid ---

    @Test
    public void r12_4_numericParsersLogMalformedNonFiniteAndInvalidZeroValues() {
        String fullTag = Logger.getFullTag(TermuxSharedProperties.LOG_TAG);

        // Null values silently use defaults without logging errors
        ShadowLog.clear();
        assertEquals(TermuxPropertyConstants.DEFAULT_IVALUE_TERMINAL_TRANSCRIPT_ROWS,
            TermuxSharedProperties.getTerminalTranscriptRowsInternalPropertyValueFromValue(null));
        assertEquals(TermuxPropertyConstants.DEFAULT_IVALUE_TERMINAL_TOOLBAR_HEIGHT_SCALE_FACTOR,
            TermuxSharedProperties.getTerminalToolbarHeightScaleFactorInternalPropertyValueFromValue(null), 0.0001f);
        assertTrue("Null property should not log errors",
            ShadowLog.getLogsForTag(fullTag).stream().noneMatch(l -> l.type == Log.ERROR));

        // Malformed int logs error and falls back to default
        ShadowLog.clear();
        assertEquals(TermuxPropertyConstants.DEFAULT_IVALUE_TERMINAL_MARGIN_HORIZONTAL,
            TermuxSharedProperties.getTerminalMarginHorizontalInternalPropertyValueFromValue("not-an-int"));
        assertTrue("Malformed int must log an error",
            ShadowLog.getLogsForTag(fullTag).stream().anyMatch(l -> l.type == Log.ERROR && l.msg.contains("not-an-int")));

        // Malformed float logs error and falls back to default
        ShadowLog.clear();
        assertEquals(TermuxPropertyConstants.DEFAULT_IVALUE_TERMINAL_TOOLBAR_HEIGHT_SCALE_FACTOR,
            TermuxSharedProperties.getTerminalToolbarHeightScaleFactorInternalPropertyValueFromValue("abc"), 0.0001f);
        assertTrue("Malformed float must log an error",
            ShadowLog.getLogsForTag(fullTag).stream().anyMatch(l -> l.type == Log.ERROR && l.msg.contains("abc")));

        // Non-finite floats (NaN, Infinity, -Infinity) log errors and fall back to default
        for (String nonFinite : new String[]{"NaN", "Infinity", "-Infinity"}) {
            ShadowLog.clear();
            assertEquals(TermuxPropertyConstants.DEFAULT_IVALUE_TERMINAL_TOOLBAR_HEIGHT_SCALE_FACTOR,
                TermuxSharedProperties.getTerminalToolbarHeightScaleFactorInternalPropertyValueFromValue(nonFinite), 0.0001f);
            assertTrue("Non-finite float " + nonFinite + " must log an error",
                ShadowLog.getLogsForTag(fullTag).stream().anyMatch(l -> l.type == Log.ERROR && l.msg.contains(nonFinite)));
        }

        // Zero is NOT ignored for terminal-transcript-rows and terminal-toolbar-height
        ShadowLog.clear();
        assertEquals(TermuxPropertyConstants.DEFAULT_IVALUE_TERMINAL_TRANSCRIPT_ROWS,
            TermuxSharedProperties.getTerminalTranscriptRowsInternalPropertyValueFromValue("0"));
        assertTrue("Zero transcript rows must log an error",
            ShadowLog.getLogsForTag(fullTag).stream().anyMatch(l -> l.type == Log.ERROR
                && l.msg.contains(TermuxPropertyConstants.KEY_TERMINAL_TRANSCRIPT_ROWS)));

        ShadowLog.clear();
        assertEquals(TermuxPropertyConstants.DEFAULT_IVALUE_TERMINAL_TOOLBAR_HEIGHT_SCALE_FACTOR,
            TermuxSharedProperties.getTerminalToolbarHeightScaleFactorInternalPropertyValueFromValue("0"), 0.0001f);
        assertTrue("Zero toolbar height scale must log an error",
            ShadowLog.getLogsForTag(fullTag).stream().anyMatch(l -> l.type == Log.ERROR
                && l.msg.contains(TermuxPropertyConstants.KEY_TERMINAL_TOOLBAR_HEIGHT_SCALE_FACTOR)));

        // Zero IS allowed/ignored for terminal-cursor-blink-rate (0 disables blinking)
        ShadowLog.clear();
        assertEquals(0, TermuxSharedProperties.getTerminalCursorBlinkRateInternalPropertyValueFromValue("0"));
        assertTrue("Zero blink rate should not log an error",
            ShadowLog.getLogsForTag(fullTag).stream().noneMatch(l -> l.type == Log.ERROR));
    }

    // --- R12-5: Default working directory expands ~/ & $PREFIX/ and requires canExecute() ---

    @Test
    public void r12_5_defaultWorkingDirectoryRequiresExecuteBitAndExpandsPrefixes() throws IOException {
        File dir = tempFolder.newFolder("workdir");
        assertEquals(dir.getAbsolutePath(),
            TermuxSharedProperties.getDefaultWorkingDirectoryInternalPropertyValueFromValue(dir.getAbsolutePath()));

        // Remove execute (search) bit: readable directory without execute cannot be chdir'd into
        assertTrue(dir.setExecutable(false, false));
        try {
            if (!dir.canExecute()) {
                assertEquals(TermuxPropertyConstants.DEFAULT_IVALUE_DEFAULT_WORKING_DIRECTORY,
                    TermuxSharedProperties.getDefaultWorkingDirectoryInternalPropertyValueFromValue(dir.getAbsolutePath()));
            }
        } finally {
            dir.setExecutable(true, false);
        }

        // Verify ~/ and $PREFIX/ are expanded before validation
        String fullTag = Logger.getFullTag(TermuxSharedProperties.LOG_TAG);
        ShadowLog.clear();
        String missingHomeSubdir = "~/nonexistent_r12_5_check";
        assertEquals(TermuxPropertyConstants.DEFAULT_IVALUE_DEFAULT_WORKING_DIRECTORY,
            TermuxSharedProperties.getDefaultWorkingDirectoryInternalPropertyValueFromValue(missingHomeSubdir));
        assertTrue("Error log should reference expanded home path",
            ShadowLog.getLogsForTag(fullTag).stream().anyMatch(
                l -> l.msg.contains(TermuxConstants.TERMUX_HOME_DIR_PATH + "/nonexistent_r12_5_check")));

        ShadowLog.clear();
        String missingPrefixSubdir = "$PREFIX/nonexistent_r12_5_check";
        assertEquals(TermuxPropertyConstants.DEFAULT_IVALUE_DEFAULT_WORKING_DIRECTORY,
            TermuxSharedProperties.getDefaultWorkingDirectoryInternalPropertyValueFromValue(missingPrefixSubdir));
        assertTrue("Error log should reference expanded prefix path",
            ShadowLog.getLogsForTag(fullTag).stream().anyMatch(
                l -> l.msg.contains(TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/nonexistent_r12_5_check")));
    }

    private static final class TestTermuxSharedProperties extends TermuxSharedProperties {
        TestTermuxSharedProperties(Context context, List<String> paths, Set<String> keys) {
            super(context, "Test", paths, keys, new SharedPropertiesParserClient());
        }
    }
}
