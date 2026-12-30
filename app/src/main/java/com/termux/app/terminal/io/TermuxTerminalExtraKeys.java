package com.termux.app.terminal.io;

import android.text.Editable;
import android.view.KeyEvent;
import android.view.View;
import android.widget.EditText;

import androidx.annotation.NonNull;
import androidx.drawerlayout.widget.DrawerLayout;

import com.google.android.material.button.MaterialButton;
import com.termux.app.TermuxActivity;
import com.termux.app.terminal.TermuxTerminalSessionActivityClient;
import com.termux.app.terminal.TermuxTerminalViewClient;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.extrakeys.ExtraKeyButton;
import com.termux.shared.termux.extrakeys.ExtraKeysConstants;
import com.termux.shared.termux.extrakeys.ExtraKeysInfo;
import com.termux.shared.termux.extrakeys.ExtraKeysView;
import com.termux.shared.termux.extrakeys.SpecialButton;
import com.termux.shared.termux.settings.properties.TermuxPropertyConstants;
import com.termux.shared.termux.settings.properties.TermuxSharedProperties;
import com.termux.shared.termux.terminal.io.TerminalExtraKeys;
import com.termux.view.TerminalView;

import org.json.JSONArray;
import org.json.JSONException;

public class TermuxTerminalExtraKeys extends TerminalExtraKeys {

    public static final String ACTION_FOCUS_PAIRED = "FOCUS_PAIRED";
    private ExtraKeysInfo mExtraKeysInfo;
    private boolean adaptiveLayout;
    private String layoutJson;
    private boolean appLayout;

    final TermuxActivity mActivity;
    final TermuxTerminalViewClient mTermuxTerminalViewClient;
    final TermuxTerminalSessionActivityClient mTermuxTerminalSessionActivityClient;

    private static final String LOG_TAG = "TermuxTerminalExtraKeys";

    public TermuxTerminalExtraKeys(TermuxActivity activity, @NonNull TerminalView terminalView,
                                   TermuxTerminalViewClient termuxTerminalViewClient,
                                   TermuxTerminalSessionActivityClient termuxTerminalSessionActivityClient) {
        super(terminalView);

        mActivity = activity;
        mTermuxTerminalViewClient = termuxTerminalViewClient;
        mTermuxTerminalSessionActivityClient = termuxTerminalSessionActivityClient;

        setExtraKeys();
    }


    /**
     * Set the terminal extra keys and style.
     */
    private void setExtraKeys() {
        mExtraKeysInfo = null;

        try {
            // The mMap stores the extra key and style string values while loading properties
            // Check {@link #getExtraKeysInternalPropertyValueFromValue(String)} and
            // {@link #getExtraKeysStyleInternalPropertyValueFromValue(String)}
            String extrakeys = (String) mActivity.getProperties().getInternalPropertyValue(TermuxPropertyConstants.KEY_EXTRA_KEYS, true);
            String savedLayout = ExtraKeysLayout.saved(mActivity);
            appLayout = savedLayout != null;
            if (appLayout) extrakeys = savedLayout;
            layoutJson = extrakeys;
            String extraKeysStyle = (String) mActivity.getProperties().getInternalPropertyValue(TermuxPropertyConstants.KEY_EXTRA_KEYS_STYLE, true);

            ExtraKeysConstants.ExtraKeyDisplayMap extraKeyDisplayMap = ExtraKeysInfo.getCharDisplayMapForStyle(extraKeysStyle);
            if (ExtraKeysConstants.EXTRA_KEY_DISPLAY_MAPS.DEFAULT_CHAR_DISPLAY.equals(extraKeyDisplayMap) && !TermuxPropertyConstants.DEFAULT_IVALUE_EXTRA_KEYS_STYLE.equals(extraKeysStyle)) {
                Logger.logError(TermuxSharedProperties.LOG_TAG, "The style \"" + extraKeysStyle + "\" for the key \"" + TermuxPropertyConstants.KEY_EXTRA_KEYS_STYLE + "\" is invalid. Using default style instead.");
                extraKeysStyle = TermuxPropertyConstants.DEFAULT_IVALUE_EXTRA_KEYS_STYLE;
            }

            mExtraKeysInfo = new ExtraKeysInfo(extrakeys, extraKeysStyle, ExtraKeysConstants.CONTROL_CHARS_ALIASES);
            adaptiveLayout = appLayout || new JSONArray(extrakeys).toString().equals(
                new JSONArray(TermuxPropertyConstants.DEFAULT_IVALUE_EXTRA_KEYS).toString());
        } catch (JSONException e) {
            Logger.showToast(mActivity, "Could not load and set the \"" + TermuxPropertyConstants.KEY_EXTRA_KEYS + "\" property from the properties file: " + e.toString(), true);
            Logger.logStackTraceWithMessage(LOG_TAG, "Could not load and set the \"" + TermuxPropertyConstants.KEY_EXTRA_KEYS + "\" property from the properties file: ", e);

            try {
                mExtraKeysInfo = new ExtraKeysInfo(TermuxPropertyConstants.DEFAULT_IVALUE_EXTRA_KEYS, TermuxPropertyConstants.DEFAULT_IVALUE_EXTRA_KEYS_STYLE, ExtraKeysConstants.CONTROL_CHARS_ALIASES);
                adaptiveLayout = true;
            } catch (JSONException e2) {
                Logger.showToast(mActivity, "Can't create default extra keys",true);
                Logger.logStackTraceWithMessage(LOG_TAG, "Could create default extra keys: ", e);
                mExtraKeysInfo = null;
            }
        }
    }

    public boolean isLayoutCurrent() {
        String fileLayout = (String) mActivity.getProperties().getInternalPropertyValue(TermuxPropertyConstants.KEY_EXTRA_KEYS, true);
        return appLayout == (ExtraKeysLayout.saved(mActivity) != null)
            && java.util.Objects.equals(layoutJson, ExtraKeysLayout.effective(mActivity, fileLayout));
    }

    public boolean isAdaptiveLayout() { return adaptiveLayout; }

    public ExtraKeysInfo getExtraKeysInfo() {
        return mExtraKeysInfo;
    }

    /** Repeats and latched modifiers belong to the input target that started them. */
    public void onComposeFocusChanged() {
        ExtraKeysView keys = mActivity.getExtraKeysView();
        if (keys == null) return;
        keys.stopScheduledExecutors();
        for (SpecialButton key : keys.getSpecialButtons().keySet()) {
            keys.readSpecialButton(key, true);
            if (Boolean.TRUE.equals(keys.readSpecialButton(key, false))) {
                // Long-press locks survive a read. Reset their state and styling together.
                keys.setSpecialButtons(keys.getDefaultSpecialButtons(keys));
                keys.reload(mExtraKeysInfo);
                break;
            }
        }
    }

    @Override
    public void onExtraKeyButtonClick(View view, ExtraKeyButton info, MaterialButton button) {
        if (info.isMacro() && mActivity.getFocusedComposeEditor() != null) {
            // Handle the navigation shortcuts as actions, never as a stream of synthetic PTY keys.
            switch (info.getKey()) {
                case "CTRL ALT DOWN" -> mTermuxTerminalSessionActivityClient.switchToSession(true);
                case "CTRL ALT UP" -> mTermuxTerminalSessionActivityClient.switchToSession(false);
                case "CTRL ALT TAB" -> mActivity.getTerminalPanes().focusPairedPane();
            }
            return;
        }
        super.onExtraKeyButtonClick(view, info, button);
    }

    private void editDraft(EditText editor, String key) {
        switch (key) {
            case ExtraKeysConstants.ACTION_PASTE -> {
                if (mTermuxTerminalViewClient != null) mTermuxTerminalViewClient.flushPendingCopy();
                editor.onTextContextMenuItem(android.R.id.pasteAsPlainText);
            }
            case "ENTER", "TAB" -> {
                Editable text = editor.getText();
                if (text == null) return;
                int len = text.length();
                int start = editor.getSelectionStart(), end = editor.getSelectionEnd();
                int from = (start >= 0 && end >= 0) ? Math.min(Math.min(start, end), len) : len;
                int to = (start >= 0 && end >= 0) ? Math.min(Math.max(start, end), len) : len;
                text.replace(from, to, key.equals("ENTER") ? "\n" : "\t");
            }
            case "BACKSPACE", "BKSP", "DEL", "LEFT", "RIGHT", "UP", "DOWN", "HOME", "END", "PGUP", "PGDN", "SPACE" -> {
                int code = ExtraKeysConstants.PRIMARY_KEY_CODES_FOR_STRINGS.get(key.equals("BACKSPACE") ? "BKSP" : key);
                editor.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, code));
                editor.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, code));
            }
            default -> {
                if (!ExtraKeysConstants.PRIMARY_KEY_CODES_FOR_STRINGS.containsKey(key)) {
                    int start = editor.getSelectionStart(), end = editor.getSelectionEnd();
                    if (start >= 0 && end >= 0) {
                        editor.getText().replace(Math.min(start, end), Math.max(start, end), key);
                    }
                }
            }
        }
    }

    @Override
    public void onTerminalExtraKeyButtonClick(View view, String key, boolean ctrlDown, boolean altDown, boolean shiftDown, boolean fnDown) {
        EditText editor = mActivity.getFocusedComposeEditor();
        if (ACTION_FOCUS_PAIRED.equals(key)) {
            mActivity.getTerminalPanes().focusPairedPane();
        } else if (ExtraKeysConstants.ACTION_NEW_SESSION.equals(key)) {
            mTermuxTerminalSessionActivityClient.addNewSession(false, null);
        } else if (ExtraKeysConstants.ACTION_KEYBOARD.equals(key)) {
            if(mTermuxTerminalViewClient != null)
                mTermuxTerminalViewClient.onToggleSoftKeyboardRequest();
        } else if (ExtraKeysConstants.ACTION_DRAWER.equals(key)) {
            DrawerLayout drawerLayout = mTermuxTerminalViewClient.getActivity().getDrawer();
            int drawerGravity = mActivity.getTerminalSessionDrawerGravity();
            if (drawerLayout.isDrawerOpen(drawerGravity))
                drawerLayout.closeDrawer(drawerGravity);
            else
                drawerLayout.openDrawer(drawerGravity);
        } else if (ExtraKeysConstants.ACTION_TEXTBAR.equals(key)) {
            mActivity.toggleTerminalToolbarTextInput();
        } else if (ExtraKeysConstants.ACTION_SCROLL.equals(key)) {
            TerminalView terminalView = mTermuxTerminalViewClient != null
                ? mTermuxTerminalViewClient.getActivity().getTerminalView()
                : mActivity.getTerminalView();
            if (terminalView != null && terminalView.mEmulator != null)
                terminalView.mEmulator.toggleAutoScrollDisabled();
        } else if (editor != null) {
            if (!ctrlDown && !altDown && !fnDown) editDraft(editor, key);
        } else if (ExtraKeysConstants.ACTION_PASTE.equals(key)) {
            if(mTermuxTerminalSessionActivityClient != null)
                mTermuxTerminalSessionActivityClient.onPasteTextFromClipboard(null);
        } else {
            super.onTerminalExtraKeyButtonClick(view, key, ctrlDown, altDown, shiftDown, fnDown);
        }
    }

}
