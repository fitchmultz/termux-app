package com.termux.app.terminal;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.JsonReader;
import android.util.JsonToken;

import com.termux.app.TermuxExecutors;
import com.termux.shared.data.DataUtils;
import com.termux.view.textselection.TerminalSelectionSnapshot;
import com.termux.view.textselection.TerminalSelectionSnapshot.Action;
import com.termux.view.textselection.TerminalSelectionSnapshot.CapturedFrameRow;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

import static com.termux.shared.termux.TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH;
import static com.termux.shared.termux.TermuxConstants.TERMUX_PREFIX_DIR_PATH;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Resolves a visible range against the Pi inbox of the tmux client attached to this PTY. */
public final class PiSelectionResolver {
    private static final int TIMEOUT_MS = 1200;
    private static final int MAX_REPLY_BYTES = 2 * 1024 * 1024;
    private static final int MAX_TMUX_OUTPUT_CHARS = 256 * 1024;
    private static final String CLIENT_FORMAT = "#{client_tty}:::#{window_id}:::#{client_width}:::#{client_height}"
        + ":::#{window_width}:::#{window_height}:::#{status}:::#{status-position}"
        + ":::#{window_offset_x}:::#{window_offset_y}";
    private static final String PANE_FORMAT = "#{pane_id}:::#{pane_left}:::#{pane_top}:::#{pane_width}:::#{pane_height}"
        + ":::#{pane_in_mode}:::#{pane_dead}:::#{pane_current_command}:::#{@pocketmux_pi_inbox}:::#{@pocketmux_pi_session_id}";
    private static final Pattern INBOX_PATH = Pattern.compile("/(?:.*/)?pmx-[A-Za-z0-9]{6}/s");

    interface TtyReader { String read(int pid) throws ErrnoException; }
    interface TmuxRunner { String run(Lookup lookup, String... args) throws IOException, InterruptedException; }
    interface SocketClient { String query(Lookup lookup, String path, byte[] request) throws IOException, ErrnoException; }
    interface StatReader { StructStat lstat(String path) throws ErrnoException; }

    private final TtyReader ttyReader;
    private final TmuxRunner tmuxRunner;
    private final SocketClient socketClient;
    private final Consumer<Runnable> mainPoster;
    private final LongSupplier clock;
    private final ExecutorService worker = TermuxExecutors.newSingleDaemonExecutor("PiSelection");
    private final ScheduledThreadPoolExecutor watchdog = new ScheduledThreadPoolExecutor(1,
        r -> daemon(r, "PiSelectionTimeout"));
    private final ExecutorService closer = TermuxExecutors.newSingleDaemonExecutor("PiSelectionClose");
    private final AtomicLong generation = new AtomicLong();
    private Lookup active;

    public PiSelectionResolver() {
        this(pid -> Os.readlink("/proc/" + pid + "/fd/0"), PiSelectionResolver::runTmux,
            PiSelectionResolver::queryInbox, new Handler(Looper.getMainLooper())::post, SystemClock::elapsedRealtime);
    }

    PiSelectionResolver(TtyReader ttyReader, TmuxRunner tmuxRunner, SocketClient socketClient,
                        Consumer<Runnable> mainPoster, LongSupplier clock) {
        this.ttyReader = ttyReader;
        this.tmuxRunner = tmuxRunner;
        this.socketClient = socketClient;
        this.mainPoster = mainPoster;
        this.clock = clock;
        watchdog.setRemoveOnCancelPolicy(true);
        watchdog.setKeepAliveTime(5L, TimeUnit.SECONDS);
        watchdog.allowCoreThreadTimeOut(true);
    }

    private static Thread daemon(Runnable runnable, String name) {
        Thread thread = new Thread(runnable, name);
        thread.setDaemon(true);
        return thread;
    }

    /** A newer Copy replaces the previous one. More must preserve the requested clipboard write. */
    public boolean resolveAsync(TerminalSelectionSnapshot snapshot, Consumer<String> onComplete) {
        if (snapshot.action == Action.MORE) flushCopyAndCancelMore();
        else cancelAll();
        if (!snapshot.hasVisibleRows() || worker.isShutdown()) return false;
        int pid = snapshot.session.getPid();
        if (pid <= 0) return false;
        active = new Lookup(snapshot.action, onComplete, snapshot.rawFallbackText);
        active.start(snapshot, pid);
        return true;
    }

    public void cancelPendingMore() {
        if (active != null && active.action == Action.MORE) cancelAll();
    }

    public boolean hasPendingCopy() {
        return active != null && active.action == Action.COPY;
    }

    public void flushPendingCopy() {
        if (hasPendingCopy()) flushCopyAndCancelMore();
    }

    /** Commit a requested copy while the activity can still write to the clipboard. */
    public void flushCopyAndCancelMore() {
        Lookup pending = active;
        cancelAll();
        if (pending != null && pending.action == Action.COPY) pending.onComplete.accept(pending.fallback);
    }

    private void cancelAll() {
        generation.incrementAndGet();
        if (active != null) {
            active.finish(null, true);
            active = null;
        }
    }

    public void shutdown() {
        cancelAll();
        worker.shutdownNow();
        watchdog.shutdownNow();
        closer.shutdown();
    }

    /** The worker and watchdog race to finish once. Only the UI thread owns the active reference. */
    final class Lookup {
        private final long id = generation.get();
        private final long deadline = clock.getAsLong() + TIMEOUT_MS;
        private final Action action;
        private final Consumer<String> onComplete;
        private final String fallback;
        private Future<?> task, timeout;
        private Runnable cancelIo;
        private boolean finished;

        Lookup(Action action, Consumer<String> onComplete, String fallback) {
            this.action = action;
            this.onComplete = onComplete;
            this.fallback = fallback;
        }

        synchronized void start(TerminalSelectionSnapshot snapshot, int pid) {
            timeout = watchdog.schedule(() -> finish(null, true), TIMEOUT_MS, TimeUnit.MILLISECONDS);
            task = worker.submit(() -> {
                String result = null;
                try {
                    result = resolve(this, snapshot, pid);
                } catch (Exception ignored) {
                    // Missing tmux, a stale frame, protocol errors and I/O failures all use the original text.
                }
                finish(result, false);
            });
        }

        synchronized int remainingMs() throws InterruptedIOException {
            long remaining = deadline - clock.getAsLong();
            if (finished || remaining <= 0) throw new InterruptedIOException();
            return (int) remaining;
        }

        synchronized void onCancel(Runnable close) throws InterruptedIOException {
            remainingMs();
            cancelIo = close;
        }

        synchronized void clearCancel() {
            cancelIo = null;
        }

        void finish(String result, boolean cancel) {
            Runnable close;
            synchronized (this) {
                if (finished) return;
                finished = true;
                timeout.cancel(false);
                if (cancel) task.cancel(true);
                close = cancel ? cancelIo : null;
            }
            if (id == generation.get()) {
                String text = result != null && clock.getAsLong() < deadline ? result : fallback;
                mainPoster.accept(() -> {
                    if (id != generation.get()) return;
                    active = null;
                    onComplete.accept(text);
                });
            }
            // Closing a socket or killing tmux can block. A final close must outlive worker.shutdownNow().
            if (close != null) {
                try {
                    closer.execute(close);
                } catch (RejectedExecutionException ignored) {
                    close.run();
                }
            }
        }
    }

    private String resolve(Lookup lookup, TerminalSelectionSnapshot selection, int pid) throws Exception {
        String tty = ttyReader.read(pid);
        if (tty == null || !tty.startsWith("/dev/pts/")) return null;
        String clients = tmuxRunner.run(lookup, "list-clients", "-F", CLIENT_FORMAT);
        Client client = findClient(clients, tty, selection);
        if (client == null) return null;
        String panes = tmuxRunner.run(lookup, "list-panes", "-t", client.windowId, "-F", PANE_FORMAT);
        Pane pane = findPane(panes, client, selection);
        if (pane == null) return null;
        byte[] request = DisplayedSelectionExtractor.request(selection, pane);
        if (request == null) return null;
        lookup.remainingMs();
        return socketClient.query(lookup, pane.inbox, request);
    }

    private static String runTmux(Lookup lookup, String... args) throws IOException, InterruptedException {
        File tmux = new File(TERMUX_BIN_PREFIX_DIR_PATH, "tmux");
        if (!tmux.canExecute()) return null;
        ProcessBuilder builder = new ProcessBuilder(tmux.getPath());
        builder.command().addAll(Arrays.asList(args));
        builder.environment().put("PREFIX", TERMUX_PREFIX_DIR_PATH);
        builder.environment().putIfAbsent("TMUX_TMPDIR", TERMUX_PREFIX_DIR_PATH + "/var/run");
        return runTmux(lookup, builder);
    }

    static String runTmux(Lookup lookup, ProcessBuilder builder) throws IOException, InterruptedException {
        // Android does not expose Redirect.DISCARD.
        builder.redirectError(ProcessBuilder.Redirect.to(new File("/dev/null")));
        lookup.remainingMs();
        Process process = builder.start();
        try {
            lookup.onCancel(process::destroyForcibly);
            StringBuilder output = new StringBuilder();
            // Drain before waitFor: a large pane list can fill the pipe. The watchdog owns blocked reads.
            try (InputStreamReader reader = new InputStreamReader(process.getInputStream(), UTF_8)) {
                char[] chunk = new char[4096];
                int count;
                while ((count = reader.read(chunk)) != -1) {
                    if (count > MAX_TMUX_OUTPUT_CHARS - output.length()) return null;
                    output.append(chunk, 0, count);
                }
            }
            if (!process.waitFor(lookup.remainingMs(), TimeUnit.MILLISECONDS) || process.exitValue() != 0) return null;
            return output.toString();
        } finally {
            lookup.clearCancel();
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    record Client(String windowId, int topStatusRows, int offsetX, int offsetY) {}

    static Client findClient(String output, String tty, TerminalSelectionSnapshot selection) {
        if (output == null) return null;
        for (String line : output.split("\n")) {
            String[] fields = line.split(":::", -1);
            if (fields.length != 10 || !tty.equals(fields[0]) || fields[1].isEmpty()) continue;
            int width = Integer.parseInt(fields[2]), height = Integer.parseInt(fields[3]);
            if (width <= 0 || height <= 0 || width != selection.columns || height != selection.rows) return null;
            int top = 0;
            if ("top".equals(fields[7])) {
                top = switch (fields[6]) {
                    case "off" -> 0;
                    case "on" -> 1;
                    default -> Math.max(0, Math.min(selection.rows, Integer.parseInt(fields[6])));
                };
            }
            int offsetX = fields[8].isEmpty() ? 0 : Integer.parseInt(fields[8]);
            int offsetY = fields[9].isEmpty() ? 0 : Integer.parseInt(fields[9]);
            return new Client(fields[1], top, offsetX, offsetY);
        }
        return null;
    }

    // Project the pane origin into the captured viewport once. Subtracting it from a cell
    // then gives the pane-relative window coordinate, even when the origin is off screen.
    record Pane(String id, int left, int top, int width, int height, String inbox, String sessionId) {
        int rightExclusive() { return Math.addExact(left, width); }
        int bottomExclusive() { return Math.addExact(top, height); }

        boolean contains(TerminalSelectionSnapshot s) {
            int first = Math.max(0, left), end = Math.min(s.columns, rightExclusive());
            return s.selX1 >= first && s.selX1 < end && s.selX2 >= first && s.selX2 < end
                && s.selY1 >= Math.max(0, top) && s.selY2 < Math.min(s.rows, bottomExclusive())
                && (s.selY1 < s.selY2 ? left >= 0 : s.selY1 == s.selY2 && s.selX1 <= s.selX2);
        }
    }

    static Pane findPane(String output, Client client, TerminalSelectionSnapshot selection) {
        if (output == null || selection.selY1 < client.topStatusRows) return null;
        Pane match = null;
        for (String line : output.split("\n")) {
            String[] fields = line.split(":::", -1);
            if (fields.length != 10) continue;
            Pane pane = new Pane(fields[0], Math.subtractExact(Integer.parseInt(fields[1]), client.offsetX),
                Math.addExact(client.topStatusRows, Math.subtractExact(Integer.parseInt(fields[2]), client.offsetY)),
                Integer.parseInt(fields[3]), Integer.parseInt(fields[4]), fields[8], fields[9]);
            if (!pane.contains(selection)) continue;
            if (match != null || !"0".equals(fields[5]) || !"0".equals(fields[6])
                || isShell(fields[7]) || pane.inbox.isEmpty() || pane.sessionId.isEmpty()) return null;
            match = pane;
        }
        return match;
    }

    private static boolean isShell(String command) {
        String name = command.toLowerCase(Locale.ROOT);
        return name.startsWith("tmux:") || switch (name) {
            case "", "sh", "bash", "zsh", "fish", "dash", "ash", "ksh", "csh", "tcsh", "nu", "elvish", "xonsh", "tmux" -> true;
            default -> false;
        };
    }

    /** PocketMux hashes physical display lines, not TerminalBuffer's joined logical selection. */
    static final class DisplayedSelectionExtractor {
        private static final String KITTY_MARKER = "\uDBFB\uDEEE";
        private static final Pattern KITTY = Pattern.compile(KITTY_MARKER + "\\p{M}*");

        private record DisplayedSelection(int startCol, int endCol, String text) {}

        static byte[] request(TerminalSelectionSnapshot s, Pane pane) throws JSONException, NoSuchAlgorithmException {
            DisplayedSelection selection = capture(s, pane);
            if (selection == null) return null;
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(selection.text.getBytes(UTF_8));
            JSONObject request = new JSONObject()
                .put("kind", "selection").put("paneId", pane.id).put("sessionId", pane.sessionId)
                .put("startRow", s.selY1 - pane.top).put("startCol", selection.startCol - pane.left)
                .put("endRow", s.selY2 - pane.top).put("endCol", selection.endCol - pane.left)
                .put("displayHash", DataUtils.bytesToHex(digest).toLowerCase(Locale.ROOT));
            byte[] frame = (request + "\n").getBytes(UTF_8);
            return frame.length <= 1024 ? frame : null;
        }

        static String extract(TerminalSelectionSnapshot s, Pane pane) {
            DisplayedSelection selection = capture(s, pane);
            return selection == null ? null : selection.text;
        }

        private static DisplayedSelection capture(TerminalSelectionSnapshot s, Pane pane) {
            if (!s.hasVisibleRows() || !pane.contains(s)) return null;
            int left = Math.max(pane.left, 0), right = Math.min(pane.rightExclusive(), s.columns);
            int startCol = s.selX1, endCol = s.selX2 + 1;
            if (startCol > left && s.visibleRow(s.selY1).isWideTrail(startCol)) startCol--;
            if (endCol < right && s.visibleRow(s.selY2).isWideTrail(endCol)) endCol++;
            boolean[] scrollbar = scrollbarRows(s, pane);
            StringBuilder out = new StringBuilder();
            StringBuilder line = new StringBuilder();
            for (int y = s.selY1; y <= s.selY2; y++) {
                CapturedFrameRow row = s.visibleRow(y);
                int start = y == s.selY1 ? startCol : left;
                int end = y == s.selY2 ? endCol : right;
                if (scrollbar[y]) end = Math.min(end, right - 1);
                line.setLength(0);
                row.appendTo(line, start, end);
                if (y != s.selY1) out.append('\n');
                if (line.indexOf(KITTY_MARKER) >= 0) out.append(KITTY.matcher(line).replaceAll(""));
                else out.append(line);
                while (out.length() > 0) {
                    char last = out.charAt(out.length() - 1);
                    if (last != ' ' && last != '\t') break;
                    out.setLength(out.length() - 1);
                }
            }
            // ECMAScript trimEnd, including NBSP and BOM, only after joining all rows.
            while (out.length() > 0) {
                char last = out.charAt(out.length() - 1);
                if (!Character.isSpaceChar(last) && last != '\uFEFF' && !(last >= '\t' && last <= '\r')) break;
                out.setLength(out.length() - 1);
            }
            return out.length() == 0 ? null : new DisplayedSelection(startCol, endCol, out.toString());
        }

        private static boolean[] scrollbarRows(TerminalSelectionSnapshot s, Pane pane) {
            boolean[] mask = new boolean[s.rows];
            int right = pane.rightExclusive() - 1;
            if (right < 0 || right >= s.columns || pane.width < 5 || pane.height < 4) return mask;
            // Only contiguous runs with a thumb count. Headers and footers retain their last cell.
            int start = Math.max(0, pane.top), bottom = Math.min(s.rows, pane.bottomExclusive());
            boolean thumb = false;
            for (int y = start; y <= bottom; y++) {
                char ch = y < bottom ? s.visibleRow(y).singleCharAt(right) : 0;
                if ("█┃▓▐▌".indexOf(ch) >= 0) thumb = true;
                else if ("│░▒▏▕".indexOf(ch) < 0) {
                    if (thumb && y - start >= 4) Arrays.fill(mask, start, y, true);
                    start = y + 1;
                    thumb = false;
                }
            }
            return mask;
        }
    }

    static boolean validInbox(String path, int uid, StatReader stat) throws ErrnoException {
        if (!INBOX_PATH.matcher(path).matches() || path.contains("/../")) return false;
        StructStat dir = stat.lstat(path.substring(0, path.lastIndexOf('/')));
        if (!OsConstants.S_ISDIR(dir.st_mode) || dir.st_uid != uid || (dir.st_mode & 0077) != 0) return false;
        StructStat socket = stat.lstat(path);
        return OsConstants.S_ISSOCK(socket.st_mode) && socket.st_uid == uid;
    }

    private static String queryInbox(Lookup lookup, String path, byte[] request) throws IOException, ErrnoException {
        if (!validInbox(path, Os.getuid(), Os::lstat)) return null;
        LocalSocket socket = new LocalSocket();
        try {
            lookup.onCancel(() -> {
                try { socket.shutdownInput(); } catch (IOException ignored) {}
                try { socket.close(); } catch (IOException ignored) {}
            });
            socket.connect(new LocalSocketAddress(path, LocalSocketAddress.Namespace.FILESYSTEM));
            socket.setSoTimeout(lookup.remainingMs());
            return exchange(socket.getInputStream(), socket.getOutputStream(), request);
        } finally {
            lookup.clearCancel();
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    static String exchange(InputStream in, OutputStream out, byte[] request) throws IOException {
        out.write(request);
        out.flush();
        // Pi ends the socket after its reply. Require EOF immediately after the sole LF.
        class ReplyBuffer extends ByteArrayOutputStream {
            ByteBuffer asByteBuffer() { return ByteBuffer.wrap(buf, 0, count); }
        }
        ReplyBuffer bytes = new ReplyBuffer();
        byte[] buffer = new byte[8192];
        int count;
        while ((count = in.read(buffer)) != -1) {
            int payloadLength = 0;
            while (payloadLength < count && buffer[payloadLength] != '\n') payloadLength++;
            if (payloadLength > MAX_REPLY_BYTES - bytes.size()) return null;
            bytes.write(buffer, 0, payloadLength);
            if (payloadLength < count) {
                if (payloadLength != count - 1 || in.read() != -1) return null;
                String line = UTF_8.newDecoder().decode(bytes.asByteBuffer()).toString();
                return selectedText(line);
            }
        }
        return null;
    }

    private static String selectedText(String line) throws IOException {
        // Android JSONObject accepts malformed input and coerces numbers and objects to strings.
        try (JsonReader reader = new JsonReader(new StringReader(line))) {
            String status = null, text = null;
            reader.beginObject();
            while (reader.hasNext()) {
                String name = reader.nextName();
                if (reader.peek() != JsonToken.STRING) reader.skipValue();
                else if ("status".equals(name)) status = reader.nextString();
                else if ("text".equals(name)) text = reader.nextString();
                else reader.skipValue();
            }
            reader.endObject();
            return reader.peek() == JsonToken.END_DOCUMENT && "selected".equals(status) ? text : null;
        }
    }
}
