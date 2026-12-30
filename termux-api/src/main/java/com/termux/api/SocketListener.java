package com.termux.api;

import android.app.Application;
import android.content.Intent;
import android.net.LocalServerSocket;
import android.net.LocalSocket;

import com.termux.api.util.ResultReturner;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import java.io.BufferedWriter;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class SocketListener {

    public static final String LISTEN_ADDRESS = TermuxConstants.TERMUX_API_PACKAGE_NAME + "://listen";
    private static final Pattern EXTRA_BOOLEAN = Pattern.compile("--ez +([^ ]+) +([^ ]+)");
    private static final Pattern EXTRA_INT = Pattern.compile("--ei +([^ ]+) +(-?[0-9]+)");
    private static final Pattern EXTRA_LONG = Pattern.compile("--el +([^ ]+) +(-?[0-9]+)");
    private static final Pattern EXTRA_FLOAT = Pattern.compile("--ef +([^ ]+) +(-?[0-9]+(?:\\.[0-9]+))");
    private static final Pattern EXTRA_INT_LIST = Pattern.compile("--eia +([^ ]+) +(-?[0-9]+(?:,-?[0-9]+)*)");
    private static final Pattern EXTRA_LONG_LIST = Pattern.compile("--ela +([^ ]+) +(-?[0-9]+(?:,-?[0-9]+)*)");
    private static final Pattern EXTRA_UNSUPPORTED = Pattern.compile("--e[^izs ] +[^ ]+ +[^ ]+");
    private static final Pattern ACTION = Pattern.compile("-a *([^ ]+)");

    private static Thread listener = null;

    static final int INITIAL_RETRY_MS = 50;
    static final int MAX_RETRY_MS = 1000;
    static final int MAX_BIND_RETRIES = 5;
    static final int CLIENT_SOCKET_TIMEOUT_MS = 10_000;

    private static final int WORKER_CORE_POOL_SIZE = 2;
    private static final int WORKER_MAX_POOL_SIZE = 8;
    private static final int WORKER_QUEUE_CAPACITY = 32;
    private static final long WORKER_KEEP_ALIVE_SECONDS = 30L;

    private static final ExecutorService CLIENT_WORKER_EXECUTOR = createClientWorkerExecutor();

    static volatile int clientSocketTimeoutMs = CLIENT_SOCKET_TIMEOUT_MS;

    private static final String LOG_TAG = "SocketListener";

    interface AcceptSource {
        LocalSocket accept() throws IOException;
    }

    interface ServerSocketHandle extends AutoCloseable {
        LocalSocket accept() throws IOException;

        @Override
        void close() throws IOException;
    }

    interface ServerSocketFactory {
        ServerSocketHandle bind(String address) throws IOException;
    }

    interface ConnectionHandler {
        void handle(LocalSocket con) throws IOException;
    }

    interface BackoffSleeper {
        void sleep(long millis) throws InterruptedException;
    }

    interface ErrorLogger {
        void log(String message, Throwable error);
    }

    private static ExecutorService createClientWorkerExecutor() {
        AtomicInteger counter = new AtomicInteger();
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, "TermuxApiSocketWorker-" + counter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
            WORKER_CORE_POOL_SIZE,
            WORKER_MAX_POOL_SIZE,
            WORKER_KEEP_ALIVE_SECONDS,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(WORKER_QUEUE_CAPACITY),
            factory,
            new ThreadPoolExecutor.AbortPolicy()
        );
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    static ExecutorService getClientWorkerExecutor() {
        return CLIENT_WORKER_EXECUTOR;
    }

    private static boolean isFatalError(Throwable t) {
        // Treat StackOverflowError as non-fatal so pathological input only fails one connection.
        return (t instanceof VirtualMachineError && !(t instanceof StackOverflowError))
            || t instanceof ThreadDeath
            || t instanceof LinkageError;
    }

    static void runAcceptLoop(AcceptSource source, ConnectionHandler handler,
                              BackoffSleeper sleeper, ErrorLogger logger) {
        runAcceptLoop(source, handler, Runnable::run, sleeper, logger);
    }

    static void runAcceptLoop(AcceptSource source, ConnectionHandler handler,
                              Executor executor, BackoffSleeper sleeper, ErrorLogger logger) {
        int retryDelayMs = INITIAL_RETRY_MS;
        String lastAcceptErrorKey = null;
        while (!Thread.currentThread().isInterrupted()) {
            final LocalSocket accepted;
            try {
                accepted = source.accept();
            } catch (IOException e) {
                if (Thread.currentThread().isInterrupted()) break;
                String errorKey = e.getClass().getName() + ":" + e.getMessage();
                if (retryDelayMs == INITIAL_RETRY_MS || !Objects.equals(errorKey, lastAcceptErrorKey)) {
                    logger.log("Connection accept error", e);
                    lastAcceptErrorKey = errorKey;
                }
                try {
                    sleeper.sleep(retryDelayMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
                retryDelayMs = Math.min(retryDelayMs * 2, MAX_RETRY_MS);
                continue;
            }

            retryDelayMs = INITIAL_RETRY_MS;
            lastAcceptErrorKey = null;

            if (accepted == null) break;

            Runnable connectionTask = () -> {
                try (LocalSocket con = accepted) {
                    handler.handle(con);
                } catch (Throwable t) {
                    if (isFatalError(t)) {
                        throw (Error) t;
                    }
                    logger.log("Connection error", t);
                }
            };

            try {
                executor.execute(connectionTask);
            } catch (RejectedExecutionException e) {
                logger.log("Connection rejected", e);
                try {
                    accepted.close();
                } catch (IOException closeError) {
                    logger.log("Connection close error", closeError);
                }
            }
        }
    }

    static void runListenerLoop(ServerSocketFactory serverFactory, String address,
                                ConnectionHandler handler, Executor executor,
                                BackoffSleeper sleeper, ErrorLogger logger) {
        int retryDelayMs = INITIAL_RETRY_MS;
        int bindFailures = 0;
        while (!Thread.currentThread().isInterrupted()) {
            try (ServerSocketHandle listen = serverFactory.bind(address)) {
                bindFailures = 0;
                retryDelayMs = INITIAL_RETRY_MS;
                runAcceptLoop(listen::accept, handler, executor, sleeper, logger);
                break;
            } catch (Throwable t) {
                if (isFatalError(t)) {
                    throw (Error) t;
                }
                if (Thread.currentThread().isInterrupted()) {
                    break;
                }
                bindFailures++;
                logger.log("Error listening for connections (attempt " + bindFailures + "/" + MAX_BIND_RETRIES + ")", t);
                if (bindFailures >= MAX_BIND_RETRIES) {
                    break;
                }
                try {
                    sleeper.sleep(retryDelayMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
                retryDelayMs = Math.min(retryDelayMs * 2, MAX_RETRY_MS);
            }
        }
    }

    static synchronized Thread getListenerThreadForTesting() {
        return listener;
    }

    public static synchronized void createSocketListener(Application app) {
        createSocketListener(app, address -> {
            LocalServerSocket socket = new LocalServerSocket(address);
            return new ServerSocketHandle() {
                @Override
                public LocalSocket accept() throws IOException {
                    return socket.accept();
                }

                @Override
                public void close() throws IOException {
                    socket.close();
                }
            };
        }, CLIENT_WORKER_EXECUTOR, Thread::sleep, (message, error) -> Logger.logStackTraceWithMessage(LOG_TAG, message, error));
    }

    static synchronized void createSocketListener(Application app,
                                                  ServerSocketFactory serverFactory,
                                                  Executor workerExecutor,
                                                  BackoffSleeper sleeper,
                                                  ErrorLogger logger) {
        if (listener == null || !listener.isAlive()) {
            Thread thread = new Thread(() -> {
                try {
                    runListenerLoop(serverFactory, LISTEN_ADDRESS,
                        con -> handleClientConnection(app, con),
                        workerExecutor, sleeper, logger);
                } finally {
                    synchronized (SocketListener.class) {
                        if (listener == Thread.currentThread()) {
                            listener = null;
                        }
                    }
                }
            }, "TermuxApiSocketListener");
            listener = thread;
            thread.start();
        }
    }

    static void handleClientConnection(Application app, LocalSocket con) throws IOException {
        con.setSoTimeout(clientSocketTimeoutMs);
        try (DataInputStream in = new DataInputStream(con.getInputStream());
             BufferedWriter out = new BufferedWriter(new OutputStreamWriter(con.getOutputStream(), StandardCharsets.UTF_8))) {
            // only accept connections from Termux programs
            if (con.getPeerCredentials().getUid() != app.getApplicationInfo().uid) {
                return;
            }
            try {
                int length = in.readUnsignedShort();
                byte[] b = new byte[length];
                in.readFully(b);
                String cmdline = new String(b, StandardCharsets.UTF_8);

                Intent intent = new Intent(app.getApplicationContext(), TermuxApiReceiver.class);
                if (!parseCommandLine(cmdline, intent, out)) {
                    out.flush();
                    return;
                }

                app.getApplicationContext().sendOrderedBroadcast(intent, null);
                // send a null byte as a sign that the arguments have been successfully received,
                // parsed and the broadcast receiver is called
                con.getOutputStream().write(0);
                con.getOutputStream().flush();
            } catch (Exception e) {
                Logger.logStackTraceWithMessage(LOG_TAG, "Error parsing arguments", e);
                out.write("Exception in the plugin\n");
                out.flush();
            }
        }
    }

    static final class StringExtrasScanResult {
        final String remaining;
        final String error;

        StringExtrasScanResult(String remaining, String error) {
            this.remaining = remaining;
            this.error = error;
        }
    }

    private static boolean isNonStringTwoArgFlag(String token) {
        return "--ez".equals(token) || "--ei".equals(token) || "--el".equals(token)
            || "--ef".equals(token) || "--eia".equals(token) || "--ela".equals(token);
    }

    private static int skipWhitespace(String s, int index, StringBuilder copyTarget) {
        int len = s.length();
        while (index < len && Character.isWhitespace(s.charAt(index))) {
            if (copyTarget != null) {
                copyTarget.append(s.charAt(index));
            }
            index++;
        }
        return index;
    }

    private static int scanTokenEnd(String s, int index) {
        int len = s.length();
        while (index < len && !Character.isWhitespace(s.charAt(index))) {
            index++;
        }
        return index;
    }

    static StringExtrasScanResult extractStringExtras(String cmdline,
                                                      Map<String, String> stringExtras,
                                                      Map<String, String[]> stringArrayExtras) {
        StringBuilder remaining = new StringBuilder(cmdline.length());
        int len = cmdline.length();
        int i = 0;

        while (i < len) {
            int wsStart = i;
            i = skipWhitespace(cmdline, i, null);
            if (i >= len) {
                remaining.append(cmdline, wsStart, i);
                break;
            }

            int tokenStart = i;
            int tokenEnd = scanTokenEnd(cmdline, i);
            String token = cmdline.substring(tokenStart, tokenEnd);

            if ("-e".equals(token) || "--es".equals(token) || "--esa".equals(token)) {
                i = skipWhitespace(cmdline, tokenEnd, null);
                if (i == tokenEnd || i >= len) {
                    return new StringExtrasScanResult(null, "Invalid string extra: missing key for " + token + "\n");
                }

                int keyStart = i;
                int keyEnd = scanTokenEnd(cmdline, i);
                String key = cmdline.substring(keyStart, keyEnd);

                i = skipWhitespace(cmdline, keyEnd, null);
                if (i == keyEnd || i >= len) {
                    return new StringExtrasScanResult(null, "Invalid string extra: missing value for " + key + "\n");
                }

                if (cmdline.charAt(i) != '"') {
                    return new StringExtrasScanResult(null, "Invalid string extra: expected quoted value for " + key + "\n");
                }
                i++; // consume opening quote

                if ("--esa".equals(token)) {
                    List<String> items = new ArrayList<>();
                    StringBuilder current = new StringBuilder();
                    boolean closed = false;
                    while (i < len) {
                        char c = cmdline.charAt(i);
                        if (c == '\\') {
                            if (i + 1 >= len) {
                                break;
                            }
                            char next = cmdline.charAt(i + 1);
                            if (next == '\\' || next == '"' || next == ',') {
                                current.append(next);
                            } else {
                                current.append('\\').append(next);
                            }
                            i += 2;
                        } else if (c == '"') {
                            closed = true;
                            i++;
                            break;
                        } else if (c == ',') {
                            items.add(current.toString());
                            current.setLength(0);
                            i++;
                        } else {
                            current.append(c);
                            i++;
                        }
                    }
                    if (!closed) {
                        return new StringExtrasScanResult(null, "Unterminated string array extra for " + key + "\n");
                    }
                    if (i < len && !Character.isWhitespace(cmdline.charAt(i))) {
                        return new StringExtrasScanResult(null, "Malformed string array extra for " + key + "\n");
                    }
                    items.add(current.toString());
                    stringArrayExtras.put(key, items.toArray(new String[0]));
                } else {
                    StringBuilder value = new StringBuilder();
                    boolean closed = false;
                    while (i < len) {
                        char c = cmdline.charAt(i);
                        if (c == '\\') {
                            if (i + 1 >= len) {
                                break;
                            }
                            char next = cmdline.charAt(i + 1);
                            if (next == '\\' || next == '"') {
                                value.append(next);
                            } else {
                                value.append('\\').append(next);
                            }
                            i += 2;
                        } else if (c == '"') {
                            closed = true;
                            i++;
                            break;
                        } else {
                            value.append(c);
                            i++;
                        }
                    }
                    if (!closed) {
                        return new StringExtrasScanResult(null, "Unterminated string extra for " + key + "\n");
                    }
                    if (i < len && !Character.isWhitespace(cmdline.charAt(i))) {
                        return new StringExtrasScanResult(null, "Malformed string extra for " + key + "\n");
                    }
                    stringExtras.put(key, value.toString());
                }

                // Preserve whitespace separation between surrounding non-string tokens.
                if (remaining.length() > 0 && !Character.isWhitespace(remaining.charAt(remaining.length() - 1))) {
                    remaining.append(' ');
                }
            } else {
                remaining.append(cmdline, wsStart, tokenEnd);
                i = tokenEnd;

                int passthroughTokens = 0;
                if (isNonStringTwoArgFlag(token)) {
                    passthroughTokens = 2;
                } else if ("-a".equals(token)) {
                    passthroughTokens = 1;
                }
                for (int p = 0; p < passthroughTokens && i < len; p++) {
                    int nextStart = skipWhitespace(cmdline, i, remaining);
                    if (nextStart >= len) {
                        i = nextStart;
                        break;
                    }
                    int nextEnd = scanTokenEnd(cmdline, nextStart);
                    remaining.append(cmdline, nextStart, nextEnd);
                    i = nextEnd;
                }
            }
        }

        return new StringExtrasScanResult(remaining.toString(), null);
    }

    static boolean parseCommandLine(String cmdline, Intent intent, BufferedWriter out) throws IOException {
        HashMap<String, String> stringExtras = new HashMap<>();
        HashMap<String, String[]> stringArrayExtras = new HashMap<>();
        HashMap<String, Boolean> booleanExtras = new HashMap<>();
        HashMap<String, Integer> intExtras = new HashMap<>();
        HashMap<String, Long> longExtras = new HashMap<>();
        HashMap<String, Float> floatExtras = new HashMap<>();
        HashMap<String, int[]> intArrayExtras = new HashMap<>();
        HashMap<String, long[]> longArrayExtras = new HashMap<>();
        boolean err = false;

        // Extract and remove quoted string extras first with a character-level scanner so embedded
        // arguments and escape sequences are handled without regex backtracking or lookbehind bugs.
        StringExtrasScanResult scanResult = extractStringExtras(cmdline, stringExtras, stringArrayExtras);
        if (scanResult.error != null) {
            Logger.logInfo(LOG_TAG, scanResult.error);
            out.write(scanResult.error);
            return false;
        }
        cmdline = scanResult.remaining;

        Matcher m = EXTRA_BOOLEAN.matcher(cmdline);
        while (m.find()) {
            String value = m.group(2);
            value = value != null ? value.toLowerCase(Locale.ROOT) : null;
            Boolean arg = null;

            if ("true".equals(value) || "t".equals(value)) {
                arg = true;
            } else if ("false".equals(value) || "f".equals(value)) {
                arg = false;
            } else {
                try {
                    if (value != null)
                        arg = Integer.decode(value) != 0;
                } catch (NumberFormatException ex) {
                    // Ignore
                }
            }
            if (arg == null) {
                String msg = "Invalid boolean extra: " + m.group(0) + "\n";
                Logger.logInfo(LOG_TAG, msg);
                out.write(msg);
                err = true;
                break;
            }
            booleanExtras.put(m.group(1), arg);
        }
        cmdline = m.replaceAll("");

        m = EXTRA_INT.matcher(cmdline);
        while (m.find()) {
            try {
                intExtras.put(m.group(1), Integer.parseInt(Objects.requireNonNull(m.group(2))));
            } catch (NumberFormatException e) {
                String msg = "Invalid integer extra: " + m.group(0) + "\n";
                Logger.logInfo(LOG_TAG, msg);
                out.write(msg);
                err = true;
                break;
            }
        }
        cmdline = m.replaceAll("");

        m = EXTRA_LONG.matcher(cmdline);
        while (m.find()) {
            try {
                longExtras.put(m.group(1), Long.parseLong(Objects.requireNonNull(m.group(2))));
            } catch (NumberFormatException e) {
                String msg = "Invalid long extra: " + m.group(0) + "\n";
                Logger.logInfo(LOG_TAG, msg);
                out.write(msg);
                err = true;
                break;
            }
        }
        cmdline = m.replaceAll("");

        m = EXTRA_FLOAT.matcher(cmdline);
        while (m.find()) {
            try {
                floatExtras.put(m.group(1), Float.parseFloat(Objects.requireNonNull(m.group(2))));
            } catch (NumberFormatException e) {
                String msg = "Invalid float extra: " + m.group(0) + "\n";
                Logger.logInfo(LOG_TAG, msg);
                out.write(msg);
                err = true;
                break;
            }
        }
        cmdline = m.replaceAll("");

        m = EXTRA_INT_LIST.matcher(cmdline);
        while (m.find()) {
            try {
                String[] parts = Objects.requireNonNull(m.group(2)).split(",");
                int[] ints = new int[parts.length];
                for (int i = 0; i < parts.length; i++) {
                    ints[i] = Integer.parseInt(parts[i]);
                }
                intArrayExtras.put(m.group(1), ints);
            } catch (NumberFormatException e) {
                String msg = "Invalid int array extra: " + m.group(0) + "\n";
                Logger.logInfo(LOG_TAG, msg);
                out.write(msg);
                err = true;
                break;
            }
        }
        cmdline = m.replaceAll("");

        m = EXTRA_LONG_LIST.matcher(cmdline);
        while (m.find()) {
            try {
                String[] parts = Objects.requireNonNull(m.group(2)).split(",");
                long[] longs = new long[parts.length];
                for (int i = 0; i < parts.length; i++) {
                    longs[i] = Long.parseLong(parts[i]);
                }
                longArrayExtras.put(m.group(1), longs);
            } catch (NumberFormatException e) {
                String msg = "Invalid long array extra: " + m.group(0) + "\n";
                Logger.logInfo(LOG_TAG, msg);
                out.write(msg);
                err = true;
                break;
            }
        }
        cmdline = m.replaceAll("");

        m = ACTION.matcher(cmdline);
        while (m.find()) {
            intent.setAction(m.group(1));
        }
        cmdline = m.replaceAll("");

        m = EXTRA_UNSUPPORTED.matcher(cmdline);
        if (m.find()) {
            String msg = "Unsupported argument type: " + m.group(0) + "\n";
            Logger.logInfo(LOG_TAG, msg);
            out.write(msg);
            err = true;
        }
        cmdline = m.replaceAll("");

        // check if there are any non-whitespace characters left after parsing all the options
        cmdline = cmdline.replaceAll("\\s", "");
        if (!"".equals(cmdline)) {
            String msg = "Unsupported options: " + cmdline + "\n";
            Logger.logInfo(LOG_TAG, msg);
            out.write(msg);
            err = true;
        }

        if (err) {
            return false;
        }

        // set the intent extras
        for (Map.Entry<String, String> e : stringExtras.entrySet()) {
            intent.putExtra(e.getKey(), e.getValue());
        }
        for (Map.Entry<String, String[]> e : stringArrayExtras.entrySet()) {
            intent.putExtra(e.getKey(), e.getValue());
        }
        for (Map.Entry<String, Integer> e : intExtras.entrySet()) {
            intent.putExtra(e.getKey(), e.getValue());
        }
        for (Map.Entry<String, Long> e : longExtras.entrySet()) {
            intent.putExtra(e.getKey(), e.getValue());
        }
        for (Map.Entry<String, Boolean> e : booleanExtras.entrySet()) {
            intent.putExtra(e.getKey(), e.getValue());
        }
        for (Map.Entry<String, Float> e : floatExtras.entrySet()) {
            intent.putExtra(e.getKey(), e.getValue());
        }
        for (Map.Entry<String, int[]> e : intArrayExtras.entrySet()) {
            intent.putExtra(e.getKey(), e.getValue());
        }
        for (Map.Entry<String, long[]> e : longArrayExtras.entrySet()) {
            intent.putExtra(e.getKey(), e.getValue());
        }

        // Strip untrusted internal ResultReturner state extras at ingress.
        ResultReturner.stripInternalExtras(intent);
        return true;
    }

}
