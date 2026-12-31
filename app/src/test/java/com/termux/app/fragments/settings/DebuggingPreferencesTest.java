package com.termux.app.fragments.settings;

import android.os.Bundle;

import androidx.appcompat.app.AppCompatActivity;
import androidx.preference.ListPreference;

import com.termux.app.fragments.settings.termux.DebuggingPreferencesFragment;
import com.termux.shared.logger.Logger;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;

import java.util.HashSet;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = android.app.Application.class)
public class DebuggingPreferencesTest {

    public static class Host extends AppCompatActivity {
        @Override
        protected void onCreate(Bundle savedInstanceState) {
            setTheme(androidx.appcompat.R.style.Theme_AppCompat);
            super.onCreate(savedInstanceState);
        }
    }

    @Test
    public void freshLoggingSettingsSelectAnAvailableLogLevel() {
        try (ActivityController<Host> controller = Robolectric.buildActivity(Host.class).setup()) {
            Host host = controller.get();
            var fragment = new DebuggingPreferencesFragment();
            host.getSupportFragmentManager().beginTransaction()
                .replace(android.R.id.content, fragment).commitNow();

            ListPreference logLevel = fragment.findPreference("log_level");
            assertNotNull(logLevel);
            assertEquals(String.valueOf(Logger.DEFAULT_LOG_LEVEL), logLevel.getValue());
            assertNotNull("The selected level must have a label", logLevel.getEntry());
            var levels = new HashSet<CharSequence>();
            for (CharSequence level : logLevel.getEntryValues()) {
                assertTrue("Duplicate log-level option: " + level, levels.add(level));
            }
        }
    }
}
