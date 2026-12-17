package com.termux.view;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Typeface;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;

import com.termux.view.textselection.TextSelectionCursorController;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowInputMethodManager;
import org.robolectric.util.ReflectionHelpers;

import java.lang.reflect.Proxy;

import static com.termux.view.TerminalRendererTest.append;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, shadows = TerminalViewTest.RecordingIme.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class TerminalViewTest {
    @Implements(InputMethodManager.class)
    public static class RecordingIme extends ShadowInputMethodManager {
        static int updates, cursor;
        @Implementation protected void updateSelection(View view, int start, int end, int from, int to) {
            updates++;
            cursor = start;
        }
    }

    private ActivityController<Activity> activity;
    private TerminalView view;

    @Before public void setUp() {
        activity = Robolectric.buildActivity(Activity.class).setup();
        view = new TerminalView(activity.get(), null);
        view.setTerminalViewClient((TerminalViewClient) Proxy.newProxyInstance(
            TerminalViewClient.class.getClassLoader(), new Class<?>[]{TerminalViewClient.class},
            (proxy, method, args) -> method.getName().equals("isTerminalViewSelected") ||
                method.getName().equals("shouldEnableImeComposing")));
        view.setTextSize(18);
        view.mEmulator = TerminalRendererTest.newTerminal();
        view.setFocusableInTouchMode(true);
        activity.get().setContentView(view);
        assertTrue(view.requestFocus());
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    @After public void close() {
        activity.close();
    }

    @Test public void rendererIsReplacedOnlyForChangedMetrics() {
        TerminalRenderer initial = view.mRenderer;
        view.setTextSize(18);
        view.setTypeface(Typeface.MONOSPACE);
        assertSame(initial, view.mRenderer);
        view.setTypeface(Typeface.DEFAULT);
        assertNotSame(initial, view.mRenderer);
        TerminalRenderer changed = view.mRenderer;
        view.setTextSize(22);
        assertNotSame(changed, view.mRenderer);
        assertEquals(Typeface.DEFAULT, view.mRenderer.mTypeface);
    }

    @Test public void onlyCurrentEditorPublishesAndPreviewSurvivesCursorMovementAndRedraws() {
        RecordingIme.updates = 0;
        InputConnection old = view.onCreateInputConnection(new EditorInfo());
        assertTrue(old.setComposingText("draft", 1));
        InputConnection input = view.onCreateInputConnection(new EditorInfo());
        assertTrue(input.setComposingText("漢字", 1));
        Object ime = ReflectionHelpers.getField(view, "mIme");
        char[] chars = ReflectionHelpers.getField(ime, "previewChars");
        assertArrayEquals("漢字".toCharArray(), chars);
        assertTrue(input.setSelection(1, 1));
        Canvas canvas = new Canvas(Bitmap.createBitmap(320, 160, Bitmap.Config.ARGB_8888));
        view.onDraw(canvas);
        view.onDraw(canvas);
        assertSame(chars, ReflectionHelpers.getField(ime, "previewChars"));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(1, RecordingIme.updates);
        assertEquals(1, RecordingIme.cursor);
        assertTrue(input.setComposingText("語", 1));
        assertArrayEquals("語".toCharArray(), (char[]) ReflectionHelpers.getField(ime, "previewChars"));
        input.closeConnection();
        assertNull(ReflectionHelpers.getField(ime, "previewChars"));
    }

    private int[] selectAt(TextSelectionCursorController selection, int column) {
        MotionEvent tap = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN,
            (column + 0.5f) * view.mRenderer.mFontWidth, view.mRenderer.mFontLineSpacingAndAscent + 1, 0);
        try {
            selection.setInitialTextSelectionPosition(tap);
            int[] coordinates = new int[4];
            selection.getSelectors(coordinates);
            return coordinates;
        } finally {
            tap.recycle();
        }
    }

    @Test public void tappingASpaceDoesNotSelectEitherNeighboringWord() {
        append(view.mEmulator, "one two");
        TextSelectionCursorController selection = new TextSelectionCursorController(view);
        assertArrayEquals(new int[]{0, 0, 3, 3}, selectAt(selection, 3));
        assertEquals("", selection.getSelectedText());
        assertArrayEquals(new int[]{0, 0, 7, 7}, selectAt(selection, 7));
        assertEquals("", selection.getSelectedText());
    }

    @Test public void wordSelectionUsesCellBoundariesAcrossWideAndCombiningCharacters() {
        append(view.mEmulator, "x 界e\u0301❤️! y");
        TextSelectionCursorController selection = new TextSelectionCursorController(view);
        for (int col = 2; col < 8; col++) {
            assertArrayEquals(new int[]{0, 0, 2, 7}, selectAt(selection, col));
            assertEquals("界e\u0301❤️!", selection.getSelectedText());
        }
    }

    @Test public void accessibilityTracksIndependentRowsButIgnoresCursorMovement() {
        ReflectionHelpers.setField(view, "mAccessibilityEnabled", true);
        Canvas canvas = new Canvas();
        append(view.mEmulator, "many edits\r\nsecond");
        view.onScreenUpdated();
        view.onDraw(canvas);
        CharSequence description = view.getContentDescription();
        assertTrue(description.toString().contains("second"));
        append(view.mEmulator, "\033[2;1H");
        view.onScreenUpdated();
        view.onDraw(canvas);
        assertSame(description, view.getContentDescription());
        append(view.mEmulator, "S");
        view.onScreenUpdated();
        view.onDraw(canvas);
        assertTrue(view.getContentDescription().toString().contains("Second"));
    }
}
