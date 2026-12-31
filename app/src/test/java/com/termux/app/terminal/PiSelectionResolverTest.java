package com.termux.app.terminal;

import android.app.Application;

import com.termux.terminal.TerminalSession;
import com.termux.view.textselection.TerminalSelectionSnapshot;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, shadows = TestSessions.NoPty.class)
public class PiSelectionResolverTest {
    private static final String TTY = "/dev/pts/9";
    private static final String INBOX = "/tmp/pmx-aB0Xz9/s";
    private static final String CLIENT = TTY + ":::@1:::80:::24:::80:::23:::on:::bottom::::::";
    private static final String PANE = "%7:::0:::0:::80:::23:::0:::0:::node:::" + INBOX + ":::sid";

    private TerminalSession session;
    private PiSelectionResolver resolver;
    private final BlockingQueue<Runnable> posted = new LinkedBlockingQueue<>();
    private final List<String> completed = new ArrayList<>();
    private final AtomicLong clock = new AtomicLong();

    @Before
    public void setup() {
        session = TestSessions.create("Pi");
    }

    @After
    public void tearDown() {
        if (resolver != null) resolver.shutdown();
    }

    private void put(String text) {
        byte[] bytes = ("\r" + text).getBytes(UTF_8);
        session.getEmulator().append(bytes, bytes.length);
    }

    private TerminalSelectionSnapshot select(int x1, int y1, int x2, int y2) {
        return snapshot(true, 0, x1, y1, x2, y2);
    }

    private TerminalSelectionSnapshot snapshot(boolean tracking, int top, int x1, int y1, int x2, int y2) {
        return new TerminalSelectionSnapshot(TerminalSelectionSnapshot.Action.COPY, session,
            session.getEmulator().getRendererState(), top, tracking, x1, y1, x2, y2);
    }

    private void createResolver(PiSelectionResolver.SocketClient socket) {
        resolver = new PiSelectionResolver(pid -> pid == 1234 ? TTY : null, (lookup, args) -> {
            if (args.length == 3 && args[0].equals("list-clients")) return CLIENT;
            if (args.length == 5 && args[0].equals("list-panes") && args[2].equals("@1")) return PANE;
            return null;
        }, socket, posted::add, clock::get);
    }

    private Runnable nextPost() throws InterruptedException {
        Runnable result = posted.poll(5, TimeUnit.SECONDS);
        assertNotNull("No selection completion", result);
        return result;
    }

    @Test
    public void plainShellScrollbackAndDeadSessionSkipWorkerSynchronously() {
        createResolver((lookup, path, request) -> "unexpected");
        TerminalSelectionSnapshot plain = snapshot(false, 0, 0, 0, 1, 0);
        TerminalSelectionSnapshot scrolled = snapshot(true, -1, 0, 0, 1, 0);
        TerminalSelectionSnapshot history = snapshot(true, 0, 0, -1, 1, 0);
        for (TerminalSelectionSnapshot s : List.of(plain, scrolled, history)) {
            assertFalse(resolver.resolveAsync(s, completed::add));
        }
        TestSessions.markShell(session, -1);
        assertFalse(resolver.resolveAsync(select(0, 0, 1, 0), completed::add));
        assertTrue(posted.isEmpty());
    }

    @Test
    public void successfulLookupPostsSourceAndMissesUseOriginalText() throws Exception {
        put("raw");
        TerminalSelectionSnapshot s = select(0, 0, 2, 0);
        put("new");
        createResolver((lookup, path, request) -> {
            if (!INBOX.equals(path) || !new String(request, UTF_8).contains("\"paneId\":\"%7\"")) return null;
            return switch (completed.size()) {
                case 0 -> "source";
                case 1 -> null;
                case 2 -> throw new IOException();
                default -> {
                    clock.addAndGet(1201);
                    yield "late";
                }
            };
        });
        for (int i = 0; i < 4; i++) {
            assertTrue(resolver.resolveAsync(s, completed::add));
            Runnable post = nextPost();
            assertEquals(i, completed.size());
            post.run();
        }
        assertEquals(List.of("source", "raw", "raw", "raw"), completed);
        assertTrue(posted.isEmpty());
    }

    @Test
    public void completedLookupReleasesItsWatchdogTaskAndBothWorkersCanRetire() throws Exception {
        put("raw");
        createResolver((lookup, path, request) -> "source");
        ScheduledThreadPoolExecutor watchdog = ReflectionHelpers.getField(resolver, "watchdog");
        ThreadPoolExecutor worker = ReflectionHelpers.getField(resolver, "worker");
        assertTrue(watchdog.allowsCoreThreadTimeOut());
        assertTrue(worker.allowsCoreThreadTimeOut());
        assertTrue(resolver.resolveAsync(select(0, 0, 2, 0), completed::add));
        nextPost().run();
        assertEquals(List.of("source"), completed);
        assertTrue("Completion must unlink the cancelled deadline immediately", watchdog.getQueue().isEmpty());
    }

    @Test
    public void deadlineAbortsBlockedIoAndCompletesExactlyOnce() throws Exception {
        put("raw");
        CountDownLatch closed = new CountDownLatch(1);
        CountDownLatch exited = new CountDownLatch(1);
        createResolver((lookup, path, request) -> {
            lookup.onCancel(closed::countDown);
            try {
                closed.await();
            } catch (InterruptedException ignored) {
                // A real socket may return or throw after the watchdog has already posted fallback.
            } finally {
                exited.countDown();
            }
            return "late";
        });
        assertTrue(resolver.resolveAsync(select(0, 0, 2, 0), completed::add));
        nextPost().run();
        assertTrue(closed.await(1, TimeUnit.SECONDS));
        assertTrue(exited.await(1, TimeUnit.SECONDS));
        assertEquals(List.of("raw"), completed);
        assertTrue(posted.isEmpty());
    }

    @Test
    public void tapPreservesCopyAndStopFlushesOnlyCopyExactlyOnce() throws Exception {
        put("raw");
        createResolver((lookup, path, request) -> "source");
        TerminalSelectionSnapshot copy = select(0, 0, 2, 0);
        TerminalSelectionSnapshot more = new TerminalSelectionSnapshot(TerminalSelectionSnapshot.Action.MORE,
            session, session.getEmulator().getRendererState(), 0, true, 0, 0, 2, 0);
        assertTrue(resolver.resolveAsync(copy, completed::add));
        Runnable result = nextPost();
        resolver.cancelPendingMore();
        result.run();
        assertEquals(List.of("source"), completed);

        assertTrue(resolver.resolveAsync(copy, completed::add));
        result = nextPost();
        resolver.flushCopyAndCancelMore();
        assertEquals(List.of("source", "raw"), completed);
        result.run();
        for (Runnable cancel : List.<Runnable>of(resolver::cancelPendingMore, resolver::flushCopyAndCancelMore)) {
            assertTrue(resolver.resolveAsync(more, completed::add));
            result = nextPost();
            cancel.run();
            result.run();
        }
        assertEquals(List.of("source", "raw"), completed);
    }

    @Test
    public void moreFlushesBlockedCopyAndSurvivesAnUnrelatedPaste() throws Exception {
        put("raw");
        CountDownLatch copying = new CountDownLatch(1);
        CompletableFuture<String> copyReply = new CompletableFuture<>();
        createResolver((lookup, path, request) -> {
            if (copying.getCount() == 0) return "menu source";
            copying.countDown();
            return copyReply.join();
        });
        TerminalSelectionSnapshot more = new TerminalSelectionSnapshot(TerminalSelectionSnapshot.Action.MORE,
            session, session.getEmulator().getRendererState(), 0, true, 0, 0, 2, 0);
        try {
            assertTrue(resolver.resolveAsync(select(0, 0, 2, 0), completed::add));
            assertTrue(copying.await(5, TimeUnit.SECONDS));
            assertTrue(resolver.resolveAsync(more, completed::add));
            assertEquals(List.of("raw"), completed);
            resolver.flushPendingCopy();
        } finally {
            copyReply.complete("late source");
        }
        nextPost().run();
        assertEquals(List.of("raw", "menu source"), completed);
        assertTrue(posted.isEmpty());
    }

    @Test
    public void shutdownClosesBlockedIoOffTheCallingThread() throws Exception {
        put("raw");
        CountDownLatch connected = new CountDownLatch(1), closed = new CountDownLatch(1);
        AtomicReference<Thread> closer = new AtomicReference<>();
        createResolver((lookup, path, request) -> {
            lookup.onCancel(() -> {
                closer.set(Thread.currentThread());
                closed.countDown();
            });
            connected.countDown();
            try {
                closed.await();
            } catch (InterruptedException ignored) {
                // The resolver interrupts the worker independently of closing the socket.
            }
            return "late";
        });
        assertTrue(resolver.resolveAsync(select(0, 0, 2, 0), completed::add));
        assertTrue(connected.await(5, TimeUnit.SECONDS));
        resolver.shutdown();
        assertTrue(closed.await(5, TimeUnit.SECONDS));
        assertNotSame(Thread.currentThread(), closer.get());
        assertTrue(posted.isEmpty());
    }

    @Test
    public void supersessionAndShutdownDiscardEvenAlreadyPostedResults() throws Exception {
        put("raw");
        createResolver((lookup, path, request) -> "source");
        TerminalSelectionSnapshot s = select(0, 0, 2, 0);
        assertTrue(resolver.resolveAsync(s, completed::add));
        Runnable stale = nextPost();
        assertTrue(resolver.resolveAsync(s, completed::add));
        stale.run();
        nextPost().run();
        assertEquals(List.of("source"), completed);
        assertTrue(resolver.resolveAsync(s, completed::add));
        stale = nextPost();
        assertFalse(resolver.resolveAsync(snapshot(false, 0, 0, 0, 2, 0), completed::add));
        stale.run();
        assertTrue(resolver.resolveAsync(s, completed::add));
        stale = nextPost();
        resolver.shutdown();
        stale.run();
        assertEquals(List.of("source"), completed);
    }
}
