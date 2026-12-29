package com.termux.shared.termux.settings.properties;

import com.termux.shared.logger.Logger;
import com.termux.shared.termux.extrakeys.ExtraKeyButton;
import com.termux.shared.termux.extrakeys.ExtraKeysConstants;
import com.termux.shared.termux.extrakeys.ExtraKeysInfo;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class FoldDeviceProfileTest {

    @Test
    public void foldPropertiesAndExtraKeysParseWithDeviceDefaults() throws Exception {
        String characterInput = TermuxPropertyConstants.KEY_ENFORCE_CHAR_BASED_INPUT;
        String toolbarInput = TermuxPropertyConstants.KEY_SHOW_TERMINAL_TOOLBAR_TEXT_INPUT;
        String keyboardNavigation = TermuxPropertyConstants.KEY_SHOW_SOFT_KEYBOARD_ON_NAVIGATION;
        String drawer = TermuxPropertyConstants.KEY_TERMINAL_SESSION_DRAWER_POSITION;
        for (String key : List.of(characterInput, toolbarInput, keyboardNavigation, drawer)) {
            assertTrue(key, TermuxPropertyConstants.TERMUX_APP_PROPERTIES_LIST.contains(key));
        }

        assertTrue((boolean) parse(characterInput, null));
        assertFalse((boolean) parse(characterInput, "false"));
        assertTrue((boolean) parse(toolbarInput, null));
        assertFalse((boolean) parse(toolbarInput, "false"));
        assertFalse((boolean) parse(keyboardNavigation, null));
        assertTrue((boolean) parse(keyboardNavigation, "true"));
        assertEquals("end", parse(drawer, null));
        assertEquals(TerminalSessionDrawerPosition.START,
            TerminalSessionDrawerPosition.fromInternalValue((String) parse(drawer, "START")));
        int logLevel = Logger.getLogLevel();
        Logger.setLogLevel(null, Logger.LOG_LEVEL_OFF);
        try {
            assertEquals("end", parse(drawer, "invalid"));
        } finally {
            Logger.setLogLevel(null, logLevel);
        }

        ExtraKeyButton[][] keys = new ExtraKeysInfo(
            (String) parse(TermuxPropertyConstants.KEY_EXTRA_KEYS, null),
            (String) parse(TermuxPropertyConstants.KEY_EXTRA_KEYS_STYLE, null),
            ExtraKeysConstants.CONTROL_CHARS_ALIASES).getMatrix();
        assertEquals(2, keys.length);
        assertEquals(6, keys[0].length);
        assertEquals(6, keys[1].length);
        assertEquals(ExtraKeysConstants.ACTION_DRAWER, keys[0][5].getKey());
        assertEquals(ExtraKeysConstants.ACTION_NEW_SESSION, keys[1][0].getKey());
        assertEquals(ExtraKeysConstants.ACTION_KEYBOARD, keys[1][5].getKey());
        assertEquals(ExtraKeysConstants.ACTION_TEXTBAR, keys[1][5].getPopup().getKey());
    }

    private static Object parse(String key, String value) {
        return TermuxSharedProperties.getInternalTermuxPropertyValueFromValue(null, key, value);
    }
}
