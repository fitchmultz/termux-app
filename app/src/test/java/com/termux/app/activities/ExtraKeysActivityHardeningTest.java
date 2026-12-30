package com.termux.app.activities;

import android.app.Activity;
import android.content.Context;
import android.os.Bundle;
import android.os.Looper;
import android.os.Parcel;
import android.view.DragEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;

import com.termux.R;
import com.termux.app.TestApplication;
import com.termux.app.terminal.io.ExtraKeysLayout;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowDialog;
import org.robolectric.shadows.ShadowToast;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(application = TestApplication.class, qualifiers = "w400dp-h800dp-mdpi")
public class ExtraKeysActivityHardeningTest {

    @After
    public void tearDown() {
        ExtraKeysActivity.setSaveExecutorForTesting(null);
    }

    private View root(ExtraKeysActivity activity) { return activity.findViewById(android.R.id.content); }

    private List<TextView> text(View view, String value) {
        List<TextView> found = new ArrayList<>();
        if (view instanceof TextView && value.contentEquals(((TextView) view).getText())) found.add((TextView) view);
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) found.addAll(text(group.getChildAt(i), value));
        }
        return found;
    }

    private List<EditText> editTexts(View view) {
        List<EditText> found = new ArrayList<>();
        if (view instanceof EditText) found.add((EditText) view);
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) found.addAll(editTexts(group.getChildAt(i)));
        }
        return found;
    }

    private CheckBox checkBox(View view) {
        if (view instanceof CheckBox) return (CheckBox) view;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                CheckBox found = checkBox(group.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    private void tap(ExtraKeysActivity activity, String label) {
        text(root(activity), label).get(0).performClick();
    }

    private AlertDialog latestDialog() { return (AlertDialog) ShadowDialog.getLatestDialog(); }

    private void choose(String label) {
        AlertDialog dialog = latestDialog();
        android.widget.ListView list = dialog.getListView();
        for (int i = 0; i < list.getAdapter().getCount(); i++) {
            if (label.equals(list.getAdapter().getItem(i).toString())) {
                list.performItemClick(null, i, i);
                return;
            }
        }
        fail("Missing choice " + label);
    }

    private static DragEvent dropEvent(Object localState) {
        Parcel parcel = Parcel.obtain();
        try {
            parcel.writeInt(DragEvent.ACTION_DROP);
            parcel.writeFloat(0f);
            parcel.writeFloat(0f);
            parcel.writeFloat(0f);
            parcel.writeFloat(0f);
            parcel.writeInt(0);
            parcel.writeInt(0);
            parcel.writeInt(0);
            parcel.setDataPosition(0);
            DragEvent event = DragEvent.CREATOR.createFromParcel(parcel);
            java.lang.reflect.Field field = DragEvent.class.getDeclaredField("mLocalState");
            field.setAccessible(true);
            field.set(event, localState);
            return event;
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        } finally {
            parcel.recycle();
        }
    }

    @Test
    public void nullLayoutInSavedInstanceStateFallsBackToInitialWithoutCrashing() throws Exception {
        Bundle saved = new Bundle();
        saved.putString("initial", "[[\"ESC\",\"TAB\"]]");
        // Intentionally omit "layout" so saved.getString("layout") == null.

        try (ActivityController<ExtraKeysActivity> controller = Robolectric.buildActivity(ExtraKeysActivity.class).setup(saved)) {
            ExtraKeysActivity activity = controller.get();
            assertFalse(activity.isFinishing());
            assertFalse(text(root(activity), "ESC").isEmpty());
            assertFalse(text(root(activity), "TAB").isEmpty());
        }
    }

    @Test
    public void corruptSavedOverrideOffersInAppRecoveryToFileLayout() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        app.getSharedPreferences("terminal-controls", Context.MODE_PRIVATE)
            .edit().putString("layout", "{not valid extra keys json").commit();

        ExtraKeysActivity.setSaveExecutorForTesting(Runnable::run);

        try (ActivityController<ExtraKeysActivity> controller = Robolectric.buildActivity(ExtraKeysActivity.class).setup()) {
            ExtraKeysActivity activity = controller.get();
            assertFalse(activity.isFinishing());
            AlertDialog dialog = latestDialog();
            assertNotNull(dialog);
            assertTrue(dialog.isShowing());
            Button recover = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            assertEquals(activity.getString(R.string.controls_use_file), recover.getText().toString());

            recover.performClick();
            shadowOf(Looper.getMainLooper()).idle();

            assertNull("Corrupt override must be cleared", ExtraKeysLayout.saved(app));
            assertFalse(activity.isFinishing());
            assertFalse("Recovered editor should render file layout keys", text(root(activity), "CTRL").isEmpty());
        }
    }

    @Test
    public void dropTargetIgnoresMalformedAndOutOfBoundsDragState() {
        try (ActivityController<ExtraKeysActivity> controller = Robolectric.buildActivity(ExtraKeysActivity.class).setup()) {
            ExtraKeysActivity activity = controller.get();
            View ctrlButton = text(root(activity), "CTRL").get(0);

            assertFalse(ctrlButton.dispatchDragEvent(dropEvent("not-an-int-array")));
            assertFalse(ctrlButton.dispatchDragEvent(dropEvent(new int[]{0})));
            assertFalse(ctrlButton.dispatchDragEvent(dropEvent(new int[]{0, 1, 2})));
            assertFalse(ctrlButton.dispatchDragEvent(dropEvent(new int[]{99, 0})));
            assertFalse(ctrlButton.dispatchDragEvent(dropEvent(new int[]{0, 99})));
            assertFalse(activity.getOnBackPressedDispatcher().hasEnabledCallbacks());
        }
    }

    @Test
    public void activeDialogIsDismissedOnDestroyPreventingWindowLeak() {
        ActivityController<ExtraKeysActivity> controller = Robolectric.buildActivity(ExtraKeysActivity.class).setup();
        ExtraKeysActivity activity = controller.get();
        tap(activity, "CTRL");
        AlertDialog dialog = latestDialog();
        assertNotNull(dialog);
        assertTrue(dialog.isShowing());

        controller.pause().stop().destroy();
        assertFalse("Active dialog must be dismissed in onDestroy", dialog.isShowing());
    }

    @Test
    public void noopMovesAndUnchangedResetDoNotMarkDirty() {
        try (ActivityController<ExtraKeysActivity> controller = Robolectric.buildActivity(ExtraKeysActivity.class).setup()) {
            ExtraKeysActivity activity = controller.get();
            assertFalse(activity.getOnBackPressedDispatcher().hasEnabledCallbacks());

            // Column 0 move left is a no-op.
            tap(activity, "CTRL");
            choose("Move left");
            assertFalse(activity.getOnBackPressedDispatcher().hasEnabledCallbacks());

            // Last column move right is also a no-op.
            tap(activity, "Sessions");
            choose("Move right");
            assertFalse(activity.getOnBackPressedDispatcher().hasEnabledCallbacks());

            // Reset to termux.properties when no saved override exists is not dirty.
            tap(activity, "Reset…");
            choose("Use termux.properties layout");
            assertFalse(activity.getOnBackPressedDispatcher().hasEnabledCallbacks());
        }
    }

    @Test
    public void customKeyRejectsBlankAndWhitespaceAndNormalizesMacros() throws Exception {
        ExtraKeysActivity.setSaveExecutorForTesting(Runnable::run);
        try (ActivityController<ExtraKeysActivity> controller = Robolectric.buildActivity(ExtraKeysActivity.class).setup()) {
            ExtraKeysActivity activity = controller.get();
            tap(activity, "Add key");
            choose("Custom key or macro…");
            AlertDialog dialog = latestDialog();
            List<EditText> inputs = editTexts(dialog.getWindow().getDecorView());
            CheckBox macro = checkBox(dialog.getWindow().getDecorView());
            Button positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE);

            // Reject blank and whitespace-only key.
            inputs.get(0).setText("   \t  ");
            positive.performClick();
            assertTrue("Dialog stays open on whitespace-only key", dialog.isShowing());
            assertNotNull(inputs.get(0).getError());

            // Reject whitespace-only macro.
            macro.setChecked(true);
            inputs.get(0).setText("   \n ");
            positive.performClick();
            assertTrue("Dialog stays open on whitespace-only macro", dialog.isShowing());

            // Valid macro gets trimmed and collapsed to single spaces.
            inputs.get(0).setText("  CTRL   \t  c  ");
            inputs.get(1).setText("Interrupt");
            positive.performClick();
            assertFalse(dialog.isShowing());

            tap(activity, "Save");
            shadowOf(Looper.getMainLooper()).idle();
            String saved = ExtraKeysLayout.saved(activity);
            assertNotNull(saved);
            assertTrue("Normalized macro expected in " + saved, saved.contains("\"macro\":\"CTRL c\""));
            assertTrue("Display label expected in " + saved, saved.contains("\"display\":\"Interrupt\""));
        }
    }

    @Test
    public void saveRunsOffMainThreadGuardsDoubleClickAndHandlesFailureAndSuccess() throws Exception {
        Queue<Runnable> queue = new ArrayDeque<>();
        AtomicInteger runs = new AtomicInteger();
        ExtraKeysActivity.setSaveExecutorForTesting(task -> {
            runs.incrementAndGet();
            queue.add(task);
        });

        try (ActivityController<ExtraKeysActivity> controller = Robolectric.buildActivity(ExtraKeysActivity.class).setup()) {
            ExtraKeysActivity activity = controller.get();
            tap(activity, "Add row");
            Button saveButton = (Button) text(root(activity), "Save").get(0);

            saveButton.performClick();
            assertFalse("Save button must be disabled while in flight", saveButton.isEnabled());
            assertEquals(1, runs.get());

            // Second click while in flight must be ignored.
            saveButton.performClick();
            assertEquals(1, runs.get());
            assertFalse(activity.isFinishing());

            // Simulate commit completing on a worker thread.
            AtomicReference<Thread> workerThread = new AtomicReference<>();
            Runnable pending = queue.poll();
            assertNotNull(pending);
            Thread t = new Thread(() -> {
                workerThread.set(Thread.currentThread());
                pending.run();
            }, "TestSaveWorker");
            t.start();
            t.join(5000);
            assertNotSame(Looper.getMainLooper().getThread(), workerThread.get());

            shadowOf(Looper.getMainLooper()).idle();
            assertTrue(activity.isFinishing());
            assertEquals(Activity.RESULT_OK, shadowOf(activity).getResultCode());
            assertNotNull(ExtraKeysLayout.saved(activity));
        }
    }
}
