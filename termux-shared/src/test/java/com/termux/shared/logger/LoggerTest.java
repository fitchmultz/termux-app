package com.termux.shared.logger;

import android.util.Log;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;

import java.io.PrintWriter;
import java.util.List;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, manifest = Config.NONE)
public class LoggerTest {
    @After public void restoreLevel() {
        Logger.setLogLevel(null, Logger.DEFAULT_LOG_LEVEL);
    }

    @Test public void offSkipsStackTraceSerialization() {
        Logger.setLogLevel(null, Logger.LOG_LEVEL_OFF);
        Throwable error = new Throwable() {
            @Override public void printStackTrace(PrintWriter writer) {
                fail("Disabled log serialized a stack trace");
            }
        };
        Logger.logStackTrace(error);
        Logger.logStackTracesWithMessage("test", "details", List.of(error));
    }

    @Test public void extendedLogsRespectPrioritiesAndKeepNewlineFraming() {
        String tag = "levels";
        String fullTag = Logger.getFullTag(tag);
        String tail = "x".repeat(4050 - fullTag.length());
        String message = "first line\n" + tail;
        for (int level = Logger.LOG_LEVEL_OFF; level <= Logger.LOG_LEVEL_VERBOSE; level++) {
            Logger.setLogLevel(null, level);
            ShadowLog.clear();
            Logger.logErrorExtended(tag, "error");
            Logger.logWarnExtended(tag, "warn");
            Logger.logInfoExtended(tag, "info");
            Logger.logDebugExtended(tag, "debug");
            Logger.logErrorPrivateExtended(tag, "private");
            Logger.logVerboseExtended(tag, message);
            var logs = ShadowLog.getLogsForTag(fullTag);
            assertEquals(new int[] {0, 3, 5, 7}[level], logs.size());
            if (level == Logger.LOG_LEVEL_VERBOSE) {
                assertEquals(Log.VERBOSE, logs.get(5).type);
                assertEquals("(1/2)\nfirst line\n", logs.get(5).msg);
                assertEquals("(2/2)\n" + tail, logs.get(6).msg);
            }
        }
    }
}
