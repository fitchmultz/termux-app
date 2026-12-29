package android.util;

/** Stand-in for the Android SDK stub: DEFAULT skips non-base64 characters. */
public final class Base64 {
    public static final int DEFAULT = 0;

    private Base64() {}

    public static byte[] decode(String input, int flags) {
        return java.util.Base64.getMimeDecoder().decode(input);
    }
}
