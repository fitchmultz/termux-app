package com.termux.view;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Typeface;
import android.os.Looper;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;

import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;
import com.termux.view.textselection.TextSelectionCursorController;
import com.termux.view.textselection.TextSelectionHandleView;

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
import org.robolectric.shadows.ShadowView;
import org.robolectric.util.ReflectionHelpers;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static com.termux.view.TerminalRendererTest.append;
import static org.junit.Assert.*;
import static org.robolectric.util.ReflectionHelpers.ClassParameter.from;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, shadows = {TerminalViewTest.RecordingIme.class, TerminalViewTest.NoPty.class})
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class TerminalViewTest {
    @Implements(className = "com.termux.terminal.JNI", isInAndroidSdk = false)
    public static class NoPty {
        static int cellWidth, cellHeight;
        @Implementation protected static void __staticInitializer__() {}
        @Implementation protected static void setPtyWindowSize(int fd, int rows, int columns, int width, int height) {
            cellWidth = width;
            cellHeight = height;
        }
    }

    @Implements(InputMethodManager.class)
    public static class RecordingIme extends ShadowInputMethodManager {
        static int updates, cursor;
        @Implementation protected void updateSelection(View view, int start, int end, int from, int to) {
            updates++;
            cursor = start;
        }
    }

    @Implements(className = "com.android.internal.view.FloatingActionMode", isInAndroidSdk = false)
    public static class RecordingFloatingActionMode {
        static int hides, shows;

        @Implementation protected void hide(long duration) {
            if (duration == 0) shows++;
            else hides++;
        }
    }

    @Implements(View.class)
    public static class RecordingKeyUp extends ShadowView {
        static KeyEvent languageSwitch;

        @Implementation protected boolean onKeyUp(int keyCode, KeyEvent event) {
            if (keyCode == KeyEvent.KEYCODE_LANGUAGE_SWITCH) languageSwitch = event;
            return false;
        }
    }

    private ActivityController<Activity> activity;
    private TerminalView view;
    private boolean composing = true;
    private int taps;

    @Before public void setUp() {
        activity = Robolectric.buildActivity(Activity.class).setup();
        view = new TerminalView(activity.get(), null);
        view.setTerminalViewClient((TerminalViewClient) Proxy.newProxyInstance(
            TerminalViewClient.class.getClassLoader(), new Class<?>[]{TerminalViewClient.class},
            (proxy, method, args) -> {
                if (method.getName().equals("onSingleTapUp")) taps++;
                return method.getName().equals("isTerminalViewSelected") ||
                    (composing && method.getName().equals("shouldEnableImeComposing"));
            }));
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

    private TerminalSession attach() {
        TerminalSessionClient client = (TerminalSessionClient) Proxy.newProxyInstance(
            TerminalSessionClient.class.getClassLoader(), new Class<?>[]{TerminalSessionClient.class},
            (proxy, method, args) -> null);
        TerminalSession session = new TerminalSession("", "", new String[0], new String[0], 100, client);
        ReflectionHelpers.setField(session, "mShellState", TerminalSession.ShellState.RUNNING);
        ReflectionHelpers.setField(session, "mEmulator", new TerminalEmulator(session, 24, 5, 11, 22, 100, client));
        view.attachSession(session);
        return session;
    }

    private String input(TerminalSession session) {
        byte[] bytes = new byte[256];
        int size = ReflectionHelpers.callInstanceMethod(ReflectionHelpers.getField(session, "mTerminalToProcessIOQueue"),
            "read", from(byte[].class, bytes), from(boolean.class, false));
        return new String(bytes, 0, size, StandardCharsets.UTF_8);
    }

    @Test public void staleLegacyEditorCannotWriteAfterRetargetOrReplacement() {
        composing = false;
        TerminalSession first = attach();
        InputConnection stale = view.onCreateInputConnection(new EditorInfo());
        stale.setComposingText("draft", 1);
        TerminalSession next = attach();
        stale.finishComposingText();
        stale.commitText("wrong", 1);
        stale.closeConnection();
        assertEquals("", input(next));
        assertEquals("", input(first));
        InputConnection old = view.onCreateInputConnection(new EditorInfo());
        InputConnection current = view.onCreateInputConnection(new EditorInfo());
        assertFalse(old.commitText("old", 1));
        assertFalse(old.setComposingText("old", 1));
        assertFalse(old.deleteSurroundingText(1, 0));
        assertFalse(old.deleteSurroundingTextInCodePoints(1, 0));
        assertFalse(old.sendKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL)));
        assertTrue(current.commitText("new", 1));
        assertEquals("new", input(next));
    }

    @Test public void legacyWindowFocusRecoveryAndCurrentCloseStillDeliverDraft() {
        composing = false;
        TerminalSession session = attach();
        InputConnection input = view.onCreateInputConnection(new EditorInfo());
        input.setComposingText("draft", 1);
        activity.windowFocusChanged(false);
        activity.windowFocusChanged(true);
        assertTrue(input.commitText("typed", 1));
        input.setComposingText("!", 1);
        input.closeConnection();
        assertEquals("typed!", input(session));
    }

    @Test public void fontChangeUpdatesPtyAndCellSizeEvenAtSameGrid() {
        view.layout(0, 0, 32, 64);
        TerminalSession session = attach();
        int originalHeight = NoPty.cellHeight;
        view.setTextSize(24);
        assertEquals(4, view.mEmulator.mColumns);
        assertEquals(4, view.mEmulator.mRows);
        assertNotEquals(originalHeight, NoPty.cellHeight);
        assertEquals(view.mRenderer.getFontLineSpacing(), NoPty.cellHeight);
        assertEquals((int) view.mRenderer.getFontWidth(), NoPty.cellWidth);
        append(view.mEmulator, "\033[16t");
        assertEquals("\033[6;" + NoPty.cellHeight + ";" + NoPty.cellWidth + "t", input(session));
    }

    @Test public void adjacentFramesHaveSeparateWatchdogWindows() {
        TerminalSession session = attach();
        drain(session, "\033[?2026hA");
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1900));
        drain(session, "\033[?2026l\033[?2026hB");
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1999));
        assertTrue(view.mEmulator.isSynchronizedOutputActive());
        drain(session, "\033[?2026h");
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1));
        assertFalse(view.mEmulator.isSynchronizedOutputActive());
    }

    private void drain(TerminalSession session, String output) {
        byte[] bytes = output.getBytes(StandardCharsets.UTF_8);
        Object queue = ReflectionHelpers.getField(session, "mProcessToTerminalIOQueue");
        assertTrue(ReflectionHelpers.callInstanceMethod(queue, "write", from(byte[].class, bytes),
            from(int.class, 0), from(int.class, bytes.length)));
        ReflectionHelpers.callInstanceMethod(session, "scheduleInputProcessing");
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    private void touch(long time, int action) {
        MotionEvent event = MotionEvent.obtain(time, time, action, 10, 10, 0);
        view.onTouchEvent(event);
        event.recycle();
    }

    @Test public void ordinaryTapIsImmediateWithoutOpeningTwiceOrAfterCancel() {
        long time = SystemClock.uptimeMillis();
        touch(time, MotionEvent.ACTION_DOWN);
        touch(time + 10, MotionEvent.ACTION_UP);
        assertEquals(1, taps);
        touch(time + 100, MotionEvent.ACTION_DOWN);
        touch(time + 110, MotionEvent.ACTION_UP);
        assertEquals(1, taps);
        touch(time + 500, MotionEvent.ACTION_DOWN);
        touch(time + 510, MotionEvent.ACTION_CANCEL);
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        assertEquals(1, taps);
    }

    @Test public void trackedTouchSendsOneMousePairInsteadOfOpeningALink() {
        TerminalSession session = attach();
        append(view.mEmulator, "\033[?1000h\033[?1006h");
        long time = SystemClock.uptimeMillis();
        touch(time, MotionEvent.ACTION_DOWN);
        touch(time + 10, MotionEvent.ACTION_UP);
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        assertEquals(0, taps);
        assertEquals("\033[<0;1;1M\033[<0;1;1m", input(session));
    }

    @Test
    @Config(shadows = RecordingKeyUp.class)
    public void languageSwitchPassesBothKeyEventsToTheSystem() {
        attach();
        InputConnection editor = view.onCreateInputConnection(new EditorInfo());
        assertTrue(editor.setComposingText("한글", 1));
        int key = KeyEvent.KEYCODE_LANGUAGE_SWITCH;
        assertFalse(view.onKeyDown(key, new KeyEvent(KeyEvent.ACTION_DOWN, key)));
        Object ime = ReflectionHelpers.getField(view, "mIme");
        assertEquals("한글", ReflectionHelpers.getField(ime, "previewText"));
        KeyEvent release = new KeyEvent(KeyEvent.ACTION_UP, key);
        assertFalse(view.onKeyUp(key, release));
        assertSame(release, RecordingKeyUp.languageSwitch);
    }

    @Test
    @Config(shadows = RecordingFloatingActionMode.class)
    public void selectionToolbarStaysVisibleThroughLongPressJitterButHidesForAHandleDrag() {
        append(view.mEmulator, "one two");
        long down = SystemClock.uptimeMillis();
        float x = view.mRenderer.mFontWidth;
        float y = view.getPointY(1) - 1;
        int slop = ViewConfiguration.get(view.getContext()).getScaledTouchSlop();

        selectionTouch(view, down, MotionEvent.ACTION_DOWN, x, y);
        var looper = Shadows.shadowOf(Looper.getMainLooper());
        looper.idleFor(Duration.ofMillis(ViewConfiguration.getLongPressTimeout()));
        assertEquals("one", view.getSelectedText());
        TextSelectionCursorController selection = view.getTextSelectionCursorController();
        assertNotNull(selection.getActionMode());

        RecordingFloatingActionMode.hides = 0;
        selectionTouch(view, down, MotionEvent.ACTION_MOVE, x + slop + 1, y);
        assertEquals(0, RecordingFloatingActionMode.hides);
        selectionTouch(view, down, MotionEvent.ACTION_UP, x, y);
        assertEquals("one", view.getSelectedText());

        Duration toolbarDelay = Duration.ofMillis(ViewConfiguration.getDoubleTapTimeout());
        looper.idleFor(toolbarDelay); // Let the initial selection's dismissal grace period expire.
        RecordingFloatingActionMode.shows = 0;
        TextSelectionHandleView handle = ReflectionHelpers.getField(selection, "mEndHandle");
        down = SystemClock.uptimeMillis();
        selectionTouch(handle, down, MotionEvent.ACTION_DOWN, x, y);
        selectionTouch(handle, down, MotionEvent.ACTION_MOVE, x + slop / 2f, y);
        assertEquals(0, RecordingFloatingActionMode.hides);
        selectionTouch(handle, down, MotionEvent.ACTION_MOVE, x + slop + 1, y);
        assertEquals(1, RecordingFloatingActionMode.hides);
        String draggedSelection = view.getSelectedText();
        assertNotNull(draggedSelection);

        // The terminal and the handle are different touch windows; each sees only its own pointer.
        long tap = SystemClock.uptimeMillis();
        selectionTouch(view, tap, MotionEvent.ACTION_DOWN, x, y, 1);
        selectionTouch(view, tap, MotionEvent.ACTION_UP, x, y, 1);
        looper.idleFor(toolbarDelay);
        assertEquals(draggedSelection, view.getSelectedText());
        assertEquals(0, RecordingFloatingActionMode.shows);

        selectionTouch(handle, down, MotionEvent.ACTION_UP, x + slop + 1, y);
        looper.idleFor(toolbarDelay);
        assertEquals(1, RecordingFloatingActionMode.shows);

        // A handle drag preempts a finger already resting on the terminal and stays hidden across a handle pointer handoff.
        RecordingFloatingActionMode.hides = 0;
        RecordingFloatingActionMode.shows = 0;
        long heldDown = SystemClock.uptimeMillis();
        selectionTouch(view, heldDown, MotionEvent.ACTION_DOWN, x, y, 0);
        long handleDown = SystemClock.uptimeMillis();
        selectionTouch(handle, handleDown, MotionEvent.ACTION_DOWN, x, y, 1);
        selectionTouch(handle, handleDown, MotionEvent.ACTION_MOVE, x + slop + 1, y, 1);
        assertEquals(1, RecordingFloatingActionMode.hides);
        selectionTouch(view, heldDown, MotionEvent.ACTION_UP, x, y, 0);
        looper.idleFor(toolbarDelay);
        assertEquals(0, RecordingFloatingActionMode.shows);
        selectionTouchTwoPointers(
            handle,
            handleDown,
            MotionEvent.ACTION_POINTER_UP,
            1,
            x + slop + 1,
            y,
            2,
            x + slop + 2,
            y
        );
        looper.idleFor(toolbarDelay);
        assertEquals(0, RecordingFloatingActionMode.shows);
        selectionTouch(handle, handleDown, MotionEvent.ACTION_UP, x + slop + 2, y, 2);
        looper.idleFor(toolbarDelay);
        assertEquals(1, RecordingFloatingActionMode.shows);
    }

    private void selectionTouchTwoPointers(
        View target,
        long down,
        int action,
        int firstId,
        float firstX,
        float firstY,
        int secondId,
        float secondX,
        float secondY
    ) {
        var p0 = new MotionEvent.PointerProperties();
        p0.id = firstId;
        p0.toolType = MotionEvent.TOOL_TYPE_FINGER;
        var p1 = new MotionEvent.PointerProperties();
        p1.id = secondId;
        p1.toolType = MotionEvent.TOOL_TYPE_FINGER;
        var c0 = new MotionEvent.PointerCoords();
        c0.x = firstX;
        c0.y = firstY;
        var c1 = new MotionEvent.PointerCoords();
        c1.x = secondX;
        c1.y = secondY;
        MotionEvent event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, 2,
            new MotionEvent.PointerProperties[]{p0, p1}, new MotionEvent.PointerCoords[]{c0, c1},
            0, 0, 1, 1, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
        target.onTouchEvent(event);
        event.recycle();
    }

    private void selectionTouch(View target, long down, int action, float x, float y) {
        selectionTouch(target, down, action, x, y, 0);
    }

    private void selectionTouch(View target, long down, int action, float x, float y, int pointerId) {
        var pointer = new MotionEvent.PointerProperties();
        pointer.id = pointerId;
        pointer.toolType = MotionEvent.TOOL_TYPE_FINGER;
        var coords = new MotionEvent.PointerCoords();
        coords.x = x;
        coords.y = y;
        MotionEvent event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, 1,
            new MotionEvent.PointerProperties[]{pointer}, new MotionEvent.PointerCoords[]{coords},
            0, 0, 1, 1, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
        target.onTouchEvent(event);
        event.recycle();
    }

    @Test public void selectionUsesPresentedRowsWhileParserSwitchesScreens() {
        append(view.mEmulator, "history\r\nvisible\r\n2\r\n3\r\n4\r\n5");
        view.setTopRow(-1);
        append(view.mEmulator, "\033[?2026h\033[?1049h\033[Hhidden");
        TextSelectionCursorController selection = view.getTextSelectionCursorController();
        assertArrayEquals(new int[]{0, 0, 0, 6}, selectAt(selection, 1));
        assertEquals("visible", selection.getSelectedText());
    }

    @Test public void narrowingCancelsSelectionBeforeComplexRowIsReflowed() {
        attach();
        append(view.mEmulator, "界       selected");
        MotionEvent tap = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN,
            10 * view.mRenderer.mFontWidth, view.mRenderer.mFontLineSpacingAndAscent + 1, 0);
        view.startTextSelectionMode(tap);
        tap.recycle();
        assertEquals("selected", view.getSelectedText());
        view.layout(0, 0, 32, 100);
        assertFalse(view.isSelectingText());
        assertNull(view.getSelectedText());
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
