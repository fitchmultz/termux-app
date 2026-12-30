package android.os;

import java.util.Objects;

/** Stand-in for the Android SDK stub: enqueue and cancel messages without a background thread. */
public class Handler {
    private final Looper looper;

    public Handler(Looper looper) {
        this.looper = Objects.requireNonNull(looper);
    }

    public final Looper getLooper() {
        return looper;
    }

    public final boolean sendEmptyMessage(int what) {
        return sendEmptyMessageDelayed(what, 0);
    }

    public final boolean sendEmptyMessageDelayed(int what, long delayMillis) {
        Message message = new Message();
        message.what = what;
        looper.enqueue(this, message, delayMillis);
        return true;
    }

    public final void removeMessages(int what) {
        looper.remove(this, what);
    }

    public void handleMessage(Message message) {}
}
