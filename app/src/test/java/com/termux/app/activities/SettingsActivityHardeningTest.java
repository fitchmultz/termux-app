package com.termux.app.activities;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.preference.Preference;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowToast;

import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(application = android.app.Application.class)
public class SettingsActivityHardeningTest {

    public static class Host extends AppCompatActivity {
        @Override
        protected void onCreate(Bundle savedInstanceState) {
            setTheme(androidx.appcompat.R.style.Theme_AppCompat);
            super.onCreate(savedInstanceState);
        }
    }

    public static class ControlledRootFragment extends SettingsActivity.RootPreferencesFragment {
        final Queue<Runnable> tasks = new ArrayDeque<>();
        final AtomicInteger aboutBuilds = new AtomicInteger();
        final AtomicBoolean apiInstalled = new AtomicBoolean(false);
        final AtomicBoolean failAbout = new AtomicBoolean(false);

        @Override
        protected Executor backgroundExecutor() {
            return tasks::add;
        }

        @Override
        protected boolean isTermuxApiInstalled(@NonNull Context app) {
            return apiInstalled.get();
        }

        @Override
        protected Intent buildAboutReport(@NonNull Context app) {
            aboutBuilds.incrementAndGet();
            if (failAbout.get()) {
                throw new IllegalStateException("Simulated report failure");
            }
            return new Intent("com.termux.test.ABOUT_REPORT");
        }

        void drainOne() {
            Runnable next = tasks.poll();
            assertNotNull("Expected queued background task", next);
            next.run();
            shadowOf(Looper.getMainLooper()).idle();
        }
    }

    private ControlledRootFragment attach(Host host, ControlledRootFragment fragment) {
        host.getSupportFragmentManager().beginTransaction()
            .replace(android.R.id.content, fragment).commitNow();
        return fragment;
    }

    @Test
    public void aboutDeduplicatesInFlightClicksRecoversFromErrorAndShowsToast() {
        ShadowToast.reset();
        try (ActivityController<Host> controller = Robolectric.buildActivity(Host.class).setup()) {
            Host host = controller.get();
            ControlledRootFragment fragment = attach(host, new ControlledRootFragment());
            fragment.apiInstalled.set(true);
            fragment.drainOne();
            assertTrue(fragment.findPreference("termux_api").isVisible());

            Preference about = fragment.findPreference("about");
            assertNotNull(about);

            // Rapid double-click while in flight triggers only one build.
            about.performClick();
            about.performClick();
            assertEquals(1, fragment.tasks.size());

            // Simulate failure -> .exceptionally logs, shows toast, and clears in-flight guard.
            fragment.failAbout.set(true);
            fragment.drainOne();
            assertEquals(1, fragment.aboutBuilds.get());
            assertNull(shadowOf(host).getNextStartedActivity());
            assertNotNull("Expected error toast on About failure", ShadowToast.getLatestToast());
            assertTrue(ShadowToast.getTextOfLatestToast().contains("Simulated report failure"));

            // Retry now succeeds and launches exactly one Activity.
            fragment.failAbout.set(false);
            about.performClick();
            fragment.drainOne();
            assertEquals(2, fragment.aboutBuilds.get());
            Intent launched = shadowOf(host).getNextStartedActivity();
            assertNotNull(launched);
            assertEquals("com.termux.test.ABOUT_REPORT", launched.getAction());
            assertNull(shadowOf(host).getNextStartedActivity());
        }
    }

    @Test
    public void onDestroyCancelsPendingFuturesAndSavedStateBlocksAboutLaunch() {
        // Case 1: onDestroy cancels pending About future.
        ActivityController<Host> controller = Robolectric.buildActivity(Host.class).setup();
        Host host = controller.get();
        ControlledRootFragment fragment = attach(host, new ControlledRootFragment());
        fragment.drainOne(); // api check
        fragment.findPreference("about").performClick();
        assertEquals(1, fragment.tasks.size());
        controller.pause().stop().destroy();
        fragment.drainOne();
        assertNull("Destroyed fragment must not start ReportActivity", shadowOf(host).getNextStartedActivity());

        // Case 2: State saved blocks ReportActivity launch even if background build completes.
        ActivityController<Host> controller2 = Robolectric.buildActivity(Host.class).setup();
        Host host2 = controller2.get();
        ControlledRootFragment fragment2 = attach(host2, new ControlledRootFragment());
        fragment2.drainOne(); // api check
        fragment2.findPreference("about").performClick();
        controller2.pause().saveInstanceState(new Bundle()).stop();
        assertTrue(fragment2.getParentFragmentManager().isStateSaved());
        fragment2.drainOne();
        assertNull("State-saved fragment must not start ReportActivity", shadowOf(host2).getNextStartedActivity());
        controller2.destroy();
    }

    @Test
    public void defaultTermuxApiVisibilityUsesPackageContextWithoutCrashingWhenAbsent() {
        try (ActivityController<SettingsActivity> controller = Robolectric.buildActivity(SettingsActivity.class).setup()) {
            SettingsActivity activity = controller.get();
            var root = (SettingsActivity.RootPreferencesFragment)
                activity.getSupportFragmentManager().findFragmentById(com.termux.R.id.settings);
            assertNotNull(root);
            assertFalse(root.isTermuxApiInstalled(activity.getApplicationContext()));
        }
    }
}
