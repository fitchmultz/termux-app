package com.termux.api.activities;

import android.Manifest;
import android.app.Activity;
import android.app.Application;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowActivity;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = TermuxApiPermissionActivityTest.CountingActivityShadow.class)
public class TermuxApiPermissionActivityTest {

    @Implements(Activity.class)
    public static class CountingActivityShadow extends ShadowActivity {
        static final List<String[]> requestedPermissions = new ArrayList<>();

        @Implementation
        @Override
        protected void requestPermissions(String[] permissions, int requestCode) {
            requestedPermissions.add(permissions);
            super.requestPermissions(permissions, requestCode);
        }
    }

    @Before
    public void resetRequests() {
        CountingActivityShadow.requestedPermissions.clear();
    }

    @Test
    public void onCreateRequestsOnceRemainsAliveUntilResultAndDoesNotLoopInOnResume() {
        Intent intent = new Intent().putStringArrayListExtra(
            TermuxApiPermissionActivity.PERMISSIONS_EXTRA,
            new ArrayList<>(List.of(Manifest.permission.CAMERA)));

        var controller = Robolectric.buildActivity(TermuxApiPermissionActivity.class, intent).create().start().resume();
        TermuxApiPermissionActivity activity = controller.get();

        assertEquals("onCreate must request permissions once", 1, CountingActivityShadow.requestedPermissions.size());
        assertArrayEquals(new String[]{Manifest.permission.CAMERA}, CountingActivityShadow.requestedPermissions.get(0));
        assertFalse("Activity must stay alive until onRequestPermissionsResult", activity.isFinishing());

        // Subsequent onResume must NOT re-request permissions.
        controller.pause().resume();
        assertEquals("onResume must not re-request permissions", 1, CountingActivityShadow.requestedPermissions.size());
        assertFalse(activity.isFinishing());

        activity.onRequestPermissionsResult(0,
            new String[]{Manifest.permission.CAMERA},
            new int[]{PackageManager.PERMISSION_GRANTED});
        assertTrue("Activity must finish in onRequestPermissionsResult", activity.isFinishing());
    }

    @Test
    public void onCreateWithSavedInstanceStateDoesNotReRequestPermissions() {
        Intent intent = new Intent().putStringArrayListExtra(
            TermuxApiPermissionActivity.PERMISSIONS_EXTRA,
            new ArrayList<>(List.of(Manifest.permission.RECORD_AUDIO)));

        Bundle restored = new Bundle();
        restored.putBoolean("restored", true);
        var controller = Robolectric.buildActivity(TermuxApiPermissionActivity.class, intent).create(restored).start().resume();
        TermuxApiPermissionActivity activity = controller.get();

        assertTrue("Config-change recreation must not re-request permissions",
            CountingActivityShadow.requestedPermissions.isEmpty());
        assertFalse(activity.isFinishing());
    }

    @Test
    public void missingOrEmptyPermissionsExtraFinishesCleanlyAndOnNewIntentRequestsUpdatedPermissions() {
        TermuxApiPermissionActivity missing = Robolectric.buildActivity(TermuxApiPermissionActivity.class, new Intent())
            .create().get();
        assertTrue(CountingActivityShadow.requestedPermissions.isEmpty());
        assertTrue("Missing PERMISSIONS_EXTRA must finish immediately", missing.isFinishing());

        Intent emptyIntent = new Intent().putStringArrayListExtra(
            TermuxApiPermissionActivity.PERMISSIONS_EXTRA, new ArrayList<>());
        TermuxApiPermissionActivity empty = Robolectric.buildActivity(TermuxApiPermissionActivity.class, emptyIntent)
            .create().get();
        assertTrue(CountingActivityShadow.requestedPermissions.isEmpty());
        assertTrue("Empty PERMISSIONS_EXTRA must finish immediately", empty.isFinishing());

        Intent first = new Intent().putStringArrayListExtra(
            TermuxApiPermissionActivity.PERMISSIONS_EXTRA,
            new ArrayList<>(List.of(Manifest.permission.CAMERA)));
        var controller = Robolectric.buildActivity(TermuxApiPermissionActivity.class, first).create();
        TermuxApiPermissionActivity activity = controller.get();
        assertEquals(1, CountingActivityShadow.requestedPermissions.size());

        Intent second = new Intent().putStringArrayListExtra(
            TermuxApiPermissionActivity.PERMISSIONS_EXTRA,
            new ArrayList<>(Arrays.asList(Manifest.permission.READ_SMS, Manifest.permission.READ_CONTACTS)));
        activity.onNewIntent(second);
        assertEquals(2, CountingActivityShadow.requestedPermissions.size());
        assertArrayEquals(new String[]{Manifest.permission.READ_SMS, Manifest.permission.READ_CONTACTS},
            CountingActivityShadow.requestedPermissions.get(1));
    }
}
