package com.termux.view;

import android.os.SystemClock;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

import com.termux.terminal.KeyHandler;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;

/**
 * Keyboard input and Kitty keyboard protocol dispatch for {@link TerminalView}.
 *
 * <p>Tracks terminal-delivered physical key presses whose release events hold reserved output
 * capacity, handles dead-key combining accents, and translates Android key events and code points
 * into terminal escape sequences.
 */
final class TerminalViewKittyKeys {

    private final TerminalView mView;

    /** Only terminal-delivered physical keys may produce a matching release. */
    private final KittyKeyPresses mKittyKeyPresses = new KittyKeyPresses();

    TerminalViewKittyKeys(TerminalView view) {
        mView = view;
    }

    /**
     * Presses whose terminal-visible DOWN was admitted and whose UP still owns the release
     * capacity. An entry is stale once its session, emulator, screen or keyboard generation moves.
     */
    private final class KittyKeyPresses {
        private final Map<Long, KittyKeyPress> mPresses = new HashMap<>();

        void put(KeyEvent event, KittyKeyPress press) { mPresses.put(kittyKeyId(event), press); }

        KittyKeyPress remove(KeyEvent event) {
            return mPresses.isEmpty() ? null : mPresses.remove(kittyKeyId(event));
        }

        void cancel(KeyEvent event) {
            KittyKeyPress press = remove(event);
            if (press != null) press.reservation.cancel();
        }

        void cancelAll() {
            for (KittyKeyPress press : mPresses.values()) press.reservation.cancel();
            mPresses.clear();
        }

        /** Drop and release presses that can no longer produce a valid release. */
        void pruneStale() {
            if (mPresses.isEmpty()) return;
            Iterator<KittyKeyPress> iterator = mPresses.values().iterator();
            while (iterator.hasNext()) {
                KittyKeyPress press = iterator.next();
                if (!isCurrent(press)) {
                    press.reservation.cancel();
                    iterator.remove();
                }
            }
        }

        boolean isCurrent(KittyKeyPress press) {
            return mView.mTermSession == press.session && mView.mEmulator == press.emulator &&
                mView.mEmulator.getScreen() == press.screen && mView.mEmulator.getKittyKeyboardGeneration() == press.generation;
        }
    }

    private static final class KittyKeyPress {
        final KeyHandler.KittyKey textKey;
        final int virtualModifiers;
        final String releaseCode;
        final TerminalSession session;
        final TerminalEmulator emulator;
        final Object screen;
        final long generation;
        final long downTime;
        final int releaseBytes;
        TerminalSession.InputReservation reservation;

        KittyKeyPress(KeyHandler.KittyKey textKey, int virtualModifiers, String releaseCode,
                      TerminalSession session, TerminalEmulator emulator, KeyEvent event, int releaseBytes) {
            this.textKey = textKey;
            this.virtualModifiers = virtualModifiers;
            this.releaseCode = releaseCode;
            this.session = session;
            this.releaseBytes = releaseBytes;
            this.emulator = emulator;
            screen = emulator.getScreen();
            generation = emulator.getKittyKeyboardGeneration();
            downTime = event.getDownTime();
        }
    }

    private static long kittyKeyId(KeyEvent event) {
        return ((long) event.getDeviceId() << 32) | (event.getKeyCode() & 0xffffffffL);
    }

    private static int kittyEventModifiers(KeyEvent event) {
        int modifiers = 0;
        if (event.isCtrlPressed()) modifiers |= KeyHandler.KEYMOD_CTRL;
        if (event.isAltPressed()) modifiers |= KeyHandler.KEYMOD_ALT;
        if (event.isShiftPressed()) modifiers |= KeyHandler.KEYMOD_SHIFT;
        if (event.isMetaPressed()) modifiers |= KeyHandler.KEYMOD_SUPER;
        if (event.isCapsLockOn()) modifiers |= KeyHandler.KEYMOD_CAPS_LOCK;
        if (event.isNumLockOn()) modifiers |= KeyHandler.KEYMOD_NUM_LOCK;
        return modifiers;
    }

    private KittyKeyPress prepareKittyKey(KeyEvent event, KeyHandler.KittyKey textKey, int modifiers, String releaseCode) {
        // Repeats reuse the initial promise and identity, even when their own admission fails.
        if (event == null || event.getAction() != KeyEvent.ACTION_DOWN || event.getRepeatCount() != 0 ||
            (mView.mEmulator.getKittyKeyboardFlags() & KeyHandler.KITTY_REPORT_EVENTS) == 0 ||
            KeyHandler.isKittyRecoveryKey(event.getKeyCode())) return null;
        // UP uses live modifiers. Encode the largest supported variant, including Shift's captured
        // alternate field; no arbitrary byte margin or changed DOWN-modifier semantics is used.
        int allModifiers = KeyHandler.KEYMOD_SHIFT | KeyHandler.KEYMOD_ALT | KeyHandler.KEYMOD_CTRL |
            KeyHandler.KEYMOD_SUPER | KeyHandler.KEYMOD_CAPS_LOCK | KeyHandler.KEYMOD_NUM_LOCK;
        String largestRelease = textKey == null ? KeyHandler.getKittyReleaseCode(releaseCode, allModifiers) :
            KeyHandler.getKittyCodePoint(textKey, allModifiers, mView.mEmulator.getKittyKeyboardFlags(), KeyHandler.KEY_EVENT_RELEASE);
        if (largestRelease == null) return null;
        return new KittyKeyPress(textKey, modifiers & ~kittyEventModifiers(event), releaseCode,
            mView.mTermSession, mView.mEmulator, event, largestRelease.getBytes(StandardCharsets.UTF_8).length);
    }

    private void writeKittyKey(String code, KeyEvent event, KeyHandler.KittyKey textKey, int modifiers, String releaseCode) {
        KittyKeyPress press = prepareKittyKey(event, textKey, modifiers, releaseCode);
        if (press == null) {
            mView.mTermSession.tryWrite(code);
        } else {
            press.reservation = press.session.tryWriteAndReserveRelease(code, press.releaseBytes);
            if (press.reservation != null) mKittyKeyPresses.put(event, press);
        }
    }

    private void writeKittyCodePoint(boolean altDown, int codePoint, KeyEvent event, KeyHandler.KittyKey textKey, int modifiers) {
        KittyKeyPress press = prepareKittyKey(event, textKey, modifiers, null);
        if (press == null) {
            mView.mTermSession.tryWriteCodePoint(altDown, codePoint);
        } else {
            press.reservation = press.session.tryWriteCodePointAndReserveRelease(altDown, codePoint, press.releaseBytes);
            if (press.reservation != null) mKittyKeyPresses.put(event, press);
        }
    }

    void cancel(KeyEvent event) {
        mKittyKeyPresses.cancel(event);
    }

    void clearAll() {
        mKittyKeyPresses.cancelAll();
    }

    void pruneStale() {
        mKittyKeyPresses.pruneStale();
    }

    boolean onKeyPreIme(int keyCode, KeyEvent event) {
        if (TerminalView.TERMINAL_VIEW_KEY_LOGGING_ENABLED)
            mView.mClient.logInfo(TerminalView.LOG_TAG, "onKeyPreIme(keyCode=" + keyCode + ", event=" + event + ")");
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            mView.cancelRequestAutoFill();
            if (mView.isSelectingText()) {
                mView.stopTextSelectionMode();
                return true;
            } else if (mView.mClient.shouldBackButtonBeMappedToEscape()) {
                // Intercept back button to treat it as escape:
                switch (event.getAction()) {
                    case KeyEvent.ACTION_DOWN:
                        return mView.onKeyDown(keyCode, event);
                    case KeyEvent.ACTION_UP:
                        return mView.onKeyUp(keyCode, event);
                }
            }
        } else if (mView.mClient.shouldUseCtrlSpaceWorkaround() &&
                   keyCode == KeyEvent.KEYCODE_SPACE && event.isCtrlPressed()) {
            /* ctrl+space does not work on some ROMs without this workaround.
               However, this breaks it on devices where it works out of the box. */
            return mView.onKeyDown(keyCode, event);
        }
        return mView.superOnKeyPreIme(keyCode, event);
    }

    /**
     * Handle hardware, virtual, and soft key-down events.
     *
     * <p>Software keyboards normally deliver committed text through {@link TerminalViewImeConnection},
     * whereas hardware keyboards, {@code TerminalExtraKeys} ({@link KeyCharacterMap#VIRTUAL_KEYBOARD}),
     * and some IMEs in {@code TYPE_NULL} mode dispatch key events here. Modifier translation uses
     * {@link KeyEvent#getUnicodeChar(int)} with Ctrl and left-Alt cleared so terminal shortcuts and
     * dead-key accents resolve cleanly against the active key character map.
     */
    boolean onKeyDown(int keyCode, KeyEvent event) {
        if (TerminalView.TERMINAL_VIEW_KEY_LOGGING_ENABLED)
            mView.mClient.logInfo(TerminalView.LOG_TAG, "onKeyDown(keyCode=" + keyCode + ", isSystem()=" + event.isSystem() + ", event=" + event + ")");
        if (mView.mEmulator == null) return true;
        if (mView.isSelectingText()) {
            mView.dismissTextSelectionMode();
        }

        // Forget stale or intercepted presses before dispatching this event to application shortcuts.
        pruneStale();
        if (event.getRepeatCount() == 0) cancel(event);
        if (mView.mClient.onKeyDown(keyCode, event, mView.mTermSession)) {
            if (!KeyEvent.isModifierKey(keyCode) &&
                (event.isCtrlPressed() || (event.getMetaState() & KeyEvent.META_ALT_LEFT_ON) != 0)) {
                mView.mCombiningAccent = TerminalView.NO_COMBINING_ACCENT;
            }
            cancel(event);
            mView.invalidate();
            return true;
        } else if (event.isSystem() && (!mView.mClient.shouldBackButtonBeMappedToEscape() || keyCode != KeyEvent.KEYCODE_BACK)) {
            return mView.superOnKeyDown(keyCode, event);
        } else if (keyCode == KeyEvent.KEYCODE_LANGUAGE_SWITCH) {
            return mView.superOnKeyDown(keyCode, event);
        }

        final int metaState = event.getMetaState();
        // ExtraKeys reads consume latched state. Resolve each modifier once, for a non-modifier key.
        final boolean applyExtraKeys = !KeyEvent.isModifierKey(keyCode);
        final boolean controlDown = event.isCtrlPressed() || (applyExtraKeys && mView.mClient.readControlKey());
        final boolean leftAltDown = (metaState & KeyEvent.META_ALT_LEFT_ON) != 0 || (applyExtraKeys && mView.mClient.readAltKey());
        final boolean shiftDown = event.isShiftPressed() || (applyExtraKeys && mView.mClient.readShiftKey());
        final boolean rightAltDownFromEvent = (metaState & KeyEvent.META_ALT_RIGHT_ON) != 0;
        final boolean shortcut = applyExtraKeys && (controlDown || leftAltDown);

        int keyMod = 0;
        if (controlDown) keyMod |= KeyHandler.KEYMOD_CTRL;
        if (event.isAltPressed() || leftAltDown) keyMod |= KeyHandler.KEYMOD_ALT;
        if (shiftDown) keyMod |= KeyHandler.KEYMOD_SHIFT;
        if (event.isNumLockOn()) keyMod |= KeyHandler.KEYMOD_NUM_LOCK;
        if (mView.mEmulator.isKittyKeyboardEnabled()) {
            if (event.isMetaPressed()) keyMod |= KeyHandler.KEYMOD_SUPER;
            if (event.isCapsLockOn()) keyMod |= KeyHandler.KEYMOD_CAPS_LOCK;
        }
        // https://github.com/termux/termux-app/issues/731
        if (!event.isFunctionPressed() && handleKeyCode(keyCode, keyMod, event)) {
            if (shortcut && mView.hasPendingCombiningAccent()) {
                mView.mCombiningAccent = TerminalView.NO_COMBINING_ACCENT;
                mView.invalidate();
            }
            if (TerminalView.TERMINAL_VIEW_KEY_LOGGING_ENABLED) mView.mClient.logInfo(TerminalView.LOG_TAG, "handleKeyCode() took key event");
            return true;
        }

        // Clear Ctrl since we handle that ourselves:
        int bitsToClear = KeyEvent.META_CTRL_MASK;
        if (mView.mEmulator.isKittyKeyboardEnabled()) bitsToClear |= KeyEvent.META_META_MASK;
        if (rightAltDownFromEvent) {
            // Let right Alt/Alt Gr be used to compose characters.
        } else {
            // Use left alt to send to terminal (e.g. Left Alt+B to jump back a word), so remove:
            bitsToClear |= KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON;
        }
        int effectiveMetaState = event.getMetaState() & ~bitsToClear;

        if (shiftDown) {
            effectiveMetaState |= KeyEvent.META_SHIFT_ON;
            // Virtual Shift keeps the existing left-Shift default; physical sides stay intact.
            if (!event.isShiftPressed()) effectiveMetaState |= KeyEvent.META_SHIFT_LEFT_ON;
        }
        if (applyExtraKeys && mView.mClient.readFnKey()) effectiveMetaState |= KeyEvent.META_FUNCTION_ON;

        int result = event.getUnicodeChar(effectiveMetaState);
        if (TerminalView.TERMINAL_VIEW_KEY_LOGGING_ENABLED)
            mView.mClient.logInfo(TerminalView.LOG_TAG, "KeyEvent#getUnicodeChar(" + effectiveMetaState + ") returned: " + result);
        if (result == 0) {
            return false;
        }

        if (applyExtraKeys) mView.mIme.finalizeComposingIfActive();
        int oldCombiningAccent = mView.mCombiningAccent;
        if (shortcut) {
            mView.mCombiningAccent = TerminalView.NO_COMBINING_ACCENT;
            // A layout dead key still represents its uncombined character in a terminal shortcut.
            result &= KeyCharacterMap.COMBINING_ACCENT_MASK;
        }
        if ((result & KeyCharacterMap.COMBINING_ACCENT) != 0) {
            // If entered combining accent previously, write it out:
            if (mView.hasPendingCombiningAccent())
                inputCodePoint(event.getDeviceId(), mView.mCombiningAccent, controlDown, leftAltDown, null, 0, null, false);
            mView.mCombiningAccent = result & KeyCharacterMap.COMBINING_ACCENT_MASK;
        } else {
            if (mView.hasPendingCombiningAccent()) {
                int combinedChar = KeyCharacterMap.getDeadChar(mView.mCombiningAccent, result);
                if (combinedChar > 0) result = combinedChar;
                mView.mCombiningAccent = TerminalView.NO_COMBINING_ACCENT;
            }
            KeyHandler.KittyKey textKey = null;
            if (mView.mEmulator.isKittyKeyboardEnabled()) {
                // Right Alt is used by the keyboard layout (AltGr), rather than a terminal Alt shortcut.
                if (rightAltDownFromEvent && !leftAltDown) keyMod &= ~KeyHandler.KEYMOD_ALT;
                textKey = kittyTextKey(event, effectiveMetaState,
                    shortcut ? TerminalView.NO_COMBINING_ACCENT : oldCombiningAccent, result, shiftDown);
            }
            inputCodePoint(event.getDeviceId(), result, controlDown, leftAltDown, textKey, keyMod, event, false);
        }

        if (mView.mCombiningAccent != oldCombiningAccent) mView.invalidate();

        return true;
    }

    // Keep the layout's unshifted key before legacy Ctrl mapping destroys its identity.
    private KeyHandler.KittyKey kittyTextKey(KeyEvent event, int metaState, int accent, int codePoint, boolean shift) {
        int unshifted = event.getUnicodeChar(metaState & ~(KeyEvent.META_SHIFT_MASK | KeyEvent.META_CAPS_LOCK_ON));
        boolean deadKey = (unshifted & KeyCharacterMap.COMBINING_ACCENT) != 0;
        if (accent != TerminalView.NO_COMBINING_ACCENT || unshifted <= 0 || deadKey)
            unshifted = Character.toLowerCase(codePoint);
        int shifted = 0, baseLayout = 0;
        if ((mView.mEmulator.getKittyKeyboardFlags() & KeyHandler.KITTY_REPORT_ALTERNATE_KEYS) != 0 &&
            accent == TerminalView.NO_COMBINING_ACCENT && unshifted > 0 && !deadKey) {
            if (shift) shifted = event.getUnicodeChar(metaState & ~KeyEvent.META_CAPS_LOCK_ON);
            if (event.getAction() == KeyEvent.ACTION_DOWN && (event.getFlags() & KeyEvent.FLAG_SOFT_KEYBOARD) == 0)
                baseLayout = KeyHandler.getKittyBaseLayoutCodePoint(event.getKeyCode());
        }
        return new KeyHandler.KittyKey(unshifted, shifted, baseLayout);
    }

    void inputCodePoint(int eventSource, int codePoint, boolean controlDownFromEvent, boolean leftAltDownFromEvent) {
        if (mView.mTermSession == null) return;
        mView.mIme.finalizeComposingIfActive();
        boolean controlDown = controlDownFromEvent || mView.mClient.readControlKey();
        boolean altDown = leftAltDownFromEvent || mView.mClient.readAltKey();
        boolean shiftDown = mView.mEmulator != null && mView.mEmulator.isKittyKeyboardEnabled() && mView.mClient.readShiftKey();
        inputCodePoint(eventSource, codePoint, controlDown, altDown,
            null, shiftDown ? KeyHandler.KEYMOD_SHIFT : 0, null, false);
    }

    void inputCodePoint(int eventSource, int codePoint, boolean controlDown,
                        boolean altDown, KeyHandler.KittyKey textKey, int keyMod, KeyEvent event,
                        boolean literalControlFromIme) {
        if (TerminalView.TERMINAL_VIEW_KEY_LOGGING_ENABLED) {
            mView.mClient.logInfo(TerminalView.LOG_TAG, "inputCodePoint(eventSource=" + eventSource + ", codePoint=" + codePoint +
                ", controlDown=" + controlDown + ", altDown=" + altDown + ")");
        }

        if (mView.mTermSession == null) return;

        if (mView.hasPendingCombiningAccent() && (altDown || (controlDown && !literalControlFromIme))) {
            mView.mCombiningAccent = TerminalView.NO_COMBINING_ACCENT;
            mView.invalidate();
        }

        // Ensure cursor is shown when a key is pressed down like long hold on (arrow) keys
        if (mView.mEmulator != null)
            mView.mEmulator.setCursorBlinkState(true);

        if (mView.mClient.onCodePoint(codePoint, controlDown, mView.mTermSession)) {
            if (event != null) cancel(event);
            return;
        }

        boolean rememberTextKey = false;
        if (!literalControlFromIme && mView.mEmulator != null && mView.mEmulator.isKittyKeyboardEnabled()) {
            if (textKey == null) textKey = new KeyHandler.KittyKey(Character.toLowerCase(codePoint), 0, 0);
            if (controlDown) keyMod |= KeyHandler.KEYMOD_CTRL;
            if (altDown) keyMod |= KeyHandler.KEYMOD_ALT;
            int eventType = event != null && event.getRepeatCount() > 0 ?
                KeyHandler.KEY_EVENT_REPEAT : KeyHandler.KEY_EVENT_PRESS;
            String kittyCode = KeyHandler.getKittyCodePoint(textKey, keyMod,
                mView.mEmulator.getKittyKeyboardFlags(), eventType);
            rememberTextKey = KeyHandler.getKittyCodePoint(textKey.codePoint, keyMod) != null;
            if (kittyCode != null) {
                if (rememberTextKey) writeKittyKey(kittyCode, event, textKey, keyMod, null);
                else mView.mTermSession.tryWrite(kittyCode);
                // Recognized input is consumed even on rejection; never retry through legacy input.
                return;
            }
        }

        if (controlDown) {
            if (codePoint >= 'a' && codePoint <= 'z') {
                codePoint = codePoint - 'a' + 1;
            } else if (codePoint >= 'A' && codePoint <= 'Z') {
                codePoint = codePoint - 'A' + 1;
            } else if (codePoint == ' ' || codePoint == '2') {
                codePoint = 0;
            } else if (codePoint == '[' || codePoint == '3') {
                codePoint = 27; // ^[ (Esc)
            } else if (codePoint == '\\' || codePoint == '4') {
                codePoint = 28;
            } else if (codePoint == ']' || codePoint == '5') {
                codePoint = 29;
            } else if (codePoint == '^' || codePoint == '6') {
                codePoint = 30; // control-^
            } else if (codePoint == '_' || codePoint == '7' || codePoint == '/') {
                // "Ctrl-/ sends 0x1f which is equivalent of Ctrl-_ since the days of VT102"
                // - http://apple.stackexchange.com/questions/24261/how-do-i-send-c-that-is-control-slash-to-the-terminal
                codePoint = 31;
            } else if (codePoint == '8') {
                codePoint = 127; // DEL
            }
        }

        if (codePoint > -1) {
            // If not virtual or soft keyboard.
            if (eventSource > TerminalView.KEY_EVENT_SOURCE_SOFT_KEYBOARD) {
                // Work around bluetooth keyboards sending funny unicode characters instead
                // of the more normal ones from ASCII that terminal programs expect - the
                // desire to input the original characters should be low.
                switch (codePoint) {
                    case 0x02DC: // SMALL TILDE.
                        codePoint = 0x007E; // TILDE (~).
                        break;
                    case 0x02CB: // MODIFIER LETTER GRAVE ACCENT.
                        codePoint = 0x0060; // GRAVE ACCENT (`).
                        break;
                    case 0x02C6: // MODIFIER LETTER CIRCUMFLEX ACCENT.
                        codePoint = 0x005E; // CIRCUMFLEX ACCENT (^).
                        break;
                }
            }

            // If left alt, send escape before the code point to make e.g. Alt+B and Alt+F work in readline:
            if (rememberTextKey) writeKittyCodePoint(altDown, codePoint, event, textKey, keyMod);
            else mView.mTermSession.tryWriteCodePoint(altDown, codePoint);
        }
    }

    boolean handleKeyCode(int keyCode, int keyMod) {
        return handleKeyCode(keyCode, keyMod, null);
    }

    private boolean handleKeyCode(int keyCode, int keyMod, KeyEvent event) {
        // Ensure cursor is shown when a key is pressed down like long hold on (arrow) keys
        if (mView.mEmulator != null)
            mView.mEmulator.setCursorBlinkState(true);

        if (handleKeyCodeAction(keyCode, keyMod)) {
            if (event != null) cancel(event);
            return true;
        }

        TerminalEmulator term = mView.mTermSession.getEmulator();
        String code = KeyHandler.getCode(keyCode, keyMod, term.isCursorKeysApplicationMode(),
            term.isKeypadApplicationMode(), term.getKittyKeyboardFlags(),
            event != null && event.getRepeatCount() > 0 ? KeyHandler.KEY_EVENT_REPEAT : KeyHandler.KEY_EVENT_PRESS);
        if (code == null) return false;
        if (event != null && !KeyEvent.isModifierKey(keyCode)) mView.mIme.finalizeComposingIfActive();
        String releaseCode = KeyHandler.getCode(keyCode, keyMod, term.isCursorKeysApplicationMode(),
            term.isKeypadApplicationMode(), term.getKittyKeyboardFlags(), KeyHandler.KEY_EVENT_RELEASE);
        if (releaseCode != null) writeKittyKey(code, event, null, keyMod, releaseCode);
        else mView.mTermSession.tryWrite(code);
        return true;
    }

    boolean handleKeyCodeAction(int keyCode, int keyMod) {
        boolean shiftDown = (keyMod & KeyHandler.KEYMOD_SHIFT) != 0;

        switch (keyCode) {
            case KeyEvent.KEYCODE_PAGE_UP:
            case KeyEvent.KEYCODE_PAGE_DOWN:
                // shift+page_up and shift+page_down should scroll scrollback history instead of
                // scrolling command history or changing pages
                if (shiftDown) {
                    mView.mIme.finalizeComposingIfActive();
                    mView.stopFling();
                    long time = SystemClock.uptimeMillis();
                    MotionEvent motionEvent = MotionEvent.obtain(time, time, MotionEvent.ACTION_DOWN, 0, 0, 0);
                    mView.doScroll(motionEvent, keyCode == KeyEvent.KEYCODE_PAGE_UP ? -mView.mEmulator.mRows : mView.mEmulator.mRows);
                    motionEvent.recycle();
                    return true;
                }
        }

        return false;
    }

    boolean onKeyUp(int keyCode, KeyEvent event) {
        if (TerminalView.TERMINAL_VIEW_KEY_LOGGING_ENABLED)
            mView.mClient.logInfo(TerminalView.LOG_TAG, "onKeyUp(keyCode=" + keyCode + ", event=" + event + ")");

        pruneStale();
        // Do not return for BACK: the client may be exiting the activity.
        if (mView.mEmulator == null && keyCode != KeyEvent.KEYCODE_BACK) return true;
        KittyKeyPress press = mKittyKeyPresses.remove(event);
        try {
            if (mView.mClient.onKeyUp(keyCode, event)) {
                mView.invalidate();
                return true;
            } else if (event.isSystem() && (!mView.mClient.shouldBackButtonBeMappedToEscape() || keyCode != KeyEvent.KEYCODE_BACK)) {
                return mView.superOnKeyUp(keyCode, event);
            } else if (keyCode == KeyEvent.KEYCODE_LANGUAGE_SWITCH) {
                return mView.superOnKeyUp(keyCode, event);
            }
            if (press != null && mKittyKeyPresses.isCurrent(press) && event.getDownTime() == press.downTime &&
                (mView.mEmulator.getKittyKeyboardFlags() & KeyHandler.KITTY_REPORT_EVENTS) != 0 && !event.isCanceled()) {
                int modifiers = kittyEventModifiers(event) | press.virtualModifiers;
                if (press.textKey != null && (event.getMetaState() & KeyEvent.META_ALT_RIGHT_ON) != 0 &&
                    (event.getMetaState() & KeyEvent.META_ALT_LEFT_ON) == 0)
                    modifiers &= ~KeyHandler.KEYMOD_ALT;
                String code = press.textKey == null ? KeyHandler.getKittyReleaseCode(press.releaseCode, modifiers) :
                    KeyHandler.getKittyCodePoint(press.textKey, modifiers,
                        mView.mEmulator.getKittyKeyboardFlags(), KeyHandler.KEY_EVENT_RELEASE);
                if (code != null) press.reservation.writeRelease(code);
            }
            return true;
        } finally {
            if (press != null) press.reservation.cancel();
        }
    }
}
