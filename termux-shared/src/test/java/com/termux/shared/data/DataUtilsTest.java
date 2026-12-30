package com.termux.shared.data;

import org.junit.Test;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

public class DataUtilsTest {
    @Test public void nonFiniteTextAndUnorderedRangesUseTheDefault() {
        for (String value : new String[]{"NaN", "Infinity", "-Infinity", "1e100"}) {
            assertEquals(7f, DataUtils.getFloatFromString(value, 7f), 0f);
        }
        assertEquals(1.5f, DataUtils.getFloatFromString("1.5", 7f), 0f);
        assertEquals(7f, DataUtils.rangedOrDefault(Float.NaN, 7f, 0f, 2f), 0f);
        assertEquals(7f, DataUtils.rangedOrDefault(1f, 7f, Float.NaN, 2f), 0f);
        assertEquals(2f, DataUtils.rangedOrDefault(2f, 7f, 0f, 2f), 0f);
    }

    @Test public void stringArrayReplacementSkipsNullArgumentsAndPreservesNullItems() {
        String[] argv = {"~/bin", null, "-v"};
        DataUtils.replaceSubStringsInStringArrayItems(null, "~", "/home");
        DataUtils.replaceSubStringsInStringArrayItems(argv, null, "/home");
        DataUtils.replaceSubStringsInStringArrayItems(argv, "~", null);
        assertArrayEquals(new String[]{"~/bin", null, "-v"}, argv);
        DataUtils.replaceSubStringsInStringArrayItems(argv, "~", "/home");
        assertArrayEquals(new String[]{"/home/bin", null, "-v"}, argv);
    }
}
