package com.termux.shared.termux.settings.properties;

import android.app.Application;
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
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;

import java.io.File;
import java.io.IOException;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class)
public class TermuxSharedPropertiesHardeningTest {
    @Rule public final TemporaryFolder tempFolder = TemporaryFolder.builder().assureDeletion().build();
    private int previousLogLevel;

    @Before public void capturePropertyErrors() {
        previousLogLevel = Logger.getLogLevel();
        Logger.setLogLevel(null, Logger.LOG_LEVEL_NORMAL);
        ShadowLog.clear();
    }

    @After public void restoreLogLevel() {
        Logger.setLogLevel(null, previousLogLevel);
    }

    @Test
    public void sessionShortcutsAcceptExactlyOneUnicodeCodePointAfterControl() {
        record Shortcut(String input, Integer expected) {}
        for (Shortcut row : List.of(
                new Shortcut("CTRL + N", (int) 'n'),
                new Shortcut("ctrl++", (int) '+'),
                new Shortcut("ctrl+ +", (int) '+'),
                new Shortcut("ctrl+\uD83D\uDE00", 0x1F600),
                new Shortcut("ctrl+ab", null),
                new Shortcut("ctrl+++", null),
                new Shortcut("ctrl+\uD83D", null),
                new Shortcut("ctrl+\uDE00", null),
                new Shortcut("ctrl+\uDE00\uD83D", null),
                new Shortcut("ctrl+\uD83Da", null),
                new Shortcut("alt+t", null),
                new Shortcut("ctrl+", null),
                new Shortcut(null, null))) {
            assertEquals(row.input(), row.expected(),
                TermuxSharedProperties.getCodePointForSessionShortcuts("shortcut.create-session", row.input()));
        }
        assertNull(TermuxSharedProperties.getCodePointForSessionShortcuts(null, "ctrl+t"));
    }

    @Test
    public void numericParsersLogMalformedNonFiniteAndInvalidZeroValues() {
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

    @Test
    public void defaultWorkingDirectoryRequiresExecuteBitAndExpandsPrefixes() throws IOException {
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
}
