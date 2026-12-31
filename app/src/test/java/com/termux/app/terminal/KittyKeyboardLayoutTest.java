package com.termux.app.terminal;

import android.app.Application;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;

import com.termux.app.terminal.KittyKeyboardCharacterMap.Layout;
import com.termux.shared.termux.terminal.TermuxTerminalViewClientBase;
import com.termux.view.TerminalView;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.robolectric.annotation.Config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** Layout-dependent Kitty keyboard encoding (AltGr, punctuation, non-Latin base layout, and shift sides). */
@Config(application = Application.class, shadows = KittyKeyboardCharacterMap.class)
public class KittyKeyboardLayoutTest extends KittyKeyboardFixture {
    @Before
    public void resetLayoutBefore() {
        KittyKeyboardCharacterMap.reset();
    }

    @After
    public void resetLayoutAfter() {
        KittyKeyboardCharacterMap.reset();
    }

    @Test
    public void altGrTextUsesTheActiveLayout() {
        KittyKeyboardCharacterMap.use(Layout.ALT_GR);
        int altGr = KeyEvent.META_ALT_ON | KeyEvent.META_ALT_RIGHT_ON;
        press(KeyEvent.KEYCODE_SPACE, altGr, "\u00a0");
        enter("\033[>1u");
        press(KeyEvent.KEYCODE_SPACE, altGr, "\u00a0");
        press(KeyEvent.KEYCODE_E, altGr, "\u20ac");
        press(KeyEvent.KEYCODE_SPACE, altGr | KeyEvent.META_CTRL_ON, "\033[160;5u");
        enter("\033[<u");
        press(KeyEvent.KEYCODE_SPACE, altGr, "\u00a0");
    }

    @Test
    public void eventsOnlyLegacyPressSelectionDoesNotBypassSpaceLayout() {
        KittyKeyboardCharacterMap.use(Layout.ALT_GR);
        int altGr = KeyEvent.META_ALT_ON | KeyEvent.META_ALT_RIGHT_ON;
        for (int flags : new int[]{2, 6}) {
            enter("\033[=" + flags + "u");
            press(KeyEvent.KEYCODE_SPACE, altGr, "\u00a0");
            press(KeyEvent.KEYCODE_SPACE, altGr | KeyEvent.META_CTRL_ON, "\u00a0");
            press(KeyEvent.KEYCODE_SPACE, KeyEvent.META_CTRL_ON, "\0");
        }
    }

    @Test
    public void altGrTextDoesNotProduceReleaseEventsAndRetainsBaseKey() {
        KittyKeyboardCharacterMap.use(Layout.ALT_GR);
        int altGr = KeyEvent.META_ALT_ON | KeyEvent.META_ALT_RIGHT_ON;
        enter("\033[>3u");
        press(KeyEvent.KEYCODE_SPACE, altGr, "\u00a0");
        repeat(KeyEvent.KEYCODE_SPACE, altGr, "\u00a0");
        release(KeyEvent.KEYCODE_SPACE, altGr, "");
        press(KeyEvent.KEYCODE_E, altGr | KeyEvent.META_CTRL_ON, "\033[8364;5u");
        release(KeyEvent.KEYCODE_E, altGr, "\033[8364;1:3u");

        enter("\033[=7u");
        press(KeyEvent.KEYCODE_SPACE, altGr, "\u00a0");
        release(KeyEvent.KEYCODE_SPACE, altGr, "");
        press(KeyEvent.KEYCODE_E, altGr | KeyEvent.META_CTRL_ON, "\033[8364::101;5u");
        release(KeyEvent.KEYCODE_E, altGr, "\033[8364::101;1:3u");
    }

    @Test
    public void alternateShiftedShortcutsUseTheAndroidLayout() {
        KittyKeyboardCharacterMap.use(Layout.PUNCTUATION);
        enter("\033[>7u");
        int modifiers = KeyEvent.META_CTRL_ON | KeyEvent.META_SHIFT_ON;
        press(KeyEvent.KEYCODE_EQUALS, modifiers, "\033[61:43;6u");
        repeat(KeyEvent.KEYCODE_EQUALS, modifiers, "\033[61:43;6:2u");
        release(KeyEvent.KEYCODE_EQUALS, modifiers, "\033[61:43;6:3u");
        press(KeyEvent.KEYCODE_A, modifiers, "\033[97:65;6u");
        release(KeyEvent.KEYCODE_A, KeyEvent.META_CTRL_ON, "\033[97;5:3u");
        press(KeyEvent.KEYCODE_A, 0, "a");
        release(KeyEvent.KEYCODE_A, 0, "");
        press(KeyEvent.KEYCODE_A, KeyEvent.META_SHIFT_ON, "A");
        release(KeyEvent.KEYCODE_A, KeyEvent.META_SHIFT_ON, "");
    }

    @Test
    public void alternateBaseLayoutFieldsPreserveTheInitialReleaseIdentity() {
        KittyKeyboardCharacterMap.use(Layout.ALTERNATE_CYRILLIC);
        enter("\033[>7u");
        int modifiers = KeyEvent.META_CTRL_ON | KeyEvent.META_SHIFT_ON;
        press(KeyEvent.KEYCODE_C, modifiers, "\033[1089:1057:99;6u");
        KittyKeyboardCharacterMap.use(Layout.ALTERNATE_GREEK);
        repeat(KeyEvent.KEYCODE_C, modifiers, "\033[960:928:99;6:2u");
        release(KeyEvent.KEYCODE_C, KeyEvent.META_CTRL_ON, "\033[1089::99;5:3u");
        press(KeyEvent.KEYCODE_C, KeyEvent.META_CTRL_ON, "\033[960::99;5u");
        release(KeyEvent.KEYCODE_C, 0, "\033[960::99;1:3u");

        // Shifted alternate is not assumed to be uppercase.
        enter("\033[=5u");
        press(KeyEvent.KEYCODE_D, modifiers, "\033[97:33:100;6u");
    }

    @Test
    public void alternateOnlyFlagDoesNotChangeLegacyTextOrShortcuts() {
        KittyKeyboardCharacterMap.use(Layout.ALTERNATE_CYRILLIC);
        for (int flags : new int[]{0, 4}) {
            enter("\033[=" + flags + "u");
            press(KeyEvent.KEYCODE_C, KeyEvent.META_META_ON, "\u03bb");
            press(KeyEvent.KEYCODE_I, KeyEvent.META_CTRL_ON, "\t");
            repeat(KeyEvent.KEYCODE_I, KeyEvent.META_CTRL_ON, "\t");
            release(KeyEvent.KEYCODE_I, KeyEvent.META_CTRL_ON, "");
            press(KeyEvent.KEYCODE_ESCAPE, 0, "\033");
        }
    }

    @Test
    public void softInputAndUnknownKeysDoNotInventBaseLayoutIdentity() {
        KittyKeyboardCharacterMap.use(Layout.ALTERNATE_CYRILLIC);
        enter("\033[>7u");
        mView.inputCodePoint(TerminalView.KEY_EVENT_SOURCE_SOFT_KEYBOARD, 'a', true, false);
        assertEquals("\033[97;5u", drainInput());
        mView.inputCodePoint(TerminalView.KEY_EVENT_SOURCE_SOFT_KEYBOARD, 0x4E2D, false, false);
        assertEquals("中", drainInput());
        KeyEvent soft = new KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_C, 0,
            KeyEvent.META_CTRL_ON | KeyEvent.META_SHIFT_ON, KeyCharacterMap.VIRTUAL_KEYBOARD, 0,
            KeyEvent.FLAG_SOFT_KEYBOARD);
        assertTrue(mView.onKeyDown(KeyEvent.KEYCODE_C, soft));
        assertEquals("\033[1089:1057;6u", drainInput());
    }

    @Test
    public void alternateShiftedCharactersRetainPhysicalShiftSides() {
        KittyKeyboardCharacterMap.use(Layout.SIDE_SHIFT);
        int[] sides = {KeyEvent.META_SHIFT_LEFT_ON, KeyEvent.META_SHIFT_RIGHT_ON,
            KeyEvent.META_SHIFT_LEFT_ON | KeyEvent.META_SHIFT_RIGHT_ON, 0};
        int[] codePoints = {'#', '*', '^', '+'};
        for (int flags : new int[]{5, 7}) {
            enter("\033[=" + flags + "u");
            for (int i = 0; i < sides.length; i++) {
                int modifiers = KeyEvent.META_CTRL_ON | KeyEvent.META_SHIFT_ON | sides[i];
                String key = "\033[61:" + codePoints[i] + ";6";
                press(KeyEvent.KEYCODE_EQUALS, modifiers, key + "u");
                repeat(KeyEvent.KEYCODE_EQUALS, modifiers, key + (flags == 7 ? ":2u" : "u"));
                release(KeyEvent.KEYCODE_EQUALS, modifiers, flags == 7 ? key + ":3u" : "");
            }
        }
        // Physical right Shift must not gain an artificial left Shift across legacy/alternate/full modes.
        for (int flags : new int[]{0, 4, 7}) {
            enter("\033[=" + flags + "u");
            press(KeyEvent.KEYCODE_EQUALS, KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_RIGHT_ON, "*");
            release(KeyEvent.KEYCODE_EQUALS, 0, "");
        }
    }

    @Test
    public void rightShiftAndAltGrResolveTheActualLayoutCombination() {
        KittyKeyboardCharacterMap.use(Layout.SIDE_SHIFT);
        enter("\033[>7u");
        int modifiers = KeyEvent.META_CTRL_ON | KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_RIGHT_ON |
            KeyEvent.META_ALT_ON | KeyEvent.META_ALT_RIGHT_ON;
        press(KeyEvent.KEYCODE_EQUALS, modifiers, "\033[8364:215:61;6u");
        repeat(KeyEvent.KEYCODE_EQUALS, modifiers, "\033[8364:215:61;6:2u");
        release(KeyEvent.KEYCODE_EQUALS, modifiers, "\033[8364:215:61;6:3u");
        press(KeyEvent.KEYCODE_EQUALS, modifiers, "\033[8364:215:61;6u");
        release(KeyEvent.KEYCODE_EQUALS, KeyEvent.META_ALT_ON | KeyEvent.META_ALT_RIGHT_ON,
            "\033[8364::61;1:3u");
    }

    @Test
    public void virtualShiftKeepsItsExistingLeftShiftLayoutBehavior() {
        KittyKeyboardCharacterMap.use(Layout.SIDE_SHIFT);
        enter("\033[>7u");
        mView.setTerminalViewClient(new TermuxTerminalViewClientBase() {
            @Override
            public boolean readShiftKey() {
                return true;
            }
        });
        press(KeyEvent.KEYCODE_EQUALS, KeyEvent.META_CTRL_ON, "\033[61:35;6u");
        release(KeyEvent.KEYCODE_EQUALS, KeyEvent.META_CTRL_ON, "\033[61:35;6:3u");
    }
}
