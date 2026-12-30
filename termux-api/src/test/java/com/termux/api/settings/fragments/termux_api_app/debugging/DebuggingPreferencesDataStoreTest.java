package com.termux.api.settings.fragments.termux_api_app.debugging;

import android.app.Activity;
import android.app.Application;

import com.termux.shared.logger.Logger;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class)
public class DebuggingPreferencesDataStoreTest {

    @Before
    public void setUp() {
        DebuggingPreferencesDataStore.resetInstanceForTesting();
    }

    @After
    public void tearDown() {
        DebuggingPreferencesDataStore.resetInstanceForTesting();
    }

    // R13-19: Store ApplicationContext (not Activity) and guard log_level parsing & validation
    @Test
    public void storesApplicationContextAndRejectsMalformedOrOutOfRangeLogLevels() {
        Application app = RuntimeEnvironment.getApplication();
        Activity activity = Robolectric.buildActivity(Activity.class).create().get();

        DebuggingPreferencesDataStore store = DebuggingPreferencesDataStore.getInstance(activity);
        assertSame("DataStore must retain Application context, not raw Activity context",
            app, store.getStoredContextForTesting());

        store.putString("log_level", String.valueOf(Logger.LOG_LEVEL_DEBUG));
        assertEquals(String.valueOf(Logger.LOG_LEVEL_DEBUG), store.getString("log_level", null));

        // Malformed values must not throw NumberFormatException or overwrite saved log level.
        store.putString("log_level", "not-a-number");
        store.putString("log_level", "");
        assertEquals(String.valueOf(Logger.LOG_LEVEL_DEBUG), store.getString("log_level", null));

        // Out-of-range values must be rejected by Logger.isLogLevelValid and leave saved level untouched.
        store.putString("log_level", "-1");
        store.putString("log_level", "999");
        assertEquals(String.valueOf(Logger.LOG_LEVEL_DEBUG), store.getString("log_level", null));
    }
}
