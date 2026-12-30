package android.os;

/** Stand-in for the Android SDK stub: uptime is monotonic and independent of wall time. */
public final class SystemClock {
    private static final long START_NANOS = System.nanoTime();

    private SystemClock() {}

    public static long uptimeMillis() {
        return (System.nanoTime() - START_NANOS) / 1_000_000L;
    }
}
