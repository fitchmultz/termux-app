package com.termux.shared.android;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.ContentResolver;
import android.net.Uri;
import android.provider.Settings;
import android.util.Log;

import com.termux.shared.logger.Logger;
import com.termux.shared.shell.command.result.ResultData;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowLog;

import java.util.Map;

import static com.termux.shared.android.SettingsProviderUtils.SettingNamespace.*;
import static com.termux.shared.android.SettingsProviderUtils.SettingType.STRING;
import static com.termux.shared.android.SettingsProviderUtils.SettingType.URI;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, manifest = Config.NONE)
public class PlatformLookupUtilsTest {
    @Test public void featureFlagLookupsRejectUnexpectedTypesAndFailedInvocations() {
        Context context = RuntimeEnvironment.getApplication();
        assertEquals(Map.of("example", "false"), FeatureFlagUtils.getAllFeatureFlags(ValidFlags.class));
        assertEquals(Boolean.FALSE, FeatureFlagUtils.isFeatureEnabled(ValidFlags.class, context, "example"));
        assertNull(FeatureFlagUtils.getAllFeatureFlags(ChangedFlags.class));
        assertNull(FeatureFlagUtils.isFeatureEnabled(ChangedFlags.class, context, "example"));
        assertNull(FeatureFlagUtils.isFeatureEnabled(ValidFlags.class, context, "throw"));
        assertEquals(FeatureFlagUtils.FeatureFlagValue.UNSUPPORTED,
            FeatureFlagUtils.getFeatureFlagValueString(context, "not_a_real_feature_flag"));
    }

    @Test public void phantomLimitReadsMultilineDumpsysOutputDespiteStderr() {
        ResultData result = new ResultData();
        result.exitCode = 0;
        result.stderr.append("Benign vendor diagnostic\n");
        result.stdout.append("ACTIVITY MANAGER SETTINGS\r\n  other_max_phantom_processes=12\r\n")
            .append("\t MAX_PHANTOM_PROCESSES \t= \t64  \r\n  another_setting=42\r\n");
        assertEquals(Integer.valueOf(64), PhantomProcessUtils.parseActivityManagerMaxPhantomProcesses(result));
    }

    @Test public void phantomLimitRejectsFailedCommandsAndMalformedValues() {
        ResultData result = new ResultData();
        result.stdout.append("  max_phantom_processes=64\n");
        assertNull(PhantomProcessUtils.parseActivityManagerMaxPhantomProcesses(result));
        result.exitCode = 1;
        assertNull(PhantomProcessUtils.parseActivityManagerMaxPhantomProcesses(result));
        result.exitCode = 0;
        for (String line : new String[]{"old_max_phantom_processes=64", "max_phantom_processes=64x",
                "max_phantom_processes=2147483648"}) {
            result.stdout.setLength(0);
            result.stdout.append(line);
            assertNull(line, PhantomProcessUtils.parseActivityManagerMaxPhantomProcesses(result));
        }
    }

    @Test public void settingsReadTheRequestedNamespaceAndDefaultMissingStrings() {
        Context context = RuntimeEnvironment.getApplication();
        ContentResolver resolver = context.getContentResolver();
        String key = "namespace_test";
        assertTrue(Settings.Global.putString(resolver, key, "global"));
        assertTrue(Settings.Secure.putString(resolver, key, "secure"));
        assertTrue(Settings.System.putString(resolver, key, "system"));
        assertEquals("global", SettingsProviderUtils.getSettingsValue(context, GLOBAL, STRING, key, "fallback"));
        assertEquals("secure", SettingsProviderUtils.getSettingsValue(context, SECURE, STRING, key, "fallback"));
        assertEquals("system", SettingsProviderUtils.getSettingsValue(context, SYSTEM, STRING, key, "fallback"));
        for (var namespace : SettingsProviderUtils.SettingNamespace.values()) {
            assertEquals("fallback", SettingsProviderUtils.getSettingsValue(context, namespace, STRING, "missing", "fallback"));
        }
    }

    @Test
    @Config(shadows = GlobalSettingsWithoutUri.class)
    public void settingsDefaultMissingUriAndLogReadFailureDetails() {
        Context app = RuntimeEnvironment.getApplication();
        Uri fallback = Uri.parse("content://fallback/settings");
        assertSame(fallback, SettingsProviderUtils.getSettingsValue(app, GLOBAL, URI, "missing", fallback));
        Context failing = new ContextWrapper(app) {
            @Override public ContentResolver getContentResolver() { throw new SecurityException("resolver inaccessible"); }
        };
        assertEquals("fallback", SettingsProviderUtils.getSettingsValue(failing, SECURE, STRING, "protected", "fallback"));
        assertTrue(ShadowLog.getLogsForTag(Logger.getFullTag("SettingsProviderUtils")).stream()
            .anyMatch(log -> log.type == Log.ERROR && log.msg.contains("resolver inaccessible")));
    }

    @Test public void libcoreLookupResolvesInheritedPublicMethodAndDoesNotUseFailedResults() throws Exception {
        assertEquals("root", UserUtils.getNameForUidFromLibcore(LibcoreFixture.class, 0));
        assertNull(UserUtils.getNameForUidFromLibcore(LibcoreFixture.class, 12345));
        assertNull(UserUtils.getNameForUidFromLibcore(Object.class, 0));
    }

    @Implements(Settings.Global.class)
    public static class GlobalSettingsWithoutUri {
        @Implementation protected static Uri getUriFor(String key) { return null; }
    }

    private static class ValidFlags {
        private static Map<String, String> getAllFeatureFlags() { return Map.of("example", "false"); }
        private static boolean isEnabled(Context context, String flag) {
            if ("throw".equals(flag)) throw new IllegalStateException("flag inaccessible");
            return false;
        }
    }

    private static class ChangedFlags {
        private static String getAllFeatureFlags() { return "not a map"; }
        private static String isEnabled(Context context, String flag) { return "false"; }
    }

    private static class LibcoreFixture {
        private static final Os os = new Os();
    }

    private static class Os extends InstrumentedOs {}
    private static class InstrumentedOs extends ForwardingOs {}
    private static class ForwardingOs {
        public Passwd getpwuid(int uid) {
            if (uid != 0) throw new IllegalArgumentException("unknown uid");
            return new Passwd();
        }
    }
    private static class Passwd { public final String pw_name = "root"; }
}
