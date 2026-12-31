package com.termux.shared.termux.shell;

import android.app.Application;
import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.PackageManager;

import com.termux.shared.errors.Errno;
import com.termux.shared.errors.Error;
import com.termux.shared.net.socket.local.LocalSocketManager;
import com.termux.shared.shell.am.AmSocketServerRunConfig;
import com.termux.shared.shell.command.ExecutionCommand;
import com.termux.shared.shell.command.result.ResultConfig;
import com.termux.shared.shell.command.result.ResultData;
import com.termux.shared.shell.command.result.ResultSender;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.TermuxUtils;
import com.termux.shared.termux.plugins.TermuxPluginUtils;
import com.termux.shared.termux.settings.properties.TermuxAppSharedProperties;
import com.termux.shared.termux.shell.am.TermuxAmSocketServer;
import com.termux.shared.termux.shell.command.environment.TermuxAppShellEnvironment;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowNotificationManager;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = {
    TermuxAmAndPluginTest.ShadowResultSender.class,
    TermuxAmAndPluginTest.ShadowPluginNotificationRecorder.class
})
public class TermuxAmAndPluginTest {

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    @Before
    public void setUp() {
        resetStaticState();
    }

    @After
    public void tearDown() {
        resetStaticState();
    }

    private static void resetStaticState() {
        ShadowResultSender.errorToReturn = null;
        ShadowPluginNotificationRecorder.reset();
        ReflectionHelpers.setStaticField(TermuxAppSharedProperties.class, "properties", null);
        ReflectionHelpers.setStaticField(TermuxAmSocketServer.class, "termuxAmSocketServer", null);
        ReflectionHelpers.setStaticField(TermuxAppShellEnvironment.class, "termuxAppEnvironment", null);
        TermuxAmSocketServer.setStateForTesting(TermuxAmSocketServer.State.SETUP_NOT_RUN);
    }

    @Test
    public void amSocketServerSetupStopErrorsWithoutLockAndUpdateState() {
        Application app = RuntimeEnvironment.getApplication();
        Context termuxContext = createPackageContextWrapper(app, TermuxConstants.TERMUX_PACKAGE_NAME);

        // setupTermuxAmSocketServer handles null properties cleanly and updates state + env.
        TermuxAmSocketServer.setupTermuxAmSocketServer(termuxContext);
        assertEquals(Boolean.FALSE, TermuxAmSocketServer.getTermuxAppAMSocketServerEnabled(termuxContext));

        // stop() reports errors even when LocalSocketManager.stop() flips isClosed() == true,
        // and does NOT hold TermuxAmSocketServer.class when sending the notification.
        AmSocketServerRunConfig runConfig = new AmSocketServerRunConfig(
            TermuxAmSocketServer.TITLE, "\0test-am", new TermuxAmSocketServer.TermuxAmSocketServerClient());
        Error stopError = Errno.ERRNO_FAILED.getError("Simulated stop failure");
        LocalSocketManager fakeManager = new LocalSocketManager(termuxContext, runConfig) {
            private boolean closed = false;

            @Override
            public synchronized Error stop() {
                closed = true;
                return stopError;
            }

            @Override
            public boolean isClosed() {
                return closed;
            }

            @Override
            public boolean isRunning() {
                return !closed;
            }
        };
        ReflectionHelpers.setStaticField(TermuxAmSocketServer.class, "termuxAmSocketServer", fakeManager);

        ShadowPluginNotificationRecorder.reset();
        ShadowPluginNotificationRecorder.recordLockHeldOnAmServer = true;
        TermuxAmSocketServer.stop();

        assertEquals("Stop error must still trigger notification after isClosed() flips true",
            1, ShadowPluginNotificationRecorder.eightArgCalls);
        assertFalse("TermuxAmSocketServer.class lock must NOT be held during showErrorNotification",
            ShadowPluginNotificationRecorder.amServerLockWasHeld);
        assertNull(TermuxAmSocketServer.getTermuxAmSocketServer());

        // updateState() keeps TERMUX_APP_AM_SOCKET_SERVER_STATE and environment in sync.
        TermuxAmSocketServer.setStateForTesting(TermuxAmSocketServer.State.ENABLED);
        ReflectionHelpers.setStaticField(TermuxAmSocketServer.class, "termuxAmSocketServer", fakeManager);
        TermuxAmSocketServer.updateState(termuxContext);
        assertNull("updateState with null/disabled properties stops server",
            TermuxAmSocketServer.getTermuxAmSocketServer());
        assertEquals("updateState must synchronize exported state to DISABLED",
            Boolean.FALSE, TermuxAmSocketServer.getTermuxAppAMSocketServerEnabled(termuxContext));
    }

    @Test
    public void pluginUtilsGuardsNullsAndForcesNotificationOnResultSenderError() {
        Application app = RuntimeEnvironment.getApplication();

        TermuxPluginUtils.processPluginExecutionCommandResult(null, "Test", null);
        TermuxPluginUtils.processPluginExecutionCommandResult(app, "Test", null);
        ExecutionCommand cmd = new ExecutionCommand(1, "/bin/sh", null, null, "/",
            ExecutionCommand.Runner.APP_SHELL.getName(), false);
        TermuxPluginUtils.processPluginExecutionCommandResult(null, "Test", cmd);
        TermuxPluginUtils.setAndProcessPluginExecutionCommandError(null, "Test", cmd, false, "err");
        TermuxPluginUtils.setAndProcessPluginExecutionCommandError(app, "Test", null, false, "err");
        assertFalse("setAndProcessPluginExecutionCommandError with null context must return early", cmd.isStateFailed());

        ExecutionCommand pluginCmd = new ExecutionCommand(2, "/bin/sh", null, null, "/",
            ExecutionCommand.Runner.APP_SHELL.getName(), false);
        pluginCmd.isPluginExecutionCommand = true;
        pluginCmd.resultConfig.resultDirectoryPath = tempFolder.getRoot().getAbsolutePath();
        pluginCmd.setState(ExecutionCommand.ExecutionState.EXECUTING);
        pluginCmd.setState(ExecutionCommand.ExecutionState.EXECUTED);

        ShadowResultSender.errorToReturn = Errno.ERRNO_FAILED.getError("delivery failed");
        TermuxPluginUtils.processPluginExecutionCommandResult(app, "Test", pluginCmd);
        assertEquals(1, ShadowPluginNotificationRecorder.tenArgCalls);
        assertTrue("ResultSender failure must pass forceNotification = true",
            ShadowPluginNotificationRecorder.lastForceNotification);
    }

    @Test
    public void pluginErrorNotificationAppliesDefaultTitleAndPostsCleanlyWithNullMessage() {
        Application app = RuntimeEnvironment.getApplication();

        // 8-arg overload applies default title BEFORE "## " and guards null message.
        TermuxPluginUtils.sendPluginCommandErrorNotification(app, "Test", null, "short", (String) null, true, false, false);
        assertEquals(1, ShadowPluginNotificationRecorder.tenArgCalls);
        assertNotNull(ShadowPluginNotificationRecorder.lastMessage);
        assertFalse("Formatted header must not contain '## null'",
            ShadowPluginNotificationRecorder.lastMessage.contains("## null"));
        assertTrue("Formatted header must use default title",
            ShadowPluginNotificationRecorder.lastMessage.startsWith("## Termux Plugin Execution Command Error\n\n"));
        assertFalse("Null message must not render literal 'null'",
            ShadowPluginNotificationRecorder.lastMessage.contains("\nnull\n"));

        // 10-arg overload with real com.termux package context and message == null must NOT NPE
        // and must post the notification with the default title and safe text.
        Context termuxCtx = createPackageContextWrapper(app, TermuxConstants.TERMUX_PACKAGE_NAME);
        NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
        assertNotNull(nm);
        ShadowNotificationManager shadowNm = Shadows.shadowOf(nm);
        nm.cancelAll();

        ShadowPluginNotificationRecorder.reset();
        ShadowPluginNotificationRecorder.delegateTenArgToReal = true;
        TermuxPluginUtils.sendPluginCommandErrorNotification(
            termuxCtx, "Test", null, "short error text", null, true, false, null, false, null);

        List<Notification> posted = shadowNm.getAllNotifications();
        assertEquals("10-arg sendPluginCommandErrorNotification with null message must post notification",
            1, posted.size());
        Notification notification = posted.getFirst();
        assertEquals(TermuxConstants.TERMUX_APP_NAME + " Plugin Execution Command Error",
            notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString());
        assertNotNull("Notification text must be non-null",
            notification.extras.getCharSequence(Notification.EXTRA_TEXT));
        assertEquals("short error text",
            notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString());
    }

    private static Context createPackageContextWrapper(Application base, String packageName) {
        return new ContextWrapper(base) {
            @Override
            public String getPackageName() {
                return packageName;
            }

            @Override
            public Context createPackageContext(String pkgName, int flags) throws PackageManager.NameNotFoundException {
                if (TermuxConstants.TERMUX_PACKAGE_NAME.equals(pkgName)
                    || TermuxConstants.TERMUX_API_PACKAGE_NAME.equals(pkgName)) {
                    return createPackageContextWrapper(base, pkgName);
                }
                throw new PackageManager.NameNotFoundException(pkgName);
            }
        };
    }

    @Implements(value = ResultSender.class, isInAndroidSdk = false)
    public static class ShadowResultSender {
        static Error errorToReturn;

        @Implementation
        protected static Error sendCommandResultData(Context context, String logTag, String label,
                                                     ResultConfig resultConfig, ResultData resultData,
                                                     boolean logResultData) {
            return errorToReturn;
        }
    }

    @Implements(value = TermuxPluginUtils.class, isInAndroidSdk = false)
    public static class ShadowPluginNotificationRecorder {
        static int eightArgCalls;
        static int tenArgCalls;
        static boolean lastForceNotification;
        static String lastMessage;
        static boolean recordLockHeldOnAmServer;
        static boolean amServerLockWasHeld;
        static boolean delegateTenArgToReal;

        static void reset() {
            eightArgCalls = 0;
            tenArgCalls = 0;
            lastForceNotification = false;
            lastMessage = null;
            recordLockHeldOnAmServer = false;
            amServerLockWasHeld = false;
            delegateTenArgToReal = false;
        }

        @Implementation
        protected static void sendPluginCommandErrorNotification(final Context currentPackageContext, String logTag,
                                                                 CharSequence title, String notificationTextString,
                                                                 String message, boolean forceNotification,
                                                                 boolean showToast,
                                                                 boolean addDeviceInfo) {
            eightArgCalls++;
            if (recordLockHeldOnAmServer && Thread.holdsLock(TermuxAmSocketServer.class)) {
                amServerLockWasHeld = true;
            }
            Shadow.directlyOn(
                TermuxPluginUtils.class,
                "sendPluginCommandErrorNotification",
                ClassParameter.from(Context.class, currentPackageContext),
                ClassParameter.from(String.class, logTag),
                ClassParameter.from(CharSequence.class, title),
                ClassParameter.from(String.class, notificationTextString),
                ClassParameter.from(String.class, message),
                ClassParameter.from(boolean.class, forceNotification),
                ClassParameter.from(boolean.class, showToast),
                ClassParameter.from(boolean.class, addDeviceInfo));
        }

        @Implementation
        protected static void sendPluginCommandErrorNotification(Context currentPackageContext, String logTag,
                                                                 CharSequence title, String notificationTextString,
                                                                 String message, boolean forceNotification,
                                                                 boolean showToast,
                                                                 TermuxUtils.AppInfoMode appInfoMode,
                                                                 boolean addDeviceInfo,
                                                                 String callingPackageName) {
            tenArgCalls++;
            lastForceNotification = forceNotification;
            lastMessage = message;
            if (delegateTenArgToReal) {
                Shadow.directlyOn(
                    TermuxPluginUtils.class,
                    "sendPluginCommandErrorNotification",
                    ClassParameter.from(Context.class, currentPackageContext),
                    ClassParameter.from(String.class, logTag),
                    ClassParameter.from(CharSequence.class, title),
                    ClassParameter.from(String.class, notificationTextString),
                    ClassParameter.from(String.class, message),
                    ClassParameter.from(boolean.class, forceNotification),
                    ClassParameter.from(boolean.class, showToast),
                    ClassParameter.from(TermuxUtils.AppInfoMode.class, appInfoMode),
                    ClassParameter.from(boolean.class, addDeviceInfo),
                    ClassParameter.from(String.class, callingPackageName));
            }
        }
    }
}
