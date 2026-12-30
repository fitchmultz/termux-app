package android.graphics;

/** Stand-in for the Android SDK stub: extract and pack sRGB color-int components. */
public final class Color {
    private Color() {}

    public static int red(int color) {
        return (color >>> 16) & 0xff;
    }

    public static int green(int color) {
        return (color >>> 8) & 0xff;
    }

    public static int blue(int color) {
        return color & 0xff;
    }

    public static int rgb(int red, int green, int blue) {
        return argb(0xff, red, green, blue);
    }

    public static int argb(int alpha, int red, int green, int blue) {
        return (alpha << 24) | (red << 16) | (green << 8) | blue;
    }
}
