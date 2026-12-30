package com.termux.app.fragments.settings.termux;

import android.content.Context;

import androidx.annotation.Nullable;
import androidx.preference.PreferenceDataStore;

import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;

class TerminalIOPreferencesDataStore extends PreferenceDataStore {

    final Context mContext;
    private final TermuxAppSharedPreferences mPreferences;

    TerminalIOPreferencesDataStore(Context context) {
        this(context, TermuxAppSharedPreferences.build(
            context.getApplicationContext() != null ? context.getApplicationContext() : context));
    }

    TerminalIOPreferencesDataStore(Context context, @Nullable TermuxAppSharedPreferences preferences) {
        Context appContext = context.getApplicationContext();
        mContext = appContext != null ? appContext : context;
        mPreferences = preferences;
    }

    @Override
    public void putBoolean(String key, boolean value) {
        if (mPreferences == null || key == null) return;

        switch (key) {
            case "soft_keyboard_enabled":
                mPreferences.setSoftKeyboardEnabled(value);
                break;
            case "soft_keyboard_enabled_only_if_no_hardware":
                mPreferences.setSoftKeyboardEnabledOnlyIfNoHardware(value);
                break;
            case "ime_composing_enabled":
                mPreferences.setImeComposingEnabled(value);
                break;
            default:
                break;
        }
    }

    @Override
    public boolean getBoolean(String key, boolean defValue) {
        if (mPreferences == null || key == null) return defValue;

        switch (key) {
            case "soft_keyboard_enabled":
                return mPreferences.isSoftKeyboardEnabled();
            case "soft_keyboard_enabled_only_if_no_hardware":
                return mPreferences.isSoftKeyboardEnabledOnlyIfNoHardware();
            case "ime_composing_enabled":
                return mPreferences.isImeComposingEnabled();
            default:
                return defValue;
        }
    }

}
