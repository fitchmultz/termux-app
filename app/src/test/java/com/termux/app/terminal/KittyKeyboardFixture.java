package com.termux.app.terminal;

import android.app.Application;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;

import com.termux.shared.termux.terminal.TermuxTerminalSessionClientBase;
import com.termux.shared.termux.terminal.TermuxTerminalViewClientBase;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;

import org.junit.After;
import org.junit.Before;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.util.ReflectionHelpers;

import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** Shared TerminalView + session input queue harness for Kitty keyboard tests, without a PTY. */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application.class)
public abstract class KittyKeyboardFixture {
    TerminalView mView;
    TerminalSession mSession;
    private Object mQueue;

    @Before
    public void setUpKittySession() {
        mSession = new TerminalSession("/bin/sh", "/", new String[0], new String[0], 100,
            new TermuxTerminalSessionClientBase());
        TerminalEmulator emulator = new TerminalEmulator(mSession, 20, 4, 8, 16, 100, null);
        ReflectionHelpers.setField(mSession, "mEmulator", emulator);
        TestSessions.markShell(mSession, 1);
        mQueue = ReflectionHelpers.getField(mSession, "mTerminalToProcessIOQueue");
        mView = new TerminalView(RuntimeEnvironment.getApplication(), null);
        mView.setTerminalViewClient(new TermuxTerminalViewClientBase());
        ReflectionHelpers.setField(mView, "mTermSession", mSession);
        mView.mEmulator = emulator;
    }

    @After
    public void tearDownKittySession() {
        ReflectionHelpers.callInstanceMethod(mQueue, "close");
    }

    void enter(String sequence) {
        byte[] bytes = sequence.getBytes(StandardCharsets.UTF_8);
        mView.mEmulator.append(bytes, bytes.length);
    }

    String drainInput() {
        return TestSessions.input(mSession);
    }

    void keyEvent(int action, int keyCode, int repeat, int metaState, int deviceId, String expected) {
        KeyEvent event = new KeyEvent(0, 0, action, keyCode, repeat, metaState, deviceId, 0);
        assertTrue(action == KeyEvent.ACTION_UP ? mView.onKeyUp(keyCode, event) : mView.onKeyDown(keyCode, event));
        assertEquals(expected, drainInput());
    }

    void press(int keyCode, int metaState, String expected) {
        keyEvent(KeyEvent.ACTION_DOWN, keyCode, 0, metaState, KeyCharacterMap.VIRTUAL_KEYBOARD, expected);
    }

    void repeat(int keyCode, int metaState, String expected) {
        keyEvent(KeyEvent.ACTION_DOWN, keyCode, 1, metaState, KeyCharacterMap.VIRTUAL_KEYBOARD, expected);
    }

    void release(int keyCode, int metaState, String expected) {
        keyEvent(KeyEvent.ACTION_UP, keyCode, 0, metaState, KeyCharacterMap.VIRTUAL_KEYBOARD, expected);
    }
}
