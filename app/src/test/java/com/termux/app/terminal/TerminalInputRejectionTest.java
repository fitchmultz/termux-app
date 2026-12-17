package com.termux.app.terminal;

import android.os.Looper;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.terminal.TerminalSession;

import org.junit.Test;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowToast;
import org.robolectric.util.ReflectionHelpers;

import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** Actual session callback to visible Activity toast, with fake sessions and no native PTY. */
@LooperMode(LooperMode.Mode.PAUSED)
public class TerminalInputRejectionTest extends KeyboardNavigationFixture {
    @Test public void fullAndClosedRejectionsIdentifyOriginalSessionWithoutPayloadOrRerouting() throws Exception {
        TerminalSession first = session("one"), second = session("two");
        ActivityController<TermuxActivity> controller = start();
        ExecutorService producer = Executors.newSingleThreadExecutor();
        try {
            TermuxActivity activity = controller.get();
            TermuxTerminalSessionActivityClient ui = new TermuxTerminalSessionActivityClient(activity);
            ui.setCurrentSession(second);
            first.updateTerminalSessionClient(ui);
            TestActivities.size(activity.findViewById(R.id.activity_termux_root_view), 900, 650);
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
            assertSame(second, activity.getCurrentSession());
            int capacity = ReflectionHelpers.getStaticField(TerminalSession.class, "MAX_PENDING_INPUT_BYTES");
            byte[] pending = new byte[capacity];
            assertTrue(first.tryWrite(pending, 0, pending.length));
            ShadowToast.reset();
            assertFalse(producer.submit(() -> first.tryWrite("PRIVATE_REJECTED_TEXT")).get(5, TimeUnit.SECONDS));
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            String full = String.valueOf(ShadowToast.getTextOfLatestToast());
            assertTrue(full.contains(activity.getString(R.string.terminal_input_rejected_full)));
            assertTrue(full.contains("[1] one"));
            assertFalse(full.contains("PRIVATE_REJECTED_TEXT"));
            int count = ShadowToast.shownToastCount();
            assertFalse(first.tryWrite("another rejected event"));
            assertEquals(count, ShadowToast.shownToastCount());

            Object queue = ReflectionHelpers.getField(first, "mTerminalToProcessIOQueue");
            ReflectionHelpers.callInstanceMethod(queue, "close");
            assertFalse(first.tryWrite("after close"));
            String closed = String.valueOf(ShadowToast.getTextOfLatestToast());
            assertTrue(closed.contains(activity.getString(R.string.terminal_input_rejected_closed)));
            assertTrue(closed.contains("[1] one"));
            assertSame(second, activity.getCurrentSession());
            assertTrue(second.tryWrite("B"));
            assertEquals("B", input(second));
        } finally {
            Object queue = ReflectionHelpers.getField(first, "mTerminalToProcessIOQueue");
            ReflectionHelpers.callInstanceMethod(queue, "close");
            producer.shutdownNow();
            assertTrue(producer.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}
