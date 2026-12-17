package com.termux.app.terminal;

import android.content.Intent;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;

import com.termux.app.TermuxActivity;
import com.termux.shared.termux.settings.properties.TermuxPropertyConstants;
import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;

import org.junit.Rule;
import org.junit.Test;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.util.ReflectionHelpers;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

import static org.junit.Assert.*;

public class KeyboardShortcutTest extends KeyboardNavigationFixture {
    @Rule public final TestArtifacts artifacts = new TestArtifacts();

    private void tapFirstCell(TerminalView terminal) {
        long now = android.os.SystemClock.uptimeMillis();
        float x = terminal.mRenderer.getFontWidth() / 2;
        float y = terminal.getPointY(terminal.getTopRow() + 1) - 1;
        MotionEvent down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0);
        MotionEvent up = MotionEvent.obtain(now, now + 1, MotionEvent.ACTION_UP, x, y, 0);
        assertArrayEquals(new int[]{0, 0}, terminal.getColumnAndRow(up, false));
        terminal.dispatchTouchEvent(down);
        terminal.dispatchTouchEvent(up);
        down.recycle();
        up.recycle();
        idle();
    }

    @Test public void labeledLinksUseActivePaneCompletedFrameAndExistingClickPreference() throws Exception {
        TerminalSession first = session("one"), second = session("two");
        ActivityController<TermuxActivity> controller = start();
        TermuxActivity activity = controller.get();
        Object properties = ReflectionHelpers.getField(activity.getProperties(), "mSharedProperties");
        Map<String, Object> values = ReflectionHelpers.getField(properties, "mMap");
        String key = TermuxPropertyConstants.KEY_TERMINAL_ONCLICK_URL_OPEN;
        Object previous = values.put(key, true);
        try {
            activity.getTermuxTerminalSessionClient().setCurrentSession(first);
            TestActivities.size(activity.getWindow().getDecorView(), 900, 1000);
            byte[] output = "first".getBytes(StandardCharsets.UTF_8);
            first.getEmulator().append(output, output.length);
            artifacts.capture(activity.getWindow().getDecorView(), "osc8-before-plain-label");
            output = "\033[H\033]8;;https://first.example\033\\first\033]8;;\033\\".getBytes(StandardCharsets.UTF_8);
            first.getEmulator().append(output, output.length);
            artifacts.capture(activity.getWindow().getDecorView(), "osc8-after-linked-label");
            tapFirstCell(activity.getTerminalView());
            Intent intent = Shadows.shadowOf(activity).getNextStartedActivity();
            assertNotNull(intent);
            assertEquals(Intent.ACTION_VIEW, intent.getAction());
            assertEquals("https://first.example", intent.getDataString());

            activity.getTermuxTerminalSessionClient().setCurrentSession(second);
            idle();
            output = ("\r\n".repeat(second.getEmulator().getRows() + 1) +
                "\033[H\033]8;;https://second.example\033\\second\033]8;;\033\\\033[?2026h\033[H\033]8;;https://pending.example\033\\pending\033]8;;\033\\").getBytes(StandardCharsets.UTF_8);
            second.getEmulator().append(output, output.length);
            assertTrue(second.getEmulator().getScreen().getActiveTranscriptRows() > 0);
            activity.getTerminalView().setTopRow(-1);
            tapFirstCell(activity.getTerminalView());
            assertEquals("https://second.example", Shadows.shadowOf(activity).getNextStartedActivity().getDataString());

            values.put(key, false);
            tapFirstCell(activity.getTerminalView());
            assertNull(Shadows.shadowOf(activity).getNextStartedActivity());
            values.put(key, true);
            output = "\033[?2026l\033[2J\033[Hhttps://ordinary.example\033[?2026h\033[Hpending".getBytes(StandardCharsets.UTF_8);
            second.getEmulator().append(output, output.length);
            activity.getTerminalView().setTopRow(-1);
            tapFirstCell(activity.getTerminalView());
            assertEquals("https://ordinary.example", Shadows.shadowOf(activity).getNextStartedActivity().getDataString());
        } finally {
            if (previous == null) values.remove(key); else values.put(key, previous);
        }
    }

    private void settleDrawer(TermuxActivity activity) {
        androidx.drawerlayout.widget.DrawerLayout drawer = activity.getDrawer();
        int gravity = activity.getTerminalSessionDrawerGravity();
        // This fixture measures/layouts views directly. Advancing the looper alone does not
        // supply the computeScroll calls that real draw traversals give an animated drawer.
        // Drive its actual ViewDragHelper animation; never force the drawer into an open state.
        for (int frame = 0; frame < 120 && !drawer.isDrawerOpen(gravity); frame++) {
            drawer.computeScroll();
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16));
        }
    }

    @Test public void unmatchedCtrlAltReachesActivePaneAndRecognizedShortcutStillSwitches() {
        TerminalSession first = session("one"), second = session("two");
        ActivityController<TermuxActivity> controller = start();
        TermuxActivity activity = controller.get();
        View root = activity.findViewById(com.termux.R.id.activity_termux_root_view);
        TestActivities.size(root, 900, 650);
        activity.getTerminalPanes().openBeside(first);
        TestActivities.size(root, 900, 650);
        idle();
        assertSame(first, activity.getCurrentSession());
        int modifiers = KeyEvent.META_CTRL_ON | KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON;

        assertTrue(activity.dispatchKeyEvent(new KeyEvent(0, 0, KeyEvent.ACTION_DOWN,
            KeyEvent.KEYCODE_X, 0, modifiers)));
        assertEquals("\033\u0018", input(first));
        assertEquals("", input(second));

        assertTrue(activity.dispatchKeyEvent(new KeyEvent(0, 0, KeyEvent.ACTION_DOWN,
            KeyEvent.KEYCODE_N, 0, modifiers)));
        assertSame(second, activity.getCurrentSession());
        assertEquals("", input(first));
        assertEquals("", input(second));

        assertTrue(activity.dispatchKeyEvent(new KeyEvent(0, 0, KeyEvent.ACTION_DOWN,
            KeyEvent.KEYCODE_X, 0, modifiers)));
        assertEquals("", input(first));
        assertEquals("\033\u0018", input(second));
    }

    @Test public void negotiatedInputRetainsFoldShortcutAndPaneReleasePrecedence() {
        TerminalSession first = session("one"), second = session("two");
        for (TerminalSession terminal : new TerminalSession[]{first, second}) {
            byte[] negotiate = "\033[>7u".getBytes(StandardCharsets.UTF_8);
            terminal.getEmulator().append(negotiate, negotiate.length);
        }
        ActivityController<TermuxActivity> controller = start();
        TermuxActivity activity = controller.get();
        View root = activity.findViewById(com.termux.R.id.activity_termux_root_view);
        TestActivities.size(root, 900, 650);
        activity.getTerminalPanes().openBeside(first);
        TestActivities.size(root, 900, 650);
        idle();
        assertSame(first, activity.getCurrentSession());
        int modifiers = KeyEvent.META_CTRL_ON | KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON;

        assertTrue(activity.dispatchKeyEvent(new KeyEvent(100, 100, KeyEvent.ACTION_DOWN,
            KeyEvent.KEYCODE_X, 0, modifiers)));
        assertEquals("\033[120;7u", input(first));
        assertEquals("", input(second));
        assertTrue(activity.dispatchKeyEvent(new KeyEvent(200, 200, KeyEvent.ACTION_DOWN,
            KeyEvent.KEYCODE_N, 0, modifiers)));
        assertSame(second, activity.getCurrentSession());
        assertTrue(activity.dispatchKeyEvent(new KeyEvent(100, 300, KeyEvent.ACTION_UP,
            KeyEvent.KEYCODE_X, 0, modifiers)));
        assertEquals("A release from the old pane must not enter either terminal", "", input(first));
        assertEquals("", input(second));

        assertTrue(activity.dispatchKeyEvent(new KeyEvent(400, 400, KeyEvent.ACTION_DOWN,
            KeyEvent.KEYCODE_X, 0, modifiers)));
        assertEquals("\033[120;7u", input(second));
        assertEquals("", input(first));
        assertTrue(activity.dispatchKeyEvent(new KeyEvent(500, 500, KeyEvent.ACTION_DOWN,
            KeyEvent.KEYCODE_DPAD_RIGHT, 0, modifiers)));
        settleDrawer(activity);
        assertTrue("The real drawer animation must finish after the recognized shortcut",
            activity.getDrawer().isDrawerOpen(activity.getTerminalSessionDrawerGravity()));
        assertEquals("Recognized drawer shortcut must not produce Kitty bytes", "", input(second));
    }
}
