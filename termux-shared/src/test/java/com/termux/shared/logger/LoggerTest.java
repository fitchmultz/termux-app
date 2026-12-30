package com.termux.shared.logger;

import android.util.Log;

import org.commonmark.node.FencedCodeBlock;
import org.commonmark.parser.Parser;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;

import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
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
        String tail = "x".repeat(payloadBudget(tag) - 6);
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

    @Test public void extendedLogsKeepUnicodeAtByteBoundariesAcrossHundredsOfChunks() {
        String tag = "诊断😀";
        int budget = payloadBudget(tag);
        String message = "x".repeat(budget - 10) + "😀汉é\0".repeat(45_000);
        Logger.logErrorExtended(tag, message);

        var logs = ShadowLog.getLogsForTag(Logger.getFullTag(tag));
        assertTrue(logs.size() >= 100);
        StringBuilder joined = new StringBuilder();
        for (int i = 0; i < logs.size(); i++) {
            String entry = logs.get(i).msg;
            String prefix = "(" + (i + 1) + "/" + logs.size() + ")\n";
            assertTrue(entry.startsWith(prefix));
            String body = entry.substring(prefix.length());
            assertFalse(Character.isHighSurrogate(body.charAt(body.length() - 1)));
            assertFalse(Character.isLowSurrogate(body.charAt(0)));
            assertTrue(utf8Bytes(entry) + entry.chars().filter(c -> c == 0).count() <= budget);
            joined.append(body);
        }
        assertEquals(message, joined.toString());
    }

    @Test public void extendedLogsDoNotTakeNewlineBeyondTheChunkBudget() {
        String tag = "boundary";
        String first = "x".repeat(payloadBudget(tag) - 6);
        String second = "\ntail text";
        Logger.logErrorExtended(tag, first + second);

        var logs = ShadowLog.getLogsForTag(Logger.getFullTag(tag));
        assertEquals(2, logs.size());
        assertEquals("(1/2)\n" + first, logs.get(0).msg);
        assertEquals("(2/2)\n" + second, logs.get(1).msg);
    }

    @Test public void stackTraceFormattersKeepEmbeddedFencesInsideCodeAndOmitMissingTraces() {
        String trace = "exception\n```\n# still in the trace";
        String[] traces = {null, trace, null};
        String plain = Logger.getStackTracesString(null, traces);
        String markdown = Logger.getStackTracesMarkdownString(null, traces);
        for (String formatted : List.of(plain, markdown)) {
            assertFalse(formatted.contains("null"));
            assertFalse(formatted.contains("Stacktrace 2"));
            var block = (FencedCodeBlock) Parser.builder().build().parse(formatted).getFirstChild().getNext();
            assertEquals(trace + "\n", block.getLiteral());
        }
        assertEquals("StackTraces: -", Logger.getStackTracesString(null, new String[]{null}));
        assertTrue(Logger.getStackTracesMarkdownString(null, new String[]{null}).contains("`-`"));
    }

    private static int payloadBudget(String tag) {
        return Logger.LOGGER_ENTRY_MAX_PAYLOAD - 3 - utf8Bytes(Logger.getFullTag(tag));
    }

    private static int utf8Bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8).length;
    }
}
