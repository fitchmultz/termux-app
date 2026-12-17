package com.termux.shared.termux.data;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;

import static org.junit.Assert.assertEquals;

public class TermuxUrlUtilsTest {
    private static void assertUrlsAre(String text, String... urls) {
        assertEquals(Arrays.asList(urls), new ArrayList<>(TermuxUrlUtils.extractUrls(text)));
    }

    @Test
    public void extractUrlsPreservesOrderSchemesAndFragments() {
        assertUrlsAre("hello http://example.com world", "http://example.com");
        assertUrlsAre("http://example.com\nhttp://another.com", "http://example.com", "http://another.com");
        assertUrlsAre("hello http://example.com world and http://more.example.com with secure https://more.example.com",
            "http://example.com", "http://more.example.com", "https://more.example.com");
        assertUrlsAre("hello https://example.com/#bar https://example.com/foo#bar",
            "https://example.com/#bar", "https://example.com/foo#bar");
    }
}
