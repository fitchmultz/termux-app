package com.termux.shared.android;

import android.content.Context;
import android.provider.Settings;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.logger.Logger;

public class SettingsProviderUtils {

    private static final String LOG_TAG = "SettingsProviderUtils";

    /** The namespaces for {@link Settings} provider. */
    public enum SettingNamespace {
        /** The {@link Settings.Global} namespace */
        GLOBAL,

        /** The {@link Settings.Secure} namespace */
        SECURE,

        /** The {@link Settings.System} namespace */
        SYSTEM
    }

    /** The type of values for {@link Settings} provider. */
    public enum SettingType {
        FLOAT,
        INT,
        LONG,
        STRING,
        URI
    }

    /**
     * Get settings key value from {@link SettingNamespace} namespace and of {@link SettingType} type.
     *
     * @param context The {@link Context} for operations.
     * @param namespace The {@link SettingNamespace} in which to get key value from.
     * @param type The {@link SettingType} for the key.
     * @param key The {@link String} name for key.
     * @param def The {@link Object} default value for key.
     * @return Returns the key value, or {@code def} if unavailable.
     */
    @Nullable
    public static Object getSettingsValue(@NonNull Context context, @NonNull SettingNamespace namespace,
                                          @NonNull SettingType type, @NonNull String key, @Nullable Object def) {
        try {
            Object value = null;
            switch (namespace) {
                case GLOBAL:
                    value = switch (type) {
                        case FLOAT -> Settings.Global.getFloat(context.getContentResolver(), key);
                        case INT -> Settings.Global.getInt(context.getContentResolver(), key);
                        case LONG -> Settings.Global.getLong(context.getContentResolver(), key);
                        case STRING -> Settings.Global.getString(context.getContentResolver(), key);
                        case URI -> Settings.Global.getUriFor(key);
                    };
                    break;
                case SECURE:
                    value = switch (type) {
                        case FLOAT -> Settings.Secure.getFloat(context.getContentResolver(), key);
                        case INT -> Settings.Secure.getInt(context.getContentResolver(), key);
                        case LONG -> Settings.Secure.getLong(context.getContentResolver(), key);
                        case STRING -> Settings.Secure.getString(context.getContentResolver(), key);
                        case URI -> Settings.Secure.getUriFor(key);
                    };
                    break;
                case SYSTEM:
                    value = switch (type) {
                        case FLOAT -> Settings.System.getFloat(context.getContentResolver(), key);
                        case INT -> Settings.System.getInt(context.getContentResolver(), key);
                        case LONG -> Settings.System.getLong(context.getContentResolver(), key);
                        case STRING -> Settings.System.getString(context.getContentResolver(), key);
                        case URI -> Settings.System.getUriFor(key);
                    };
                    break;
            }
            return value == null ? def : value;
        } catch (Settings.SettingNotFoundException e) {
            // Ignore
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Failed to get \"" + key + "\" key value from settings \"" +
                namespace + "\" namespace of type \"" + type + "\": " + e.getMessage());
        }
        return def;
    }

}
