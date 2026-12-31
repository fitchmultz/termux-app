package com.termux.shared.shell;

import com.termux.shared.data.DataUtils;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class ShellAndDataUtilsTest {

    @Test
    public void argumentTokenizerPreservesTrailingBackslashInDoubleQuotes() {
        assertEquals(List.of("abc\\"), ArgumentTokenizer.tokenize("\"abc\\"));
        assertEquals(List.of("one", "two\\"), ArgumentTokenizer.tokenize("one \"two\\"));
    }

    @Test
    public void stringifiedArgumentsRoundTripControlCharactersAndLiteralEscapes() {
        String input = "'' 'line\ncolumn\ttail\rback\bform\f' 'literal\\n\\t\\r\\b\\f' 'quote\" and slash\\'";
        var expected = List.of("", "line\ncolumn\ttail\rback\bform\f", "literal\\n\\t\\r\\b\\f", "quote\" and slash\\");
        assertEquals(expected, ArgumentTokenizer.tokenize(input, false));
        assertEquals(expected, ArgumentTokenizer.tokenize(
            String.join(" ", ArgumentTokenizer.tokenize(input, true)), false));
    }

    @Test
    public void truncatedCommandOutputUsesUtf8ByteBudgetWithoutSplittingCodePoints() {
        // Each '🚀' (U+1F680) is 2 UTF-16 chars and 4 UTF-8 bytes.
        String rockets = "🚀🚀🚀"; // 12 UTF-8 bytes
        assertEquals(rockets, DataUtils.getTruncatedCommandOutput(rockets, 12, true, false, false));

        String fromEnd = DataUtils.getTruncatedCommandOutput(rockets, 9, true, false, false);
        assertEquals("🚀🚀", fromEnd);
        assertTrue(fromEnd.getBytes(StandardCharsets.UTF_8).length <= 9);

        String fromStart = DataUtils.getTruncatedCommandOutput(rockets, 9, false, false, false);
        assertEquals("🚀🚀", fromStart);
        assertTrue(fromStart.getBytes(StandardCharsets.UTF_8).length <= 9);

        assertEquals("🚀🚀🚀🚀🚀", DataUtils.getTruncatedCommandOutput("🚀🚀🚀🚀🚀", 20, true, false, true));
        String withPrefix = DataUtils.getTruncatedCommandOutput("🚀🚀🚀🚀🚀🚀", 20, true, false, true);
        assertEquals("(truncated) 🚀🚀", withPrefix);
        assertEquals(20, withPrefix.getBytes(StandardCharsets.UTF_8).length);

        // Short string within maxLength with addPrefix=true must remain untruncated.
        assertEquals("abc", DataUtils.getTruncatedCommandOutput("abc", 5, true, false, true));
        // Over-budget string when maxLength cannot even fit prefix must never exceed maxLength.
        assertEquals("", DataUtils.getTruncatedCommandOutput("abcdefghij", 5, true, false, true));
    }
}
