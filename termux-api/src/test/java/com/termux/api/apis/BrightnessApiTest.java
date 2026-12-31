package com.termux.api.apis;

import android.app.AppOpsManager;
import android.app.Application;
import android.content.ContentResolver;
import android.content.Intent;
import android.os.Process;
import android.provider.Settings;

import com.termux.api.TermuxApiReceiver;
import com.termux.api.apis.LocationServiceTransportTest.BlockingLocalSocketShadow;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowSettings;
import org.robolectric.util.reflector.Direct;
import org.robolectric.util.reflector.ForType;
import org.robolectric.util.reflector.Static;

import java.util.List;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;
import static org.robolectric.util.reflector.Reflector.reflector;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = BlockingLocalSocketShadow.class)
public class BrightnessApiTest {
    private final Application app = RuntimeEnvironment.getApplication();
    private final TermuxApiReceiver receiver = new TermuxApiReceiver();

    @After public void resetSockets() {
        BlockingLocalSocketShadow.reset();
    }

    @Test public void brightnessAutoOnlyPreservesTheSavedBrightness() throws Exception {
        setWriteSettingsMode(AppOpsManager.MODE_ALLOWED);
        ContentResolver resolver = app.getContentResolver();
        assertTrue(Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS, 172));

        assertEquals("", brightness(new Intent().putExtra("auto", true)));
        assertEquals(172, Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS));
        assertEquals(Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC,
            Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE));
        assertEquals("", brightness(new Intent().putExtra("brightness", 340)));
        assertEquals(255, Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS));
    }

    @Test public void brightnessReturnsErrorWithoutModifyingSettingsWhenPermissionIsDenied() throws Exception {
        ContentResolver resolver = app.getContentResolver();
        assertTrue(Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS, 140));
        setWriteSettingsMode(AppOpsManager.MODE_IGNORED);
        assertFalse(Settings.System.canWrite(app));

        assertTrue(brightness(new Intent().putExtra("brightness", 20)).contains("modify system settings"));
        assertEquals(140, Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS));
    }

    @Test
    @Config(shadows = RefusingSettings.class)
    public void brightnessAcceptsUnchangedSettingsAcrossConsecutiveManualCommands() throws Exception {
        setWriteSettingsMode(AppOpsManager.MODE_ALLOWED);
        ContentResolver resolver = app.getContentResolver();
        Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE,
            Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC);

        for (int level : List.of(100, 200, 200)) {
            assertEquals("", brightness(new Intent().putExtra("auto", false).putExtra("brightness", level)));
            assertEquals(Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL,
                Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE));
            assertEquals(level, Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS));
        }
    }

    @Test
    @Config(shadows = RefusingSettings.class)
    public void brightnessReportsBothRejectedSettingsAndProviderExceptions() throws Exception {
        setWriteSettingsMode(AppOpsManager.MODE_ALLOWED);
        assertTrue(Settings.System.canWrite(app));
        ContentResolver resolver = app.getContentResolver();
        Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS, 140);
        RefusingSettings.rejectedKey = Settings.System.SCREEN_BRIGHTNESS_MODE;
        RefusingSettings.failure = null;
        try {
            assertTrue(brightness(new Intent().putExtra("auto", true)).contains("brightness mode"));
            RefusingSettings.rejectedKey = Settings.System.SCREEN_BRIGHTNESS;
            assertTrue(brightness(new Intent().putExtra("brightness", 50)).contains("ERROR:"));
            assertEquals(140, Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS));
            for (RuntimeException e : List.of(new SecurityException("permission revoked"),
                    new IllegalArgumentException("provider rejected value"))) {
                RefusingSettings.failure = e;
                assertTrue(brightness(new Intent().putExtra("brightness", 50)).contains(e.getMessage()));
            }
        } finally {
            RefusingSettings.rejectedKey = null;
            RefusingSettings.failure = null;
        }
    }

    private String brightness(Intent request) throws Exception {
        return HardwareApiResult.run(request, intent -> BrightnessAPI.onReceive(receiver, app, intent));
    }

    private void setWriteSettingsMode(int mode) {
        shadowOf(app.getSystemService(AppOpsManager.class))
            .setMode(AppOpsManager.OPSTR_WRITE_SETTINGS, Process.myUid(), app.getPackageName(), mode);
    }

    @Implements(Settings.System.class)
    public static class RefusingSettings extends ShadowSettings.ShadowSystem {
        static String rejectedKey;
        static RuntimeException failure;

        @Implementation protected static boolean putInt(ContentResolver resolver, String key, int value) {
            if (key.equals(rejectedKey)) {
                if (failure != null) {
                    throw failure;
                }
                return false;
            }
            // Android's SettingsProvider can report no change as false.
            if (Settings.System.getInt(resolver, key, Integer.MIN_VALUE) == value) {
                return false;
            }
            return reflector(DirectSettings.class).putInt(resolver, key, value);
        }
    }

    @ForType(Settings.System.class)
    interface DirectSettings {
        @Direct @Static boolean putInt(ContentResolver resolver, String key, int value);
    }
}
