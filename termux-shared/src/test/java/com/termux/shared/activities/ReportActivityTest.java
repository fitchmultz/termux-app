package com.termux.shared.activities;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;

import androidx.appcompat.app.ActionBar;
import androidx.appcompat.widget.ResourceManagerInternal;
import androidx.recyclerview.widget.RecyclerView;

import com.termux.shared.R;
import com.termux.shared.data.DataUtils;
import com.termux.shared.models.ReportInfo;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.fakes.RoboMenu;
import org.robolectric.fakes.RoboMenuItem;
import org.robolectric.util.ReflectionHelpers;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class ReportActivityTest {
    private static final String EXTRA_PREFIX = ReportActivity.class.getCanonicalName() + ".EXTRA_REPORT_INFO_OBJECT";
    private static final String REPORT_PATH = EXTRA_PREFIX + "_FILE_PATH";

    private boolean hadVectorCheck;

    @Before public void skipAppCompatVectorProbeWithoutLibraryResources() {
        ResourceManagerInternal resources = ResourceManagerInternal.get();
        hadVectorCheck = ReflectionHelpers.getField(resources, "mHasCheckedVectorDrawableSetup");
        ReflectionHelpers.setField(resources, "mHasCheckedVectorDrawableSetup", true);
    }

    @After public void restoreAppCompatVectorProbe() {
        ReflectionHelpers.setField(ResourceManagerInternal.get(), "mHasCheckedVectorDrawableSetup", hadVectorCheck);
    }

    @Test public void redeliveryThroughCanonicalAliasRetainsTheBackingFileUntilReplacement() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        ReportInfo report = new ReportInfo("test", "activity test", "File-backed report");
        report.setReportString("x".repeat(DataUtils.TRANSACTION_SIZE_LIMIT_IN_BYTES));
        Intent initial = ReportActivity.newInstance(context, report).contentIntent;
        Path backingFile = Path.of(initial.getStringExtra(REPORT_PATH));
        try (var controller = Robolectric.buildActivity(ResourceFreeReportActivity.class, initial).create()) {
            assertFalse(controller.get().isFinishing());
            Path alias = backingFile.getParent().resolve(".").resolve(backingFile.getFileName());
            assertNotEquals(backingFile.toString(), alias.toString());
            controller.newIntent(new Intent(initial).putExtra(REPORT_PATH, alias.toString()));
            assertTrue(Files.isRegularFile(backingFile));
            assertFalse(controller.get().isFinishing());

            controller.newIntent(inlineReportIntent("Replacement"));
            assertFalse(Files.exists(backingFile));
            assertFalse(controller.get().isFinishing());
        } finally {
            Files.deleteIfExists(backingFile);
        }
    }

    @Test public void emptyLaunchIntentRestoresSavedReport() {
        Bundle originalState = inlineReportIntent("Restored report").getExtras();
        try (var controller = Robolectric.buildActivity(ResourceFreeReportActivity.class, new Intent()).create(originalState)) {
            assertFalse(controller.get().isFinishing());
            Bundle state = new Bundle();
            controller.get().onSaveInstanceState(state);
            assertEquals("Restored report", state.getSerializable(EXTRA_PREFIX, ReportInfo.class).reportTitle);
        }
    }

    @Test public void activityFinishingWithoutReportCanSaveStateAndIgnoreMenuActions() {
        try (var controller = Robolectric.buildActivity(ResourceFreeReportActivity.class, new Intent()).create()) {
            ReportActivity activity = controller.get();
            assertTrue(activity.isFinishing());
            Bundle state = new Bundle();
            activity.onSaveInstanceState(state);
            assertFalse(state.containsKey(EXTRA_PREFIX));
            assertFalse(state.containsKey(REPORT_PATH));
            assertFalse(activity.onCreateOptionsMenu(new RoboMenu(activity)));
            assertFalse(activity.onOptionsItemSelected(new RoboMenuItem(R.id.menu_item_save_report_to_file)));
        }
    }

    @Test public void unserializableReportDoesNotCreateAnIntent() {
        ReportInfo report = new ReportInfo("test", "activity test", "Broken report") {
            private static final long serialVersionUID = 1L;
            private final Object unserializable = new Object();
        };
        var result = ReportActivity.newInstance(RuntimeEnvironment.getApplication(), report);
        assertNull(result.contentIntent);
        assertNull(result.deleteIntent);
    }

    private static Intent inlineReportIntent(String title) {
        ReportInfo report = new ReportInfo("test", "activity test", title);
        report.setReportString("Report content");
        return ReportActivity.newInstance(RuntimeEnvironment.getApplication(), report).contentIntent;
    }

    /** The app suite exercises the inflated layout. Keep the real report lifecycle in the library suite. */
    public static class ResourceFreeReportActivity extends ReportActivity {
        private RecyclerView reportView;

        @Override public void setContentView(int resource) {
            reportView = new RecyclerView(this);
            reportView.setId(R.id.recycler_view);
        }

        @Override public <T extends View> T findViewById(int id) {
            return id == R.id.recycler_view && reportView != null ? reportView.findViewById(id) : null;
        }

        @Override public ActionBar getSupportActionBar() { return null; }
    }
}
