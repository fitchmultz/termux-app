package com.termux.terminal;

import android.graphics.Color;

import java.util.Arrays;

/** Current terminal colors (if different from default). */
public final class TerminalColors {

    /** Static data - a bit ugly but ok for now. */
    public static final TerminalColorScheme COLOR_SCHEME = new TerminalColorScheme();

    /**
     * The current terminal colors, which are normally set from the color theme, but may be set dynamically with the OSC
     * 4 control sequence. Read-only for callers; use the methods below for changes so completed
     * frames retain their colors.
     */
    public int[] mCurrentColors = new int[TextStyle.NUM_INDEXED_COLORS];
    private long mPaletteVersion;
    private boolean mShared;
    private final int[] mAppliedDefaultColors = new int[TextStyle.NUM_INDEXED_COLORS];

    /** Create a new instance with default colors from the theme. */
    public TerminalColors() {
        reset();
    }

    public long getPaletteVersion() {
        return mPaletteVersion;
    }

    int[] snapshotPalette() {
        mShared = true;
        return mCurrentColors;
    }

    private void preparePaletteWrite() {
        if (mShared) {
            mCurrentColors = mCurrentColors.clone();
            mShared = false;
        }
    }

    private void setColor(int index, int color) {
        preparePaletteWrite();
        mCurrentColors[index] = color;
        mPaletteVersion++;
    }

    /** Reset a particular indexed color with the default color from the color theme. */
    public void reset(int index) {
        setColor(index, COLOR_SCHEME.mDefaultColors[index]);
    }

    /** Reset all indexed colors with the default color from the color theme. */
    public void reset() {
        if (mShared) {
            mCurrentColors = COLOR_SCHEME.mDefaultColors.clone();
            mShared = false;
        } else {
            System.arraycopy(COLOR_SCHEME.mDefaultColors, 0, mCurrentColors, 0, TextStyle.NUM_INDEXED_COLORS);
        }
        mPaletteVersion++;
        System.arraycopy(COLOR_SCHEME.mDefaultColors, 0, mAppliedDefaultColors, 0, TextStyle.NUM_INDEXED_COLORS);
    }

    /** Reset ANSI palette entries, preserving dynamic foreground, background, and cursor colors. */
    public void resetPalette() {
        preparePaletteWrite();
        int paletteSize = TextStyle.COLOR_INDEX_FOREGROUND;
        System.arraycopy(COLOR_SCHEME.mDefaultColors, 0, mCurrentColors, 0, paletteSize);
        System.arraycopy(COLOR_SCHEME.mDefaultColors, 0, mAppliedDefaultColors, 0, paletteSize);
        mPaletteVersion++;
    }

    /** Apply changed defaults without resetting application colors on unrelated activity recreation. */
    public boolean updateDefaultColors(boolean force) {
        if (!force && Arrays.equals(mAppliedDefaultColors, COLOR_SCHEME.mDefaultColors)) return false;
        boolean changed = !Arrays.equals(mCurrentColors, COLOR_SCHEME.mDefaultColors);
        reset();
        return changed;
    }

    private static int parseHexComponent(String c, int start, int length) {
        int value = 0;
        for (int i = 0; i < length; i++) {
            char ch = c.charAt(start + i);
            int digit;
            if (ch >= '0' && ch <= '9') digit = ch - '0';
            else if (ch >= 'a' && ch <= 'f') digit = ch - 'a' + 10;
            else if (ch >= 'A' && ch <= 'F') digit = ch - 'A' + 10;
            else return -1;
            value = (value << 4) | digit;
        }
        return value;
    }

    /**
     * Parse color according to http://manpages.ubuntu.com/manpages/intrepid/man3/XQueryColor.3.html
     * <p/>
     * Highest bit is set if successful, so return value is 0xFF${R}${G}${B}. Return 0 if failed.
     */
    static int parse(String c) {
        if (c == null || c.isEmpty()) return 0;
        int skipInitial, skipBetween;
        if (c.charAt(0) == '#') {
            // #RGB, #RRGGBB, #RRRGGGBBB or #RRRRGGGGBBBB. Most significant bits.
            skipInitial = 1;
            skipBetween = 0;
        } else if (c.startsWith("rgb:")) {
            // rgb:<red>/<green>/<blue> where <red>, <green>, <blue> := h | hh | hhh | hhhh. Scaled.
            skipInitial = 4;
            skipBetween = 1;
        } else {
            return 0;
        }
        int charsForColors = c.length() - skipInitial - 2 * skipBetween;
        if (charsForColors <= 0 || charsForColors % 3 != 0) return 0; // Empty or unequal lengths.
        int componentLength = charsForColors / 3;
        if (componentLength < 1 || componentLength > 4) return 0;
        if (skipBetween == 1 && (c.charAt(skipInitial + componentLength) != '/'
            || c.charAt(skipInitial + 2 * componentLength + 1) != '/')) {
            return 0;
        }

        int currentPosition = skipInitial;
        int rRaw = parseHexComponent(c, currentPosition, componentLength);
        currentPosition += componentLength + skipBetween;
        int gRaw = parseHexComponent(c, currentPosition, componentLength);
        currentPosition += componentLength + skipBetween;
        int bRaw = parseHexComponent(c, currentPosition, componentLength);
        if (rRaw < 0 || gRaw < 0 || bRaw < 0) return 0;

        int max = (1 << (componentLength * 4)) - 1;
        int r = (rRaw * 255 + max / 2) / max;
        int g = (gRaw * 255 + max / 2) / max;
        int b = (bRaw * 255 + max / 2) / max;
        return 0xFF << 24 | r << 16 | g << 8 | b;
    }

    /** Apply a valid color spec, returning true even if it matches the current color. */
    public boolean tryParseColor(int intoIndex, String textParameter) {
        int c = parse(textParameter);
        if (c == 0) return false;
        if (mCurrentColors[intoIndex] != c) setColor(intoIndex, c);
        return true;
    }

    /**
     * Get the perceived brightness of the color based on its RGB components.
     *
     * https://www.nbdtech.com/Blog/archive/2008/04/27/Calculating-the-Perceived-Brightness-of-a-Color.aspx
     * http://alienryderflex.com/hsp.html
     *
     * @param color The color code int.
     * @return Returns value between 0-255.
     */
    public static int getPerceivedBrightnessOfColor(int color) {
        return (int)
            Math.floor(Math.sqrt(
                Math.pow(Color.red(color), 2) * 0.241 +
                    Math.pow(Color.green(color), 2) * 0.691 +
                    Math.pow(Color.blue(color), 2) * 0.068
            ));
    }

}
