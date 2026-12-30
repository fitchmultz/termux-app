package com.termux.shared.termux.extrakeys;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

public final class ExtraKeyButton {

    /** The key name for the name of the extra key if using a dict to define the extra key. {key: name, ...} */
    public static final String KEY_KEY_NAME = "key";

    /** The key name for the macro value of the extra key if using a dict to define the extra key. {macro: value, ...} */
    public static final String KEY_MACRO = "macro";

    /** The key name for the alternate display name of the extra key if using a dict to define the extra key. {display: name, ...} */
    public static final String KEY_DISPLAY_NAME = "display";

    /** The key name for the nested dict to define popup extra key info if using a dict to define the extra key. {popup: {key: name, ...}, ...} */
    public static final String KEY_POPUP = "popup";


    /**
     * The key that will be sent to the terminal, either a control character, like defined in
     * {@link ExtraKeysConstants#PRIMARY_KEY_CODES_FOR_STRINGS} (LEFT, RIGHT, PGUP...) or some text.
     */
    private final String key;

    /**
     * If the key is a macro, i.e. a sequence of keys separated by space.
     */
    private final boolean macro;

    /**
     * The text that will be displayed on the button.
     */
    private final String display;
    private final boolean customDisplay;

    /**
     * The {@link ExtraKeyButton} containing the information of the popup button (triggered by swipe up).
     */
    @Nullable
    private final ExtraKeyButton popup;


    /**
     * Initialize a {@link ExtraKeyButton}.
     *
     * @param config The {@link JSONObject} containing the info to create the {@link ExtraKeyButton}.
     * @param extraKeyDisplayMap The {@link ExtraKeysConstants.ExtraKeyDisplayMap} that defines the
     *                           display text mapping for the keys if a custom value is not defined
     *                           by {@link #KEY_DISPLAY_NAME}.
     * @param extraKeyAliasMap The {@link ExtraKeysConstants.ExtraKeyDisplayMap} that defines the
     *                           aliases for the actual key names.
     */
    public ExtraKeyButton(@NonNull JSONObject config,
                          @NonNull ExtraKeysConstants.ExtraKeyDisplayMap extraKeyDisplayMap,
                          @NonNull ExtraKeysConstants.ExtraKeyDisplayMap extraKeyAliasMap) throws JSONException {
        this(config, null, extraKeyDisplayMap, extraKeyAliasMap);
    }

    /**
     * Initialize a {@link ExtraKeyButton}.
     *
     * @param config The {@link JSONObject} containing the info to create the {@link ExtraKeyButton}.
     * @param popup The {@link ExtraKeyButton} optional {@link #popup} button.
     * @param extraKeyDisplayMap The {@link ExtraKeysConstants.ExtraKeyDisplayMap} that defines the
     *                           display text mapping for the keys if a custom value is not defined
     *                           by {@link #KEY_DISPLAY_NAME}.
     * @param extraKeyAliasMap The {@link ExtraKeysConstants.ExtraKeyDisplayMap} that defines the
     *                           aliases for the actual key names.
     */
    public ExtraKeyButton(@NonNull JSONObject config, @Nullable ExtraKeyButton popup,
                          @NonNull ExtraKeysConstants.ExtraKeyDisplayMap extraKeyDisplayMap,
                          @NonNull ExtraKeysConstants.ExtraKeyDisplayMap extraKeyAliasMap) throws JSONException {
        String keyFromConfig = getStringFromJson(config, KEY_KEY_NAME);
        String macroFromConfig = getStringFromJson(config, KEY_MACRO);
        String[] keys;
        if (keyFromConfig != null && macroFromConfig != null) {
            throw new JSONException("Both key and macro can't be set for the same key. key: \"" + keyFromConfig + "\", macro: \"" + macroFromConfig + "\"");
        } else if (keyFromConfig != null) {
            if (keyFromConfig.trim().isEmpty()) {
                throw new JSONException("Key value cannot be empty or whitespace-only");
            }
            keys = new String[]{replaceAlias(extraKeyAliasMap, keyFromConfig)};
            this.macro = false;
        } else if (macroFromConfig != null) {
            String trimmedMacro = macroFromConfig.trim();
            if (trimmedMacro.isEmpty()) {
                throw new JSONException("Macro value cannot be empty or whitespace-only");
            }
            keys = parseMacroTokens(trimmedMacro, extraKeyAliasMap);
            this.macro = true;
        } else {
            throw new JSONException("All keys have to specify either key or macro");
        }

        this.key = String.join(" ", keys);

        String displayFromConfig = getStringFromJson(config, KEY_DISPLAY_NAME);
        customDisplay = displayFromConfig != null;
        if (displayFromConfig != null) {
            this.display = displayFromConfig;
        } else {
            this.display = Arrays.stream(keys)
                .map(key -> extraKeyDisplayMap.get(key, key))
                .collect(Collectors.joining(" "));
        }

        this.popup = popup;
    }

    private static String[] parseMacroTokens(@NonNull String trimmedMacro,
                                             @NonNull ExtraKeysConstants.ExtraKeyDisplayMap extraKeyAliasMap) {
        String[] rawTokens = trimmedMacro.split("\\s+");
        int maxAliasWords = 1;
        for (String alias : extraKeyAliasMap.keySet()) {
            if (alias != null && alias.indexOf(' ') >= 0) {
                int words = alias.trim().split("\\s+").length;
                if (words > maxAliasWords) maxAliasWords = words;
            }
        }

        List<String> resolved = new ArrayList<>(rawTokens.length);
        int i = 0;
        while (i < rawTokens.length) {
            String matchedValue = null;
            int matchedLen = 1;
            int maxLen = Math.min(maxAliasWords, rawTokens.length - i);
            for (int len = maxLen; len >= 2; len--) {
                StringBuilder candidate = new StringBuilder(rawTokens[i]);
                for (int j = 1; j < len; j++) {
                    candidate.append(' ').append(rawTokens[i + j]);
                }
                String keyCandidate = candidate.toString();
                if (extraKeyAliasMap.containsKey(keyCandidate)) {
                    matchedValue = extraKeyAliasMap.get(keyCandidate);
                    matchedLen = len;
                    break;
                }
            }
            if (matchedValue != null) {
                resolved.add(matchedValue);
                i += matchedLen;
            } else {
                resolved.add(replaceAlias(extraKeyAliasMap, rawTokens[i]));
                i++;
            }
        }
        return resolved.toArray(new String[0]);
    }

    public String getStringFromJson(@NonNull JSONObject config, @NonNull String key) {
        try {
            if (config.isNull(key)) return null;
            return config.getString(key);
        } catch (JSONException e) {
            return null;
        }
    }

    /** Get {@link #key}. */
    public String getKey() {
        return key;
    }

    /** Check whether a {@link #macro} is defined or not. */
    public boolean isMacro() {
        return macro;
    }

    /** Get {@link #display}. */
    public boolean hasCustomDisplay() { return customDisplay; }

    public String getDisplay() {
        return display;
    }

    /** Get {@link #popup}. */
    @Nullable
    public ExtraKeyButton getPopup() {
        return popup;
    }

    /**
     * Replace the alias with its actual key name if found in extraKeyAliasMap.
     */
    public static String replaceAlias(@NonNull ExtraKeysConstants.ExtraKeyDisplayMap extraKeyAliasMap, String key) {
        return extraKeyAliasMap.get(key, key);
    }

}
