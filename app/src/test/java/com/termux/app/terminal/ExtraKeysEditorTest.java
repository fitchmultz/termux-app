package com.termux.app.terminal;

import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;

import com.termux.app.TestApplication;
import com.termux.app.activities.ExtraKeysActivity;
import com.termux.app.terminal.io.ExtraKeysLayout;
import com.termux.shared.termux.extrakeys.ExtraKeyButton;
import com.termux.shared.termux.extrakeys.ExtraKeysConstants;
import com.termux.shared.termux.extrakeys.ExtraKeysInfo;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowDialog;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = TestApplication.class, qualifiers = "w400dp-h800dp-mdpi")
public class ExtraKeysEditorTest {

    private List<TextView> text(View view, String value) {
        List<TextView> found = new ArrayList<>();
        if (view instanceof TextView && value.contentEquals(((TextView) view).getText())) found.add((TextView) view);
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) found.addAll(text(group.getChildAt(i), value));
        }
        return found;
    }

    private View root(ExtraKeysActivity activity) { return activity.findViewById(android.R.id.content); }
    private void tap(ExtraKeysActivity activity, String label) { text(root(activity), label).get(0).performClick(); }
    private void saveAndAwait(ExtraKeysActivity activity) throws Exception {
        tap(activity, "Save");
        ExtraKeysActivity.flushSaveExecutorForTesting();
        shadowOf(Looper.getMainLooper()).idle();
    }
    private AlertDialog dialog() { return (AlertDialog) ShadowDialog.getLatestDialog(); }
    private void choose(String label) {
        AlertDialog dialog = dialog();
        android.widget.ListView list = dialog.getListView();
        for (int i = 0; i < list.getAdapter().getCount(); i++) {
            if (label.equals(list.getAdapter().getItem(i).toString())) {
                list.performItemClick(null, i, i);
                return;
            }
        }
        fail("Missing choice " + label);
    }

    private List<EditText> fields(View view) {
        List<EditText> found = new ArrayList<>();
        if (view instanceof EditText) found.add((EditText) view);
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) found.addAll(fields(group.getChildAt(i)));
        }
        return found;
    }

    @Test
    public void onlyUnsavedChangesInterceptBack() {
        try (ActivityController<ExtraKeysActivity> controller = Robolectric.buildActivity(ExtraKeysActivity.class).setup()) {
            ExtraKeysActivity activity = controller.get();
            assertFalse(activity.getOnBackPressedDispatcher().hasEnabledCallbacks());
            tap(activity, "CTRL");
            choose("Move right");
            assertTrue(activity.getOnBackPressedDispatcher().hasEnabledCallbacks());
            activity.getOnBackPressedDispatcher().onBackPressed();
            assertFalse(activity.isFinishing());
            dialog().getButton(AlertDialog.BUTTON_NEGATIVE).performClick();
            tap(activity, "CTRL");
            choose("Move left");
            assertFalse(activity.getOnBackPressedDispatcher().hasEnabledCallbacks());
        }
    }

    @Test
    public void editsSurviveRecreationAndSaveWithoutLosingPopupActions() throws Exception {
        try (ActivityController<ExtraKeysActivity> controller = Robolectric.buildActivity(ExtraKeysActivity.class).setup()) {
            ExtraKeysActivity activity = controller.get();
            tap(activity, "CTRL");
            choose("Move right");
            tap(activity, "New session");
            choose("Remove key");
            text(root(activity), "Add key").get(1).performClick();
            choose("HOME");
            tap(activity, "Add key");
            choose("Focus paired pane");
            assertNull("Drafts are not saved implicitly", ExtraKeysLayout.saved(activity));
            controller.recreate();
            activity = controller.get();
            saveAndAwait(activity);
            ExtraKeyButton[][] keys = new ExtraKeysInfo(ExtraKeysLayout.saved(activity), "default",
                ExtraKeysConstants.CONTROL_CHARS_ALIASES).getMatrix();
            assertEquals("ALT", keys[0][0].getKey());
            assertEquals("CTRL", keys[0][1].getKey());
            assertEquals("CTRL ALT UP", keys[0][1].getPopup().getKey());
            assertEquals("FOCUS_PAIRED", keys[0][keys[0].length - 1].getKey());
            assertEquals("HOME", keys[1][keys[1].length - 1].getKey());
            for (ExtraKeyButton key : keys[1]) assertNotEquals(ExtraKeysConstants.ACTION_NEW_SESSION, key.getKey());
        }

        try (ActivityController<ExtraKeysActivity> controller = Robolectric.buildActivity(ExtraKeysActivity.class).setup()) {
            ExtraKeysActivity activity = controller.get();
            assertEquals("HOME", text(root(activity), "HOME").get(0).getText().toString());
            tap(activity, "Reset…");
            choose("Use termux.properties layout");
            tap(activity, "Cancel");
            assertNotNull("Cancel does not clear the saved layout", ExtraKeysLayout.saved(activity));
        }

        try (ActivityController<ExtraKeysActivity> controller = Robolectric.buildActivity(ExtraKeysActivity.class).setup()) {
            ExtraKeysActivity activity = controller.get();
            tap(activity, "Reset…");
            choose("Use termux.properties layout");
            saveAndAwait(activity);
            assertNull(ExtraKeysLayout.saved(activity));
        }
    }

    @Test
    public void saveStripsEmptyRowsAndScrollsHelpAndActionsAboveStickyBar() throws Exception {
        try (ActivityController<ExtraKeysActivity> controller = Robolectric.buildActivity(ExtraKeysActivity.class).setup()) {
            ExtraKeysActivity activity = controller.get();
            tap(activity, "Add row");
            saveAndAwait(activity);
            ExtraKeyButton[][] keys = new ExtraKeysInfo(ExtraKeysLayout.saved(activity), "default",
                ExtraKeysConstants.CONTROL_CHARS_ALIASES).getMatrix();
            assertEquals("Empty trailing row must be pruned on Save", 2, keys.length);
        }

        try (ActivityController<ExtraKeysActivity> controller = Robolectric.buildActivity(ExtraKeysActivity.class).setup()) {
            ExtraKeysActivity activity = controller.get();
            android.widget.ScrollView scroll = null;
            ViewGroup screen = (ViewGroup) ((ViewGroup) root(activity)).getChildAt(0);
            for (int i = 0; i < screen.getChildCount(); i++) {
                if (screen.getChildAt(i) instanceof android.widget.ScrollView) scroll = (android.widget.ScrollView) screen.getChildAt(i);
            }
            assertNotNull(scroll);
            assertFalse("Add row should scroll inside ScrollView", text(scroll, "Add row").isEmpty());
            assertTrue("Save stays outside ScrollView in sticky footer", text(scroll, "Save").isEmpty());
            assertFalse("Save stays visible in root screen", text(screen, "Save").isEmpty());
        }
    }

    @Test
    @Config(qualifiers = "w400dp-h800dp-night-mdpi")
    public void customKeyTextSurvivesRotationAndCancelDoesNotSave() {
        try (ActivityController<ExtraKeysActivity> controller = Robolectric.buildActivity(ExtraKeysActivity.class).setup()) {
            ExtraKeysActivity activity = controller.get();
            tap(activity, "Add key");
            choose("Custom key or macro…");
            List<EditText> fields = fields(dialog().getWindow().getDecorView());
            fields.get(0).setText("git status");
            fields.get(1).setText("Status");
            controller.recreate();
            activity = controller.get();
            fields = fields(dialog().getWindow().getDecorView());
            assertEquals("git status", fields.get(0).getText().toString());
            assertEquals("Status", fields.get(1).getText().toString());
            dialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            assertFalse(text(root(activity), "Status").isEmpty());
            tap(activity, "Cancel");
            assertNull(ExtraKeysLayout.saved(activity));
        }
    }
}
