package com.termux.app.terminal;

import android.app.Activity;
import android.app.Application;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.LinearLayout;

import com.termux.shared.termux.terminal.TermuxTerminalViewClientBase;
import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;

import org.junit.After;
import org.junit.Before;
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

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application.class,
    shadows = {TestSessions.NoPty.class, TerminalImeComposingFixture.RecordingImm.class})
public abstract class TerminalImeComposingFixture {
    @Implements(InputMethodManager.class)
    public static class RecordingImm extends ShadowInputMethodManager {
        static final List<View> restarts = new ArrayList<>();
        static final List<View> selections = new ArrayList<>();
        static final List<Integer> extractedTokens = new ArrayList<>();
        static int selectionStart, selectionEnd, composingStart, composingEnd;
        static ExtractedText extracted;
        @Implementation protected void restartInput(View view) { restarts.add(view); }

        /**
         * Deterministic test-only bridge for the hidden IMM key-dispatch method. Preserve the
         * BaseInputConnection -> IMM call and deferred timing; the real target handles each key.
         * This does not emulate served-view fallback or ViewRootImpl routing, and fabricates no PTY bytes.
         */
        @Implementation protected void dispatchKeyEventFromInputMethod(View target, KeyEvent event) {
            new Handler(Looper.getMainLooper()).post(() -> target.dispatchKeyEvent(event));
        }

        @Implementation protected void updateSelection(View view, int start, int end, int candidateStart, int candidateEnd) {
            selections.add(view);
            selectionStart = start;
            selectionEnd = end;
            composingStart = candidateStart;
            composingEnd = candidateEnd;
        }
        @Implementation protected void updateExtractedText(View view, int token, ExtractedText text) {
            extractedTokens.add(token);
            extracted = text;
        }
        static void clear() {
            restarts.clear();
            selections.clear();
            extractedTokens.clear();
            extracted = null;
            selectionStart = selectionEnd = composingStart = composingEnd = Integer.MIN_VALUE;
        }
    }

    ActivityController<Activity> controller;
    Activity activity;
    TerminalView terminal, other;
    TerminalSession session, otherSession;
    EditText editor;
    boolean enabled, enforce = true;

    @Before public void setUp() {
        RecordingImm.clear();
        controller = Robolectric.buildActivity(Activity.class).setup();
        activity = controller.get();
        Settings.Secure.putString(activity.getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD,
            "com.samsung.android.honeyboard/.service.HoneyBoardService");
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        editor = new EditText(activity);
        terminal = terminal();
        other = terminal();
        session = TestSessions.create(null);
        otherSession = TestSessions.create(null);
        layout.addView(terminal, new LinearLayout.LayoutParams(900, 300));
        layout.addView(other, new LinearLayout.LayoutParams(900, 300));
        layout.addView(editor, new LinearLayout.LayoutParams(900, 100));
        activity.setContentView(layout);
        terminal.attachSession(session);
        other.attachSession(otherSession);
        layout.measure(View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(700, View.MeasureSpec.EXACTLY));
        layout.layout(0, 0, 900, 700);
        assertTrue(terminal.requestFocus());
        idle();
        RecordingImm.clear();
    }

    private TerminalView terminal() {
        TerminalView view = new TerminalView(activity, null);
        view.setFocusableInTouchMode(true);
        view.setTextSize(16);
        view.setTerminalViewClient(new TermuxTerminalViewClientBase() {
            @Override public boolean shouldEnforceCharBasedInput() { return enforce; }
            @Override public boolean shouldEnableImeComposing() { return enabled; }
            @Override public boolean isTerminalViewSelected() { return !editor.hasFocus(); }
        });
        return view;
    }

    void setDefaultIme(String id) {
        Settings.Secure.putString(activity.getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD, id);
    }

    String received(TerminalSession target) {
        return TestSessions.input(target);
    }

    void output(String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        session.getEmulator().append(bytes, bytes.length);
    }

    void idle() { Shadows.shadowOf(Looper.getMainLooper()).idle(); }
    Object imeConnection() { return ReflectionHelpers.getField(terminal, "mIme"); }

    String preview() { return ReflectionHelpers.getField(imeConnection(), "previewText"); }

    void assertSingleRestart() {
        assertSingleRestart(terminal);
    }

    void assertSingleRestart(TerminalView expected) {
        assertEquals(1, RecordingImm.restarts.size());
        assertSame(expected, RecordingImm.restarts.get(0));
    }

    void assertTerminalBackspace(InputConnection input, boolean codePoints) {
        assertTrue(codePoints ? input.deleteSurroundingTextInCodePoints(1, 0) : input.deleteSurroundingText(1, 0));
        assertEquals("IMM key dispatch must remain asynchronous", "", received(session));
        idle();
        assertEquals("\u007f", received(session));
        assertEquals("", received(otherSession));
    }

    @After public void tearDown() {
        try {
            if (controller != null) controller.close();
        } finally {
            RecordingImm.clear();
        }
    }
}
