package com.termux.app.fragments.settings;

import android.os.Bundle;

import androidx.appcompat.app.AppCompatActivity;
import androidx.preference.ListPreference;
import androidx.preference.PreferenceCategory;
import androidx.preference.PreferenceFragmentCompat;

import com.termux.app.fragments.settings.termux.DebuggingPreferencesFragment;
import com.termux.shared.logger.Logger;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;

import java.lang.reflect.Field;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = android.app.Application.class)
public class SettingsFragmentsHardeningTest {

    public static class Host extends AppCompatActivity {
        @Override
        protected void onCreate(Bundle savedInstanceState) {
            setTheme(androidx.appcompat.R.style.Theme_AppCompat);
            super.onCreate(savedInstanceState);
        }
    }

    private <T extends PreferenceFragmentCompat> T attach(Host host, T fragment) {
        host.getSupportFragmentManager().beginTransaction()
            .replace(android.R.id.content, fragment).commitNow();
        return fragment;
    }

    @Test
    public void containerFragmentsDoNotAttachDeadNoOpPreferenceDataStores() {
        try (ActivityController<Host> controller = Robolectric.buildActivity(Host.class).setup()) {
            Host host = controller.get();
            TermuxPreferencesFragment termux = attach(host, new TermuxPreferencesFragment());
            assertNull(termux.getPreferenceManager().getPreferenceDataStore());

            TermuxAPIPreferencesFragment api = attach(host, new TermuxAPIPreferencesFragment());
            assertNull(api.getPreferenceManager().getPreferenceDataStore());
        }
    }

    @Test
    public void logLevelListPreferenceUsesStringDefaultAndHasNoDuplicateEntries() throws Exception {
        try (ActivityController<Host> controller = Robolectric.buildActivity(Host.class).setup()) {
            Host host = controller.get();
            DebuggingPreferencesFragment fragment = attach(host, new DebuggingPreferencesFragment());

            PreferenceCategory logging = fragment.findPreference("logging");
            assertNotNull(logging);
            assertEquals("logging category must contain exactly 4 XML preferences", 4, logging.getPreferenceCount());

            ListPreference logLevel = fragment.findPreference("log_level");
            assertNotNull(logLevel);
            Field defaultValueField = androidx.preference.Preference.class.getDeclaredField("mDefaultValue");
            defaultValueField.setAccessible(true);
            Object defaultValue = defaultValueField.get(logLevel);
            assertTrue("Default value must be String, not boxed Integer", defaultValue instanceof String);
            assertEquals(String.valueOf(Logger.DEFAULT_LOG_LEVEL), defaultValue);
        }
    }
}
