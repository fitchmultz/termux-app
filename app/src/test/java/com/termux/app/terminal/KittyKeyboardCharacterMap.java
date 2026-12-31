package com.termux.app.terminal;

import android.view.KeyCharacterMap;
import android.view.KeyEvent;

import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowKeyCharacterMap;

/**
 * Configurable partial KeyCharacterMap shadow for Kitty layout tests.
 * Unhandled keys retain Robolectric's default map via {@link ShadowKeyCharacterMap#nativeGetCharacter}.
 */
@Implements(KeyCharacterMap.class)
public class KittyKeyboardCharacterMap extends ShadowKeyCharacterMap {
    enum Layout {
        DEFAULT,
        ALT_GR,
        PUNCTUATION,
        ALTERNATE_CYRILLIC,
        ALTERNATE_GREEK,
        SIDE_SHIFT
    }

    private static Layout sLayout = Layout.DEFAULT;

    static void use(Layout layout) {
        sLayout = layout;
    }

    static void reset() {
        sLayout = Layout.DEFAULT;
    }

    @Implementation
    protected static char nativeGetCharacter(long ptr, int keyCode, int metaState) {
        switch (sLayout) {
            case ALT_GR -> {
                if ((metaState & KeyEvent.META_ALT_RIGHT_ON) != 0) {
                    if (keyCode == KeyEvent.KEYCODE_SPACE) return 0x00A0;
                    if (keyCode == KeyEvent.KEYCODE_E) return 0x20AC;
                }
            }
            case PUNCTUATION -> {
                if (keyCode == KeyEvent.KEYCODE_EQUALS) {
                    return (metaState & KeyEvent.META_SHIFT_ON) != 0 ? '+' : '=';
                }
            }
            case ALTERNATE_CYRILLIC, ALTERNATE_GREEK -> {
                if (keyCode == KeyEvent.KEYCODE_D) {
                    return (metaState & KeyEvent.META_SHIFT_ON) != 0 ? '!' : 'a';
                }
                if (keyCode == KeyEvent.KEYCODE_C) {
                    if ((metaState & KeyEvent.META_META_ON) != 0) return 0x03BB;
                    boolean shift = (metaState & KeyEvent.META_SHIFT_ON) != 0;
                    boolean greek = sLayout == Layout.ALTERNATE_GREEK;
                    return (char) (greek ? (shift ? 0x03A0 : 0x03C0) : (shift ? 0x0421 : 0x0441));
                }
            }
            case SIDE_SHIFT -> {
                if (keyCode == KeyEvent.KEYCODE_EQUALS) {
                    boolean left = (metaState & KeyEvent.META_SHIFT_LEFT_ON) != 0;
                    boolean right = (metaState & KeyEvent.META_SHIFT_RIGHT_ON) != 0;
                    if ((metaState & KeyEvent.META_ALT_RIGHT_ON) != 0) return (char) (right ? 0x00D7 : 0x20AC);
                    if (left && right) return '^';
                    if (right) return '*';
                    if (left) return '#';
                    return (metaState & KeyEvent.META_SHIFT_ON) != 0 ? '+' : '=';
                }
            }
            case DEFAULT -> {
            }
        }
        return ShadowKeyCharacterMap.nativeGetCharacter(ptr, keyCode, metaState);
    }
}
