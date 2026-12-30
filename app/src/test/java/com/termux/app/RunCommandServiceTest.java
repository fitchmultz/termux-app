package com.termux.app;

import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Intent;
import android.os.BadParcelableException;
import android.os.Bundle;

import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.TermuxConstants.TERMUX_APP.RUN_COMMAND_SERVICE;
import com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_SERVICE;
import com.termux.shared.termux.settings.properties.TermuxAppSharedProperties;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowService;
import org.robolectric.util.ReflectionHelpers;

import java.io.File;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(application = android.app.Application.class)
public class RunCommandServiceTest {
    @Test
    public void nullAndRejectedStartsAreRetired() {
        ServiceController<RunCommandService> controller = Robolectric.buildService(RunCommandService.class).create();
        try {
            RunCommandService service = controller.get();
            service.onStartCommand(null, 0, 7);
            ShadowService shadow = shadowOf(service);
            assertTrue(shadow.isStoppedBySelf());
            assertEquals(7, shadow.getStopSelfResultId());
            service.onStartCommand(new Intent("invalid"), 0, 8);
            assertEquals(8, shadow.getStopSelfResultId());
            assertTrue(shadow.isForegroundStopped());
        } finally {
            controller.destroy();
        }
    }

    @Test
    public void successfulHandoffRetiresOnlyItsOwnStart() throws Exception {
        ServiceController<RunCommandService> controller = Robolectric.buildService(RunCommandService.class).create();
        try {
            RunCommandService service = controller.get();
            TermuxAppSharedProperties properties = TermuxAppSharedProperties.init(service);
            Object shared = ReflectionHelpers.getField(properties, "mSharedProperties");
            Map<String, Object> values = ReflectionHelpers.getField(shared, "mMap");
            Object previous = values.put(TermuxConstants.PROP_ALLOW_EXTERNAL_APPS, true);
            File executable = File.createTempFile("command", ".sh", service.getCacheDir());
            try {
                assertTrue(executable.setExecutable(true));
                Intent command = new Intent(RUN_COMMAND_SERVICE.ACTION_RUN_COMMAND)
                    .putExtra(RUN_COMMAND_SERVICE.EXTRA_COMMAND_PATH, executable.getAbsolutePath());
                service.onStartCommand(command, 0, 42);
                Intent forwarded = shadowOf(service).getNextStartedService();
                assertNotNull(forwarded);
                assertEquals(TermuxService.class.getName(), forwarded.getComponent().getClassName());
                assertEquals(42, shadowOf(service).getStopSelfResultId());
                assertTrue(shadowOf(service).isForegroundStopped());
            } finally {
                executable.delete();
                if (previous == null) values.remove(TermuxConstants.PROP_ALLOW_EXTERNAL_APPS);
                else values.put(TermuxConstants.PROP_ALLOW_EXTERNAL_APPS, previous);
            }
        } finally {
            controller.destroy();
        }
    }

    @Test
    public void invalidActionAndRunnerDeliverResultToCallerPendingIntent() {
        ServiceController<RunCommandService> controller = Robolectric.buildService(RunCommandService.class).create();
        try {
            RunCommandService service = controller.get();
            PendingIntent callback = PendingIntent.getService(
                service, 101, new Intent("com.example.RESULT_CALLBACK").setPackage(service.getPackageName()),
                PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

            Intent badAction = new Intent("com.example.INVALID_ACTION")
                .putExtra(RUN_COMMAND_SERVICE.EXTRA_PENDING_INTENT, callback);
            service.onStartCommand(badAction, 0, 11);
            Intent deliveredActionError = shadowOf(service).getNextStartedService();
            assertNotNull("PendingIntent must receive invalid-action error", deliveredActionError);
            Bundle actionResult = deliveredActionError.getBundleExtra(TERMUX_SERVICE.EXTRA_PLUGIN_RESULT_BUNDLE);
            assertNotNull(actionResult);
            assertNotEquals(0, actionResult.getInt(TERMUX_SERVICE.EXTRA_PLUGIN_RESULT_BUNDLE_ERR));
            assertTrue(actionResult.getString(TERMUX_SERVICE.EXTRA_PLUGIN_RESULT_BUNDLE_ERRMSG, "").contains("INVALID_ACTION"));

            Intent badRunner = new Intent(RUN_COMMAND_SERVICE.ACTION_RUN_COMMAND)
                .putExtra(RUN_COMMAND_SERVICE.EXTRA_RUNNER, "bogus-runner")
                .putExtra(RUN_COMMAND_SERVICE.EXTRA_PENDING_INTENT, callback);
            service.onStartCommand(badRunner, 0, 12);
            Intent deliveredRunnerError = shadowOf(service).getNextStartedService();
            assertNotNull("PendingIntent must receive invalid-runner error", deliveredRunnerError);
            Bundle runnerResult = deliveredRunnerError.getBundleExtra(TERMUX_SERVICE.EXTRA_PLUGIN_RESULT_BUNDLE);
            assertNotNull(runnerResult);
            assertNotEquals(0, runnerResult.getInt(TERMUX_SERVICE.EXTRA_PLUGIN_RESULT_BUNDLE_ERR));
            assertTrue(runnerResult.getString(TERMUX_SERVICE.EXTRA_PLUGIN_RESULT_BUNDLE_ERRMSG, "").contains("bogus-runner"));
        } finally {
            controller.destroy();
        }
    }

    @Test
    public void nullElementInArgumentsProducesCleanPluginErrorWithoutNpe() {
        ServiceController<RunCommandService> controller = Robolectric.buildService(RunCommandService.class).create();
        try {
            RunCommandService service = controller.get();
            PendingIntent callback = PendingIntent.getService(
                service, 102, new Intent("com.example.ARGS_CALLBACK").setPackage(service.getPackageName()),
                PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

            Intent intent = new Intent(RUN_COMMAND_SERVICE.ACTION_RUN_COMMAND)
                .putExtra(RUN_COMMAND_SERVICE.EXTRA_ARGUMENTS, new String[]{"first", null, "third"})
                .putExtra(RUN_COMMAND_SERVICE.EXTRA_REPLACE_COMMA_ALTERNATIVE_CHARS_IN_ARGUMENTS, true)
                .putExtra(RUN_COMMAND_SERVICE.EXTRA_PENDING_INTENT, callback);
            service.onStartCommand(intent, 0, 15);

            Intent delivered = shadowOf(service).getNextStartedService();
            assertNotNull("PendingIntent must receive malformed-arguments error", delivered);
            assertEquals("com.example.ARGS_CALLBACK", delivered.getAction());
            Bundle result = delivered.getBundleExtra(TERMUX_SERVICE.EXTRA_PLUGIN_RESULT_BUNDLE);
            assertNotNull(result);
            assertNotEquals(0, result.getInt(TERMUX_SERVICE.EXTRA_PLUGIN_RESULT_BUNDLE_ERR));
            assertTrue(result.getString(TERMUX_SERVICE.EXTRA_PLUGIN_RESULT_BUNDLE_ERRMSG, "").contains("null"));
            assertNull("TermuxService must not be started", shadowOf(service).getNextStartedService());
            assertEquals(15, shadowOf(service).getStopSelfResultId());
            assertTrue(shadowOf(service).isForegroundStopped());
        } finally {
            controller.destroy();
        }
    }

    @Implements(android.app.Service.class)
    public static class TrackingServiceShadow extends ShadowService {
        static int latestStartId = -1;
        static final AtomicInteger stopSelfResultCalls = new AtomicInteger();
        static final AtomicInteger stopForegroundCalls = new AtomicInteger();

        static void reset(int latest) {
            latestStartId = latest;
            stopSelfResultCalls.set(0);
            stopForegroundCalls.set(0);
        }

        @Implementation
        protected boolean stopSelfResult(int id) {
            stopSelfResultCalls.incrementAndGet();
            if (latestStartId >= 0 && id != latestStartId) {
                return false;
            }
            return super.stopSelfResult(id);
        }

        @Implementation
        protected void stopForeground(int flags) {
            stopForegroundCalls.incrementAndGet();
            super.stopForeground(flags);
        }
    }

    @Test
    @Config(shadows = TrackingServiceShadow.class)
    public void retiringOlderStartIdNeverDemotesForegroundService() {
        TrackingServiceShadow.reset(21);
        ServiceController<RunCommandService> controller =
            Robolectric.buildService(RunCommandService.class).create();
        try {
            RunCommandService service = controller.get();
            service.onStartCommand(new Intent("invalid"), 0, 20);
            assertEquals(1, TrackingServiceShadow.stopSelfResultCalls.get());
            assertEquals("Older startId must not call stopForeground", 0, TrackingServiceShadow.stopForegroundCalls.get());
            assertFalse(shadowOf(service).isForegroundStopped());

            service.onStartCommand(new Intent("invalid"), 0, 21);
            assertEquals(2, TrackingServiceShadow.stopSelfResultCalls.get());
            assertEquals("Latest startId must stop foreground once", 1, TrackingServiceShadow.stopForegroundCalls.get());
            assertTrue(shadowOf(service).isForegroundStopped());
            assertEquals(21, shadowOf(service).getStopSelfResultId());
        } finally {
            TrackingServiceShadow.reset(-1);
            controller.destroy();
        }
    }

    public static class ThrowingForwardRunCommandService extends RunCommandService {
        @Override
        public ComponentName startForegroundService(Intent service) {
            throw new IllegalStateException("ForegroundServiceStartNotAllowed");
        }
    }

    @Test
    @Config(shadows = TrackingServiceShadow.class)
    public void runtimeExceptionDuringStartCommandStillRetiresForegroundOnce() throws Exception {
        TrackingServiceShadow.reset(-1);
        ServiceController<ThrowingForwardRunCommandService> controller =
            Robolectric.buildService(ThrowingForwardRunCommandService.class).create();
        try {
            ThrowingForwardRunCommandService service = controller.get();
            TermuxAppSharedProperties properties = TermuxAppSharedProperties.init(service);
            Object shared = ReflectionHelpers.getField(properties, "mSharedProperties");
            Map<String, Object> values = ReflectionHelpers.getField(shared, "mMap");
            Object previous = values.put(TermuxConstants.PROP_ALLOW_EXTERNAL_APPS, true);
            File executable = File.createTempFile("command", ".sh", service.getCacheDir());
            try {
                assertTrue(executable.setExecutable(true));
                Intent command = new Intent(RUN_COMMAND_SERVICE.ACTION_RUN_COMMAND)
                    .putExtra(RUN_COMMAND_SERVICE.EXTRA_COMMAND_PATH, executable.getAbsolutePath());
                assertThrows(IllegalStateException.class, () -> service.onStartCommand(command, 0, 33));
                assertEquals("finally must retire startId exactly once", 1, TrackingServiceShadow.stopSelfResultCalls.get());
                assertEquals(1, TrackingServiceShadow.stopForegroundCalls.get());
                assertEquals(33, shadowOf(service).getStopSelfResultId());
                assertTrue(shadowOf(service).isForegroundStopped());
            } finally {
                executable.delete();
                if (previous == null) values.remove(TermuxConstants.PROP_ALLOW_EXTERNAL_APPS);
                else values.put(TermuxConstants.PROP_ALLOW_EXTERNAL_APPS, previous);
            }

            Intent badParcelIntent = new Intent(RUN_COMMAND_SERVICE.ACTION_RUN_COMMAND) {
                @Override
                public <T> T getParcelableExtra(String name, Class<T> clazz) {
                    throw new BadParcelableException("corrupt parcel");
                }
            };
            assertThrows(BadParcelableException.class, () -> service.onStartCommand(badParcelIntent, 0, 34));
            assertEquals("finally must retire Parcelable exception once", 2, TrackingServiceShadow.stopSelfResultCalls.get());
            assertEquals(2, TrackingServiceShadow.stopForegroundCalls.get());
            assertEquals(34, shadowOf(service).getStopSelfResultId());
            assertTrue(shadowOf(service).isForegroundStopped());
        } finally {
            TrackingServiceShadow.reset(-1);
            controller.destroy();
        }
    }

    @Test
    public void nonExecutableFileIsRejectedWithoutMutatingPermissions() throws Exception {
        ServiceController<RunCommandService> controller = Robolectric.buildService(RunCommandService.class).create();
        try {
            RunCommandService service = controller.get();
            TermuxAppSharedProperties properties = TermuxAppSharedProperties.init(service);
            Object shared = ReflectionHelpers.getField(properties, "mSharedProperties");
            Map<String, Object> values = ReflectionHelpers.getField(shared, "mMap");
            Object previous = values.put(TermuxConstants.PROP_ALLOW_EXTERNAL_APPS, true);
            File nonExecutable = File.createTempFile("plain-data", ".txt", service.getCacheDir());
            try {
                assertTrue(nonExecutable.setReadable(true, true));
                assertTrue(nonExecutable.setExecutable(false, false));
                assertFalse(nonExecutable.canExecute());

                Intent command = new Intent(RUN_COMMAND_SERVICE.ACTION_RUN_COMMAND)
                    .putExtra(RUN_COMMAND_SERVICE.EXTRA_COMMAND_PATH, nonExecutable.getAbsolutePath());
                service.onStartCommand(command, 0, 50);

                assertNull("Non-executable file must not be forwarded to TermuxService",
                    shadowOf(service).getNextStartedService());
                assertFalse("Rejected request must not chmod +x the file", nonExecutable.canExecute());
                assertEquals(50, shadowOf(service).getStopSelfResultId());
                assertTrue(shadowOf(service).isForegroundStopped());
            } finally {
                nonExecutable.delete();
                if (previous == null) values.remove(TermuxConstants.PROP_ALLOW_EXTERNAL_APPS);
                else values.put(TermuxConstants.PROP_ALLOW_EXTERNAL_APPS, previous);
            }
        } finally {
            controller.destroy();
        }
    }
}
