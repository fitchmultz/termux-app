package com.termux.shared.termux.data;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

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

    @Test
    public void extractUrlsSupportsIpv6LiteralsAndUserinfo() {
        assertUrlsAre("Connect to http://[::1]:8080/x now", "http://[::1]:8080/x");
        assertUrlsAre("Auth https://user:pass@[2001:db8::1]/x done", "https://user:pass@[2001:db8::1]/x");
        assertUrlsAre("Zone http://[fe80::1%25eth0]:8080/status and http://[fe80::1%wlan0]/",
            "http://[fe80::1%25eth0]:8080/status", "http://[fe80::1%wlan0]/");
        assertUrlsAre("Mapped http://[::ffff:192.0.2.128]/test", "http://[::ffff:192.0.2.128]/test");
    }

    @Test
    public void extractUrlsAllowsQueryDirectlyAfterHostOrPort() {
        assertUrlsAre("Open https://example.com?tab=1 right now", "https://example.com?tab=1");
        assertUrlsAre("Port https://example.com:8443?x=1&y=2#top!", "https://example.com:8443?x=1&y=2#top");
        assertUrlsAre("Did you visit https://example.com?", "https://example.com");
        assertUrlsAre("Mail https://example.com?email=a@b.com.", "https://example.com?email=a@b.com");
    }

    @Test
    public void extractUrlsDoesNotTruncateIpv4PrefixedDomainsOrShortFinalLabels() {
        assertUrlsAre("See http://127.0.0.1.example.com/path and http://999.1.1.1/path",
            "http://127.0.0.1.example.com/path", "http://999.1.1.1/path");
        assertUrlsAre("Dash http://127.0.0.1-dev.example.com/a and single http://a.b/c",
            "http://127.0.0.1-dev.example.com/a", "http://a.b/c");
        assertUrlsAre("Loopback http://127.0.0.1. and http://127.0.0.1:8080/ok",
            "http://127.0.0.1", "http://127.0.0.1:8080/ok");
    }

    @Test
    public void extractUrlsAvoidsQuadraticBacktrackingInUserinfo() {
        StringBuilder hostile = new StringBuilder("http://");
        for (int i = 0; i < 40_000; i++) hostile.append(':');
        hostile.append(" http://a");
        for (int i = 0; i < 40_000; i++) hostile.append(':');
        hostile.append(" https://user:pass@example.com/x");

        long startNanos = System.nanoTime();
        assertUrlsAre(hostile.toString(), "http://a", "https://user:pass@example.com/x");
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
        assertTrue("Expected linear-time URL extraction, took " + elapsedMs + "ms", elapsedMs < 2000L);

        assertUrlsAre("https://user@example.com/x https://user:p:ass@example.com/y https://example.com/path@at",
            "https://user@example.com/x", "https://user:p:ass@example.com/y", "https://example.com/path@at");
    }

    @Test
    public void extractUrlsTrimsMarkdownEmphasisWithoutDamagingInternalOrPairedTokens() {
        assertUrlsAre("*https://example.com/foo* **https://example.com/bar**.",
            "https://example.com/foo", "https://example.com/bar");
        assertUrlsAre("_https://example.com/foo_ __https://example.com/bar__!",
            "https://example.com/foo", "https://example.com/bar");
        assertUrlsAre("_https://example.com/foo_bar_ (_https://en.wikipedia.org/wiki/Foo_(bar)_).",
            "https://example.com/foo_bar", "https://en.wikipedia.org/wiki/Foo_(bar)");
        assertUrlsAre("**_https://example.com/baz_**", "https://example.com/baz");
        assertUrlsAre("https://example.com/a*b/c_d https://docs.python.org/3/reference/datamodel.html#object.__init__ https://example.com/_private_ https://example.com/foo__bar__",
            "https://example.com/a*b/c_d",
            "https://docs.python.org/3/reference/datamodel.html#object.__init__",
            "https://example.com/_private_",
            "https://example.com/foo__bar__");
        assertUrlsAre("https://example.com/foo_ _https://example.com/foo__bar___",
            "https://example.com/foo",
            "https://example.com/foo__bar__");
    }

    @Test
    public void trimTrailingPunctuationIsLinearOnAlternatingUnderscoresAndDots() {
        StringBuilder hostile = new StringBuilder("http://a/x");
        for (int i = 0; i < 20_000; i++) hostile.append("_.");
        hostile.append('_');

        long startNanos = System.nanoTime();
        assertUrlsAre(hostile.toString(), "http://a/x");
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
        assertTrue("Expected O(n) trailing punctuation trimming, took " + elapsedMs + "ms", elapsedMs < 500L);
    }
}
