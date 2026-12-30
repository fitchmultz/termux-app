package android.util;

import java.util.logging.Level;
import java.util.logging.Logger;

/** Stand-in for the Android SDK stub: fallback terminal logs go to the JVM logger. */
public final class Log {
    private Log() {}

    public static int e(String tag, String message) {
        return log(Level.SEVERE, tag, message);
    }

    public static int w(String tag, String message) {
        return log(Level.WARNING, tag, message);
    }

    public static int i(String tag, String message) {
        return log(Level.INFO, tag, message);
    }

    public static int d(String tag, String message) {
        return log(Level.FINE, tag, message);
    }

    public static int v(String tag, String message) {
        return log(Level.FINER, tag, message);
    }

    private static int log(Level level, String tag, String message) {
        Logger logger = Logger.getLogger(tag);
        if (!logger.isLoggable(level)) return 0;
        String text = String.valueOf(message);
        logger.log(level, text);
        return text.length();
    }
}
