package com.termux.app.terminal;

import android.app.Activity;
import android.app.Application;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;

import com.termux.shared.termux.terminal.TermuxTerminalViewClientBase;
import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application.class, shadows = TestSessions.NoPty.class)
public class TerminalImePasteTest {
    private ActivityController<Activity> controller;
    private TerminalSession session;
    private TerminalView terminal;
    private InputConnection input;

    @Before
    public void setUp() {
        controller = Robolectric.buildActivity(Activity.class).setup();
        Activity activity = controller.get();
        session = TestSessions.create(null);
        terminal = new TerminalView(activity, null);
        terminal.setTerminalViewClient(new TermuxTerminalViewClientBase() {
            @Override public boolean shouldEnforceCharBasedInput() { return true; }
        });
        terminal.setTextSize(16);
        activity.setContentView(terminal);
        terminal.attachSession(session);
        terminal.measure(View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY));
        terminal.layout(0, 0, 900, 1000);
        input = terminal.onCreateInputConnection(new EditorInfo());
    }

    @After public void tearDown() {
        if (controller != null) controller.close();
    }

    private void output(String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        session.getEmulator().append(bytes, bytes.length);
    }

    private String received() {
        return TestSessions.input(session);
    }

    @Test
    public void multilineImeCommitUsesNativePasteWhenEnabledAndRetainsLegacyInputOtherwise() {
        output("\033[?2004h");
        assertTrue(session.getEmulator().isBracketedPasteModeEnabled());
        input.commitText("First line\nSecond line\n", 1);
        assertEquals("\033[200~First line\rSecond line\r\033[201~", received());
        input.commitText("First line\r\nSecond line", 1);
        assertEquals("\033[200~First line\rSecond line\033[201~", received());

        output("\033[?2004l");
        input.commitText("First line\nSecond line", 1);
        assertEquals("First line\rSecond line", received());
    }

    @Test
    public void fullySanitizedPasteDoesNotCrashRunningSessionOrBlockLaterInput() {
        session.getEmulator().paste("\033");
        assertEquals("", received());
        session.getEmulator().paste("after");
        assertEquals("after", received());

        output("\033[?2004h");
        session.getEmulator().paste("\033");
        assertEquals("\033[200~\033[201~", received());
        input.commitText("ok", 1);
        assertEquals("ok", received());
    }

    @Test
    public void negotiatedImeCommitsPreserveLiteralControlsCompositionAndPaste() {
        for (int flags : new int[]{1, 7}) {
            for (boolean bracketed : new boolean[]{false, true}) {
                output("\033[>" + flags + "u\033[?u");
                assertEquals("\033[?" + flags + "u", received());
                output(bracketed ? "\033[?2004h" : "\033[?2004l");

                input.commitText("\n", 1);
                assertEquals("IME Enter is CR, not synthetic Kitty Ctrl+M", "\r", received());
                input.commitText("\r", 1);
                assertEquals("\r", received());
                input.commitText("\t", 1);
                assertEquals("\t", received());
                String controls = "\u0001\u0003\b\u001c\u001d\u001e\u001f";
                input.commitText(controls, 1);
                assertEquals(controls, received());

                input.setComposingText("한글\t\n", 1);
                assertEquals("", received());
                input.finishComposingText();
                assertEquals("한글\t\r", received());
                input.finishComposingText();
                assertEquals("Composition must not be replayed", "", received());

                input.commitText("first\nsecond\n", 1);
                assertEquals(bracketed ? "\033[200~first\rsecond\r\033[201~" : "first\rsecond\r", received());
                input.commitText("after", 1);
                assertEquals("after", received());
                output("\033[<u");
            }
        }
    }

    @Test
    public void explicitPhysicalAndExtraKeyModifiersRemainNegotiatedUnlikeImeControlBytes() {
        for (int flags : new int[]{1, 7}) {
            output("\033[>" + flags + "u");
            terminal.onKeyDown(KeyEvent.KEYCODE_ENTER,
                new KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0, KeyEvent.META_SHIFT_ON));
            assertEquals("\033[13;2u", received());
            terminal.onKeyDown(KeyEvent.KEYCODE_ENTER,
                new KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0, KeyEvent.META_CTRL_ON));
            assertEquals("\033[13;5u", received());
            terminal.inputCodePoint(TerminalView.KEY_EVENT_SOURCE_SOFT_KEYBOARD, 'i', true, false);
            assertEquals("Explicit soft-key Ctrl identity must not be blanket-disabled", "\033[105;5u", received());
            new com.termux.shared.termux.terminal.io.TerminalExtraKeys(terminal) {
                void tap() {
                    onTerminalExtraKeyButtonClick(null, "ENTER", false, false, true, false);
                }
            }.tap();
            assertEquals("\033[13;2u", received());
            input.commitText("\n", 1);
            assertEquals("\r", received());
            output("\033[<u");
        }
    }

    @Test
    public void typingCompositionAndSingleReturnKeepTheirExistingInput() {
        output("\033[?2004h");
        input.commitText("hello", 1);
        assertEquals("hello", received());
        input.setComposingText("world", 1);
        input.finishComposingText();
        assertEquals("world", received());
        input.commitText("\n", 1);
        assertEquals("\r", received());
        terminal.onKeyDown(KeyEvent.KEYCODE_ENTER, new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER));
        assertEquals("\r", received());
        terminal.onKeyDown(KeyEvent.KEYCODE_J,
            new KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_J, 0, KeyEvent.META_CTRL_ON));
        assertEquals("\n", received());
    }
}
