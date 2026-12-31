package com.termux.view;

import android.app.Activity;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;

import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalOutput;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;
import com.termux.view.textselection.TextSelectionCursorController;

import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.Resetter;
import org.robolectric.shadows.ShadowInputMethodManager;
import org.robolectric.util.ReflectionHelpers;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertTrue;
import static org.robolectric.util.ReflectionHelpers.ClassParameter.from;

/** Shared stateless test helpers and isolated shadows for {@code terminal-view} unit tests. */
final class TerminalViewTestSupport {

    private TerminalViewTestSupport() {}

    record MountedView(FrameLayout parent, TerminalView view) {}

    @Implements(className = "com.termux.terminal.JNI", isInAndroidSdk = false)
    public static class NoPty {
        static int cellWidth;
        static int cellHeight;

        @Resetter
        public static void reset() {
            cellWidth = 0;
            cellHeight = 0;
        }

        @Implementation
        protected static void __staticInitializer__() {}

        @Implementation
        protected static void setPtyWindowSize(int fd, int rows, int columns, int width, int height) {
            cellWidth = width;
            cellHeight = height;
        }
    }

    @Implements(InputMethodManager.class)
    public static class RecordingImm extends ShadowInputMethodManager {
        final List<View> restarts = new ArrayList<>();
        int selectionUpdates;
        int selectionCursor;

        void clear() {
            restarts.clear();
            selectionUpdates = 0;
            selectionCursor = 0;
        }

        @Override
        @Implementation
        protected void restartInput(View view) {
            restarts.add(view);
        }

        @Implementation
        protected void updateSelection(View view, int start, int end, int from, int to) {
            selectionUpdates++;
            selectionCursor = start;
        }
    }

    static TerminalEmulator newTerminal() {
        return newEmulator(24, 5, 11, 22, 100);
    }

    static TerminalEmulator newEmulator(int cols, int rows, int transcript) {
        return newEmulator(cols, rows, 10, 20, transcript);
    }

    private static TerminalEmulator newEmulator(int cols, int rows, int cellWidth, int cellHeight, int transcript) {
        TerminalOutput output = new TerminalOutput() {
            @Override public void write(byte[] data, int offset, int count) {}
            @Override public void titleChanged(String oldTitle, String newTitle) {}
            @Override public void onCopyTextToClipboard(String text) {}
            @Override public void onPasteTextFromClipboard() {}
            @Override public void onBell() {}
            @Override public void onColorsChanged() {}
        };
        return new TerminalEmulator(output, cols, rows, cellWidth, cellHeight, transcript, noopSessionClient());
    }

    static TerminalSessionClient noopSessionClient() {
        return (TerminalSessionClient) Proxy.newProxyInstance(
            TerminalSessionClient.class.getClassLoader(), new Class<?>[]{TerminalSessionClient.class},
            (proxy, method, args) -> null);
    }

    static TerminalSession newRunningSession() {
        TerminalSessionClient client = noopSessionClient();
        TerminalSession session = new TerminalSession("", "", new String[0], new String[0], 100, client);
        ReflectionHelpers.setField(session, "mShellState", TerminalSession.ShellState.RUNNING);
        ReflectionHelpers.setField(session, "mEmulator", new TerminalEmulator(session, 24, 5, 11, 22, 100, client));
        return session;
    }

    static MountedView mountTerminalView(Activity activity, int width, int height, TerminalViewClient client) {
        TerminalView view = new TerminalView(activity, null);
        view.setTerminalViewClient(client);
        view.setTextSize(18);
        view.setFocusableInTouchMode(true);
        FrameLayout parent = new FrameLayout(activity);
        parent.addView(view, new FrameLayout.LayoutParams(width, height));
        activity.setContentView(parent);
        assertTrue(view.requestFocus());
        return new MountedView(parent, view);
    }

    static TerminalView createSelectionView(Activity activity, TerminalViewClient client) {
        TerminalView view = new TerminalView(activity, null);
        view.setTerminalViewClient(client);
        view.setTextSize(18);
        view.mEmulator = newEmulator(40, 12, 100);
        view.setFocusableInTouchMode(true);
        return view;
    }

    static TerminalSession attach(TerminalView view) {
        TerminalSession session = newRunningSession();
        view.attachSession(session);
        return session;
    }

    static TerminalSession attachSized(TerminalView view) {
        TerminalSession session = attach(view);
        view.layout(0, 0, 480, 180);
        return session;
    }

    static void startSelectionAt(TerminalView target, int col, int row) {
        float x = (col + 0.5f) * target.mRenderer.getFontWidth();
        float y = target.getPointY(row) + target.mRenderer.getFontLineSpacing() * 0.5f;
        long now = SystemClock.uptimeMillis();
        MotionEvent press = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0);
        try {
            target.startTextSelectionMode(press);
        } finally {
            press.recycle();
        }
    }

    static int[] selectors(TextSelectionCursorController controller) {
        int[] sel = new int[4];
        controller.getSelectors(sel);
        return sel;
    }

    static void dispatchTouch(View target, MotionEvent event) {
        try {
            target.onTouchEvent(event);
        } finally {
            event.recycle();
        }
    }

    static void append(TerminalEmulator terminal, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        terminal.append(bytes, bytes.length);
    }

    static String readInput(TerminalSession session) {
        return new String(readInputBytes(session), StandardCharsets.UTF_8);
    }

    static byte[] readInputBytes(TerminalSession session) {
        byte[] bytes = new byte[4096];
        int size = ReflectionHelpers.callInstanceMethod(
            ReflectionHelpers.getField(session, "mTerminalToProcessIOQueue"),
            "read", from(byte[].class, bytes), from(boolean.class, false));
        byte[] result = new byte[size];
        System.arraycopy(bytes, 0, result, 0, size);
        return result;
    }

    static MotionEvent singlePointerEvent(long downTime, long eventTime, int action, int pointerId, float x, float y) {
        MotionEvent.PointerProperties pointer = new MotionEvent.PointerProperties();
        pointer.id = pointerId;
        pointer.toolType = MotionEvent.TOOL_TYPE_FINGER;
        MotionEvent.PointerCoords coords = new MotionEvent.PointerCoords();
        coords.x = x;
        coords.y = y;
        return MotionEvent.obtain(downTime, eventTime, action, 1,
            new MotionEvent.PointerProperties[]{pointer}, new MotionEvent.PointerCoords[]{coords},
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
    }

    static MotionEvent twoPointerEvent(long downTime, long eventTime, int action,
                                       int id0, float x0, float y0,
                                       int id1, float x1, float y1) {
        MotionEvent.PointerProperties p0 = new MotionEvent.PointerProperties();
        p0.id = id0;
        p0.toolType = MotionEvent.TOOL_TYPE_FINGER;
        MotionEvent.PointerProperties p1 = new MotionEvent.PointerProperties();
        p1.id = id1;
        p1.toolType = MotionEvent.TOOL_TYPE_FINGER;
        MotionEvent.PointerCoords c0 = new MotionEvent.PointerCoords();
        c0.x = x0;
        c0.y = y0;
        MotionEvent.PointerCoords c1 = new MotionEvent.PointerCoords();
        c1.x = x1;
        c1.y = y1;
        return MotionEvent.obtain(downTime, eventTime, action, 2,
            new MotionEvent.PointerProperties[]{p0, p1}, new MotionEvent.PointerCoords[]{c0, c1},
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
    }

    static MotionEvent pointerEvent(long downTime, long eventTime, int action, float x, float y,
                                    int buttons, float vertical, float horizontal, int source, int toolType) {
        MotionEvent.PointerProperties pointer = new MotionEvent.PointerProperties();
        pointer.id = 0;
        pointer.toolType = toolType;
        MotionEvent.PointerCoords coords = new MotionEvent.PointerCoords();
        coords.x = x;
        coords.y = y;
        coords.setAxisValue(MotionEvent.AXIS_VSCROLL, vertical);
        coords.setAxisValue(MotionEvent.AXIS_HSCROLL, horizontal);
        return MotionEvent.obtain(downTime, eventTime, action, 1,
            new MotionEvent.PointerProperties[]{pointer}, new MotionEvent.PointerCoords[]{coords},
            0, buttons, 1f, 1f, 0, 0, source, 0);
    }
}
