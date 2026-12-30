package com.termux.app.fragments.settings.termux;

import android.app.Application;
import android.os.Bundle;

import androidx.appcompat.app.AppCompatActivity;

import com.termux.shared.logger.Logger;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class)
public class TermuxSettingsDataStoreTest {

    public static class Host extends AppCompatActivity {
        @Override
        protected void onCreate(Bundle savedInstanceState) {
            setTheme(androidx.appcompat.R.style.Theme_AppCompat);
            super.onCreate(savedInstanceState);
        }
    }

    @After
    public void resetLogLevel() {
        Logger.setLogLevel(null, Logger.DEFAULT_LOG_LEVEL);
    }

    @Test
    public void debuggingDataStoreUsesApplicationContextAndGuardsNullUnknownAndInvalidNumbers() {
        try (ActivityController<Host> controller = Robolectric.buildActivity(Host.class).setup()) {
            Host activity = controller.get();
            DebuggingPreferencesDataStore store = new DebuggingPreferencesDataStore(activity);
            assertSame("Must store Application context, not Activity",
                activity.getApplicationContext(), store.mContext);
            assertTrue(store.mContext instanceof Application);

            // Unknown key & null key return defValue.
            assertEquals("fallback", store.getString(null, "fallback"));
            assertEquals("fallback", store.getString("unknown_key", "fallback"));
            assertTrue(store.getBoolean(null, true));
            assertFalse(store.getBoolean(null, false));
            assertTrue(store.getBoolean("unknown_key", true));
            assertFalse(store.getBoolean("unknown_key", false));

            // Null preferences returns defValue.
            DebuggingPreferencesDataStore nullStore = new DebuggingPreferencesDataStore(activity, null);
            assertEquals("def", nullStore.getString("log_level", "def"));
            assertTrue(nullStore.getBoolean("terminal_view_key_logging_enabled", true));
            assertFalse(nullStore.getBoolean("terminal_view_key_logging_enabled", false));

            // Non-numeric log_level catches NumberFormatException without crashing or changing level.
            Logger.setLogLevel(null, Logger.LOG_LEVEL_DEBUG);
            store.putString("log_level", "not_an_int");
            assertEquals(Logger.LOG_LEVEL_DEBUG, Logger.getLogLevel());
        }
    }

    @Test
    public void terminalIoDataStoreUsesApplicationContextAndReturnsDefValueOnNullOrUnknown() {
        try (ActivityController<Host> controller = Robolectric.buildActivity(Host.class).setup()) {
            Host activity = controller.get();
            TerminalIOPreferencesDataStore store = new TerminalIOPreferencesDataStore(activity);
            assertSame("Must store Application context, not Activity",
                activity.getApplicationContext(), store.mContext);
            assertTrue(store.mContext instanceof Application);

            assertTrue(store.getBoolean(null, true));
            assertFalse(store.getBoolean(null, false));
            assertTrue(store.getBoolean("unknown_key", true));
            assertFalse(store.getBoolean("unknown_key", false));

            TerminalIOPreferencesDataStore nullStore = new TerminalIOPreferencesDataStore(activity, null);
            assertTrue(nullStore.getBoolean("soft_keyboard_enabled", true));
            assertFalse(nullStore.getBoolean("soft_keyboard_enabled", false));
        }
    }
}
