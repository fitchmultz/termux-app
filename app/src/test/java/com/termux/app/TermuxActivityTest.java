package com.termux.app;

import android.app.Application;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.os.Environment;
import android.provider.Settings;
import android.view.View;
import android.widget.TextView;

import com.termux.R;
import com.termux.app.terminal.TestActivities;
import com.termux.shared.interact.MessageDialogUtils;
import com.termux.shared.file.FileUtils;
import com.termux.shared.termux.file.TermuxFileUtils;
import com.termux.shared.termux.shell.am.TermuxAmSocketServer;
import com.termux.shared.termux.shell.command.environment.TermuxShellEnvironment;
import com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_ACTIVITY;
import com.termux.shared.termux.settings.properties.TermuxAppSharedProperties;
import com.termux.shared.termux.shell.TermuxShellManager;

import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowDialog;
import org.robolectric.shadows.ShadowEnvironment;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

import java.util.List;

@RunWith(RobolectricTestRunner.class)
@Config(application = TestApplication.class)
public class TermuxActivityTest {
    @Rule public final TestActivities activities = new TestActivities();

    @Implements(value = FileUtils.class, isInAndroidSdk = false)
    public static class Prefix {
        static boolean exists;
        @Implementation protected static boolean directoryFileExists(String path, boolean followLinks) { return exists; }
        @Implementation protected static boolean fileExists(String path, boolean followLinks) { return exists; }
    }

    @Implements(value = TermuxFileUtils.class, isInAndroidSdk = false)
    public static class StartupFiles {
        static boolean empty;
        @Implementation protected static boolean isTermuxPrefixDirectoryEmpty() { return empty; }
        @Implementation protected static com.termux.shared.errors.Error isTermuxFilesDirectoryAccessible(
            android.content.Context context, boolean create, boolean permissions) { return null; }
        @Implementation protected static com.termux.shared.errors.Error isAppsTermuxAppDirectoryAccessible(
            boolean create, boolean permissions) { return null; }
    }

    @Implements(value = TermuxAmSocketServer.class, isInAndroidSdk = false)
    public static class NoSocket {
        @Implementation protected static void setupTermuxAmSocketServer(android.content.Context context) {}
    }

    @Implements(value = TermuxShellEnvironment.class, isInAndroidSdk = false)
    public static class StartupEnvironment {
        static Boolean write;
        @Implementation protected static void prepareAsync(android.content.Context context, boolean writeFile) { write = writeFile; }
    }

    @Test @Config(application = TermuxApplication.class,
        shadows = {Prefix.class, StartupFiles.class, NoSocket.class, StartupEnvironment.class})
    public void startupLeavesUninstalledPrefixToTheInstaller() {
        Assert.assertEquals(Boolean.FALSE, StartupEnvironment.write);
        Prefix.exists = true;
        StartupFiles.empty = true;
        Assert.assertFalse(TermuxInstaller.isBootstrapInstalled());
        StartupFiles.empty = false;
        Assert.assertTrue(TermuxInstaller.isBootstrapInstalled());
    }

    @Implements(value = TermuxFileUtils.class, isInAndroidSdk = false)
    public static class InaccessibleSocketDirectory {
        @Implementation protected static com.termux.shared.errors.Error isTermuxFilesDirectoryAccessible(
            android.content.Context context, boolean create, boolean permissions) { return null; }
        @Implementation protected static com.termux.shared.errors.Error isAppsTermuxAppDirectoryAccessible(
            boolean create, boolean permissions) { return new com.termux.shared.errors.Error("apps directory is unavailable"); }
    }

    @Implements(value = TermuxAmSocketServer.class, isInAndroidSdk = false)
    public static class UnexpectedSocket {
        @Implementation protected static void setupTermuxAmSocketServer(android.content.Context context) {
            throw new AssertionError("Startup must skip an inaccessible socket directory");
        }
    }

    @Test @Config(application = TermuxApplication.class,
        shadows = {Prefix.class, InaccessibleSocketDirectory.class, UnexpectedSocket.class, StartupEnvironment.class})
    public void anUnavailableSocketDirectoryDoesNotSkipShellEnvironmentPreparation() {
        Prefix.exists = false;
        StartupEnvironment.write = null;
        RuntimeEnvironment.getApplication().onCreate();
        Assert.assertEquals(Boolean.FALSE, StartupEnvironment.write);
    }

    @Test
    public void failedBindingRetiresAnEmptyForegroundServiceAndFinishesTheActivity() {
        verifyFailedBinding(false);
    }

    @Test
    public void failedBindingFinishesTheActivityWithoutStoppingAnExistingSession() {
        verifyFailedBinding(true);
    }

    private void verifyFailedBinding(boolean hasSession) {
        Application app = RuntimeEnvironment.getApplication();
        TermuxAppSharedProperties.init(app);
        TermuxShellManager manager = TermuxShellManager.init(app);
        var serviceController = Robolectric.buildService(TermuxService.class).create();
        TermuxService runningService = serviceController.get();
        var existing = hasSession ? runningService.createTermuxSession(null, null, null, "/", true, "existing") : null;
        if (hasSession) Assert.assertNotNull(existing);
        var shadow = Shadows.shadowOf(app);
        ComponentName component = new ComponentName(app, TermuxService.class);
        shadow.declareComponentUnbindable(component);
        try (var controller = Robolectric.buildActivity(TermuxActivity.class).create()) {
            Assert.assertTrue(controller.get().isFinishing());
            Assert.assertNull(shadow.getNextStoppedService());
            Assert.assertTrue(shadow.getUnboundServiceConnections().isEmpty());
            Intent start = shadow.getNextStartedService();
            Assert.assertTrue(start.getBooleanExtra(TermuxService.EXTRA_ACTIVITY_START, false));
            runningService.onStartCommand(start, 0, 1);
            var serviceShadow = Shadows.shadowOf(runningService);
            Assert.assertFalse(serviceShadow.isForegroundStopped());
            Intent reconcile = shadow.getNextStartedService();
            Assert.assertEquals(TermuxService.ACTION_RECONCILE_IDLE, reconcile.getAction());
            runningService.onStartCommand(reconcile, 0, 2);
            Assert.assertEquals(!hasSession, serviceShadow.isStoppedBySelf());
            Assert.assertEquals(!hasSession, serviceShadow.isForegroundStopped());
            if (hasSession) Assert.assertSame(existing, runningService.getTermuxSession(0));
        } finally {
            List.copyOf(manager.mTermuxSessions).forEach(manager::untrackSession);
            serviceController.destroy();
        }
    }

    @Implements(Instrumentation.class)
    public static class PendingBind extends org.robolectric.shadows.ShadowInstrumentation {
        static ServiceConnection pending;

        @Implementation @Override protected boolean bindService(Intent intent, ServiceConnection connection, int flags) {
            Assert.assertEquals(0, flags);
            pending = connection;
            return true;
        }

        @Implementation @Override protected void unbindService(ServiceConnection connection) {
            Assert.assertSame(pending, connection);
            pending = null;
        }
    }

    @Test @Config(shadows = PendingBind.class)
    public void destroyingTheActivityBeforeBindingCompletesReconcilesItsEmptyService() {
        Application app = RuntimeEnvironment.getApplication();
        TermuxAppSharedProperties.init(app);
        TermuxShellManager.init(app);
        var serviceController = Robolectric.buildService(TermuxService.class).create();
        try {
            var shadow = Shadows.shadowOf(app);
            TermuxService service = serviceController.get();
            try (var controller = Robolectric.buildActivity(TermuxActivity.class).create()) {
                Assert.assertNull(controller.get().getTermuxService());
                Assert.assertSame(controller.get(), PendingBind.pending);
                service.onStartCommand(shadow.getNextStartedService(), 0, 1);
                Assert.assertFalse(Shadows.shadowOf(service).isStoppedBySelf());
            }
            Assert.assertNull(PendingBind.pending);
            Intent reconcile = shadow.getNextStartedService();
            Assert.assertEquals(TermuxService.ACTION_RECONCILE_IDLE, reconcile.getAction());
            service.onStartCommand(reconcile, 0, 2);
            Assert.assertTrue(Shadows.shadowOf(service).isStoppedBySelf());
            Assert.assertTrue(Shadows.shadowOf(service).isForegroundStopped());
        } finally {
            serviceController.destroy();
        }
    }

    @Test
    public void bootstrapJobReplacesActivityObserversWithoutReplacingTheWriter() throws Exception {
        TermuxApplication application = (TermuxApplication) RuntimeEnvironment.getApplication();
        TermuxInstaller installer = application.getBootstrapInstaller();
        // Seed a running job at the filesystem boundary, without extracting into a real prefix.
        Class<?> jobClass = Class.forName("com.termux.app.TermuxInstaller$BootstrapJob");
        Object job = ReflectionHelpers.callConstructor(jobClass, ClassParameter.from(TermuxInstaller.class, installer));
        ReflectionHelpers.setField(installer, "mJob", job);
        java.util.concurrent.atomic.AtomicInteger oldCompletions = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger newCompletions = new java.util.concurrent.atomic.AtomicInteger();
        org.robolectric.android.controller.ActivityController<android.app.Activity> old =
            activities.build(android.app.Activity.class).setup();
        TermuxInstaller.setupBootstrapIfNeeded(old.get(), oldCompletions::incrementAndGet);
        android.app.Dialog oldProgress = ShadowDialog.getLatestDialog();
        Assert.assertTrue(oldProgress.isShowing());
        TermuxInstaller.detachBootstrapObserver(old.get());
        Assert.assertNull(ReflectionHelpers.getField(installer, "mObserver"));
        Assert.assertFalse(oldProgress.isShowing());
        old.pause().stop().destroy();

        org.robolectric.android.controller.ActivityController<android.app.Activity> replacement =
            activities.build(android.app.Activity.class).setup();
        TermuxInstaller.setupBootstrapIfNeeded(replacement.get(), newCompletions::incrementAndGet);
        Assert.assertSame(job, ReflectionHelpers.getField(installer, "mJob"));
        android.app.Dialog newProgress = ShadowDialog.getLatestDialog();
        Assert.assertNotSame(oldProgress, newProgress);
        Assert.assertTrue(newProgress.isShowing());
        TermuxInstaller.detachBootstrapObserver(old.get());
        Assert.assertNotNull(ReflectionHelpers.getField(installer, "mObserver"));
        ReflectionHelpers.callInstanceMethod(job, "complete");
        Assert.assertEquals(0, oldCompletions.get());
        Assert.assertEquals(1, newCompletions.get());
        Assert.assertNull(ReflectionHelpers.getField(installer, "mObserver"));
        Assert.assertNull(ReflectionHelpers.getField(installer, "mJob"));
        Assert.assertFalse(newProgress.isShowing());

        Object backgroundJob = ReflectionHelpers.callConstructor(jobClass,
            ClassParameter.from(TermuxInstaller.class, installer));
        ReflectionHelpers.setField(installer, "mJob", backgroundJob);
        TermuxInstaller.setupBootstrapIfNeeded(replacement.get(), newCompletions::incrementAndGet);
        TermuxInstaller.detachBootstrapObserver(replacement.get());
        ReflectionHelpers.callInstanceMethod(backgroundJob, "complete");
        Assert.assertEquals(1, newCompletions.get());
        Assert.assertNull(ReflectionHelpers.getField(installer, "mObserver"));
        Assert.assertNull(ReflectionHelpers.getField(installer, "mJob"));
        replacement.pause().stop().destroy();
    }

    @Test
    public void overlappingActivityDestroyDoesNotClobberReplacementSessionClient() {
        Application app = RuntimeEnvironment.getApplication();
        TermuxAppSharedProperties.init(app);
        TermuxShellManager manager = TermuxShellManager.init(app);
        List.copyOf(manager.mTermuxSessions).forEach(manager::untrackSession);
        TermuxService service = Robolectric.buildService(TermuxService.class).create().get();
        Shadows.shadowOf(app).setComponentNameAndServiceForBindService(
            new ComponentName(app, TermuxService.class), service.onBind(new Intent(app, TermuxService.class)));

        ActivityController<TermuxActivity> firstController = activities.build(TermuxActivity.class);
        TermuxActivity first = firstController.create().get();
        first.mTermuxService = service;
        service.setTermuxTerminalSessionClient(first.mTermuxTerminalSessionActivityClient);

        ActivityController<TermuxActivity> secondController = activities.build(TermuxActivity.class);
        TermuxActivity second = secondController.create().get();
        second.mTermuxService = service;
        service.setTermuxTerminalSessionClient(second.mTermuxTerminalSessionActivityClient);

        // Simulate first activity finishing teardown after replacement activity already bound.
        firstController.destroy();
        Assert.assertSame(second.mTermuxTerminalSessionActivityClient, service.getTermuxTerminalSessionClient());

        secondController.destroy();
        Assert.assertNotSame(second.mTermuxTerminalSessionActivityClient, service.getTermuxTerminalSessionClient());
        service.onDestroy();
    }

    @Test
    public void messageDialogPreservesWhiteHeaderTitleAndDialogThemeButtonColors() {
        AlertDialog dialog = showSampleMessageDialog();
        int surfaceColor = dialogSurfaceColor(dialog);
        TextView messageView = dialog.findViewById(com.termux.shared.R.id.dialog_message);
        int buttonColor = dialog.getButton(AlertDialog.BUTTON_POSITIVE).getCurrentTextColor();

        Assert.assertTrue("Expected light dialog surface in day mode", Color.red(surfaceColor) > 200);
        Assert.assertTrue("Expected dark body text in day mode", Color.red(messageView.getCurrentTextColor()) < 80);
        Assert.assertTrue("Expected dark button text in day mode", Color.red(buttonColor) < 80);
        dialog.dismiss();
    }

    @Test
    @Config(qualifiers = "night")
    public void messageDialogNightModeUsesDarkWindowSurfaceForLightText() {
        AlertDialog dialog = showSampleMessageDialog();
        int surfaceColor = dialogSurfaceColor(dialog);
        TextView messageView = dialog.findViewById(com.termux.shared.R.id.dialog_message);
        int buttonColor = dialog.getButton(AlertDialog.BUTTON_POSITIVE).getCurrentTextColor();

        Assert.assertTrue("Expected dark dialog surface in night mode", Color.red(surfaceColor) < 100);
        Assert.assertTrue("Expected light body text in night mode", Color.red(messageView.getCurrentTextColor()) > 200);
        Assert.assertTrue("Expected light button text in night mode", Color.red(buttonColor) > 200);
        dialog.dismiss();
    }

    private AlertDialog showSampleMessageDialog() {
        android.app.Activity host = activities.build(android.app.Activity.class).setup().get();
        MessageDialogUtils.showMessage(host, "Header", "Body https://example.com",
            "Yes", null, "No", null, null);
        AlertDialog dialog = (AlertDialog) ShadowDialog.getLatestDialog();
        Assert.assertNotNull(dialog);
        Assert.assertTrue(dialog.isShowing());

        TextView titleView = dialog.findViewById(com.termux.shared.R.id.dialog_title);
        Assert.assertEquals(Color.WHITE, titleView.getCurrentTextColor());
        Assert.assertEquals(
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).getCurrentTextColor(),
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).getCurrentTextColor());
        return dialog;
    }

    private static int dialogSurfaceColor(AlertDialog dialog) {
        InsetDrawable inset = (InsetDrawable) dialog.getWindow().getDecorView().getBackground();
        GradientDrawable shape = (GradientDrawable) inset.getDrawable();
        return shape.getColor().getDefaultColor();
    }

    @Implements(Environment.class)
    public static class DeniedStorage extends ShadowEnvironment {
        @Implementation protected static boolean isExternalStorageManager() { return false; }
    }

    @Test
    @Config(shadows = DeniedStorage.class)
    @SuppressWarnings("deprecation") // Exercise the legacy termux-setup-storage broadcast.
    public void setupStorageBroadcastLaunchesSettingsAndDenialDoesNotPromptAgain() {
        TermuxAppSharedProperties.init(RuntimeEnvironment.getApplication());
        try (ActivityController<TermuxActivity> controller = Robolectric.buildActivity(TermuxActivity.class).create().start()) {
            TermuxActivity activity = controller.get();
            Intent storage = new Intent(TERMUX_ACTIVITY.ACTION_RELOAD_STYLE)
                .putExtra(TERMUX_ACTIVITY.EXTRA_RELOAD_STYLE, "storage");
            activity.new TermuxActivityBroadcastReceiver().onReceive(activity, storage);
            var settings = Shadows.shadowOf(activity).getNextStartedActivityForResult();
            Assert.assertEquals(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, settings.intent.getAction());
            Assert.assertEquals("package:" + activity.getPackageName(), settings.intent.getDataString());
            Assert.assertTrue(activity.getActivityResultRegistry().dispatchResult(settings.requestCode,
                android.app.Activity.RESULT_CANCELED, null));
            Assert.assertNull(Shadows.shadowOf(activity).getNextStartedActivityForResult());
        }
    }

    @Test
    public void closingComposeRestoresRememberedToolbarVisibility() {
        TermuxAppSharedProperties.init(RuntimeEnvironment.getApplication());
        try (ActivityController<TermuxActivity> controller = Robolectric.buildActivity(TermuxActivity.class).create().start()) {
            TermuxActivity activity = controller.get();
            View toolbar = activity.getTerminalToolbarContainer();
            View compose = activity.findViewById(R.id.evidence_dock_toggle);
            View keyboard = activity.findViewById(R.id.toggle_keyboard_button);

            Assert.assertFalse(activity.getOnBackPressedDispatcher().hasEnabledCallbacks());
            Assert.assertEquals(View.VISIBLE, toolbar.getVisibility());
            keyboard.performLongClick();
            Assert.assertFalse(activity.getPreferences().shouldShowTerminalToolbar());
            Assert.assertEquals(View.GONE, toolbar.getVisibility());

            compose.performClick();
            Assert.assertTrue(activity.isEvidenceDockVisible());
            Assert.assertTrue(activity.getOnBackPressedDispatcher().hasEnabledCallbacks());
            activity.getOnBackPressedDispatcher().onBackPressed();
            Assert.assertFalse(activity.getOnBackPressedDispatcher().hasEnabledCallbacks());
            Assert.assertFalse(activity.isEvidenceDockVisible());
            Assert.assertEquals("Back restores the hidden toolbar", View.GONE, toolbar.getVisibility());
            Assert.assertFalse(activity.getPreferences().shouldShowTerminalToolbar());

            activity.showEvidenceDock();
            Assert.assertTrue(activity.isEvidenceDockVisible());
            compose.performClick();
            Assert.assertFalse(activity.isEvidenceDockVisible());
            Assert.assertEquals("Closing Evidence Dock restores the hidden toolbar", View.GONE, toolbar.getVisibility());

            keyboard.performLongClick();
            Assert.assertTrue(activity.getPreferences().shouldShowTerminalToolbar());
            compose.performClick();
            Assert.assertTrue(activity.getOnBackPressedDispatcher().hasEnabledCallbacks());
            activity.getOnBackPressedDispatcher().onBackPressed();
            Assert.assertFalse(activity.getOnBackPressedDispatcher().hasEnabledCallbacks());
            Assert.assertFalse(activity.isEvidenceDockVisible());
            Assert.assertEquals("An enabled toolbar stays visible", View.VISIBLE, toolbar.getVisibility());
        }
    }

    @Test
    public void configurationChangePreservesExtraKeyButtonInstancesAndUpdatesIconDensity() {
        Application app = RuntimeEnvironment.getApplication();
        TermuxAppSharedProperties.init(app);
        TermuxShellManager manager = TermuxShellManager.init(app);
        List.copyOf(manager.mTermuxSessions).forEach(manager::untrackSession);
        TermuxService service = Robolectric.buildService(TermuxService.class).create().get();
        Shadows.shadowOf(app).setComponentNameAndServiceForBindService(
            new ComponentName(app, TermuxService.class), service.onBind(new Intent(app, TermuxService.class)));
        ActivityController<TermuxActivity> controller = activities.build(TermuxActivity.class).setup();
        try {
            TermuxActivity activity = controller.get();
            com.termux.shared.termux.extrakeys.ExtraKeysView extraKeys = activity.getExtraKeysView();
            Assert.assertNotNull(extraKeys);
            int iconIndex = -1;
            int textIndex = -1;
            com.google.android.material.button.MaterialButton beforeButton = null;
            com.google.android.material.button.MaterialButton beforeTextButton = null;
            for (int i = 0; i < extraKeys.getChildCount(); i++) {
                View child = extraKeys.getChildAt(i);
                if (child instanceof com.google.android.material.button.MaterialButton) {
                    com.google.android.material.button.MaterialButton candidate =
                        (com.google.android.material.button.MaterialButton) child;
                    if (beforeButton == null && candidate.getIcon() != null) {
                        iconIndex = i;
                        beforeButton = candidate;
                    } else if (beforeTextButton == null && candidate.getIcon() == null && candidate.getText().length() > 0) {
                        textIndex = i;
                        beforeTextButton = candidate;
                    }
                }
            }
            Assert.assertNotNull("Expected an icon extra-key button", beforeButton);
            Assert.assertNotNull("Expected a text extra-key button", beforeTextButton);
            float beforeTextSizePx = beforeTextButton.getTextSize();

            RuntimeEnvironment.setQualifiers("+xhdpi");
            android.content.res.Configuration newConfig =
                new android.content.res.Configuration(activity.getResources().getConfiguration());
            activity.onConfigurationChanged(newConfig);

            View afterChild = extraKeys.getChildAt(iconIndex);
            View afterTextChild = extraKeys.getChildAt(textIndex);
            Assert.assertSame("onConfigurationChanged must preserve extra-key button instances", beforeButton, afterChild);
            Assert.assertSame("onConfigurationChanged must preserve text extra-key button instances", beforeTextButton, afterTextChild);
            Assert.assertEquals(48, ((com.google.android.material.button.MaterialButton) afterChild).getIconSize());
            Assert.assertEquals(beforeTextSizePx * 2.0f,
                ((com.google.android.material.button.MaterialButton) afterTextChild).getTextSize(), 0.5f);
        } finally {
            controller.pause().stop().destroy();
            service.onDestroy();
        }
    }

    @Test
    @Config(qualifiers = "w411dp-h915dp-mdpi")
    public void configurationChangePreservesExtraKeyLabelSizeUnderNonLinearFontScale() {
        RuntimeEnvironment.setFontScale(2.0f);
        Application app = RuntimeEnvironment.getApplication();
        TermuxAppSharedProperties.init(app);
        TermuxShellManager manager = TermuxShellManager.init(app);
        List.copyOf(manager.mTermuxSessions).forEach(manager::untrackSession);
        TermuxService service = Robolectric.buildService(TermuxService.class).create().get();
        Shadows.shadowOf(app).setComponentNameAndServiceForBindService(
            new ComponentName(app, TermuxService.class), service.onBind(new Intent(app, TermuxService.class)));
        ActivityController<TermuxActivity> controller = activities.build(TermuxActivity.class).setup();
        try {
            TermuxActivity activity = controller.get();
            com.termux.shared.termux.extrakeys.ExtraKeysView extraKeys = activity.getExtraKeysView();
            Assert.assertNotNull("Expected extra-keys view", extraKeys);
            android.util.DisplayMetrics metrics = activity.getResources().getDisplayMetrics();
            float linear200Px = 14f * metrics.density * 2.0f;
            float actual14SpPx = android.util.TypedValue.applyDimension(
                android.util.TypedValue.COMPLEX_UNIT_SP, 14f, metrics);
            Assert.assertTrue("Expected Android 14+ non-linear font scaling at 2.0x (" + actual14SpPx + " vs " + linear200Px + ")",
                Math.abs(actual14SpPx - linear200Px) > 1.0f);

            com.google.android.material.button.MaterialButton textButton = null;
            int textIndex = -1;
            for (int i = 0; i < extraKeys.getChildCount(); i++) {
                View child = extraKeys.getChildAt(i);
                if (child instanceof com.google.android.material.button.MaterialButton) {
                    com.google.android.material.button.MaterialButton candidate =
                        (com.google.android.material.button.MaterialButton) child;
                    if (candidate.getIcon() == null && candidate.getText().length() > 0) {
                        textIndex = i;
                        textButton = candidate;
                        break;
                    }
                }
            }
            Assert.assertNotNull("Expected a text extra-key button", textButton);
            float beforeTextSizePx = textButton.getTextSize();

            // Same-density configuration change must not drift label text size under non-linear scaling.
            android.content.res.Configuration sameDensityConfig =
                new android.content.res.Configuration(activity.getResources().getConfiguration());
            activity.onConfigurationChanged(sameDensityConfig);
            Assert.assertSame(textButton, extraKeys.getChildAt(textIndex));
            Assert.assertEquals("Non-linear font scale must not drift label text size on refresh",
                beforeTextSizePx, textButton.getTextSize(), 0.5f);

            // Doubling display density at the same non-linear 2.0x font scale must double pixel text size.
            RuntimeEnvironment.setQualifiers("+xhdpi");
            activity.onConfigurationChanged(activity.getResources().getConfiguration());
            Assert.assertSame(textButton, extraKeys.getChildAt(textIndex));
            Assert.assertEquals("Density doubling under non-linear font scale must scale label pixels 2x",
                beforeTextSizePx * 2.0f, textButton.getTextSize(), 0.5f);
        } finally {
            controller.pause().stop().destroy();
            service.onDestroy();
        }
    }
}
