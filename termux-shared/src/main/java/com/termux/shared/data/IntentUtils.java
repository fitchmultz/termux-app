package com.termux.shared.data;

import android.content.Intent;
import android.os.Bundle;
import android.os.Parcelable;

import androidx.annotation.NonNull;

import java.util.Arrays;
import java.util.IdentityHashMap;

public class IntentUtils {

    private static final int MAX_BUNDLE_DEPTH = 16;
    private static final int MAX_BUNDLE_LOG_ENTRIES = 256;
    private static final String UNAVAILABLE = "<unavailable>";


    /**
     * Get a {@link String} extra from an {@link Intent} if its not {@code null} or empty.
     *
     * @param intent The {@link Intent} to get the extra from.
     * @param key The {@link String} key name.
     * @param def The default value if extra is not set.
     * @param throwExceptionIfNotSet If set to {@code true}, then an exception will be thrown if extra
     *                               is not set.
     * @return Returns the {@link String} extra if set, otherwise {@code null}.
     */
    public static String getStringExtraIfSet(@NonNull Intent intent, String key, String def, boolean throwExceptionIfNotSet) throws Exception {
        String value = getStringExtraIfSet(intent, key, def);
        if (value == null && throwExceptionIfNotSet)
            throw new Exception("The \"" + key + "\" key string value is null or empty");
        return value;
    }

    /**
     * Get a {@link String} extra from an {@link Intent} if its not {@code null} or empty.
     *
     * @param intent The {@link Intent} to get the extra from.
     * @param key The {@link String} key name.
     * @param def The default value if extra is not set.
     * @return Returns the {@link String} extra if set, otherwise {@code null}.
     */
    public static String getStringExtraIfSet(@NonNull Intent intent, String key, String def) {
        try {
            String value = intent.getStringExtra(key);
            if (value != null && !value.isEmpty()) return value;
        } catch (RuntimeException ignored) {
            // Unparceling malformed or unknown values can fail even for a String lookup.
        }
        return def != null && !def.isEmpty() ? def : null;
    }

    /**
     * Get an {@link Integer} from an {@link Intent} stored as a {@link String} extra if its not
     * {@code null} or empty.
     *
     * @param intent The {@link Intent} to get the extra from.
     * @param key The {@link String} key name.
     * @param def The default value if extra is not set.
     * @return Returns the {@link Integer} extra if set, otherwise {@code null}.
     */
    public static Integer getIntegerExtraIfSet(@NonNull Intent intent, String key, Integer def) {
        try {
            String value = intent.getStringExtra(key);
            if (value == null || value.isEmpty()) {
                return def;
            }

            return Integer.parseInt(value);
        }
        catch (Exception e) {
            return def;
        }
    }



    /**
     * Get a {@link String[]} extra from an {@link Intent} if its not {@code null} or empty.
     *
     * @param intent The {@link Intent} to get the extra from.
     * @param key The {@link String} key name.
     * @param def The default value if extra is not set.
     * @param throwExceptionIfNotSet If set to {@code true}, then an exception will be thrown if extra
     *                               is not set.
     * @return Returns the {@link String[]} extra if set, otherwise {@code null}.
     */
    public static String[] getStringArrayExtraIfSet(@NonNull Intent intent, String key, String[] def, boolean throwExceptionIfNotSet) throws Exception {
        String[] value = getStringArrayExtraIfSet(intent, key, def);
        if (value == null && throwExceptionIfNotSet)
            throw new Exception("The \"" + key + "\" key string array is null or empty");
        return value;
    }

    /**
     * Get a {@link String[]} extra from an {@link Intent} if its not {@code null} or empty.
     *
     * @param intent The {@link Intent} to get the extra from.
     * @param key The {@link String} key name.
     * @param def The default value if extra is not set.
     * @return Returns the {@link String[]} extra if set, otherwise {@code null}.
     */
    public static String[] getStringArrayExtraIfSet(Intent intent, String key, String[] def) {
        if (intent != null) {
            try {
                String[] value = intent.getStringArrayExtra(key);
                if (value != null && value.length != 0) return value;
            } catch (RuntimeException ignored) {
                // Treat malformed extras as unset.
            }
        }
        return def != null && def.length != 0 ? def : null;
    }

    public static String getIntentString(Intent intent) {
        if (intent == null) return null;

        String description;
        try {
            description = intent.toString();
        } catch (RuntimeException | StackOverflowError | AssertionError ignored) {
            description = "Intent[" + UNAVAILABLE + "]";
        }
        try {
            return description + "\n" + getBundleString(intent.getExtras());
        } catch (RuntimeException | StackOverflowError ignored) {
            return description + "\nBundle[" + UNAVAILABLE + "]";
        }
    }

    public static String getBundleString(Bundle bundle) {
        return getBundleString(bundle, new BundleLogState());
    }

    private static final class BundleLogState {
        final IdentityHashMap<Bundle, Boolean> activeBundles = new IdentityHashMap<>();
        int remainingEntries = MAX_BUNDLE_LOG_ENTRIES;
    }

    private static String getBundleString(Bundle bundle, BundleLogState state) {
        if (bundle == null) return "Bundle[]";
        if (state.activeBundles.containsKey(bundle)) return "Bundle[<cycle>]";
        if (state.activeBundles.size() >= MAX_BUNDLE_DEPTH) return "Bundle[<depth limit>]";
        if (state.remainingEntries == 0) return "Bundle[<entry limit>]";

        state.activeBundles.put(bundle, true);
        try {
            StringBuilder result = new StringBuilder("Bundle[");
            for (String key : bundle.keySet()) {
                // Count repeated visits too: a shallow DAG can represent millions of paths.
                if (state.remainingEntries == 0) {
                    result.append("\n<entry limit>");
                    break;
                }
                state.remainingEntries--;
                result.append("\n").append(key).append(": `");
                try {
                    // Diagnostic extras can contain any type; Bundle has no untyped replacement.
                    @SuppressWarnings("deprecation") Object value = bundle.get(key);
                    result.append(switch (value) {
                        case null -> "null";
                        case int[] values -> Arrays.toString(values);
                        case byte[] values -> Arrays.toString(values);
                        case boolean[] values -> Arrays.toString(values);
                        case short[] values -> Arrays.toString(values);
                        case long[] values -> Arrays.toString(values);
                        case float[] values -> Arrays.toString(values);
                        case double[] values -> Arrays.toString(values);
                        case String[] values -> Arrays.toString(values);
                        case CharSequence[] values -> Arrays.toString(values);
                        case Parcelable[] values -> Arrays.toString(values);
                        case Bundle nested -> getBundleString(nested, state);
                        case Object other -> other.toString();
                    });
                } catch (RuntimeException | StackOverflowError | AssertionError ignored) {
                    result.append(UNAVAILABLE);
                }
                result.append("`");
            }
            if (result.length() > "Bundle[".length()) result.append("\n");
            return result.append("]").toString();
        } catch (RuntimeException | StackOverflowError ignored) {
            return "Bundle[" + UNAVAILABLE + "]";
        } finally {
            state.activeBundles.remove(bundle);
        }
    }
}
