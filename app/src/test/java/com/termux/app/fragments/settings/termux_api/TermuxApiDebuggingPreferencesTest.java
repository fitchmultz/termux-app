package com.termux.app.fragments.settings.termux_api;

import android.app.Application;
import android.content.Context;
import android.content.ContextWrapper;
import android.os.Bundle;

import androidx.appcompat.app.AppCompatActivity;
import androidx.preference.ListPreference;
import androidx.preference.PreferenceCategory;

import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.settings.preferences.TermuxAPIAppSharedPreferences;
import com.termux.shared.termux.settings.preferences.TermuxPreferenceConstants;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowDialog;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class)
public class TermuxApiDebuggingPreferencesTest {

    public static class Host extends AppCompatActivity {
        @Override
        protected void onCreate(Bundle savedInstanceState) {
            setTheme(androidx.appcompat.R.style.Theme_AppCompat);
            super.onCreate(savedInstanceState);
        }
    }

    @After
    public void tearDown() {
        DebuggingPreferencesDataStore.setWriteExecutorForTesting(null);
        Logger.setLogLevel(null, Logger.DEFAULT_LOG_LEVEL);
    }

    @Test
    public void missingTermuxApiPackageDoesNotShowExitDialogOrCrash() {
        ShadowDialog.reset();
        try (ActivityController<Host> controller = Robolectric.buildActivity(Host.class).setup()) {
            Host host = controller.get();
            DebuggingPreferencesFragment fragment = new DebuggingPreferencesFragment();
            host.getSupportFragmentManager().beginTransaction()
                .replace(android.R.id.content, fragment).commitNow();

            assertNull("Must not trigger exit-app error dialog when Termux:API is absent",
                ShadowDialog.getLatestDialog());
            PreferenceCategory logging = fragment.findPreference("logging");
            assertNotNull(logging);
            assertEquals(1, logging.getPreferenceCount());

            ListPreference logLevel = fragment.findPreference("log_level");
            assertNotNull(logLevel);
            assertFalse("log_level must be disabled when Termux:API prefs are unavailable", logLevel.isEnabled());
            assertFalse("log_level must be hidden when Termux:API prefs are unavailable", logLevel.isVisible());
            logLevel.performClick();
            assertNull("Disabled log_level must not open a dialog or crash", ShadowDialog.getLatestDialog());

            var store = fragment.getPreferenceManager().getPreferenceDataStore();
            assertNotNull(store);
            assertEquals("fallback", store.getString("log_level", "fallback"));
            assertEquals("fallback", store.getString(null, "fallback"));
            assertEquals("fallback", store.getString("unknown", "fallback"));
        }
    }

    @Test
    public void putStringPersistsToApiPrefsOffMainThreadWithoutMutatingTermuxProcessLogLevel() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        Context apiMockContext = new ContextWrapper(app) {
            @Override
            public Context createPackageContext(String packageName, int flags) {
                if (TermuxConstants.TERMUX_API_PACKAGE_NAME.equals(packageName)) {
                    return app;
                }
                throw new AssertionError("Unexpected package: " + packageName);
            }
        };
        TermuxAPIAppSharedPreferences apiPrefs = TermuxAPIAppSharedPreferences.build(apiMockContext);
        assertNotNull(apiPrefs);

        try (ActivityController<Host> controller = Robolectric.buildActivity(Host.class).setup()) {
            Host activity = controller.get();
            DebuggingPreferencesDataStore store = new DebuggingPreferencesDataStore(activity, apiPrefs);
            assertSame("Must store Application context, not Activity",
                activity.getApplicationContext(), store.mContext);

            Logger.setLogLevel(null, Logger.LOG_LEVEL_NORMAL);

            // Invalid string and out-of-range int are ignored cleanly.
            store.putString("log_level", "abc");
            store.putString("log_level", "99");
            DebuggingPreferencesDataStore.flushWriteExecutorForTesting();
            assertEquals(Logger.DEFAULT_LOG_LEVEL, apiPrefs.getLogLevel(false));

            // Valid log level writes to Termux:API prefs on background thread without changing com.termux Logger.
            AtomicBoolean ranOffMain = new AtomicBoolean(false);
            DebuggingPreferencesDataStore.setWriteExecutorForTesting(task -> {
                Thread t = new Thread(() -> {
                    ranOffMain.set(Thread.currentThread() != android.os.Looper.getMainLooper().getThread());
                    task.run();
                });
                t.start();
                try { t.join(5000); } catch (InterruptedException e) { throw new AssertionError(e); }
            });

            store.putString("log_level", String.valueOf(Logger.LOG_LEVEL_VERBOSE));
            assertTrue("Termux:API preference commit must run off main thread", ranOffMain.get());
            assertEquals("com.termux in-process Logger level must remain untouched",
                Logger.LOG_LEVEL_NORMAL, Logger.getLogLevel());
            assertEquals(Logger.LOG_LEVEL_VERBOSE,
                apiPrefs.getSharedPreferences().getInt(TermuxPreferenceConstants.TERMUX_API_APP.KEY_LOG_LEVEL, -1));
            assertEquals(String.valueOf(Logger.LOG_LEVEL_VERBOSE), store.getString("log_level", "0"));
            assertEquals("def", store.getString("unknown", "def"));
            assertEquals("def", store.getString(null, "def"));
        }
    }
}
