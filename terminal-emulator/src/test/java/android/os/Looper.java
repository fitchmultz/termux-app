package android.os;

import java.util.Comparator;
import java.util.PriorityQueue;

/** Each runner thread has a test main queue whose virtual clock advances explicitly. */
public final class Looper {
    private static final ThreadLocal<Looper> MAIN = new ThreadLocal<>();
    private final Thread owner = Thread.currentThread();
    private final PriorityQueue<PendingMessage> queue = new PriorityQueue<>(
        Comparator.comparingLong(PendingMessage::due).thenComparingLong(PendingMessage::sequence));
    private long now;
    private long sequence;

    private Looper() {}

    public static Looper getMainLooper() {
        Looper looper = MAIN.get();
        if (looper == null) {
            looper = new Looper();
            MAIN.set(looper);
        }
        return looper;
    }

    public static Looper myLooper() {
        return MAIN.get();
    }

    public static void clearTestLooper() {
        MAIN.remove();
    }

    synchronized void enqueue(Handler target, Message message, long delayMillis) {
        queue.add(new PendingMessage(target, message, now + Math.max(0, delayMillis), sequence++));
    }

    synchronized void remove(Handler target, int what) {
        queue.removeIf(pending -> pending.target() == target && pending.message().what == what);
    }

    public void advanceTimeBy(long millis) {
        if (Thread.currentThread() != owner) throw new IllegalStateException("Not on the test main thread");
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
