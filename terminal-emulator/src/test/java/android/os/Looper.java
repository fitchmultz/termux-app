package android.os;

import java.util.Comparator;
import java.util.PriorityQueue;

/** Stand-in for the Android SDK stub: tests advance the main queue's virtual clock explicitly. */
public final class Looper {
    private static final Looper MAIN = new Looper();
    private static final Thread MAIN_THREAD = Thread.currentThread();
    private final PriorityQueue<PendingMessage> queue = new PriorityQueue<>(
        Comparator.comparingLong(PendingMessage::due).thenComparingLong(PendingMessage::sequence));
    private long now;
    private long sequence;

    private Looper() {}

    public static Looper getMainLooper() {
        return MAIN;
    }

    public static Looper myLooper() {
        return Thread.currentThread() == MAIN_THREAD ? MAIN : null;
    }

    synchronized void enqueue(Handler target, Message message, long delayMillis) {
        queue.add(new PendingMessage(target, message, now + Math.max(0, delayMillis), sequence++));
    }

    synchronized void remove(Handler target, int what) {
        queue.removeIf(pending -> pending.target() == target && pending.message().what == what);
    }

    public void advanceTimeBy(long millis) {
        if (Thread.currentThread() != MAIN_THREAD) throw new IllegalStateException("Not on the test main thread");
        if (millis < 0) throw new IllegalArgumentException("Time cannot move backwards");
        long end = now + millis;
        while (true) {
            PendingMessage pending;
            synchronized (this) {
                pending = queue.peek();
                if (pending == null || pending.due() > end) {
                    now = end;
                    return;
                }
                queue.remove();
                now = pending.due();
            }
            pending.target().handleMessage(pending.message());
        }
    }

    private record PendingMessage(Handler target, Message message, long due, long sequence) {}
}
