package com.termux.api.apis;

import android.app.Application;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;

import com.termux.api.TermuxApiReceiver;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowClipboardManager;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;

@RunWith(RobolectricTestRunner.class)
@Config(
    sdk = 37,
    application = Application.class,
    shadows = {
        CapturingResultReturner.class,
        ClipboardApiTest.CountingClipboardShadow.class
    }
)
public class ClipboardApiTest {

    private Application app;

    @Implements(ClipboardManager.class)
    public static class CountingClipboardShadow extends ShadowClipboardManager {
        static final AtomicInteger getPrimaryClipCalls = new AtomicInteger();

        @Implementation
        @Override
        protected ClipData getPrimaryClip() {
            getPrimaryClipCalls.incrementAndGet();
            return super.getPrimaryClip();
        }
    }

    @Before
    public void setUp() {
        app = RuntimeEnvironment.getApplication();
        CapturingResultReturner.reset();
        CountingClipboardShadow.getPrimaryClipCalls.set(0);
    }

    @After
    public void tearDown() {
        CapturingResultReturner.reset();
        CountingClipboardShadow.getPrimaryClipCalls.set(0);
    }

    @Test
    public void clipboardSetDoesNotReadPrimaryClipAndPreservesWhitespace() {
        TermuxApiReceiver receiver = new TermuxApiReceiver();

        CapturingResultReturner.stdin = "  copied-v2\n";
        ClipboardAPI.onReceive(receiver, app, new Intent()
            .putExtra("api_version", "2")
            .putExtra("set", true));
        assertEquals("v2 set must not call getPrimaryClip()", 0,
            CountingClipboardShadow.getPrimaryClipCalls.get());

        CapturingResultReturner.reset();
        ClipboardAPI.onReceive(receiver, app, new Intent()
            .putExtra("api_version", "2")
            .putExtra("set", false));
        assertEquals("v2 get must call getPrimaryClip() once", 1,
            CountingClipboardShadow.getPrimaryClipCalls.get());
        assertEquals("  copied-v2\n", CapturingResultReturner.singleOutput());

        CapturingResultReturner.reset();
        ClipboardAPI.onReceive(receiver, app, new Intent().putExtra("text", "copied-v1"));
        assertEquals("v1 set must not call getPrimaryClip()", 1,
            CountingClipboardShadow.getPrimaryClipCalls.get());

        CapturingResultReturner.reset();
        ClipboardAPI.onReceive(receiver, app, new Intent()
            .putExtra("api_version", "2")
            .putExtra("set", false));
        assertEquals("second v2 get must call getPrimaryClip() once more", 2,
            CountingClipboardShadow.getPrimaryClipCalls.get());
        assertEquals("copied-v1", CapturingResultReturner.singleOutput());
    }
}
