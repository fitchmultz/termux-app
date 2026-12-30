package com.termux.shared.termux.interact;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Application;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class)
public class TextInputDialogUtilsTest {

    private static EditText findEditText(View root) {
        if (root instanceof EditText) return (EditText) root;
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) {
                EditText found = findEditText(group.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    @Test
    public void textInputReturnsDialogAndUsesImeActionDone() {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        List<String> submitted = new ArrayList<>();

        AlertDialog dialog = TextInputDialogUtils.textInput(
            activity,
            android.R.string.dialog_alert_title,
            "initial",
            android.R.string.ok,
            submitted::add,
            0, null,
            0, null,
            null);

        assertNotNull(dialog);
        assertTrue(dialog.isShowing());

        EditText input = findEditText(dialog.getWindow().getDecorView());
        assertNotNull(input);
        assertEquals(EditorInfo.IME_ACTION_DONE, input.getImeActionId());

        // Unrelated IME actions must NOT submit or dismiss the dialog.
        input.onEditorAction(EditorInfo.IME_ACTION_NEXT);
        input.onEditorAction(EditorInfo.IME_ACTION_SEARCH);
        assertTrue(submitted.isEmpty());
        assertTrue(dialog.isShowing());

        // IME_ACTION_DONE submits once and dismisses.
        input.setText("renamed");
        input.onEditorAction(EditorInfo.IME_ACTION_DONE);
        assertEquals(List.of("renamed"), submitted);
        assertFalse(dialog.isShowing());
    }

    @Test
    public void physicalEnterKeyInvokesOnPositiveOnlyOnce() {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        List<String> submitted = new ArrayList<>();

        AlertDialog dialog = TextInputDialogUtils.textInput(
            activity,
            android.R.string.dialog_alert_title,
            "session-1",
            android.R.string.ok,
            submitted::add,
            0, null,
            0, null,
            null);

        EditText input = findEditText(dialog.getWindow().getDecorView());
        assertNotNull(input);

        // Simulate hardware Enter ACTION_DOWN followed by ACTION_UP (and a duplicate IME_ACTION_DONE).
        KeyEvent down = new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER);
        KeyEvent up = new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER);
        input.dispatchKeyEvent(down);
        input.dispatchKeyEvent(up);
        input.onEditorAction(EditorInfo.IME_ACTION_DONE);

        assertEquals(List.of("session-1"), submitted);
        assertFalse(dialog.isShowing());
    }
}
