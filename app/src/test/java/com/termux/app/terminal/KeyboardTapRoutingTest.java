package com.termux.app.terminal;

import android.content.Intent;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.WindowInsets;

import com.termux.app.TermuxActivity;
import com.termux.shared.termux.settings.properties.TermuxPropertyConstants;
import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;

import org.junit.Test;
import org.robolectric.Shadows;

import java.nio.charset.StandardCharsets;

import static org.junit.Assert.*;

public class KeyboardTapRoutingTest extends KeyboardNavigationFixture {
    private void tap(TerminalView terminal, int row, int source) {
        tap(terminal, row, source, 2.5f * terminal.mRenderer.getFontWidth());
    }

    private void tap(TerminalView terminal, int row, int source, float x) {
        long now = SystemClock.uptimeMillis();
        float y = terminal.getPointY(row + 1) - 1;
        for (int action : new int[]{MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP}) {
            MotionEvent event = MotionEvent.obtain(now, now + action, action, x, y, 0);
            event.setSource(source);
            terminal.dispatchTouchEvent(event);
            event.recycle();
        }
    }

    @Test public void piEditorTapsRouteKeyboardWithoutConsumingMouseReports() {
        TerminalSession session = session("Pi");
        TermuxActivity activity = start().get();
        idle();
        TerminalView terminal = activity.getTerminalView();
        activity.getWindow().getInsetsController().hide(WindowInsets.Type.ime());
        publishIme(activity, false);
        String border = "─".repeat(session.getEmulator().getColumns());
        byte[] frame = ("\033[?1049h\033[?1000h\033[?1006h\033[?25l\033[2;1HTranscript\033[3;1H  Reply"
            + "\033[4;1H" + border + "\033[5;1H> \033[7m \033[0m"
            + "\033[6;1H" + border + "\033[7;1HAutocomplete\033[5;3H").getBytes(StandardCharsets.UTF_8);
        session.getEmulator().append(frame, frame.length);

        activity.getTermuxTerminalViewClient().setSoftKeyboardState(false, false);
        tap(terminal, 1, InputDevice.SOURCE_TOUCHSCREEN);
        idle();
        assertFalse(imeRequested(activity));
        assertEquals("\033[<0;3;2M\033[<0;3;2m", input(session));
        tap(terminal, 4, InputDevice.SOURCE_TOUCHSCREEN);
        assertTrue(imeRequested(activity));
        assertEquals("\033[<0;3;5M\033[<0;3;5m", input(session));
        publishIme(activity, true);
        tap(terminal, 2, InputDevice.SOURCE_TOUCHSCREEN);
        assertTrue(imeRequested(activity));
        assertEquals("\033[<0;3;3M\033[<0;3;3m", input(session));
        tap(terminal, 6, InputDevice.SOURCE_TOUCHSCREEN);
        assertTrue(imeRequested(activity));
        assertEquals("\033[<0;3;7M\033[<0;3;7m", input(session));
        tap(terminal, 1, InputDevice.SOURCE_TOUCHSCREEN);
        assertFalse(imeRequested(activity));
        assertEquals("\033[<0;3;2M\033[<0;3;2m", input(session));
        publishIme(activity, false);
        tap(terminal, 4, InputDevice.SOURCE_MOUSE);
        assertFalse(imeRequested(activity));
        assertEquals("\033[<0;3;5M\033[<0;3;5m", input(session));
        tap(terminal, 2, InputDevice.SOURCE_TOUCHSCREEN);
        assertTrue(imeRequested(activity));
        activity.getWindow().getInsetsController().hide(WindowInsets.Type.ime());
        assertFalse(imeRequested(activity));
        tap(terminal, 4, InputDevice.SOURCE_TOUCHSCREEN,
            (session.getEmulator().getColumns() + 0.01f) * terminal.mRenderer.getFontWidth());
        assertTrue(imeRequested(activity));
    }

    @Test public void trackedLinksFocusKeyboardWithoutOpeningUrlsEvenWhenUrlOpeningIsEnabled() {
        TerminalSession session = session("Pi");
        TermuxActivity activity = start().get();
        idle();
        KeyboardLifecycleTest.withProperty(activity, TermuxPropertyConstants.KEY_TERMINAL_ONCLICK_URL_OPEN, true, () -> {
            byte[] frame = ("\033[?1000h\033[?1006h\033[Hhttps://ordinary.example"
                + "\033[2;1H\033]8;;https://linked.example\033\\label\033]8;;\033\\").getBytes(StandardCharsets.UTF_8);
            session.getEmulator().append(frame, frame.length);
            activity.getWindow().getInsetsController().hide(WindowInsets.Type.ime());
            publishIme(activity, false);
            assertFalse(imeRequested(activity));
            tap(activity.getTerminalView(), 0, InputDevice.SOURCE_TOUCHSCREEN);
            tap(activity.getTerminalView(), 1, InputDevice.SOURCE_TOUCHSCREEN);
            assertTrue(imeRequested(activity));
            assertEquals("\033[<0;3;1M\033[<0;3;1m\033[<0;3;2M\033[<0;3;2m", input(session));
            assertNull(Shadows.shadowOf(activity).getNextStartedActivity());
        });
    }

    @Test public void plainShellTapStillOpensKeyboardWithoutMouseReports() {
        TerminalSession session = session("shell");
        TermuxActivity activity = start().get();
        idle();
        activity.getWindow().getInsetsController().hide(WindowInsets.Type.ime());
        publishIme(activity, false);
        assertFalse(imeRequested(activity));
        tap(activity.getTerminalView(), 1, InputDevice.SOURCE_MOUSE);
        assertFalse(imeRequested(activity));
        tap(activity.getTerminalView(), 1, InputDevice.SOURCE_TOUCHSCREEN);
        assertTrue(imeRequested(activity));
        assertEquals("", input(session));
    }

    @Test public void untrackedPhysicalMouseClickStillOpensLinksWithoutShowingKeyboard() {
        TerminalSession session = session("shell");
        TermuxActivity activity = start().get();
        idle();
        KeyboardLifecycleTest.withProperty(activity, TermuxPropertyConstants.KEY_TERMINAL_ONCLICK_URL_OPEN, true, () -> {
            byte[] frame = ("\033[Hhttps://ordinary.example"
                + "\033[2;1H\033]8;;https://linked.example\033\\label\033]8;;\033\\").getBytes(StandardCharsets.UTF_8);
            session.getEmulator().append(frame, frame.length);
            activity.getWindow().getInsetsController().hide(WindowInsets.Type.ime());
            publishIme(activity, false);
            assertFalse(imeRequested(activity));
            tap(activity.getTerminalView(), 0, InputDevice.SOURCE_MOUSE);
            Intent first = Shadows.shadowOf(activity).getNextStartedActivity();
            assertNotNull(first);
            assertEquals("https://ordinary.example", first.getDataString());
            assertFalse(imeRequested(activity));
            tap(activity.getTerminalView(), 1, InputDevice.SOURCE_MOUSE);
            Intent second = Shadows.shadowOf(activity).getNextStartedActivity();
            assertNotNull(second);
            assertEquals("https://linked.example", second.getDataString());
            assertFalse(imeRequested(activity));
        });
    }
}
