package com.termux.app.terminal;

import android.view.KeyCharacterMap;
import android.view.KeyEvent;

import com.termux.shared.termux.terminal.TermuxTerminalViewClientBase;
import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;

import org.junit.Test;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** Exercise Android key events through TerminalView into the real session input queue, without a PTY. */
public class KittyKeyboardInputTest extends KittyKeyboardFixture {

    @Test
    public void disambiguatedShortcutsSpecialKeysSpaceAndRestoredLegacyMode() {
        enter("\033[>1u");
        int[][] disambiguated = {
            {KeyEvent.KEYCODE_0, KeyEvent.META_CTRL_ON},
            {KeyEvent.KEYCODE_I, KeyEvent.META_CTRL_ON},
            {KeyEvent.KEYCODE_A, KeyEvent.META_CTRL_ON | KeyEvent.META_SHIFT_ON},
            {KeyEvent.KEYCODE_EQUALS, KeyEvent.META_CTRL_ON | KeyEvent.META_SHIFT_ON},
            {KeyEvent.KEYCODE_ENTER, KeyEvent.META_SHIFT_ON},
            {KeyEvent.KEYCODE_ENTER, KeyEvent.META_CTRL_ON},
            {KeyEvent.KEYCODE_TAB, KeyEvent.META_CTRL_ON},
            {KeyEvent.KEYCODE_TAB, 0},
            {KeyEvent.KEYCODE_ENTER, 0},
            {KeyEvent.KEYCODE_ESCAPE, 0},
            {KeyEvent.KEYCODE_SPACE, 0},
            {KeyEvent.KEYCODE_SPACE, KeyEvent.META_CTRL_ON},
            {KeyEvent.KEYCODE_SPACE, KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON},
            {KeyEvent.KEYCODE_A, KeyEvent.META_SHIFT_ON}
        };
        String[] expected = {
            "\033[48;5u",
            "\033[105;5u",
            "\033[97;6u",
            "\033[61;6u",
            "\033[13;2u",
            "\033[13;5u",
            "\033[9;5u",
            "\t",
            "\r",
            "\033[27u",
            " ",
            "\033[32;5u",
            "\033[32;3u",
            "A"
        };
        for (int i = 0; i < disambiguated.length; i++) {
            press(disambiguated[i][0], disambiguated[i][1], expected[i]);
        }

        enter("\033[<u");
        press(KeyEvent.KEYCODE_I, KeyEvent.META_CTRL_ON, "\t");
        press(KeyEvent.KEYCODE_ENTER, KeyEvent.META_SHIFT_ON, "\r");
        press(KeyEvent.KEYCODE_0, KeyEvent.META_CTRL_ON, "0");
        press(KeyEvent.KEYCODE_SPACE, KeyEvent.META_CTRL_ON, "\0");
    }

    @Test
    public void softInputAndApplicationShortcuts() {
        enter("\033[>1u");
        mView.inputCodePoint(TerminalView.KEY_EVENT_SOURCE_SOFT_KEYBOARD, '0', true, false);
        assertEquals("\033[48;5u", drainInput());
        mView.inputCodePoint(TerminalView.KEY_EVENT_SOURCE_SOFT_KEYBOARD, 0x4E2D, false, false);
        assertEquals("中", drainInput());
        mView.setTerminalViewClient(new TermuxTerminalViewClientBase() {
            @Override
            public boolean onKeyDown(int keyCode, KeyEvent event, TerminalSession session) {
                return true;
            }
        });
        press(KeyEvent.KEYCODE_0, KeyEvent.META_CTRL_ON, "");
    }

    @Test
    public void pageKeysPreserveScrollbackForShiftAndForwardOthers() {
        enter("1\r\n2\r\n3\r\n4\r\n5\r\n6\r\n7\r\n8\r\n9\r\n10\r\n");
        for (boolean kitty : new boolean[]{false, true}) {
            if (kitty) enter("\033[>1u");
            press(KeyEvent.KEYCODE_PAGE_UP, KeyEvent.META_SHIFT_ON, "");
            assertEquals(-mView.mEmulator.mRows, (int) ReflectionHelpers.getField(mView, "mTopRow"));
            press(KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.META_SHIFT_ON, "");
            assertEquals(0, (int) ReflectionHelpers.getField(mView, "mTopRow"));
            if (kitty) {
                press(KeyEvent.KEYCODE_PAGE_UP, KeyEvent.META_CTRL_ON, "\033[5;5~");
                press(KeyEvent.KEYCODE_PAGE_DOWN, 0, "\033[6~");
                enter("\033[<u");
            }
        }
    }

    @Test
    public void negotiatedRepeatsAndReleasesReachSession() {
        enter("\033[>3u");
        press(KeyEvent.KEYCODE_DPAD_UP, 0, "\033[A");
        repeat(KeyEvent.KEYCODE_DPAD_UP, 0, "\033[1;1:2A");
        release(KeyEvent.KEYCODE_DPAD_UP, 0, "\033[1;1:3A");
        press(KeyEvent.KEYCODE_I, KeyEvent.META_CTRL_ON, "\033[105;5u");
        repeat(KeyEvent.KEYCODE_I, KeyEvent.META_CTRL_ON, "\033[105;5:2u");
        release(KeyEvent.KEYCODE_I, KeyEvent.META_CTRL_ON, "\033[105;5:3u");
        press(KeyEvent.KEYCODE_F3, KeyEvent.META_SHIFT_ON, "\033[13;2~");
        release(KeyEvent.KEYCODE_F3, KeyEvent.META_SHIFT_ON, "\033[13;2:3~");
        press(KeyEvent.KEYCODE_ESCAPE, 0, "\033[27u");
        release(KeyEvent.KEYCODE_ESCAPE, 0, "\033[27;1:3u");
    }

    @Test
    public void eventReportingCanBeEnabledWithoutDisambiguation() {
        enter("\033[>2u");
        press(KeyEvent.KEYCODE_I, KeyEvent.META_CTRL_ON, "\t");
        repeat(KeyEvent.KEYCODE_I, KeyEvent.META_CTRL_ON, "\033[105;5:2u");
        release(KeyEvent.KEYCODE_I, KeyEvent.META_CTRL_ON, "\033[105;5:3u");
        press(KeyEvent.KEYCODE_DPAD_UP, 0, "\033[A");
        release(KeyEvent.KEYCODE_DPAD_UP, 0, "\033[1;1:3A");
        press(KeyEvent.KEYCODE_ENTER, KeyEvent.META_CTRL_ON, "\r");
        release(KeyEvent.KEYCODE_ENTER, KeyEvent.META_CTRL_ON, "");
        press(KeyEvent.KEYCODE_ESCAPE, 0, "\033");
        repeat(KeyEvent.KEYCODE_ESCAPE, 0, "\033[27;1:2u");
        release(KeyEvent.KEYCODE_ESCAPE, 0, "\033[27;1:3u");
    }

    @Test
    public void functionalKeysPreserveAndroidIdentityAcrossModesAndReleaseOrder() {
        enter("\033[=2u\033[?1h");
        press(KeyEvent.KEYCODE_DPAD_LEFT, 0, "\033OD");
        press(KeyEvent.KEYCODE_F3, 0, "\033OR");
        repeat(KeyEvent.KEYCODE_F3, 0, "\033[13;1:2~");
        release(KeyEvent.KEYCODE_DPAD_LEFT, 0, "\033[1;1:3D");
        release(KeyEvent.KEYCODE_F3, 0, "\033[13;1:3~");

        enter("\033[=7u");
        assertTrue(mView.mEmulator.isCursorKeysApplicationMode());
        press(KeyEvent.KEYCODE_DPAD_LEFT, 0, "\033[D");
        release(KeyEvent.KEYCODE_DPAD_LEFT, 0, "\033[1;1:3D");
        int modifiers = KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON
            | KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_RIGHT_ON;
        press(KeyEvent.KEYCODE_F3, modifiers, "\033[13;4~");
        repeat(KeyEvent.KEYCODE_F3, modifiers, "\033[13;4:2~");
        release(KeyEvent.KEYCODE_F3, KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_RIGHT_ON, "\033[13;2:3~");
    }

    @Test
    public void textAndRecoveryKeysKeepPressAndRepeatPaths() {
        enter("\033[>3u");
        press(KeyEvent.KEYCODE_A, 0, "a");
        repeat(KeyEvent.KEYCODE_A, 0, "a");
        release(KeyEvent.KEYCODE_A, 0, "");
        press(KeyEvent.KEYCODE_A, KeyEvent.META_SHIFT_ON, "A");
        release(KeyEvent.KEYCODE_A, KeyEvent.META_SHIFT_ON, "");
        int[] keys = {KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_TAB, KeyEvent.KEYCODE_DEL};
        String[] bytes = {"\r", "\t", "\u007f"};
        for (int i = 0; i < keys.length; i++) {
            press(keys[i], 0, bytes[i]);
            repeat(keys[i], 0, bytes[i]);
            release(keys[i], 0, "");
        }
        press(KeyEvent.KEYCODE_ENTER, KeyEvent.META_CTRL_ON, "\033[13;5u");
        repeat(KeyEvent.KEYCODE_ENTER, KeyEvent.META_CTRL_ON, "\033[13;5:2u");
        release(KeyEvent.KEYCODE_ENTER, KeyEvent.META_CTRL_ON, "");
    }

    @Test
    public void releasesUseCurrentModifiersAndRememberLayoutIdentity() {
        enter("\033[>3u");
        press(KeyEvent.KEYCODE_EQUALS, KeyEvent.META_CTRL_ON | KeyEvent.META_SHIFT_ON, "\033[61;6u");
        release(KeyEvent.KEYCODE_EQUALS, 0, "\033[61;1:3u");
        press(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.META_CTRL_ON, "\033[1;5A");
        release(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.META_SHIFT_ON, "\033[1;2:3A");
    }

    @Test
    public void orphanedCanceledAndModeChangedReleasesAreSuppressed() {
        enter("\033[>3u");
        release(KeyEvent.KEYCODE_DPAD_UP, 0, "");
        press(KeyEvent.KEYCODE_DPAD_UP, 0, "\033[A");
        enter("\033[>0u\033[<u");
        release(KeyEvent.KEYCODE_DPAD_UP, 0, "");
        press(KeyEvent.KEYCODE_DPAD_UP, 0, "\033[A");
        enter("\033c\033[>3u");
        release(KeyEvent.KEYCODE_DPAD_UP, 0, "");
        press(KeyEvent.KEYCODE_DPAD_UP, 0, "\033[A");
        KeyEvent canceled = new KeyEvent(0, 0, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_UP, 0, 0,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, KeyEvent.FLAG_CANCELED);
        assertTrue(mView.onKeyUp(KeyEvent.KEYCODE_DPAD_UP, canceled));
        assertEquals("", drainInput());
        release(KeyEvent.KEYCODE_DPAD_UP, 0, "");
    }

    @Test
    public void releasesDoNotCrossScreensDevicesOrFocusLoss() {
        enter("\033[>3u");
        press(KeyEvent.KEYCODE_DPAD_UP, 0, "\033[A");
        enter("\033[?1049h\033[>3u");
        release(KeyEvent.KEYCODE_DPAD_UP, 0, "");
        enter("\033[?1049l");
        press(KeyEvent.KEYCODE_DPAD_UP, 0, "\033[A");
        keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_UP, 0, 0, 42, "");
        release(KeyEvent.KEYCODE_DPAD_UP, 0, "\033[1;1:3A");

        press(KeyEvent.KEYCODE_DPAD_UP, 0, "\033[A");
        enter("\033[?1049h\033[?1049l");
        release(KeyEvent.KEYCODE_DPAD_UP, 0, "");
        press(KeyEvent.KEYCODE_DPAD_UP, 0, "\033[A");
        ReflectionHelpers.callInstanceMethod(mView, "onFocusChanged",
            ClassParameter.from(boolean.class, false),
            ClassParameter.from(int.class, 0),
            ClassParameter.from(android.graphics.Rect.class, null));
        release(KeyEvent.KEYCODE_DPAD_UP, 0, "");
    }

    @Test
    public void shortcutsScrollAndSoftInputDoNotSynthesizeReleases() {
        enter("\033[>3u");
        press(KeyEvent.KEYCODE_PAGE_UP, KeyEvent.META_SHIFT_ON, "");
        release(KeyEvent.KEYCODE_PAGE_UP, 0, "");
        mView.inputCodePoint(TerminalView.KEY_EVENT_SOURCE_SOFT_KEYBOARD, 'i', true, false);
        assertEquals("\033[105;5u", drainInput());
        release(KeyEvent.KEYCODE_I, KeyEvent.META_CTRL_ON, "");
        mView.setTerminalViewClient(new TermuxTerminalViewClientBase() {
            @Override
            public boolean onCodePoint(int codePoint, boolean ctrlDown, TerminalSession session) {
                return true;
            }
        });
        press(KeyEvent.KEYCODE_I, KeyEvent.META_CTRL_ON, "");
        release(KeyEvent.KEYCODE_I, KeyEvent.META_CTRL_ON, "");
        mView.setTerminalViewClient(new TermuxTerminalViewClientBase() {
            @Override
            public boolean onKeyDown(int keyCode, KeyEvent event, TerminalSession session) {
                return true;
            }
        });
        press(KeyEvent.KEYCODE_DPAD_UP, 0, "");
        release(KeyEvent.KEYCODE_DPAD_UP, 0, "");
    }

    @Test
    public void disabledEventReportingKeepsRepeatAsPress() {
        for (int flags : new int[]{0, 1}) {
            enter("\033[=" + flags + "u");
            press(KeyEvent.KEYCODE_DPAD_UP, 0, "\033[A");
            repeat(KeyEvent.KEYCODE_DPAD_UP, 0, "\033[A");
            release(KeyEvent.KEYCODE_DPAD_UP, 0, "");
        }
    }

    @Test
    public void extraKeyBridgeSendsOnePressWithoutPendingRelease() {
        enter("\033[>3u");
        new com.termux.shared.termux.terminal.io.TerminalExtraKeys(mView) {
            void tap() {
                onTerminalExtraKeyButtonClick(null, "UP", true, false, false, false);
            }
        }.tap();
        assertEquals("\033[1;5A", drainInput());
        keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_UP, 0, KeyEvent.META_CTRL_ON, 0, "");
    }

    @Test
    public void virtualFnPressEncodingUsesActualNegotiatedFlags() {
        TermuxTerminalViewClient client = new TermuxTerminalViewClient(null, null);
        client.mVirtualFnKeyDown = true;
        for (int flags : new int[]{0, 1, 2, 3}) {
            enter("\033[=" + flags + "u");
            assertTrue(client.onCodePoint('b', false, mSession));
            assertEquals((flags & 1) != 0 ? "\033[98;3u" : "\033b", drainInput());
            assertTrue(client.onCodePoint('e', false, mSession));
            assertEquals((flags & 1) != 0 ? "\033[27u" : "\033", drainInput());
            // The separately deferred virtual Fn Ctrl-loss behavior remains unchanged.
            assertTrue(client.onCodePoint('w', true, mSession));
            assertEquals("\033[A", drainInput());
        }
    }

    @Test
    public void keypadRepeatsPreserveInitialReleaseIdentity() {
        enter("\033[>3u");
        press(KeyEvent.KEYCODE_NUMPAD_0, KeyEvent.META_NUM_LOCK_ON, "\033[57399;129u");
        repeat(KeyEvent.KEYCODE_NUMPAD_0, 0, "\033[57425;1:2u");
        release(KeyEvent.KEYCODE_NUMPAD_0, 0, "\033[57399;1:3u");
        press(KeyEvent.KEYCODE_NUMPAD_0, 0, "\033[57425u");
        repeat(KeyEvent.KEYCODE_NUMPAD_0, KeyEvent.META_NUM_LOCK_ON, "\033[57399;129:2u");
        release(KeyEvent.KEYCODE_NUMPAD_0, KeyEvent.META_NUM_LOCK_ON, "\033[57425;129:3u");
        enter("\033[=2u");
        press(KeyEvent.KEYCODE_NUMPAD_0, 0, "\033[2~");
        repeat(KeyEvent.KEYCODE_NUMPAD_0, KeyEvent.META_NUM_LOCK_ON, "0");
        release(KeyEvent.KEYCODE_NUMPAD_0, KeyEvent.META_NUM_LOCK_ON, "\033[2;129:3~");
    }

    @Test
    public void repeatsDoNotCreateOrRevivePendingReleases() {
        enter("\033[>3u");
        repeat(KeyEvent.KEYCODE_DPAD_UP, 0, "\033[1;1:2A");
        release(KeyEvent.KEYCODE_DPAD_UP, 0, "");
        press(KeyEvent.KEYCODE_DPAD_UP, 0, "\033[A");
        enter("\033[>0u\033[<u");
        repeat(KeyEvent.KEYCODE_DPAD_UP, 0, "\033[1;1:2A");
        release(KeyEvent.KEYCODE_DPAD_UP, 0, "");
    }

    @Test
    public void flag2ModifiedRecoveryRepeatsReportEventType() {
        enter("\033[>2u");
        int[] keys = {KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_TAB, KeyEvent.KEYCODE_DEL};
        int[] modifiers = {KeyEvent.META_CTRL_ON, KeyEvent.META_SHIFT_ON, KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON};
        String[] pressBytes = {"\r", "\033[Z", "\033\u007f"};
        String[] repeatBytes = {"\033[13;5:2u", "\033[9;2:2u", "\033[127;3:2u"};
        for (int i = 0; i < keys.length; i++) {
            press(keys[i], modifiers[i], pressBytes[i]);
            repeat(keys[i], modifiers[i], repeatBytes[i]);
            release(keys[i], modifiers[i], "");
        }
        String[] plainBytes = {"\r", "\t", "\u007f"};
        for (int i = 0; i < keys.length; i++) {
            press(keys[i], KeyEvent.META_NUM_LOCK_ON | KeyEvent.META_CAPS_LOCK_ON, plainBytes[i]);
            repeat(keys[i], KeyEvent.META_NUM_LOCK_ON | KeyEvent.META_CAPS_LOCK_ON, plainBytes[i]);
            release(keys[i], 0, "");
        }
    }

    @Test
    public void alternateFlagCombinationsKeepTextAndModeRestoration() {
        int modifiers = KeyEvent.META_CTRL_ON | KeyEvent.META_SHIFT_ON;
        for (int flags = 0; flags < 8; flags++) {
            enter("\033[=" + flags + "u");
            press(KeyEvent.KEYCODE_A, KeyEvent.META_SHIFT_ON, "A");
            boolean disambiguate = (flags & 1) != 0, events = (flags & 2) != 0, alternate = (flags & 4) != 0;
            String key = alternate ? "97:65" : "97";
            press(KeyEvent.KEYCODE_A, modifiers, disambiguate ? "\033[" + key + ";6u" : "\u0001");
            repeat(KeyEvent.KEYCODE_A, modifiers, events ? "\033[" + key + ";6:2u" :
                disambiguate ? "\033[" + key + ";6u" : "\u0001");
            release(KeyEvent.KEYCODE_A, modifiers, events ? "\033[" + key + ";6:3u" : "");
        }
        enter("\033[>0u");
        press(KeyEvent.KEYCODE_A, modifiers, "\u0001");
        enter("\033[<u");
        press(KeyEvent.KEYCODE_A, modifiers, "\033[97:65;6u");
    }
}
