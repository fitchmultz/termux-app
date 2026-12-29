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

    @Test
    public void extractUrlsTrimsSentencePunctuationAndDeduplicatesNormalizedUrls() {
        for (char punctuation : ".,;:!?".toCharArray()) {
            assertUrlsAre("See https://example.com/foo" + punctuation, "https://example.com/foo");
        }
        assertUrlsAre("See https://example.com/foo?!, then https://example.com/bar#section; " +
                "and https://example.com/foo.",
            "https://example.com/foo", "https://example.com/bar#section");
        assertUrlsAre("https://example.com/foo/ https://example.com/?a=b&c= https://example.com/%21",
            "https://example.com/foo/", "https://example.com/?a=b&c=", "https://example.com/%21");
    }

    @Test
    public void extractUrlsKeepsPairedParenthesesInMarkdownAndProse() {
        assertUrlsAre("[foo](https://example.com/foo). (https://example.com/bar).",
            "https://example.com/foo", "https://example.com/bar");
        assertUrlsAre("https://en.wikipedia.org/wiki/Foo_(bar) (https://example.com/foo_(one(two))).",
            "https://en.wikipedia.org/wiki/Foo_(bar)", "https://example.com/foo_(one(two))");
        assertUrlsAre("https://example.com/foo)(bar))!", "https://example.com/foo)(bar)");
        assertUrlsAre("(https://example.com/#foo)", "https://example.com/#foo");
    }
}
