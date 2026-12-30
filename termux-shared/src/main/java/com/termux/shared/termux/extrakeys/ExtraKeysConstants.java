package com.termux.shared.termux.extrakeys;

import android.view.KeyEvent;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class ExtraKeysConstants {

    /** Termux-specific action names shared by configuration, display, dispatch, and tests. */
    public static final String ACTION_NEW_SESSION = "NEW_SESSION";
    public static final String ACTION_KEYBOARD = "KEYBOARD";
    public static final String ACTION_DRAWER = "DRAWER";
    public static final String ACTION_PASTE = "PASTE";
    public static final String ACTION_SCROLL = "SCROLL";
    public static final String ACTION_TEXTBAR = "TEXTBAR";

    /** Defines the repetitive keys that can be passed to {@link ExtraKeysView#setRepetitiveKeys(List)}. */
    public static List<String> PRIMARY_REPETITIVE_KEYS = Arrays.asList(
        "UP", "DOWN", "LEFT", "RIGHT",
        "BKSP", "DEL",
        "PGUP", "PGDN");



    /** Defines the {@link KeyEvent} for common keys. */
    public static Map<String, Integer> PRIMARY_KEY_CODES_FOR_STRINGS = createPrimaryKeyCodesForStrings();

    private static Map<String, Integer> createPrimaryKeyCodesForStrings() {
        Map<String, Integer> map = new HashMap<>();
        map.put("SPACE", KeyEvent.KEYCODE_SPACE);
        map.put("ESC", KeyEvent.KEYCODE_ESCAPE);
        map.put("TAB", KeyEvent.KEYCODE_TAB);
        map.put("HOME", KeyEvent.KEYCODE_MOVE_HOME);
        map.put("END", KeyEvent.KEYCODE_MOVE_END);
        map.put("PGUP", KeyEvent.KEYCODE_PAGE_UP);
        map.put("PGDN", KeyEvent.KEYCODE_PAGE_DOWN);
        map.put("INS", KeyEvent.KEYCODE_INSERT);
        map.put("DEL", KeyEvent.KEYCODE_FORWARD_DEL);
        map.put("BKSP", KeyEvent.KEYCODE_DEL);
        map.put("UP", KeyEvent.KEYCODE_DPAD_UP);
        map.put("LEFT", KeyEvent.KEYCODE_DPAD_LEFT);
        map.put("RIGHT", KeyEvent.KEYCODE_DPAD_RIGHT);
        map.put("DOWN", KeyEvent.KEYCODE_DPAD_DOWN);
        map.put("ENTER", KeyEvent.KEYCODE_ENTER);
        map.put("F1", KeyEvent.KEYCODE_F1);
        map.put("F2", KeyEvent.KEYCODE_F2);
        map.put("F3", KeyEvent.KEYCODE_F3);
        map.put("F4", KeyEvent.KEYCODE_F4);
        map.put("F5", KeyEvent.KEYCODE_F5);
        map.put("F6", KeyEvent.KEYCODE_F6);
        map.put("F7", KeyEvent.KEYCODE_F7);
        map.put("F8", KeyEvent.KEYCODE_F8);
        map.put("F9", KeyEvent.KEYCODE_F9);
        map.put("F10", KeyEvent.KEYCODE_F10);
        map.put("F11", KeyEvent.KEYCODE_F11);
        map.put("F12", KeyEvent.KEYCODE_F12);
        return map;
    }



    /**
     * HashMap that implements Python dict.get(key, default) function.
     * Default java.util .get(key) is then the same as .get(key, null);
     */
    static class CleverMap<K,V> extends HashMap<K,V> {
        private static final long serialVersionUID = 1L;

        V get(K key, V defaultValue) {
            if (containsKey(key))
                return get(key);
            else
                return defaultValue;
        }
    }

    public static class ExtraKeyDisplayMap extends CleverMap<String, String> {
        private static final long serialVersionUID = 1L;

        static ExtraKeyDisplayMap ofEntries(String... keyValues) {
            ExtraKeyDisplayMap map = new ExtraKeyDisplayMap();
            for (int i = 0; i + 1 < keyValues.length; i += 2) {
                map.put(keyValues[i], keyValues[i + 1]);
            }
            return map;
        }

        static ExtraKeyDisplayMap merge(ExtraKeyDisplayMap... maps) {
            ExtraKeyDisplayMap merged = new ExtraKeyDisplayMap();
            for (ExtraKeyDisplayMap map : maps) {
                merged.putAll(map);
            }
            return merged;
        }
    }



    /*
     * Multiple maps are available to quickly change
     * the style of the keys.
     */

    public static class EXTRA_KEY_DISPLAY_MAPS {
        /**
         * Keys are displayed in a natural looking way, like "→" for "RIGHT"
         */
        public static final ExtraKeyDisplayMap CLASSIC_ARROWS_DISPLAY = ExtraKeyDisplayMap.ofEntries(
            // classic arrow keys (for ◀ ▶ ▲ ▼ @see arrowVariationDisplay)
            "LEFT", "←", // U+2190 ← LEFTWARDS ARROW
            "RIGHT", "→", // U+2192 → RIGHTWARDS ARROW
            "UP", "↑", // U+2191 ↑ UPWARDS ARROW
            "DOWN", "↓" // U+2193 ↓ DOWNWARDS ARROW
        );

        public static final ExtraKeyDisplayMap WELL_KNOWN_CHARACTERS_DISPLAY = ExtraKeyDisplayMap.ofEntries(
            // well known characters // https://en.wikipedia.org/wiki/{Enter_key, Tab_key, Delete_key}
            "ENTER", "↲", // U+21B2 ↲ DOWNWARDS ARROW WITH TIP LEFTWARDS
            "TAB", "↹", // U+21B9 ↹ LEFTWARDS ARROW TO BAR OVER RIGHTWARDS ARROW TO BAR
            "BKSP", "⌫", // U+232B ⌫ ERASE TO THE LEFT sometimes seen and easy to understand
            "DEL", "⌦", // U+2326 ⌦ ERASE TO THE RIGHT not well known but easy to understand
            ACTION_NEW_SESSION, "+",
            ACTION_DRAWER, "☰", // U+2630 ☰ TRIGRAM FOR HEAVEN not well known but easy to understand
            ACTION_KEYBOARD, "⌨", // U+2328 ⌨ KEYBOARD not well known but easy to understand
            ACTION_PASTE, "⎘", // U+2398
            ACTION_SCROLL, "⇳", // U+21F3
            ACTION_TEXTBAR, "▤" // U+25A4
        );

        public static final ExtraKeyDisplayMap LESS_KNOWN_CHARACTERS_DISPLAY = ExtraKeyDisplayMap.ofEntries(
            // https://en.wikipedia.org/wiki/{Home_key, End_key, Page_Up_and_Page_Down_keys}
            // home key can mean "goto the beginning of line" or "goto first page" depending on context, hence the diagonal
            "HOME", "⇱", // from IEC 9995 // U+21F1 ⇱ NORTH WEST ARROW TO CORNER
            "END", "⇲", // from IEC 9995 // ⇲ // U+21F2 ⇲ SOUTH EAST ARROW TO CORNER
            "PGUP", "⇑", // no ISO character exists, U+21D1 ⇑ UPWARDS DOUBLE ARROW will do the trick
            "PGDN", "⇓" // no ISO character exists, U+21D3 ⇓ DOWNWARDS DOUBLE ARROW will do the trick
        );

        public static final ExtraKeyDisplayMap ARROW_TRIANGLE_VARIATION_DISPLAY = ExtraKeyDisplayMap.ofEntries(
            // alternative to classic arrow keys
            "LEFT", "◀", // U+25C0 ◀ BLACK LEFT-POINTING TRIANGLE
            "RIGHT", "▶", // U+25B6 ▶ BLACK RIGHT-POINTING TRIANGLE
            "UP", "▲", // U+25B2 ▲ BLACK UP-POINTING TRIANGLE
            "DOWN", "▼" // U+25BC ▼ BLACK DOWN-POINTING TRIANGLE
        );

        public static final ExtraKeyDisplayMap NOT_KNOWN_ISO_CHARACTERS = ExtraKeyDisplayMap.ofEntries(
            // Control chars that are more clear as text // https://en.wikipedia.org/wiki/{Function_key, Alt_key, Control_key, Esc_key}
            // "FN", "FN", // no ISO character exists
            "CTRL", "⎈", // ISO character "U+2388 ⎈ HELM SYMBOL" is unknown to people and never printed on computers, however "U+25C7 ◇ WHITE DIAMOND" is a nice presentation, and "^" for terminal app and mac is often used
            "ALT", "⎇", // ISO character "U+2387 ⎇ ALTERNATIVE KEY SYMBOL'" is unknown to people and only printed as the Option key "⌥" on Mac computer
            "ESC", "⎋" // ISO character "U+238B ⎋ BROKEN CIRCLE WITH NORTHWEST ARROW" is unknown to people and not often printed on computers
        );

        public static final ExtraKeyDisplayMap NICER_LOOKING_DISPLAY = ExtraKeyDisplayMap.ofEntries(
            // nicer looking for most cases
            "-", "―" // U+2015 ― HORIZONTAL BAR
        );

        /**
         * Full Iso
         */
        public static final ExtraKeyDisplayMap FULL_ISO_CHAR_DISPLAY = ExtraKeyDisplayMap.merge(
            CLASSIC_ARROWS_DISPLAY,
            WELL_KNOWN_CHARACTERS_DISPLAY,
            LESS_KNOWN_CHARACTERS_DISPLAY, // NEW
            NICER_LOOKING_DISPLAY,
            NOT_KNOWN_ISO_CHARACTERS // NEW
        );

        /**
         * Only arrows
         */
        public static final ExtraKeyDisplayMap ARROWS_ONLY_CHAR_DISPLAY = ExtraKeyDisplayMap.merge(
            CLASSIC_ARROWS_DISPLAY,
            NICER_LOOKING_DISPLAY
        );

        /**
         * Classic symbols and less known symbols
         */
        public static final ExtraKeyDisplayMap LOTS_OF_ARROWS_CHAR_DISPLAY = ExtraKeyDisplayMap.merge(
            CLASSIC_ARROWS_DISPLAY,
            WELL_KNOWN_CHARACTERS_DISPLAY,
            LESS_KNOWN_CHARACTERS_DISPLAY, // NEW
            NICER_LOOKING_DISPLAY
        );

        /**
         * Some classic symbols everybody knows
         */
        public static final ExtraKeyDisplayMap DEFAULT_CHAR_DISPLAY = ExtraKeyDisplayMap.merge(
            CLASSIC_ARROWS_DISPLAY,
            WELL_KNOWN_CHARACTERS_DISPLAY,
            NICER_LOOKING_DISPLAY
            // all other characters are displayed as themselves
        );

    }



    /**
     * Aliases for the keys
     */
    public static final ExtraKeyDisplayMap CONTROL_CHARS_ALIASES = ExtraKeyDisplayMap.ofEntries(
        "ESCAPE", "ESC",
        "CONTROL", "CTRL",
        "SHFT", "SHIFT",
        "RETURN", "ENTER", // Technically different keys, but most applications won't see the difference
        "FUNCTION", "FN",
        // no alias for ALT

        // Directions are sometimes written as first and last letter for brevety
        "LT", "LEFT",
        "RT", "RIGHT",
        "DN", "DOWN",
        // "UP", "UP", well, "UP" is already two letters

        "PAGEUP", "PGUP",
        "PAGE_UP", "PGUP",
        "PAGE UP", "PGUP",
        "PAGE-UP", "PGUP",

        // no alias for HOME
        // no alias for END

        "PAGEDOWN", "PGDN",
        "PAGE_DOWN", "PGDN",
        "PAGE DOWN", "PGDN",
        "PAGE-DOWN", "PGDN",

        "DELETE", "DEL",
        "BACKSPACE", "BKSP",

        // easier for writing in termux.properties
        "BACKSLASH", "\\",
        "QUOTE", "\"",
        "APOSTROPHE", "'"
    );

}
