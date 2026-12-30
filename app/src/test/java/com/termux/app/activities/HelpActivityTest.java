package com.termux.app.activities;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import com.termux.shared.termux.TermuxConstants;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowWebView;

import java.util.Collections;
import java.util.Map;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(application = android.app.Application.class)
public class HelpActivityTest {

    private static WebResourceRequest request(String url, boolean mainFrame) {
        return new WebResourceRequest() {
            @Override public Uri getUrl() { return url == null ? null : Uri.parse(url); }
            @Override public boolean isForMainFrame() { return mainFrame; }
            @Override public boolean isRedirect() { return false; }
            @Override public boolean hasGesture() { return false; }
            @Override public String getMethod() { return "GET"; }
            @Override public Map<String, String> getRequestHeaders() { return Collections.emptyMap(); }
        };
    }

    // The WebView creates this detail in production; its only constructor is deprecated.
    @SuppressWarnings("deprecation")
    private static RenderProcessGoneDetail rendererCrash(boolean didCrash) {
        return new RenderProcessGoneDetail() {
            @Override public boolean didCrash() { return didCrash; }
            @Override public int rendererPriorityAtExit() { return 0; }
        };
    }

    @Test
    public void backIsConsumedOnlyWhileThereIsWebHistory() {
        try (ActivityController<HelpActivity> controller = Robolectric.buildActivity(HelpActivity.class).setup()) {
            HelpActivity activity = controller.get();
            WebView view = activity.mWebView;
            ShadowWebView shadow = shadowOf(view);
            WebViewClient client = shadow.getWebViewClient();
            assertFalse(activity.getOnBackPressedDispatcher().hasEnabledCallbacks());
            shadow.pushEntryToHistory(TermuxConstants.TERMUX_WIKI_URL);
            shadow.pushEntryToHistory(TermuxConstants.TERMUX_WIKI_URL + "/Help");
            client.doUpdateVisitedHistory(view, TermuxConstants.TERMUX_WIKI_URL + "/Help", false);
            assertTrue(activity.getOnBackPressedDispatcher().hasEnabledCallbacks());
            activity.getOnBackPressedDispatcher().onBackPressed();
            assertEquals(1, shadow.getGoBackInvocations());
            assertFalse(activity.isFinishing());
            client.onPageFinished(view, TermuxConstants.TERMUX_WIKI_URL);
            assertFalse(activity.getOnBackPressedDispatcher().hasEnabledCallbacks());
        }
    }

    @Test
    public void staleEnabledBackCallbackRedispatchesAndFinishesWhenCannotGoBack() {
        try (ActivityController<HelpActivity> controller = Robolectric.buildActivity(HelpActivity.class).setup()) {
            HelpActivity activity = controller.get();
            WebView view = activity.mWebView;
            ShadowWebView shadow = shadowOf(view);
            WebViewClient client = shadow.getWebViewClient();

            shadow.pushEntryToHistory(TermuxConstants.TERMUX_WIKI_URL);
            shadow.pushEntryToHistory(TermuxConstants.TERMUX_WIKI_URL + "/Help");
            client.doUpdateVisitedHistory(view, TermuxConstants.TERMUX_WIKI_URL + "/Help", false);
            assertTrue(activity.getOnBackPressedDispatcher().hasEnabledCallbacks());

            // Rapid Back before history callback updates: canGoBack() is now false.
            view.clearHistory();
            activity.getOnBackPressedDispatcher().onBackPressed();

            assertFalse(activity.getOnBackPressedDispatcher().hasEnabledCallbacks());
            assertEquals(0, shadow.getGoBackInvocations());
            assertTrue("Back press must not be swallowed when canGoBack() is false", activity.isFinishing());
        }
    }

    @Test
    public void destroyReleasesBothLoadingAndDisplayedWebViews() {
        for (boolean loaded : new boolean[]{false, true}) {
            ActivityController<HelpActivity> controller = Robolectric.buildActivity(HelpActivity.class).setup();
            HelpActivity activity = controller.get();
            WebView webView = activity.mWebView;
            ShadowWebView shadow = shadowOf(webView);
            WebViewClient client = shadow.getWebViewClient();
            if (loaded) {
                client.onPageFinished(webView, TermuxConstants.TERMUX_WIKI_URL);
                assertNotNull(webView.getParent());
            }
            controller.pause().stop().destroy();
            assertNull(activity.mWebView);
            assertNull(webView.getParent());
            assertTrue(shadow.wasDestroyCalled());
            client.onPageFinished(webView, TermuxConstants.TERMUX_WIKI_URL);
            assertNull(webView.getParent());
            assertTrue(client.shouldOverrideUrlLoading(webView, request(TermuxConstants.TERMUX_WIKI_URL, true)));
        }
    }

    @Test
    public void renderProcessGoneTearsDownWebViewShowsErrorAndReloadsOnRetry() {
        try (ActivityController<HelpActivity> controller = Robolectric.buildActivity(HelpActivity.class).setup()) {
            HelpActivity activity = controller.get();
            WebView original = activity.mWebView;
            ShadowWebView originalShadow = shadowOf(original);
            WebViewClient client = originalShadow.getWebViewClient();

            originalShadow.pushEntryToHistory(TermuxConstants.TERMUX_WIKI_URL);
            originalShadow.pushEntryToHistory(TermuxConstants.TERMUX_WIKI_URL + "/Page");
            client.doUpdateVisitedHistory(original, TermuxConstants.TERMUX_WIKI_URL + "/Page", false);
            assertTrue(activity.getOnBackPressedDispatcher().hasEnabledCallbacks());

            assertTrue(client.onRenderProcessGone(original, rendererCrash(true)));
            assertNull(activity.mWebView);
            assertNull(original.getParent());
            assertTrue(originalShadow.wasDestroyCalled());
            assertFalse(activity.getOnBackPressedDispatcher().hasEnabledCallbacks());
            assertEquals(View.GONE, activity.mProgressBar.getVisibility());
            assertEquals(View.VISIBLE, activity.mErrorView.getVisibility());

            // Stale callback after teardown still returns true and does not throw.
            assertTrue(client.onRenderProcessGone(original, rendererCrash(false)));

            activity.mReloadButton.performClick();
            assertNotNull(activity.mWebView);
            assertNotSame(original, activity.mWebView);
            assertSame(activity.mRootLayout, activity.mWebView.getParent());
            assertEquals(View.GONE, activity.mErrorView.getVisibility());
            assertEquals(View.VISIBLE, activity.mProgressBar.getVisibility());
            assertFalse(activity.mWebView.getSettings().getAllowFileAccess());
            assertFalse(activity.mWebView.getSettings().getAllowContentAccess());
        }
    }

    @Test
    public void shouldOverrideUrlLoadingEnforcesWikiBoundariesSchemesMainFrameAndExceptions() {
        try (ActivityController<HelpActivity> controller = Robolectric.buildActivity(HelpActivity.class).setup()) {
            HelpActivity activity = controller.get();
            WebView view = activity.mWebView;
            WebViewClient client = shadowOf(view).getWebViewClient();

            // Valid inline wiki URLs (exact, /, ?, #).
            assertFalse(client.shouldOverrideUrlLoading(view, request(TermuxConstants.TERMUX_WIKI_URL, true)));
            assertFalse(client.shouldOverrideUrlLoading(view, request(TermuxConstants.TERMUX_WIKI_URL + "/wiki/Main", true)));
            assertFalse(client.shouldOverrideUrlLoading(view, request(TermuxConstants.TERMUX_WIKI_URL + "?action=history", true)));
            assertFalse(client.shouldOverrideUrlLoading(view, request(TermuxConstants.TERMUX_WIKI_URL + "#section", true)));
            assertNull(shadowOf(activity).getNextStartedActivity());

            // Subframe requests are always blocked (never inline, never ACTION_VIEW).
            assertTrue(client.shouldOverrideUrlLoading(view, request(TermuxConstants.TERMUX_WIKI_URL + "/frame", false)));
            assertTrue(client.shouldOverrideUrlLoading(view, request("https://example.com", false)));
            assertNull(shadowOf(activity).getNextStartedActivity());

            // Null request / null uri / stale view are blocked.
            assertTrue(client.shouldOverrideUrlLoading(view, (WebResourceRequest) null));
            assertTrue(client.shouldOverrideUrlLoading(view, request(null, true)));
            assertTrue(client.shouldOverrideUrlLoading(new WebView(activity), request(TermuxConstants.TERMUX_WIKI_URL, true)));

            // Non-http(s) schemes are blocked without launching ACTION_VIEW.
            for (String blocked : new String[]{
                "file:///data/data/com.termux/files/home/.bashrc",
                "content://com.termux.documents/tree/root",
                "javascript:alert(1)",
                "intent://scan/#Intent;scheme=zxing;end",
                "tel:5551234"
            }) {
                assertTrue("Expected blocked scheme: " + blocked,
                    client.shouldOverrideUrlLoading(view, request(blocked, true)));
                assertNull("Must not startActivity for " + blocked, shadowOf(activity).getNextStartedActivity());
            }

            // Host-suffix, userinfo, port, and http downgrade are treated as external, not inline.
            for (String external : new String[]{
                TermuxConstants.TERMUX_WIKI_URL + ".evil.com/wiki",
                "https://wiki.termux.com@evil.com/wiki",
                "https://wiki.termux.com:8443/wiki",
                "http://wiki.termux.com/wiki"
            }) {
                assertTrue("Expected external override: " + external,
                    client.shouldOverrideUrlLoading(view, request(external, true)));
                Intent started = shadowOf(activity).getNextStartedActivity();
                assertNotNull("Expected ACTION_VIEW for " + external, started);
                assertEquals(Intent.ACTION_VIEW, started.getAction());
                assertEquals(Uri.parse(external), started.getData());
                assertEquals(View.GONE, activity.mProgressBar.getVisibility());
                assertSame("WebView must remain attached after redirect", activity.mRootLayout, view.getParent());
            }

            // ActivityNotFoundException and SecurityException still return true (no inline fallback).
            activity.mExternalLauncher = intent -> { throw new ActivityNotFoundException("No browser"); };
            assertTrue(client.shouldOverrideUrlLoading(view, request("https://example.org/docs", true)));
            assertEquals(View.GONE, activity.mProgressBar.getVisibility());

            activity.mExternalLauncher = intent -> { throw new SecurityException("Denied"); };
            assertTrue(client.shouldOverrideUrlLoading(view, request("https://example.org/private", true)));
            assertEquals(View.GONE, activity.mProgressBar.getVisibility());
        }
    }

    @Test
    public void persistentRootHidesSpinnerOnFinishedRedirectAndMainFrameError() {
        try (ActivityController<HelpActivity> controller = Robolectric.buildActivity(HelpActivity.class).setup()) {
            HelpActivity activity = controller.get();
            WebView view = activity.mWebView;
            WebViewClient client = shadowOf(view).getWebViewClient();

            assertSame(activity.mRootLayout, view.getParent());
            assertEquals(View.VISIBLE, activity.mProgressBar.getVisibility());

            client.onPageFinished(view, TermuxConstants.TERMUX_WIKI_URL);
            assertEquals(View.GONE, activity.mProgressBar.getVisibility());
            assertSame(activity.mRootLayout, view.getParent());

            // Simulate wiki link load followed by 3xx redirect to external URL.
            assertFalse(client.shouldOverrideUrlLoading(view, request(TermuxConstants.TERMUX_WIKI_URL + "/redirect", true)));
            assertEquals(View.VISIBLE, activity.mProgressBar.getVisibility());
            assertTrue(client.shouldOverrideUrlLoading(view, request("https://github.com/termux", true)));
            assertEquals(View.GONE, activity.mProgressBar.getVisibility());
            assertSame(activity.mRootLayout, view.getParent());

            // Simulate main-frame load error hiding spinner.
            client.onPageStarted(view, TermuxConstants.TERMUX_WIKI_URL + "/broken", null);
            assertEquals(View.VISIBLE, activity.mProgressBar.getVisibility());
            client.onReceivedError(view, request(TermuxConstants.TERMUX_WIKI_URL + "/broken", true), (WebResourceError) null);
            assertEquals(View.GONE, activity.mProgressBar.getVisibility());
        }
    }

    @Test
    public void webSettingsHardenedLifecycleForwardedNoCacheClearAndStateRestored() {
        ActivityController<HelpActivity> controller = Robolectric.buildActivity(HelpActivity.class).setup();
        HelpActivity activity = controller.get();
        WebView view = activity.mWebView;
        ShadowWebView shadow = shadowOf(view);
        WebSettings settings = view.getSettings();

        assertFalse(settings.getAllowFileAccess());
        assertFalse(settings.getAllowContentAccess());
        assertFalse("Unconditional clearCache(true) must not be called", shadow.wasClearCacheCalled());
        assertTrue(shadow.wasOnResumeCalled());

        String deepPage = TermuxConstants.TERMUX_WIKI_URL + "/wiki/Touch_Keyboard";
        shadow.pushEntryToHistory(TermuxConstants.TERMUX_WIKI_URL);
        shadow.pushEntryToHistory(deepPage);
        shadow.getWebViewClient().onPageFinished(view, deepPage);

        Bundle saved = new Bundle();
        controller.pause().saveInstanceState(saved);
        assertTrue(shadow.wasOnPauseCalled());
        controller.stop().destroy();

        try (ActivityController<HelpActivity> recreated = Robolectric.buildActivity(HelpActivity.class).setup(saved)) {
            HelpActivity next = recreated.get();
            assertEquals(deepPage, next.mWebView.getUrl());
        }
    }
}
