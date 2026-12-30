package com.termux.app.terminal;

import android.app.Application;
import android.system.OsConstants;
import android.system.StructStat;

import com.termux.app.terminal.PiSelectionResolver.Client;
import com.termux.app.terminal.PiSelectionResolver.DisplayedSelectionExtractor;
import com.termux.app.terminal.PiSelectionResolver.Pane;
import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TextStyle;
import com.termux.terminal.WcWidth;
import com.termux.view.textselection.TerminalSelectionSnapshot;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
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

import static com.termux.app.terminal.PiSelectionResolver.exchange;
import static com.termux.app.terminal.PiSelectionResolver.findClient;
import static com.termux.app.terminal.PiSelectionResolver.findPane;
import static com.termux.app.terminal.PiSelectionResolver.validInbox;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, shadows = TestSessions.NoPty.class)
public class PiSelectionResolverTest {
    private static final String TTY = "/dev/pts/9";
    private static final String INBOX = "/tmp/pmx-aB0Xz9/s";
    private static final String CLIENT = TTY + ":::@1:::80:::24:::80:::23:::on:::bottom::::::";
    private static final String PANE = "%7:::0:::0:::80:::23:::0:::0:::node:::" + INBOX + ":::sid";
    private static final Pane FULL = new Pane("%7", 0, 0, 80, 23, INBOX, "sid");

    private TerminalSession session;
    private TerminalBuffer screen;
    private PiSelectionResolver resolver;
    private final BlockingQueue<Runnable> posted = new LinkedBlockingQueue<>();
    private final List<String> completed = new ArrayList<>();
    private final AtomicLong clock = new AtomicLong();

    @Before
    public void setup() {
        session = TestSessions.create("Pi");
        screen = session.getEmulator().getScreen();
    }

    @After
    public void tearDown() {
        if (resolver != null) resolver.shutdown();
    }

    private void put(int x, int y, String text) {
        for (int cp : text.codePoints().toArray()) {
            int width = WcWidth.width(cp);
            screen.setChar(width == 0 ? x - 1 : x, y, cp, TextStyle.NORMAL);
            x += width;
        }
    }

    private TerminalSelectionSnapshot select(int x1, int y1, int x2, int y2) {
        return snapshot(true, 0, x1, y1, x2, y2);
    }

    private TerminalSelectionSnapshot snapshot(boolean tracking, int top, int x1, int y1, int x2, int y2) {
        return new TerminalSelectionSnapshot(TerminalSelectionSnapshot.Action.COPY, session,
            session.getEmulator().getRendererState(), top, tracking, x1, y1, x2, y2);
    }

    @Test
    public void physicalRowsPreservePillAndIndentationAndSendOnlyDigestAndRelativeRange() throws Exception {
        String pill = "  \u00a0In\u00a0progress Waiting for...";
        put(5, 5, pill);
        screen.setLineWrap(5);
        put(3, 6, "  the second line");
        Pane pane = new Pane("%3", 3, 3, 34, 9, INBOX, "test");
        TerminalSelectionSnapshot s = select(5, 5, 19, 6);
        put(5, 5, "new output");
        assertEquals(pill + "\n  the second line", DisplayedSelectionExtractor.extract(s, pane));
        String frame = new String(DisplayedSelectionExtractor.request(s, pane), UTF_8);
        assertEquals("{\"kind\":\"selection\",\"paneId\":\"%3\",\"sessionId\":\"test\","
            + "\"startRow\":2,\"startCol\":2,\"endRow\":3,\"endCol\":17,"
            + "\"displayHash\":\"f9a1c86e14fc24c4df8c0f42f799c743a2a7175e5ee47a117d6ff42e61449277\"}\n", frame);
        Pane oversized = new Pane("%3", 3, 3, 34, 9, INBOX, "界".repeat(300));
        assertNull(DisplayedSelectionExtractor.request(s, oversized));
    }

    @Test
    public void wideEdgesAndCombiningCellsRemainIntactAfterLiveRowChanges() throws Exception {
        put(0, 1, "A界e\u0301🙂Z");
        TerminalSelectionSnapshot s = select(2, 1, 4, 1);
        put(0, 1, "abcdefg");
        assertEquals("界e\u0301🙂", DisplayedSelectionExtractor.extract(s, FULL));
        assertEquals(0, s.visibleRow(1).singleCharAt(2));
        assertEquals(0, s.visibleRow(1).singleCharAt(5));
        JSONObject request = new JSONObject(new String(DisplayedSelectionExtractor.request(s, FULL), UTF_8));
        assertEquals(1, request.getInt("startCol"));
        assertEquals(6, request.getInt("endCol"));
    }

    @Test
    public void onlyFinalTrimRemovesNbspAndKittyMarksDoNotLeak() {
        put(0, 0, "A" + Character.toString(0x10EEEE) + "\u0301\u0335B\u00a0   ");
        put(0, 1, "  C\u00a0\u1680\u2007\u202f\u205f\u3000\ufeff");
        assertEquals("AB\u00a0\n  C", DisplayedSelectionExtractor.extract(select(0, 0, 79, 2), FULL));
        assertNull(DisplayedSelectionExtractor.extract(select(0, 2, 79, 2), FULL));
    }

    @Test
    public void scrollbarIsPerContiguousRunAndDoesNotClipRequestEnd() throws Exception {
        Pane pane = new Pane("%3", 3, 1, 5, 10, INBOX, "test");
        String edge = "││││!█│▒▏X";
        for (int i = 0; i < edge.length(); i++) put(3, i + 1, "line" + edge.charAt(i));
        TerminalSelectionSnapshot s = select(3, 1, 7, 9);
        assertEquals("line│\nline│\nline│\nline│\nline!\nline\nline\nline\nline",
            DisplayedSelectionExtractor.extract(s, pane));
        JSONObject request = new JSONObject(new String(DisplayedSelectionExtractor.request(s, pane), UTF_8));
        assertEquals(5, request.getInt("endCol"));
        // The selected rows alone do not include the thumb.
        assertEquals("line\nline\nline", DisplayedSelectionExtractor.extract(select(3, 7, 7, 9), pane));
        assertEquals("lineX", DisplayedSelectionExtractor.extract(select(3, 10, 7, 10), pane));
    }

    @Test
    public void exactClientTtyAndDimensionsDetermineTheViewportNotTheWindowSize() {
        TerminalSelectionSnapshot s = select(1, 2, 4, 2);
        String unrelated = CLIENT.replace(TTY, TTY + "0").replace("@1", "@2");
        assertNull(findClient(unrelated, TTY, s));
        assertEquals(new Client("@1", 0, 0, 0), findClient(unrelated + "\n" + CLIENT, TTY, s));
        String top = CLIENT.replace("bottom", "top");
        assertEquals(new Client("@1", 1, 0, 0), findClient(top, TTY, s));
        assertEquals(new Client("@1", 0, 0, 0), findClient(top.replace("on", "off"), TTY, s));
        assertEquals(new Client("@1", 2, 0, 0), findClient(top.replace("on", "2"), TTY, s));
        assertNull(findClient(CLIENT.replace("80:::24", "0:::24"), TTY, s));
        assertNull(findClient(CLIENT.replace("80:::24", "80:::0"), TTY, s));
        assertNull(findClient(CLIENT.replace("80:::24", "81:::24"), TTY, s));
    }

    @Test
    public void phoneCanSelectVisibleProseInWiderSharedWindow() throws Exception {
        session.getEmulator().resize(72, 38, 8, 16);
        screen = session.getEmulator().getScreen();
        put(2, 2, "hello");
        put(0, 3, "  world");
        TerminalSelectionSnapshot single = select(2, 2, 6, 2);
        Client client = findClient(TTY + ":::@0:::72:::38:::91:::35:::on:::bottom:::0:::0", TTY, single);
        assertEquals(new Client("@0", 0, 0, 0), client);
        String window = PANE.replace("80:::23", "91:::35");
        Pane pane = findPane(window, client, single);
        assertEquals("hello", DisplayedSelectionExtractor.extract(single, pane));
        TerminalSelectionSnapshot multi = select(2, 2, 6, 3);
        assertEquals(pane, findPane(window, client, multi));
        assertEquals("hello\n  world", DisplayedSelectionExtractor.extract(multi, pane));
        JSONObject request = new JSONObject(new String(DisplayedSelectionExtractor.request(multi, pane), UTF_8));
        assertEquals(2, request.getInt("startCol"));
        assertEquals(7, request.getInt("endCol"));
        assertEquals(2, request.getInt("startRow"));
        assertEquals(3, request.getInt("endRow"));

        // The viewport edge is not the pane's scrollbar column.
        for (int y = 2; y < 6; y++) put(71, y, y == 2 ? "█" : "│");
        assertEquals("█", DisplayedSelectionExtractor.extract(select(71, 2, 71, 2), pane));
    }

    @Test
    public void pannedWindowTranslatesSnappedEndpointsAndRequiresVisibleLineStarts() throws Exception {
        put(1, 2, "界ab日");
        TerminalSelectionSnapshot single = select(2, 2, 5, 2);
        Client client = findClient(TTY + ":::@1:::80:::24:::103:::40:::on:::top:::12:::5", TTY, single);
        assertEquals(new Client("@1", 1, 12, 5), client);
        String window = "%7:::4:::3:::82:::35:::0:::0:::node:::" + INBOX + ":::sid";
        Pane pane = findPane(window, client, single);
        assertEquals("界ab日", DisplayedSelectionExtractor.extract(single, pane));
        JSONObject request = new JSONObject(new String(DisplayedSelectionExtractor.request(single, pane), UTF_8));
        assertEquals(9, request.getInt("startCol"));
        assertEquals(15, request.getInt("endCol"));
        assertEquals(3, request.getInt("startRow"));
        assertEquals(3, request.getInt("endRow"));
        assertNull(findPane(window, client, select(1, 2, 3, 3)));
        assertNull(findPane(window, client, select(1, 0, 3, 0)));
        assertNull(findPane(window, client, select(1, 2, 74, 2)));
        assertNotNull(findPane(window.replace(":::4:::3", ":::12:::3"), client, select(1, 2, 3, 3)));
    }

    @Test
    public void onlyOneLivePiPaneMayContainBothEndpoints() {
        Client bottom = new Client("@1", 0, 0, 0);
        TerminalSelectionSnapshot s = select(41, 2, 45, 3);
        assertEquals(FULL, findPane(PANE, bottom, s));
        String left = PANE.replace("80:::23", "39:::20");
        String right = "%8:::40:::0:::40:::20:::0:::0:::pi:::" + INBOX + ":::sid";
        String split = left + "\n" + right;
        assertEquals(new Pane("%8", 40, 2, 40, 20, INBOX, "sid"), findPane(split, new Client("@1", 2, 0, 0), s));
        assertNull(findPane(split, new Client("@1", 2, 0, 0), select(41, 1, 45, 2)));
        assertNull(findPane(split, bottom, select(10, 0, 50, 1)));
        assertNull(findPane(split, bottom, select(50, 0, 10, 1)));
        assertNull(findPane(split, bottom, select(45, 2, 41, 2)));
        assertNull(findPane(right + "\n" + right, bottom, s));
        assertNull(findPane(PANE.replace("23:::0:::0", "23:::1:::0"), bottom, s));
        assertNull(findPane(PANE.replace("23:::0:::0", "23:::0:::1"), bottom, s));
        for (String command : List.of("sh", "Bash", "zsh", "fish", "dash", "ash", "ksh", "csh", "tcsh",
            "nu", "elvish", "xonsh", "tmux", "TMUX: client", "")) {
            assertNull(command, findPane(PANE.replace("node", command), bottom, s));
        }
        assertNull(findPane(PANE.replace(INBOX, ""), bottom, s));
        assertNull(findPane(PANE.replace("sid", ""), bottom, s));
    }

    private static StructStat stat(int mode, int uid) {
        return new StructStat(0, 0, mode, 1, uid, 0, 0, 0, 0, 0, 0, 0, 0);
    }

    @Test
    public void inboxMustBePrivateOwnedDirectoryAndOwnedSocket() throws Exception {
        int dir = OsConstants.S_IFDIR | 0700, socket = OsConstants.S_IFSOCK | 0600;
        PiSelectionResolver.StatReader valid = path -> stat(path.endsWith("/s") ? socket : dir, 42);
        assertTrue(validInbox(INBOX, 42, valid));
        for (String bad : List.of("pmx-abc123/s", "/tmp/pmx-ABCDE/s", "/pmx-ab.123/s",
            "/tmp/../pmx-abc123/s", "/tmp/pmx-abc123/s/other")) {
            assertFalse(bad, validInbox(bad, 42, valid));
        }
        assertFalse(validInbox(INBOX, 43, valid));
        assertFalse(validInbox(INBOX, 42, path -> path.equals(INBOX) ? stat(socket, 43) : stat(dir, 42)));
        assertFalse(validInbox(INBOX, 42, path -> path.equals(INBOX) ? stat(socket, 42) : stat(dir | 0055, 42)));
        assertFalse(validInbox(INBOX, 42, path -> path.equals(INBOX) ? stat(OsConstants.S_IFREG, 42) : stat(dir, 42)));
        assertFalse(validInbox(INBOX, 42, path -> path.equals(INBOX) ? stat(socket, 42) : stat(OsConstants.S_IFLNK, 42)));
    }

    private static String reply(String frame) throws IOException {
        byte[] request = "{\"kind\":\"selection\"}\n".getBytes(UTF_8);
        ByteArrayOutputStream sent = new ByteArrayOutputStream();
        String text = exchange(new ByteArrayInputStream(frame.getBytes(UTF_8)), sent, request);
        assertArrayEquals(request, sent.toByteArray());
        return text;
    }

    @Test
    public void socketAcceptsOnlyOneCompleteSelectedFrame() throws Exception {
        String valid = "{\"status\":\"selected\",\"text\":\"first\\n二\"}\n";
        assertEquals("first\n二", reply(valid));
        assertEquals("", reply("{\"status\":\"selected\",\"text\":\"\"}\n"));
        assertNull(reply(valid.replace("selected", "stale")));
        assertNull(reply(valid.replace("selected", "failed")));
        assertNull(reply("{\"status\":\"selected\"}\n"));
        assertNull(reply("{\"status\":\"selected\",\"text\":null}\n"));
        assertNull(reply("{\"status\":\"selected\",\"text\":1}\n"));
        assertNull(reply(valid.trim()));
        assertNull(reply(valid + valid));
        assertNull(reply(valid + "x"));
        assertThrows(IOException.class, () -> reply("{broken}\n"));
        assertThrows(IOException.class, () -> reply(valid.trim() + " garbage\n"));
        String longText = "界".repeat(700_000);
        assertNull(reply(valid.replace("first", longText)));
    }

    @Test
    public void replyPayloadLimitDoesNotCountTheTerminatingLf() throws Exception {
        String start = "{\"status\":\"selected\",\"text\":\"";
        String end = "\"}";
        String text = "x".repeat(2 * 1024 * 1024 - start.length() - end.length());
        assertEquals(text, reply(start + text + end + "\n"));
        assertNull(reply(start + text + "x" + end + "\n"));
        assertNull(reply(start + text + end + "\nx"));
    }

    @Test
    public void tmuxIgnoresStderrAndKillsAnOversizedUnterminatedListing() throws Exception {
        createResolver((lookup, path, request) -> null);
        var lookup = resolver.new Lookup(TerminalSelectionSnapshot.Action.COPY, completed::add, "");
        assertEquals("client\n", PiSelectionResolver.runTmux(lookup, new ProcessBuilder("/bin/sh", "-c",
            "printf 'client\\n'; printf 'tmux warning\\n' >&2")));

        Path pidFile = Files.createTempFile("tmux-listing", ".pid");
        try {
            assertNull(PiSelectionResolver.runTmux(lookup, new ProcessBuilder("/bin/sh", "-c",
                "printf '%s' \"$$\" > \"$1\"; head -c 262145 /dev/zero; exec sleep 4",
                "tmux-fixture", pidFile.toString())));
            String pid = Long.toString(Long.parseLong(Files.readString(pidFile)));
            Process check = new ProcessBuilder("/bin/sh", "-c",
                "for i in 1 2 3 4 5 6 7 8 9 10; do kill -0 \"$1\" 2>/dev/null || exit 0; sleep 0.05; done; exit 1",
                "tmux-fixture", pid).start();
            assertEquals("The oversized tmux process must be reaped", 0, check.waitFor());
        } finally {
            Files.delete(pidFile);
        }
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
            assertFalse(s.hasVisibleRows());
            assertFalse(resolver.resolveAsync(s, completed::add));
        }
        TestSessions.markShell(session, -1);
        assertFalse(resolver.resolveAsync(select(0, 0, 1, 0), completed::add));
        assertTrue(posted.isEmpty());
    }

    @Test
    public void successfulLookupPostsSourceAndMissesUseOriginalText() throws Exception {
        put(0, 0, "raw");
        TerminalSelectionSnapshot s = select(0, 0, 2, 0);
        put(0, 0, "new");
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
        put(0, 0, "raw");
        createResolver((lookup, path, request) -> "source");
        ScheduledThreadPoolExecutor watchdog = ReflectionHelpers.getField(resolver, "watchdog");
        ThreadPoolExecutor worker = ReflectionHelpers.getField(resolver, "worker");
        assertTrue(watchdog.allowsCoreThreadTimeOut());
        assertTrue(worker.allowsCoreThreadTimeOut());
        assertEquals(5L, watchdog.getKeepAliveTime(TimeUnit.SECONDS));
        assertEquals(5L, worker.getKeepAliveTime(TimeUnit.SECONDS));
        assertTrue(resolver.resolveAsync(select(0, 0, 2, 0), completed::add));
        nextPost().run();
        assertEquals(List.of("source"), completed);
        assertTrue("Completion must unlink the cancelled deadline immediately", watchdog.getQueue().isEmpty());
    }

    @Test
    public void deadlineAbortsBlockedIoAndCompletesExactlyOnce() throws Exception {
        put(0, 0, "raw");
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
        put(0, 0, "raw");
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
        put(0, 0, "raw");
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
        put(0, 0, "raw");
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
        put(0, 0, "raw");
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
