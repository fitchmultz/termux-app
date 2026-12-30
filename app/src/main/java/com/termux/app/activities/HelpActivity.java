package com.termux.app.activities;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebBackForwardList;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;

import com.termux.R;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import java.util.function.Consumer;

/** Basic embedded browser for viewing help pages. */
public final class HelpActivity extends AppCompatActivity {

    private static final String LOG_TAG = "HelpActivity";
    private static final String STATE_WEBVIEW = "help_webview_state";
    private static final String STATE_LAST_URL = "help_last_url";

    WebView mWebView;
    FrameLayout mRootLayout;
    ProgressBar mProgressBar;
    LinearLayout mErrorView;
    Button mReloadButton;
    Consumer<Intent> mExternalLauncher = this::startActivity;
    private String mLastUrl = TermuxConstants.TERMUX_WIKI_URL;

    private final OnBackPressedCallback mHistoryCallback = new OnBackPressedCallback(false) {
        @Override
        public void handleOnBackPressed() {
            if (mWebView != null && mWebView.canGoBack()) {
                mWebView.goBack();
            } else {
                setEnabled(false);
                getOnBackPressedDispatcher().onBackPressed();
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        mRootLayout = new FrameLayout(this);

        mProgressBar = new ProgressBar(this);
        mProgressBar.setIndeterminate(true);
        FrameLayout.LayoutParams progressParams = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        mProgressBar.setLayoutParams(progressParams);

        mErrorView = buildErrorView();
        mErrorView.setVisibility(View.GONE);

        mRootLayout.addView(mProgressBar);
        mRootLayout.addView(mErrorView);
        setContentView(mRootLayout);

        getOnBackPressedDispatcher().addCallback(this, mHistoryCallback);

        attachWebView();

        boolean restored = false;
        if (savedInstanceState != null) {
            String savedUrl = savedInstanceState.getString(STATE_LAST_URL);
            if (savedUrl != null && isInlineWikiUrl(Uri.parse(savedUrl))) {
                mLastUrl = savedUrl;
            }
            Bundle webViewState = savedInstanceState.getBundle(STATE_WEBVIEW);
            if (webViewState != null && mWebView.restoreState(webViewState) != null) {
                restored = true;
            }
        }

        if (restored) {
            mProgressBar.setVisibility(View.GONE);
            mHistoryCallback.setEnabled(mWebView.canGoBack());
        } else {
            mProgressBar.setVisibility(View.VISIBLE);
            mWebView.loadUrl(mLastUrl);
        }
    }

    private LinearLayout buildErrorView() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setGravity(Gravity.CENTER);
        int padding = Math.round(24 * getResources().getDisplayMetrics().density);
        layout.setPadding(padding, padding, padding, padding);
        layout.setLayoutParams(new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        TextView message = new TextView(this);
        message.setGravity(Gravity.CENTER);
        message.setText("The help page renderer stopped. Tap Retry to reload.");
        layout.addView(message);

        mReloadButton = new Button(this);
        mReloadButton.setText(R.string.bootstrap_error_try_again);
        mReloadButton.setMinHeight(Math.round(48 * getResources().getDisplayMetrics().density));
        mReloadButton.setOnClickListener(v -> reloadAfterRendererGone());
        LinearLayout.LayoutParams buttonParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        buttonParams.topMargin = Math.round(16 * getResources().getDisplayMetrics().density);
        layout.addView(mReloadButton, buttonParams);

        return layout;
    }

    private void attachWebView() {
        destroyWebView();

        WebView webView = new WebView(this);
        WebSettings settings = webView.getSettings();
        settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);

        webView.setLayoutParams(new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        webView.setWebViewClient(createWebViewClient());

        mWebView = webView;
        mRootLayout.addView(webView, 0);
    }

    private void reloadAfterRendererGone() {
        mErrorView.setVisibility(View.GONE);
        attachWebView();
        mProgressBar.setVisibility(View.VISIBLE);
        mWebView.loadUrl(mLastUrl);
    }

    private WebViewClient createWebViewClient() {
        return new WebViewClient() {
            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                if (view != mWebView) return;
                if (url != null && isInlineWikiUrl(Uri.parse(url))) {
                    mLastUrl = url;
                }
                mErrorView.setVisibility(View.GONE);
                mProgressBar.setVisibility(View.VISIBLE);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if (view == null || view != mWebView || request == null) return true;
                if (!request.isForMainFrame()) return true;
                return handleMainFrameNavigation(request.getUrl());
            }

            @SuppressWarnings("deprecation")
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                if (view == null || view != mWebView) return true;
                return handleMainFrameNavigation(url == null ? null : Uri.parse(url));
            }

            @Override
            public void doUpdateVisitedHistory(WebView view, String url, boolean isReload) {
                if (view == mWebView) mHistoryCallback.setEnabled(view.canGoBack());
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (view != mWebView) return;
                if (url != null && isInlineWikiUrl(Uri.parse(url))) {
                    mLastUrl = url;
                }
                mHistoryCallback.setEnabled(view.canGoBack());
                mProgressBar.setVisibility(View.GONE);
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (view != mWebView) return;
                if (request == null || request.isForMainFrame()) {
                    mProgressBar.setVisibility(View.GONE);
                }
            }

            @SuppressWarnings("deprecation")
            @Override
            public void onReceivedError(WebView view, int errorCode, String description, String failingUrl) {
                if (view != mWebView) return;
                mProgressBar.setVisibility(View.GONE);
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                if (view != mWebView) return true;
                String currentUrl = view.getUrl();
                if (currentUrl != null && isInlineWikiUrl(Uri.parse(currentUrl))) {
                    mLastUrl = currentUrl;
                }
                Logger.logWarn(LOG_TAG, "Help WebView render process gone (didCrash="
                    + (detail != null && detail.didCrash()) + ")");
                destroyWebView();
                mHistoryCallback.setEnabled(false);
                mProgressBar.setVisibility(View.GONE);
                mErrorView.setVisibility(View.VISIBLE);
                return true;
            }
        };
    }

    private boolean handleMainFrameNavigation(@Nullable Uri uri) {
        if (uri == null) {
            mProgressBar.setVisibility(View.GONE);
            return true;
        }
        if (isInlineWikiUrl(uri)) {
            mLastUrl = uri.toString();
            mErrorView.setVisibility(View.GONE);
            mProgressBar.setVisibility(View.VISIBLE);
            return false;
        }

        mProgressBar.setVisibility(View.GONE);
        String scheme = uri.getScheme();
        if ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) {
            try {
                mExternalLauncher.accept(new Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (ActivityNotFoundException | SecurityException e) {
                Logger.logWarn(LOG_TAG, "Failed to open external help URL: " + e.getMessage());
            }
        }
        return true;
    }

    static boolean isInlineWikiUrl(@Nullable Uri uri) {
        if (uri == null) return false;
        if (!"https".equalsIgnoreCase(uri.getScheme())) return false;
        if (uri.getUserInfo() != null) return false;
        Uri wikiUri = Uri.parse(TermuxConstants.TERMUX_WIKI_URL);
        String expectedHost = wikiUri.getHost();
        if (expectedHost == null || !expectedHost.equalsIgnoreCase(uri.getHost())) return false;
        if (uri.getPort() != wikiUri.getPort()) return false;
        String raw = uri.toString();
        String base = TermuxConstants.TERMUX_WIKI_URL;
        if (raw.length() < base.length()) return false;
        if (!raw.regionMatches(true, 0, base, 0, base.length())) return false;
        if (raw.length() == base.length()) return true;
        char boundary = raw.charAt(base.length());
        return boundary == '/' || boundary == '?' || boundary == '#';
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (mWebView != null) {
            mWebView.onResume();
        }
    }

    @Override
    protected void onPause() {
        if (mWebView != null) {
            mWebView.onPause();
        }
        super.onPause();
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putString(STATE_LAST_URL, mLastUrl);
        if (mWebView != null) {
            Bundle webViewState = new Bundle();
            WebBackForwardList list = mWebView.saveState(webViewState);
            if (list != null || !webViewState.isEmpty()) {
                outState.putBundle(STATE_WEBVIEW, webViewState);
            }
        }
    }

    private void destroyWebView() {
        WebView webView = mWebView;
        mWebView = null;
        if (webView != null) {
            webView.stopLoading();
            // WebView.destroy() requires removal from the view system first.
            if (webView.getParent() instanceof ViewGroup) {
                ((ViewGroup) webView.getParent()).removeView(webView);
            }
            webView.removeAllViews();
            webView.setWebViewClient(null);
            webView.destroy();
        }
    }

    @Override
    protected void onDestroy() {
        destroyWebView();
        super.onDestroy();
    }
}
