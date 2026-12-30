package com.termux.shared.android;

import android.Manifest;
import android.app.ActivityManager;
import android.app.AppOpsManager;
import android.app.Application;
import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.content.res.Resources;
import android.os.Looper;
import android.os.Process;
import android.os.UserHandle;
import android.os.UserManager;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowToast;

import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class PackagePermissionUtilsTest {
    @Test public void sixArgumentComponentSetterAlwaysShowsRequestedToastButRespectsErrorFlag() {
        Context context = RuntimeEnvironment.getApplication();
        ComponentName component = addComponent(context);
        assertNull(PackageUtils.setComponentState(context, component.getPackageName(), component.getClassName(),
            true, "Already enabled", false));
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals("Already enabled", ShadowToast.getTextOfLatestToast());
        int toasts = ShadowToast.shownToastCount();

        Resources base = context.getResources();
        // A Resources subclass supplies the failure string without loading app resources.
        @SuppressWarnings("deprecation")
        Resources strings = new Resources(base.getAssets(), base.getDisplayMetrics(), base.getConfiguration()) {
            @Override public String getString(int id, Object... args) { return "Component state change failed"; }
        };
        Context unavailablePackageManager = new ContextWrapper(context) {
            @Override public PackageManager getPackageManager() { throw new SecurityException("PM denied"); }
            @Override public Resources getResources() { return strings; }
        };
        assertNotNull(PackageUtils.setComponentState(unavailablePackageManager,
            component.getPackageName(), component.getClassName(), true, null, false));
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals(toasts, ShadowToast.shownToastCount());

        assertNotNull(PackageUtils.setComponentState(unavailablePackageManager,
            component.getPackageName(), component.getClassName(), true, null, true));
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals(toasts + 1, ShadowToast.shownToastCount());
    }

    @Test public void allExplicitDisabledStatesCanBeReenabled() {
        Context context = RuntimeEnvironment.getApplication();
        PackageManager manager = context.getPackageManager();
        ComponentName component = addComponent(context);
        for (int disabled : new int[]{
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER,
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED}) {
            manager.setComponentEnabledSetting(component, disabled, PackageManager.DONT_KILL_APP);
            assertEquals(Boolean.TRUE, PackageUtils.isComponentDisabled(context, component.getPackageName(),
                component.getClassName(), true));
            assertNull(PackageUtils.setComponentState(context, component.getPackageName(),
                component.getClassName(), true, null, false));
            assertEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED, manager.getComponentEnabledSetting(component));
        }
    }

    @Test public void signingIdentityRejectsCoSignersAndPreservesFirstCertificateInRotationLineage() {
        Context context = RuntimeEnvironment.getApplication();
        String name = "com.example.signed";
        Signature original = new Signature("0102");
        Signature rotated = new Signature("0304");
        String originalDigest = "A12871FEE210FB8619291EAEA194581CBD2531E4B23759D225F6806923F63222";

        installSigners(context, name, new Signature[]{original, rotated}, null);
        assertNull(PackageUtils.getSigningCertificateSHA256DigestForPackage(context, name));
        installSigners(context, name, new Signature[]{rotated}, new Signature[]{original, rotated});
        assertEquals(originalDigest, PackageUtils.getSigningCertificateSHA256DigestForPackage(context, name));
        installSigners(context, name, new Signature[]{null}, null);
        assertNull(PackageUtils.getSigningCertificateSHA256DigestForPackage(context, name));
    }

    @Test public void missingUserSerialIsNullAndPrimaryUsesSystemUserIdentity() {
        Context context = RuntimeEnvironment.getApplication();
        var manager = shadowOf(context.getSystemService(UserManager.class));
        UserHandle handle = UserHandle.getUserHandleForUid(context.getApplicationInfo().uid);
        manager.setSerialNumberForUser(handle, 0L);
        assertEquals(Long.valueOf(0), PackageUtils.getUserIdForPackage(context));
        assertTrue(PackageUtils.isCurrentUserThePrimaryUser(context));

        Context profile = new ContextWrapper(context) {
            @Override public ApplicationInfo getApplicationInfo() {
                ApplicationInfo info = new ApplicationInfo(super.getApplicationInfo());
                info.uid = 1_010_000; // First app UID for user 10.
                return info;
            }
        };
        UserHandle profileHandle = UserHandle.getUserHandleForUid(profile.getApplicationInfo().uid);
        assertNull(PackageUtils.getUserIdForPackage(profile));
        assertFalse(PackageUtils.isCurrentUserThePrimaryUser(profile));
        manager.setSerialNumberForUser(profileHandle, 42L);
        assertEquals(Long.valueOf(42), PackageUtils.getUserIdForPackage(profile));
        assertFalse(PackageUtils.isCurrentUserThePrimaryUser(profile));
    }

    @Test public void processLookupSkipsMalformedEntriesAndRequiresAnExactPackageName() {
        Context context = RuntimeEnvironment.getApplication();
        var manager = shadowOf(context.getSystemService(ActivityManager.class));
        manager.setProcesses(Arrays.asList(null, process(null, 36), process("com.example:worker", 41),
            process("com.example", 42)));
        assertNull(PackageUtils.getPackagePID(null, "com.example"));
        assertNull(PackageUtils.getPackagePID(context, null));
        assertNull(PackageUtils.getPackagePID(context, "com.missing"));
        assertEquals("42", PackageUtils.getPackagePID(context, "com.example"));
    }

    @Test
    @Config(shadows = UnavailableActivityManager.class)
    public void processLookupToleratesActivityManagerFailure() {
        assertNull(PackageUtils.getPackagePID(RuntimeEnvironment.getApplication(), "com.example"));
    }

    @Test public void usageAccessHonorsAppOpsAndChecksPermissionOnlyForDefaultMode() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        PackageInfo pkg = app.getPackageManager().getPackageInfo(app.getPackageName(), 0);
        String usageStats = Manifest.permission.PACKAGE_USAGE_STATS;
        String dump = Manifest.permission.DUMP;
        pkg.requestedPermissions = new String[]{usageStats, dump};
        shadowOf(app.getPackageManager()).installPackage(pkg);
        shadowOf(app).grantPermissions(dump);
        shadowOf(app).denyPermissions(usageStats);
        String[] permissions = {dump, usageStats};
        AppOpsManager appOps = app.getSystemService(AppOpsManager.class);
        var ops = shadowOf(appOps);

        ops.setMode(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), app.getPackageName(), AppOpsManager.MODE_ALLOWED);
        assertTrue(PermissionUtils.checkPermissions(app, permissions));
        shadowOf(app).denyPermissions(dump);
        assertFalse(PermissionUtils.checkPermissions(app, permissions));
        shadowOf(app).grantPermissions(dump);

        ops.setMode(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), app.getPackageName(), AppOpsManager.MODE_DEFAULT);
        assertFalse(PermissionUtils.checkPermissions(app, permissions));
        shadowOf(app).grantPermissions(usageStats);
        assertTrue(PermissionUtils.checkPermissions(app, permissions));

        ops.setMode(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), app.getPackageName(), AppOpsManager.MODE_IGNORED);
        assertFalse(PermissionUtils.checkPermissions(app, permissions));
    }

    private static ComponentName addComponent(Context context) {
        ActivityInfo activity = new ActivityInfo();
        activity.packageName = context.getPackageName();
        activity.name = activity.packageName + ".SettingsActivity";
        shadowOf(context.getPackageManager()).addOrUpdateActivity(activity);
        return new ComponentName(activity.packageName, activity.name);
    }

    private static void installSigners(Context context, String name, Signature[] current, Signature[] history) {
        PackageInfo pkg = new PackageInfo();
        pkg.packageName = name;
        pkg.signingInfo = new SigningInfo();
        var signing = shadowOf(pkg.signingInfo);
        signing.setSignatures(current);
        signing.setPastSigningCertificates(history);
        shadowOf(context.getPackageManager()).installPackage(pkg);
    }

    private static ActivityManager.RunningAppProcessInfo process(String name, int pid) {
        var process = new ActivityManager.RunningAppProcessInfo();
        process.processName = name;
        process.pid = pid;
        return process;
    }

    @Implements(ActivityManager.class)
    public static class UnavailableActivityManager {
        @Implementation protected List<ActivityManager.RunningAppProcessInfo> getRunningAppProcesses() {
            throw new SecurityException("Process list unavailable");
        }
    }
}
