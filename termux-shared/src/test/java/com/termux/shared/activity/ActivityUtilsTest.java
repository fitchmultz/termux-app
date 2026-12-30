package com.termux.shared.activity;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.os.Bundle;
import android.widget.FrameLayout;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContract;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;
import androidx.core.app.ActivityOptionsCompat;

import com.termux.shared.activity.media.AppCompatActivityUtils;
import com.termux.shared.errors.Error;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, manifest = Config.NONE)
public class ActivityUtilsTest {
    @Test public void startingFromApplicationAddsNewTaskWithoutMutatingTheRequest() {
        var application = RuntimeEnvironment.getApplication();
        Intent request = new Intent("test.action").addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
        assertNull(ActivityUtils.startActivity(application, request, false, false));
        Intent launched = shadowOf(application).getNextStartedActivity();
        assertEquals("test.action", launched.getAction());
        assertEquals(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_NEW_TASK, launched.getFlags());
        assertEquals(Intent.FLAG_ACTIVITY_CLEAR_TOP, request.getFlags());

        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            assertNull(ActivityUtils.startActivity(activity, request, false, false));
            assertEquals(Intent.FLAG_ACTIVITY_CLEAR_TOP, shadowOf(activity).getNextStartedActivity().getFlags());
        }
    }

    @Test public void legacyResultRequestsRejectBothOutOfRangeCodesBeforeLaunching() {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            Intent request = new Intent("test.result");
            for (int code : new int[]{-1, 0x10000}) {
                Error error = ActivityUtils.startActivityForResult(activity, code, request, false, false);
                assertNotNull(error);
                assertEquals(ActivityErrno.ERRNO_START_ACTIVITY_FOR_RESULT_FAILED_WITH_EXCEPTION.getCode(), error.getCode().intValue());
                assertNull(shadowOf(activity).getNextStartedActivityForResult());
            }
            for (int code : new int[]{0, 0xFFFF}) {
                assertNull(ActivityUtils.startActivityForResult(activity, code, request, false, false));
                assertEquals(code, shadowOf(activity).getNextStartedActivityForResult().requestCode);
            }
        }

        AtomicReference<Intent> launched = new AtomicReference<>();
        ActivityResultLauncher<Intent> launcher = new ActivityResultLauncher<>() {
            @Override public void launch(Intent input, ActivityOptionsCompat options) {
                launched.set(input);
            }

            @Override public void unregister() {}

            @Override public ActivityResultContract<Intent, ?> getContract() {
                return new ActivityResultContracts.StartActivityForResult();
            }
        };
        Intent modern = new Intent("test.modern");
        assertNull(ActivityUtils.startActivityForResult(null, -1, modern, false, false, launcher));
        assertSame(modern, launched.get());
    }

    @Test public void titleIsAppliedToTheResolvedToolbarEvenWithoutASupportActionBar() {
        ToolbarHost activity = Robolectric.buildActivity(ToolbarHost.class).get();
        activity.toolbars = new FrameLayout(activity);
        Toolbar first = new Toolbar(activity);
        first.setId(100);
        first.setTitle("Other toolbar");
        activity.toolbars.addView(first);
        Toolbar requested = new Toolbar(activity);
        requested.setId(101);
        activity.toolbars.addView(requested);

        AppCompatActivityUtils.setToolbarTitle(activity, requested.getId(), "Requested title", 0);
        assertEquals("Requested title", requested.getTitle());
        assertEquals("Other toolbar", first.getTitle());
    }

    @Test public void supportToolbarKeepsItsTitleAfterPostCreateAndSecondaryToolbarIsIndependent() throws ClassNotFoundException {
        var application = RuntimeEnvironment.getApplication();
        var activityInfo = shadowOf(application.getPackageManager())
            .addActivityIfNotPresent(new ComponentName(application, LabeledToolbarHost.class));
        activityInfo.nonLocalizedLabel = "Manifest label";
        shadowOf(application.getPackageManager()).addOrUpdateActivity(activityInfo);

        // Unit tests omit AppCompat resources, including its vector drawable setup probe.
        Object drawables = ReflectionHelpers.callStaticMethod(
            Class.forName("androidx.appcompat.widget.ResourceManagerInternal"), "get");
        boolean vectorSetupChecked = ReflectionHelpers.getField(drawables, "mHasCheckedVectorDrawableSetup");
        ReflectionHelpers.setField(drawables, "mHasCheckedVectorDrawableSetup", true);
        try (var controller = Robolectric.buildActivity(LabeledToolbarHost.class).setup()) {
            LabeledToolbarHost activity = controller.get();
            assertEquals("Manifest label", activity.getTitle());
            assertEquals("Requested title", activity.support.getTitle());
            assertEquals("Requested title", activity.getSupportActionBar().getTitle());

            AppCompatActivityUtils.setToolbarTitle(activity, activity.secondary.getId(), "Secondary title", 0);
            assertEquals("Secondary title", activity.secondary.getTitle());
            assertEquals("Requested title", activity.getSupportActionBar().getTitle());
        } finally {
            ReflectionHelpers.setField(drawables, "mHasCheckedVectorDrawableSetup", vectorSetupChecked);
        }
    }

    public static class ToolbarHost extends AppCompatActivity {
        FrameLayout toolbars;

        @Override public <T extends android.view.View> T findViewById(int id) {
            return toolbars.findViewById(id);
        }
    }

    public static class LabeledToolbarHost extends AppCompatActivity {
        Toolbar support;
        Toolbar secondary;

        @Override protected void onCreate(Bundle savedInstanceState) {
            super.onCreate(savedInstanceState);
            // This suite does not package AppCompat layouts. Only bypass subdecor inflation;
            // the real AppCompat delegate and ToolbarActionBar still handle lifecycle titles.
            ReflectionHelpers.setField(getDelegate(), "mSubDecorInstalled", true);
            FrameLayout toolbars = new FrameLayout(this);
            support = new Toolbar(this);
            support.setId(100);
            support.setNavigationContentDescription("Navigate up");
            toolbars.addView(support);
            secondary = new Toolbar(this);
            secondary.setId(101);
            toolbars.addView(secondary);
            getWindow().setContentView(toolbars);
            AppCompatActivityUtils.setToolbar(this, support.getId());
            AppCompatActivityUtils.setToolbarTitle(this, support.getId(), "Requested title", 0);
        }
    }
}
