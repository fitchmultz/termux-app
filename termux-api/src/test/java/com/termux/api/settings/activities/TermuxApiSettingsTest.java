package com.termux.api.settings.activities;

import android.app.Application;
import android.content.Context;
import android.os.Bundle;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.fragment.app.FragmentActivity;
import androidx.preference.Preference;

import com.termux.api.R;
import com.termux.api.settings.fragments.termux_api_app.TermuxAPIPreferencesFragment;
import com.termux.shared.models.ReportInfo;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class)
public class TermuxApiSettingsTest {

    public static class TestHostActivity extends FragmentActivity {
        @Override
        protected void onCreate(Bundle savedInstanceState) {
            setTheme(com.termux.shared.R.style.Theme_BaseActivity_DayNight_NoActionBar);
            super.onCreate(savedInstanceState);
            setContentView(R.layout.activity_termux_api_settings);
        }
    }

    public static class TestRootPreferencesFragment extends TermuxAPISettingsActivity.RootPreferencesFragment {
        final CountDownLatch prefsChecked = new CountDownLatch(1);
        final CountDownLatch aboutBuildStarted = new CountDownLatch(1);
        final CountDownLatch releaseAboutBuild = new CountDownLatch(1);
        final AtomicInteger aboutBuildCount = new AtomicInteger();
        final AtomicInteger reportStartCount = new AtomicInteger();
        final AtomicBoolean reportStartedOnMain = new AtomicBoolean();
        final AtomicBoolean prefsBuiltWithAppContext = new AtomicBoolean();
        final AtomicBoolean aboutBuiltWithAppContext = new AtomicBoolean();
        volatile ExecutorService createdExecutor;

        @Override
        protected ExecutorService createBackgroundExecutor() {
            createdExecutor = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "TestSettingsWorker");
                t.setDaemon(true);
                return t;
            });
            return createdExecutor;
        }

        @Override
        protected boolean hasTermuxAPIPreferences(@NonNull Context appContext) {
            prefsBuiltWithAppContext.set(appContext instanceof Application);
            prefsChecked.countDown();
            return true;
        }

        @Override
        protected ReportInfo buildAboutReportInfo(@NonNull Context appContext) {
            aboutBuiltWithAppContext.set(appContext instanceof Application);
            aboutBuildCount.incrementAndGet();
            aboutBuildStarted.countDown();
            try {
                releaseAboutBuild.await(3, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new ReportInfo("About", "Test", "About");
        }

        @Override
        protected void startAboutReportActivity(@NonNull Context context, @NonNull ReportInfo reportInfo) {
            reportStartedOnMain.set(Looper.myLooper() == Looper.getMainLooper());
            reportStartCount.incrementAndGet();
        }
    }

    // R13-18: Main-looper preference updates, deduplicated About clicks, and managed executor shutdown
    @Test
    public void r13_18_rootPreferencesUpdatesOnMainLooperDeduplicatesAboutAndCancelsOnDestroy() throws Exception {
        var controller = Robolectric.buildActivity(TestHostActivity.class).setup();
        TestRootPreferencesFragment fragment = new TestRootPreferencesFragment();
        controller.get().getSupportFragmentManager()
            .beginTransaction()
            .replace(R.id.settings, fragment)
            .commitNow();

        assertTrue("Background preference check must run", fragment.prefsChecked.await(3, TimeUnit.SECONDS));
        assertTrue("Preference check must use Application context", fragment.prefsBuiltWithAppContext.get());

        // Drain worker completion -> posted main callback updates visibility on main looper.
        CountDownLatch barrier = new CountDownLatch(1);
        fragment.createdExecutor.execute(barrier::countDown);
        assertTrue(barrier.await(3, TimeUnit.SECONDS));
        shadowOf(Looper.getMainLooper()).idle();

        Preference apiPref = fragment.findPreference("sets__termux_api_app");
        assertNotNull(apiPref);
        assertTrue("Preference visibility must be updated on main looper", apiPref.isVisible());

        // Trigger two rapid clicks on About while background build is blocked -> must deduplicate.
        Preference aboutPref = fragment.findPreference("link__termux_about");
        assertNotNull(aboutPref);
        Preference.OnPreferenceClickListener clickListener = aboutPref.getOnPreferenceClickListener();
        assertNotNull(clickListener);
        assertTrue(clickListener.onPreferenceClick(aboutPref));
        assertTrue("First About build must start", fragment.aboutBuildStarted.await(3, TimeUnit.SECONDS));
        assertTrue(clickListener.onPreferenceClick(aboutPref));

        fragment.releaseAboutBuild.countDown();
        CountDownLatch aboutDone = new CountDownLatch(1);
        fragment.createdExecutor.execute(aboutDone::countDown);
        assertTrue(aboutDone.await(3, TimeUnit.SECONDS));
        shadowOf(Looper.getMainLooper()).idle();

        assertTrue("About info must be built with Application context", fragment.aboutBuiltWithAppContext.get());
        assertEquals("Rapid duplicate About clicks must be deduplicated", 1, fragment.aboutBuildCount.get());
        assertEquals("ReportActivity must start once", 1, fragment.reportStartCount.get());
        assertTrue("ReportActivity.startReportActivity must run on main looper", fragment.reportStartedOnMain.get());

        // Destroy fragment -> managed executor must be shut down.
        ExecutorService exec = fragment.createdExecutor;
        controller.destroy();
        assertTrue("Managed background executor must shut down on destroy", exec.isShutdown());
    }

    @Test
    public void r13_18_destroyingFragmentCancelsInFlightAboutWithoutLaunchingReport() throws Exception {
        var controller = Robolectric.buildActivity(TestHostActivity.class).setup();
        TestRootPreferencesFragment fragment = new TestRootPreferencesFragment();
        controller.get().getSupportFragmentManager()
            .beginTransaction()
            .replace(R.id.settings, fragment)
            .commitNow();
        assertTrue(fragment.prefsChecked.await(3, TimeUnit.SECONDS));
        shadowOf(Looper.getMainLooper()).idle();

        Preference aboutPref = fragment.findPreference("link__termux_about");
        assertNotNull(aboutPref);
        aboutPref.getOnPreferenceClickListener().onPreferenceClick(aboutPref);
        assertTrue(fragment.aboutBuildStarted.await(3, TimeUnit.SECONDS));

        // Destroy while About build is still running; release latch and drain main looper.
        ExecutorService exec = fragment.createdExecutor;
        controller.destroy();
        fragment.releaseAboutBuild.countDown();
        assertTrue(exec.awaitTermination(3, TimeUnit.SECONDS));
        shadowOf(Looper.getMainLooper()).idle();

        assertEquals("Destroyed fragment must not start ReportActivity", 0, fragment.reportStartCount.get());
    }

    // R13-19: Dead TermuxAPIPreferencesDataStore is removed and fragment inflates without leaking Activity context
    @Test
    public void r13_19_termuxApiPreferencesFragmentRemovesDeadDataStore() {
        assertThrows(ClassNotFoundException.class, () ->
            Class.forName("com.termux.api.settings.fragments.termux_api_app.TermuxAPIPreferencesDataStore"));

        var controller = Robolectric.buildActivity(TestHostActivity.class).setup();
        TermuxAPIPreferencesFragment fragment = new TermuxAPIPreferencesFragment();
        controller.get().getSupportFragmentManager()
            .beginTransaction()
            .replace(R.id.settings, fragment)
            .commitNow();

        assertNull("TermuxAPIPreferencesFragment must not install a dead custom PreferenceDataStore",
            fragment.getPreferenceManager().getPreferenceDataStore());
        controller.destroy();
    }
}
