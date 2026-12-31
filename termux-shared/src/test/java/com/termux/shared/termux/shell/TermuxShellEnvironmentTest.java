package com.termux.shared.termux.shell;

import android.app.Application;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;

import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.shell.am.TermuxAmSocketServer;
import com.termux.shared.termux.shell.command.environment.TermuxAppShellEnvironment;
import com.termux.shared.termux.shell.command.environment.TermuxShellEnvironment;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;
import org.robolectric.util.ReflectionHelpers;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class)
public class TermuxShellEnvironmentTest {

    @Before
    public void setUp() {
        resetStaticState();
    }

    @After
    public void tearDown() {
        resetStaticState();
    }

    private static void resetStaticState() {
        ReflectionHelpers.setStaticField(TermuxAppShellEnvironment.class, "termuxAppEnvironment", null);
        ReflectionHelpers.setStaticField(TermuxShellEnvironment.class, "startup",
            CompletableFuture.completedFuture(null));
        TermuxAmSocketServer.setStateForTesting(TermuxAmSocketServer.State.SETUP_NOT_RUN);
        ShadowLog.clear();
    }

    @Test
    public void failedAsyncPreparationDoesNotPoisonFutureShells() throws Exception {
        Context context = termuxContextWithPackage();
        TermuxShellEnvironment.prepareAsync(new ContextWrapper(context) {
            @Override public String getPackageName() { throw new SecurityException("package temporarily unavailable"); }
        }, false);
        startup().get(5, TimeUnit.SECONDS);
        assertTrue(ShadowLog.getLogsForTag(Logger.getFullTag("TermuxShellEnvironment")).stream()
            .anyMatch(item -> item.msg.contains("Failed to prepare the Termux shell environment")));

        TermuxShellEnvironment.prepareAsync(context, false);
        startup().get(5, TimeUnit.SECONDS);
        // Observe what the retry published without a synchronous getter rebuilding the cache.
        Map<String, String> environment = ReflectionHelpers.getStaticField(
            TermuxAppShellEnvironment.class, "termuxAppEnvironment");
        assertNotNull(environment);
        assertEquals("test-termux", environment.get(TermuxAppShellEnvironment.ENV_TERMUX_VERSION));
    }

    @Test
    public void repeatedAsyncPreparationsWaitForPredecessorAndRunInOrder() throws Exception {
        Context context = termuxContextWithPackage();
        var pending = new CompletableFuture<Void>();
        ReflectionHelpers.setStaticField(TermuxShellEnvironment.class, "startup", pending);
        var prepared = new ArrayList<Integer>();
        try {
            for (int i = 1; i <= 2; i++) {
                int call = i;
                TermuxShellEnvironment.prepareAsync(new ContextWrapper(context) {
                    @Override public String getPackageName() {
                        // getPackageName is also called during metadata collection for the first app startup.
                        if (!prepared.contains(call)) prepared.add(call);
                        return super.getPackageName();
                    }
                }, false);
            }
            // With an incomplete predecessor, completing the latest request within this interval is a bug.
            assertThrows(TimeoutException.class, () -> startup().get(250, TimeUnit.MILLISECONDS));
        } finally {
            pending.complete(null);
        }
        startup().get(5, TimeUnit.SECONDS);
        assertEquals(List.of(1, 2), prepared);
    }

    @Test
    public void amFlagUpdatePublishesNewSnapshotWithoutChangingExistingReaders() {
        Context context = termuxContextWithPackage();
        String key = TermuxAppShellEnvironment.ENV_TERMUX_APP__AM_SOCKET_SERVER_ENABLED;
        TermuxAmSocketServer.setStateForTesting(TermuxAmSocketServer.State.ENABLED);
        var before = TermuxAppShellEnvironment.getEnvironment(context);
        assertNotNull(before);
        assertEquals("true", before.get(key));
        assertThrows(UnsupportedOperationException.class, () -> before.remove(key));
        var iterator = before.entrySet().iterator();

        TermuxAmSocketServer.setStateForTesting(TermuxAmSocketServer.State.DISABLED);
        TermuxAppShellEnvironment.updateTermuxAppAMSocketServerEnabled(context);

        var copied = new HashMap<String, String>();
        iterator.forEachRemaining(entry -> copied.put(entry.getKey(), entry.getValue()));
        assertEquals("true", copied.get(key));
        assertEquals("false", TermuxAppShellEnvironment.getEnvironment(context).get(key));
    }

    @Test
    public void missingPackageMetadataDoesNotBecomeLiteralNullInEnvironment() {
        var environment = TermuxAppShellEnvironment.getEnvironment(termuxContextWithPackage());

        assertNotNull(environment);
        assertEquals("test-termux", environment.get(TermuxAppShellEnvironment.ENV_TERMUX_VERSION));
        assertFalse(environment.containsKey(TermuxAppShellEnvironment.ENV_TERMUX_APP__SE_INFO));
        assertFalse(environment.containsKey(TermuxAppShellEnvironment.ENV_TERMUX_APP__USER_ID));
    }

    private static Context termuxContextWithPackage() {
        Application app = RuntimeEnvironment.getApplication();
        var info = new PackageInfo();
        info.packageName = TermuxConstants.TERMUX_PACKAGE_NAME;
        info.versionName = "test-termux";
        info.applicationInfo = new ApplicationInfo();
        info.applicationInfo.packageName = info.packageName;
        info.applicationInfo.enabled = true;
        ReflectionHelpers.setField(info.applicationInfo, "seInfoUser", ":complete");
        Shadows.shadowOf(app.getPackageManager()).installPackage(info);
        return new ContextWrapper(app) {
            @Override public String getPackageName() { return info.packageName; }
            @Override public Context createPackageContext(String packageName, int flags) { return this; }
            @Override public Object getSystemService(String name) {
                return USER_SERVICE.equals(name) ? null : super.getSystemService(name);
            }
        };
    }

    private static CompletableFuture<Void> startup() {
        return ReflectionHelpers.getStaticField(TermuxShellEnvironment.class, "startup");
    }
}
