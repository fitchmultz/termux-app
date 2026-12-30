package com.termux.api.util;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.BroadcastReceiver.PendingResult;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.net.LocalSocketAddress.Namespace;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.util.JsonWriter;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.android.PackageUtils;
import com.termux.shared.data.IntentUtils;
import com.termux.shared.file.FileUtils;
import com.termux.shared.file.filesystem.FileType;
import com.termux.shared.logger.Logger;
import com.termux.shared.markdown.MarkdownUtils;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.plugins.TermuxPluginUtils;

import java.io.ByteArrayOutputStream;
import java.io.FileDescriptor;
import java.io.FilterWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.Writer;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public abstract class ResultReturner {

    /** Marker for services that invoke {@link #returnData} from their own worker thread. */
    public interface SynchronousWorker {}

    private static final String LOG_TAG = "ResultReturner";

    /**
     * An extra intent parameter which specifies a unix socket address where output from the API
     * call should be written.
     */
    private static final String SOCKET_OUTPUT_EXTRA = "socket_output";

    /**
     * An extra intent parameter which specifies a unix socket address where input to the API call
     * can be read from.
     */
    private static final String SOCKET_INPUT_EXTRA = "socket_input";

    /**
     * An `int` extra intent parameter for the `pid` of the API server that sent the command returned by
     * `getpid()`.
     *
     * A `pid` and `starttime` combo can uniquely identify a process even if pid gets recycled,
     * check {@link #API_SERVER_STARTTIME_EXTRA}.
     *
     * This is passed by the client themselves and is considered untrusted, it must not be used for
     * access control.
     *
     * - https://manpages.debian.org/testing/manpages-dev/getpid.2.en.html
     */
    private static final String API_SERVER_PID_EXTRA = "api_server_pid";

    /**
     * An `int` extra intent parameter for the `uid` of the API server that sent the command returned by
     * `getuid()`.
     *
     * This is passed by the client themselves and is considered untrusted, it must not be used for
     * access control.
     *
     * - https://manpages.debian.org/testing/manpages-dev/getuid.2.en.html
     */
    private static final String API_SERVER_UID_EXTRA = "api_server_uid";

    /**
     * A `long` extra intent parameter for the `starttime` of the API server that sent the command
     * from the field 22 of `/proc/<pid>/stat` file.
     *
     * A `pid` and `starttime` combo can uniquely identify a process even if pid gets recycled,
     * check {@link #API_SERVER_PID_EXTRA}.
     *
     * This is passed by the client themselves and is considered untrusted, it must not be used for
     * access control.
     *
     * > The time the process started after system boot.
     * > Since Linux 2.6, the value is expressed in clock ticks (divide by sysconf(_SC_CLK_TCK)).
     *
     * - https://manpages.debian.org/testing/manpages/proc_pid_stat.5.en.html
     */
    private static final String API_SERVER_STARTTIME_EXTRA = "api_server_starttime";

    /**
     * Legacy internal extra name that must never be trusted from callers and is stripped at ingress
     * and during {@link #copyIntentExtras(Intent, Intent)}.
     */
    public static final String __RETURN_DATA_CALLED_EXTRA = "__return_data_called";

    /** Default per-operation socket timeout for local IPC sockets. */
    static final int DEFAULT_SOCKET_TIMEOUT_MS = 30_000;

    /** Default end-to-end transport deadline before sockets are closed and the worker is interrupted. */
    static final long DEFAULT_TRANSPORT_DEADLINE_MS = TimeUnit.MINUTES.toMillis(5);

    /** Default maximum bytes buffered by {@link WithStringInput} (8 MiB). */
    public static final int DEFAULT_MAX_STRING_INPUT_BYTES = 8 * 1024 * 1024;

    private static final int EXECUTOR_MAX_POOL_SIZE = 16;
    private static final int EXECUTOR_CORE_POOL_SIZE = EXECUTOR_MAX_POOL_SIZE;
    private static final int EXECUTOR_QUEUE_CAPACITY = 64;
    private static final long EXECUTOR_KEEP_ALIVE_SECONDS = 30L;
    private static final int REJECTION_SOCKET_TIMEOUT_MS = 2_000;
    private static final int REJECTION_QUEUE_CAPACITY = 128;

    interface LocalSocketFactory {
        LocalSocket create();
    }

    interface ErrorNotifier {
        void notifyError(Context context, String logTag, String title, String header, String message, Throwable t);
    }

    interface ApiServerAliveChecker {
        @Nullable
        Boolean isAlive(@NonNull Context context, Intent intent, boolean logMessage);
    }

    private static final Map<Intent, Boolean> RETURNED_INTENTS = new WeakHashMap<>();

    private static final ExecutorService DEFAULT_EXECUTOR = createDefaultExecutor();
    private static final ExecutorService DEFAULT_REJECTION_CLEANUP_EXECUTOR = createDefaultRejectionCleanupExecutor();
    private static final ScheduledExecutorService DEADLINE_SCHEDULER =
        Executors.newSingleThreadScheduledExecutor(createDaemonThreadFactory("TermuxApiResultDeadline-"));

    private static final LocalSocketFactory DEFAULT_SOCKET_FACTORY = LocalSocket::new;
    private static final ErrorNotifier DEFAULT_ERROR_NOTIFIER = (ctx, logTag, title, header, message, t) ->
        TermuxPluginUtils.sendPluginCommandErrorNotification(ctx, logTag, title, header,
            MarkdownUtils.getMarkdownCodeForString(Logger.getMessageAndStackTraceString(message, t), true),
            false, false, true);
    private static final ApiServerAliveChecker DEFAULT_ALIVE_CHECKER = ResultReturner::isApiServerAlive;

    static volatile ExecutorService resultExecutor = DEFAULT_EXECUTOR;
    static volatile ExecutorService rejectionCleanupExecutor = DEFAULT_REJECTION_CLEANUP_EXECUTOR;
    static volatile LocalSocketFactory socketFactory = DEFAULT_SOCKET_FACTORY;
    static volatile ErrorNotifier errorNotifier = DEFAULT_ERROR_NOTIFIER;
    static volatile ApiServerAliveChecker apiServerAliveChecker = DEFAULT_ALIVE_CHECKER;
    static volatile int socketTimeoutMs = DEFAULT_SOCKET_TIMEOUT_MS;
    static volatile long transportDeadlineMs = DEFAULT_TRANSPORT_DEADLINE_MS;
    static volatile int maxStringInputBytes = DEFAULT_MAX_STRING_INPUT_BYTES;

    private static ExecutorService createDefaultExecutor() {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
            EXECUTOR_CORE_POOL_SIZE,
            EXECUTOR_MAX_POOL_SIZE,
            EXECUTOR_KEEP_ALIVE_SECONDS,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(EXECUTOR_QUEUE_CAPACITY),
            createDaemonThreadFactory("TermuxApiResultReturner-"),
            new ThreadPoolExecutor.AbortPolicy()
        );
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    private static ExecutorService createDefaultRejectionCleanupExecutor() {
        return new ThreadPoolExecutor(
            0,
            1,
            15L,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(REJECTION_QUEUE_CAPACITY),
            createDaemonThreadFactory("TermuxApiResultReject-"),
            new ThreadPoolExecutor.AbortPolicy()
        );
    }

    private static ThreadFactory createDaemonThreadFactory(String prefix) {
        AtomicInteger counter = new AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(runnable, prefix + counter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }

    static ExecutorService getDefaultExecutor() {
        return DEFAULT_EXECUTOR;
    }

    static void resetTestHooks() {
        resultExecutor = DEFAULT_EXECUTOR;
        rejectionCleanupExecutor = DEFAULT_REJECTION_CLEANUP_EXECUTOR;
        socketFactory = DEFAULT_SOCKET_FACTORY;
        errorNotifier = DEFAULT_ERROR_NOTIFIER;
        apiServerAliveChecker = DEFAULT_ALIVE_CHECKER;
        socketTimeoutMs = DEFAULT_SOCKET_TIMEOUT_MS;
        transportDeadlineMs = DEFAULT_TRANSPORT_DEADLINE_MS;
        maxStringInputBytes = DEFAULT_MAX_STRING_INPUT_BYTES;
    }

    public static void stripInternalExtras(@Nullable Intent intent) {
        if (intent != null) {
            intent.removeExtra(__RETURN_DATA_CALLED_EXTRA);
        }
    }

    public interface ResultWriter {
        void writeResult(PrintWriter out) throws Exception;
    }

    /**
     * Possible subclass of {@link ResultWriter} when input is to be read from {@link #SOCKET_INPUT_EXTRA}.
     */
    public static abstract class WithInput implements ResultWriter {
        protected InputStream in;

        public void setInput(InputStream inputStream) throws Exception {
            this.in = inputStream;
        }
    }

    /**
     * Possible subclass of {@link ResultWriter} when the output is binary data instead of text.
     */
    public static abstract class BinaryOutput implements ResultWriter {
        private OutputStream out;

        public void setOutput(OutputStream outputStream) {
            this.out = outputStream;
        }

        public abstract void writeResult(OutputStream out) throws Exception;

        /**
         * writeResult with a PrintWriter is marked as final and overwritten, so you don't accidentally use it
         */
        public final void writeResult(PrintWriter unused) throws Exception {
            writeResult(out);
            out.flush();
        }
    }

    /**
     * Possible marker interface for a {@link ResultWriter} when input is to be read from {@link #SOCKET_INPUT_EXTRA}.
     */
    public static abstract class WithStringInput extends WithInput {
        protected String inputString;

        protected boolean trimInput() {
            return true;
        }

        protected int getMaxInputBytes() {
            return maxStringInputBytes;
        }

        @Override
        public final void setInput(InputStream inputStream) throws Exception {
            int maxBytes = getMaxInputBytes();
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int totalRead = 0;
            int l;
            while ((l = inputStream.read(buffer)) > 0) {
                if (maxBytes >= 0 && l > maxBytes - totalRead) {
                    throw new IOException("Input stream exceeds maximum allowed size of " + maxBytes + " bytes");
                }
                baos.write(buffer, 0, l);
                totalRead += l;
            }
            inputString = new String(baos.toByteArray(), StandardCharsets.UTF_8);
            if (trimInput()) inputString = inputString.trim();
        }
    }

    public static abstract class WithAncillaryFd implements ResultWriter {
        private LocalSocket outputSocket = null;
        private final ParcelFileDescriptor[] pfds = { null };

        public final void setOutputSocketForFds(LocalSocket outputSocket) {
            this.outputSocket = outputSocket;
        }

        /**
         * Borrows {@code fd} by duplicating it with {@link ParcelFileDescriptor#fromFd(int)},
         * sends the duplicate as ancillary data on the output socket, and leaves ownership of the
         * caller's original descriptor untouched.
         */
        public final void sendFd(PrintWriter out, int fd) throws IOException {
            if (this.outputSocket == null) {
                throw new IllegalStateException("Output socket is not set for ancillary file descriptor transfer");
            }
            // If fd already sent, then error out as we only support sending one currently.
            if (this.pfds[0] != null) {
                Logger.logStackTraceWithMessage(LOG_TAG, "File descriptor already sent", new Exception());
                return;
            }

            ParcelFileDescriptor dup = ParcelFileDescriptor.fromFd(fd);
            this.pfds[0] = dup;
            FileDescriptor[] fds = { dup.getFileDescriptor() };

            // Set fd to be sent
            outputSocket.setFileDescriptorsForSend(fds);
            try {
                // As per the docs:
                // > The file descriptors will be sent with the next write of normal data, and will be
                //   delivered in a single ancillary message.
                // - https://developer.android.com/reference/android/net/LocalSocket#setFileDescriptorsForSend(java.io.FileDescriptor[])
                // So we write the `@` character. It is not special, it is just the chosen character
                // expected as the message by the native `termux-api` command when a fd is sent.
                // - https://github.com/termux/termux-api-package/blob/e62bdadea3f26b60430bb85248f300fee68ecdcc/termux-api.c#L358
                out.print("@");

                // Actually send the fd by flushing the data previously written (`@`) as PrintWriter is buffered.
                out.flush();
            } finally {
                // Clear existing fd after it has been sent (or failed), otherwise it will get sent for
                // every subsequent data write. Android will not clear it automatically.
                // - https://cs.android.com/android/platform/superproject/main/+/main:frameworks/base/core/java/android/net/LocalSocketImpl.java;l=523?q=setFileDescriptorsForSend
                // - https://cs.android.com/android/_/android/platform/frameworks/base/+/refs/tags/android-14.0.0_r1:core/jni/android_net_LocalSocketImpl.cpp;l=194
                try {
                    outputSocket.setFileDescriptorsForSend(null);
                } catch (Exception e) {
                    Logger.logStackTraceWithMessage(LOG_TAG, "Failed to clear ancillary file descriptors", e);
                }
            }
        }

        public final void cleanupFds() {
            ParcelFileDescriptor local = this.pfds[0];
            this.pfds[0] = null;
            if (local != null) {
                try {
                    local.close();
                } catch (IOException e) {
                    Logger.logStackTraceWithMessage(LOG_TAG, "Failed to close file descriptor", e);
                }
            }
        }
    }

    private static final class NonClosingWriter extends FilterWriter {
        boolean closed;

        NonClosingWriter(@NonNull Writer out) {
            super(out);
        }

        @Override
        public void close() throws IOException {
            closed = true;
            flush();
        }
    }

    private static final class NonClosingPrintWriter extends PrintWriter {
        NonClosingPrintWriter(@NonNull Writer out) {
            super(out);
        }

        @Override
        public void close() {
            flush();
        }
    }

    private static final class DeadlineState {
        boolean completed;
        boolean timedOut;

        synchronized boolean isTimedOut() {
            return timedOut;
        }
    }

    public static abstract class ResultJsonWriter implements ResultWriter {
        @Override
        public final void writeResult(PrintWriter out) throws Exception {
            NonClosingWriter nonClosing = new NonClosingWriter(out);
            JsonWriter writer = new JsonWriter(nonClosing);
            writer.setIndent("  ");
            writeJson(writer);
            if (!nonClosing.closed) {
                writer.flush();
            }
            out.println(); // To add trailing newline.
        }

        public abstract void writeJson(JsonWriter out) throws Exception;
    }

    /**
     * Just tell termux-api.c that we are done.
     */
    public static void noteDone(@Nullable BroadcastReceiver receiver, @NonNull Context context, final Intent intent) {
        returnData(receiver, context, intent, null, null);
    }

    public static void copyIntentExtras(Intent origIntent, Intent newIntent) {
        newIntent.putExtra("api_method", origIntent.getStringExtra("api_method"));
        newIntent.putExtra(SOCKET_OUTPUT_EXTRA, origIntent.getStringExtra(SOCKET_OUTPUT_EXTRA));
        newIntent.putExtra(SOCKET_INPUT_EXTRA, origIntent.getStringExtra(SOCKET_INPUT_EXTRA));
        newIntent.putExtra(API_SERVER_PID_EXTRA, origIntent.getIntExtra(API_SERVER_PID_EXTRA, -1));
        newIntent.putExtra(API_SERVER_UID_EXTRA, origIntent.getIntExtra(API_SERVER_UID_EXTRA, -1));
        newIntent.putExtra(API_SERVER_STARTTIME_EXTRA, origIntent.getLongExtra(API_SERVER_STARTTIME_EXTRA, -1));
        stripInternalExtras(newIntent);
    }

    /**
     * Get {@link LocalSocketAddress} for a socket address.
     *
     * If socket address starts with a path separator `/`, then a {@link Namespace#FILESYSTEM}
     * {@link LocalSocketAddress} is returned, otherwise an {@link Namespace#ABSTRACT}.
     *
     * The `termux-api-package` versions `<= 0.58.0` create a abstract namespace socket and higher
     * version create filesystem path socket.
     *
     * - https://man7.org/linux/man-pages/man7/unix.7.html
     */
    public static LocalSocketAddress getApiLocalSocketAddress(@NonNull Context context,
                                                              @NonNull String socketLabel, @NonNull String socketAddress) {
        if (socketAddress.startsWith("/")) {
            isPathInTermuxAppDataDirectory(context, socketLabel + " socket address",
                    socketAddress, /* `throwException` */ true);

            return new LocalSocketAddress(socketAddress, Namespace.FILESYSTEM);
        } else {
            return new LocalSocketAddress(socketAddress, Namespace.ABSTRACT);
        }
    }

    public static boolean isPathInTermuxAppDataDirectory(@NonNull Context context,
                                                         @NonNull String label,
                                                         String path,
                                                         boolean throwException) {
        if (path == null || !path.startsWith("/")) return false;

        ApplicationInfo termuxApplicationInfo = PackageUtils.getApplicationInfoForPackage(context,
                TermuxConstants.TERMUX_PACKAGE_NAME);
        if (termuxApplicationInfo == null) {
            if (throwException) {
                throw new RuntimeException("Failed to get ApplicationInfo for the Termux app package: " +
                    TermuxConstants.TERMUX_PACKAGE_NAME);
            }
            return false;
        }

        List<String> termuxAppDataDirectories = Arrays.asList(termuxApplicationInfo.dataDir,
                TermuxConstants.TERMUX_INTERNAL_PRIVATE_APP_DATA_DIR_PATH);
        if (!FileUtils.isPathInDirPaths(path, termuxAppDataDirectories, true)) {
            if (throwException) {
                throw new RuntimeException("The " + label + " \"" + path + "\"" +
                        " is not under Termux app data directories: " + termuxAppDataDirectories);
            }
            return false;
        }

        return true;
    }

    public static boolean shouldRunThreadForResultRunnable(@NonNull Context context) {
        return !(context instanceof SynchronousWorker);
    }

    /**
     * Run in a separate thread, unless the context is a {@link SynchronousWorker}.
     */
    public static void returnData(@NonNull Context context, final Intent intent, final ResultWriter resultWriter) {
        returnData(null, context, intent, resultWriter, null);
    }

    /**
     * Run in a separate thread, unless the context is a {@link SynchronousWorker}.
     */
    public static void returnData(@NonNull Context context, final Intent intent, final ResultWriter resultWriter,
                                  @Nullable final Runnable onFinished) {
        returnData(null, context, intent, resultWriter, onFinished);
    }

    /**
     * Run in a separate thread for a broadcast receiver or context.
     */
    public static void returnData(@Nullable BroadcastReceiver receiver, @NonNull Context context,
                                  final Intent intent, final ResultWriter resultWriter) {
        returnData(receiver, context, intent, resultWriter, null);
    }

    private static void invokeOnFinished(@Nullable final Runnable onFinished) {
        if (onFinished != null) {
            try {
                onFinished.run();
            } catch (Exception e) {
                Logger.logStackTraceWithMessage(LOG_TAG, "Failed to run onFinished", e);
            }
        }
    }

    private static void finishResult(final boolean isOrderedBroadcast,
                                     @Nullable final PendingResult asyncResult,
                                     @Nullable final Activity activity,
                                     final int resultCode) {
        if (asyncResult != null) {
            try {
                if (isOrderedBroadcast) {
                    asyncResult.setResultCode(resultCode);
                }
            } catch (Exception e) {
                Logger.logStackTraceWithMessage(LOG_TAG, "Failed to set broadcast result code", e);
            }
            try {
                asyncResult.finish();
            } catch (Exception e) {
                Logger.logStackTraceWithMessage(LOG_TAG, "Failed to finish PendingResult", e);
            }
        } else if (activity != null) {
            Runnable finishActivity = () -> {
                try {
                    activity.setResult(resultCode);
                } catch (Exception e) {
                    Logger.logStackTraceWithMessage(LOG_TAG, "Failed to set activity result", e);
                }
                try {
                    activity.finish();
                } catch (Exception e) {
                    Logger.logStackTraceWithMessage(LOG_TAG, "Failed to finish activity", e);
                }
            };
            Looper mainLooper = Looper.getMainLooper();
            if (mainLooper != null && Looper.myLooper() != mainLooper) {
                new Handler(mainLooper).post(finishActivity);
            } else {
                finishActivity.run();
            }
        }
    }

    private static void abortSocket(@Nullable LocalSocket socket) {
        if (socket == null) return;
        try {
            socket.shutdownInput();
        } catch (Exception ignored) {
        }
        try {
            socket.shutdownOutput();
        } catch (Exception ignored) {
        }
        try {
            socket.close();
        } catch (Exception ignored) {
        }
    }

    private static void sendRejectionErrorAndFinish(@NonNull Context appContext,
                                                    @NonNull Intent intent,
                                                    boolean isOrderedBroadcast,
                                                    @Nullable PendingResult asyncResult,
                                                    @Nullable Activity activity,
                                                    @Nullable Runnable onFinished,
                                                    @NonNull AtomicBoolean finalized) {
        String outputSocketAddress = intent.getStringExtra(SOCKET_OUTPUT_EXTRA);
        if (outputSocketAddress == null || outputSocketAddress.isEmpty()) {
            if (finalized.compareAndSet(false, true)) {
                finishResult(isOrderedBroadcast, asyncResult, activity, 1);
                invokeOnFinished(onFinished);
            }
            return;
        }

        try {
            rejectionCleanupExecutor.execute(() -> {
                LocalSocket outputSocket = null;
                AtomicReference<LocalSocket> activeSocket = new AtomicReference<>();
                ScheduledFuture<?> abortFuture = null;
                try {
                    outputSocket = socketFactory.create();
                    activeSocket.set(outputSocket);
                    int timeoutMs = Math.min(socketTimeoutMs > 0 ? socketTimeoutMs : REJECTION_SOCKET_TIMEOUT_MS,
                        REJECTION_SOCKET_TIMEOUT_MS);
                    abortFuture = DEADLINE_SCHEDULER.schedule(() -> abortSocket(activeSocket.get()),
                        timeoutMs, TimeUnit.MILLISECONDS);
                    outputSocket.connect(getApiLocalSocketAddress(appContext, "output", outputSocketAddress));
                    outputSocket.setSoTimeout(timeoutMs);
                    OutputStream os = outputSocket.getOutputStream();
                    os.write("{\"error\": \"Too many concurrent API requests\"}\n".getBytes(StandardCharsets.UTF_8));
                    os.flush();
                } catch (Throwable ignored) {
                    // Best-effort unblock of CLI parent on executor saturation.
                } finally {
                    if (abortFuture != null) {
                        abortFuture.cancel(false);
                    }
                    activeSocket.set(null);
                    if (outputSocket != null) {
                        try {
                            outputSocket.close();
                        } catch (Exception ignored) {
                        }
                    }
                    if (finalized.compareAndSet(false, true)) {
                        finishResult(isOrderedBroadcast, asyncResult, activity, 1);
                        invokeOnFinished(onFinished);
                    }
                }
            });
        } catch (RejectedExecutionException fallbackRejected) {
            if (finalized.compareAndSet(false, true)) {
                finishResult(isOrderedBroadcast, asyncResult, activity, 1);
                invokeOnFinished(onFinished);
            }
        }
    }

    static boolean isClientGoneConnectException(@NonNull Throwable t) {
        if (!(t instanceof IOException)) return false;
        String message = t.getMessage();
        if (message == null) return false;
        return message.contains("Connection refused") || message.contains("No such file or directory");
    }

    static boolean shouldSendErrorNotification(@NonNull Context appContext, @Nullable Intent intent,
                                               @NonNull Throwable t, boolean inConnectPhase) {
        if (inConnectPhase && isClientGoneConnectException(t)) {
            Boolean apiServerAlive = intent != null ? apiServerAliveChecker.isAlive(appContext, intent, true) : null;
            // If API server is still alive and connect still failed, only then show notification.
            // The client API server process may exit early without waiting for result (yielding
            // ECONNREFUSED on abstract sockets or ENOENT on unlinked filesystem sockets).
            return Boolean.TRUE.equals(apiServerAlive);
        }
        return true;
    }

    /**
     * Run in a bounded background worker pool, unless the context is a {@link SynchronousWorker},
     * invoking {@code onFinished} unconditionally exactly once when the transport attempt finishes
     * or fails (including pre-transport setup or executor rejection errors).
     */
    public static void returnData(@Nullable BroadcastReceiver receiver, @NonNull Context context,
                                  final Intent intent, final ResultWriter resultWriter,
                                  @Nullable final Runnable onFinished) {
        final Activity activity = (context instanceof Activity) ? (Activity) context : null;
        // Capture ordered-broadcast state before goAsync(), which clears BroadcastReceiver.mPendingResult.
        final boolean isOrderedBroadcast = receiver != null && receiver.isOrderedBroadcast();
        PendingResult asyncResult = null;
        final Runnable runnable;
        final boolean runInThread;
        final Context appContext;
        final AtomicBoolean finalized = new AtomicBoolean(false);

        try {
            if (context == null) {
                throw new IllegalArgumentException("Context cannot be null");
            }
            if (intent == null) {
                throw new IllegalArgumentException("Intent cannot be null");
            }
            Context resolvedAppContext = context.getApplicationContext();
            appContext = resolvedAppContext != null ? resolvedAppContext : context;

            // Never trust caller-supplied __return_data_called extras; track duplicate calls
            // internally by Intent identity.
            stripInternalExtras(intent);
            final boolean returnDataCalled;
            synchronized (RETURNED_INTENTS) {
                returnDataCalled = RETURNED_INTENTS.put(intent, Boolean.TRUE) != null;
            }

            final PendingResult pendingResult = (receiver != null && !returnDataCalled) ? receiver.goAsync() : null;
            asyncResult = pendingResult;

            // Store caller function stack trace to add to exception messages thrown inside `Runnable`
            // lambda in case its run in a worker thread as it will not be included by default.
            runInThread = shouldRunThreadForResultRunnable(context);
            final Throwable callerStackTrace = runInThread ? new Exception("Called by:") : null;

            runnable = () -> {
                PrintWriter writer = null;
                PrintWriter handlerWriter = null;
                LocalSocket outputSocket = null;
                AtomicReference<LocalSocket> activeOutputSocket = new AtomicReference<>();
                AtomicReference<LocalSocket> activeInputSocket = new AtomicReference<>();
                DeadlineState deadlineState = new DeadlineState();
                ScheduledFuture<?> deadlineFuture = null;
                boolean inConnectPhase = false;
                int resultCode = 1;
                final Thread workerThread = Thread.currentThread();

                try {
                    // If `ResultReturner.returnData()` is called again for the same Intent,
                    // surface an IllegalStateException so faulty command receivers are caught.
                    if (returnDataCalled) {
                        throw new IllegalStateException("ResultReturner.returnData() is being called again for the same API command");
                    }

                    final long deadlineMs = transportDeadlineMs;
                    if (deadlineMs > 0) {
                        deadlineFuture = DEADLINE_SCHEDULER.schedule(() -> {
                            LocalSocket inputToAbort;
                            LocalSocket outputToAbort;
                            synchronized (deadlineState) {
                                if (deadlineState.completed || deadlineState.timedOut) {
                                    return;
                                }
                                deadlineState.timedOut = true;
                                inputToAbort = activeInputSocket.get();
                                outputToAbort = activeOutputSocket.get();
                                workerThread.interrupt();
                            }
                            Logger.logError(LOG_TAG, "Result transport timed out after " + deadlineMs + " ms for "
                                + getApiMethodLabel(intent));
                            abortSocket(inputToAbort);
                            abortSocket(outputToAbort);
                        }, deadlineMs, TimeUnit.MILLISECONDS);
                    }

                    outputSocket = socketFactory.create();
                    activeOutputSocket.set(outputSocket);
                    String outputSocketAddress = intent.getStringExtra(SOCKET_OUTPUT_EXTRA);
                    if (outputSocketAddress == null || outputSocketAddress.isEmpty())
                        throw new IOException("Missing '" + SOCKET_OUTPUT_EXTRA + "' extra");
                    Logger.logDebug(LOG_TAG, "Connecting to output socket \"" + outputSocketAddress + "\"");
                    inConnectPhase = true;
                    outputSocket.connect(getApiLocalSocketAddress(appContext, "output", outputSocketAddress));
                    inConnectPhase = false;
                    outputSocket.setSoTimeout(socketTimeoutMs);
                    writer = new PrintWriter(outputSocket.getOutputStream());
                    handlerWriter = new NonClosingPrintWriter(writer);

                    if (resultWriter != null) {
                        try {
                            if (resultWriter instanceof WithAncillaryFd) {
                                ((WithAncillaryFd) resultWriter).setOutputSocketForFds(outputSocket);
                            }
                            if (resultWriter instanceof BinaryOutput) {
                                BinaryOutput bout = (BinaryOutput) resultWriter;
                                bout.setOutput(outputSocket.getOutputStream());
                            }
                            if (resultWriter instanceof WithInput) {
                                try (LocalSocket inputSocket = socketFactory.create()) {
                                    activeInputSocket.set(inputSocket);
                                    String inputSocketAddress = intent.getStringExtra(SOCKET_INPUT_EXTRA);
                                    if (inputSocketAddress == null || inputSocketAddress.isEmpty())
                                        throw new IOException("Missing '" + SOCKET_INPUT_EXTRA + "' extra");
                                    inConnectPhase = true;
                                    inputSocket.connect(getApiLocalSocketAddress(appContext, "input", inputSocketAddress));
                                    inConnectPhase = false;
                                    inputSocket.setSoTimeout(socketTimeoutMs);
                                    ((WithInput) resultWriter).setInput(inputSocket.getInputStream());
                                    resultWriter.writeResult(handlerWriter);
                                } finally {
                                    activeInputSocket.set(null);
                                }
                            } else {
                                resultWriter.writeResult(handlerWriter);
                            }
                        } finally {
                            if (resultWriter instanceof WithAncillaryFd) {
                                ((WithAncillaryFd) resultWriter).cleanupFds();
                            }
                        }
                    }

                    handlerWriter.flush();
                    writer.flush();
                    if (handlerWriter.checkError() || writer.checkError()) {
                        throw new IOException("Failed to write command result");
                    }
                    if (deadlineState.isTimedOut()) {
                        throw new SocketTimeoutException("Result transport timed out");
                    }

                    Logger.logVerbose(LOG_TAG, "Exiting " + LOG_TAG + " for " + getApiMethodLabel(intent) +
                        " sent by API server " + getApiServerLabel(intent));
                    resultCode = 0;
                } catch (Throwable t) {
                    if (deadlineState.isTimedOut() && !(t instanceof SocketTimeoutException)) {
                        SocketTimeoutException timeoutException = new SocketTimeoutException("Result transport timed out");
                        timeoutException.initCause(t);
                        t = timeoutException;
                    }

                    String header = "Error in " + LOG_TAG + " for " + getApiMethodLabel(intent) +
                        " sent by API server " + getApiServerLabel(intent);
                    String message = header + ":\n\n" +
                        IntentUtils.getIntentString(intent) + "\n\n" +
                        "Error";

                    if (callerStackTrace != null)
                        t.addSuppressed(callerStackTrace);

                    Logger.logStackTraceWithMessage(LOG_TAG, message, t);

                    if (shouldSendErrorNotification(appContext, intent, t, inConnectPhase)) {
                        errorNotifier.notifyError(appContext, LOG_TAG,
                            TermuxConstants.TERMUX_API_APP_NAME + " Error", header, message, t);
                    }
                    resultCode = 1;
                } finally {
                    if (deadlineFuture != null) {
                        deadlineFuture.cancel(false);
                    }
                    boolean wasTimedOut;
                    synchronized (deadlineState) {
                        deadlineState.completed = true;
                        wasTimedOut = deadlineState.timedOut;
                    }
                    activeOutputSocket.set(null);
                    activeInputSocket.set(null);
                    if (wasTimedOut) {
                        // Clear interrupt flag strictly after deadlineState.completed prevents any
                        // late interrupt from racing onto a reused pooled or HandlerThread worker.
                        Thread.interrupted();
                    }

                    if (writer != null) {
                        try {
                            writer.close();
                        } catch (Exception e) {
                            Logger.logStackTraceWithMessage(LOG_TAG, "Failed to close writer", e);
                        }
                    }
                    if (outputSocket != null) {
                        try {
                            outputSocket.close();
                        } catch (Exception e) {
                            Logger.logStackTraceWithMessage(LOG_TAG, "Failed to close output socket", e);
                        }
                    }

                    if (finalized.compareAndSet(false, true)) {
                        finishResult(isOrderedBroadcast, pendingResult, activity, resultCode);
                        invokeOnFinished(onFinished);
                    }
                }
            };
        } catch (Throwable t) {
            if (finalized.compareAndSet(false, true)) {
                finishResult(isOrderedBroadcast, asyncResult, activity, 1);
                invokeOnFinished(onFinished);
            }
            throw t;
        }

        if (runInThread) {
            try {
                resultExecutor.execute(runnable);
            } catch (RejectedExecutionException e) {
                String header = "Error in " + LOG_TAG + " for " + getApiMethodLabel(intent) +
                    " sent by API server " + getApiServerLabel(intent);
                String message = header + ":\n\n" +
                    IntentUtils.getIntentString(intent) + "\n\n" +
                    "Error";
                Logger.logStackTraceWithMessage(LOG_TAG, message, e);
                errorNotifier.notifyError(appContext, LOG_TAG,
                    TermuxConstants.TERMUX_API_APP_NAME + " Error", header, message, e);
                sendRejectionErrorAndFinish(appContext, intent, isOrderedBroadcast, asyncResult, activity, onFinished, finalized);
            } catch (Throwable t) {
                if (finalized.compareAndSet(false, true)) {
                    finishResult(isOrderedBroadcast, asyncResult, activity, 1);
                    invokeOnFinished(onFinished);
                }
                throw t;
            }
        } else {
            runnable.run();
        }
    }



    /** Get API method label. */
    @NonNull
    public static String getApiMethodLabel(@Nullable Intent intent) {
        String apiMethod = intent != null ? intent.getStringExtra("api_method") : null;
        return apiMethod != null ? apiMethod + " command" : "command";
    }

    /** Get API server label. */
    @NonNull
    public static String getApiServerLabel(@Nullable Intent intent) {
        String outputSocketAddress = intent != null ? intent.getStringExtra(SOCKET_OUTPUT_EXTRA) : null;
        boolean isFileSystemSocket = outputSocketAddress != null && outputSocketAddress.startsWith("/");

        int apiServerPid = intent != null ? intent.getIntExtra(API_SERVER_PID_EXTRA, -1) : -1;
        int apiServerUid = intent != null ? intent.getIntExtra(API_SERVER_UID_EXTRA, -1) : -1;
        long apiServerStartTime = intent != null ? intent.getLongExtra(API_SERVER_STARTTIME_EXTRA, -1) : -1;
        if (apiServerPid < 1 || apiServerUid < 0 || apiServerStartTime < 1) {
            return  "(" +
                "socketType=" + (isFileSystemSocket ? "filesystem" : "abstract") +
                ")";
        } else {
            return  "(" +
                "pid=" + apiServerPid +
                ", uid=" + apiServerUid +
                ", starttime=" + apiServerStartTime +
                ", socketType=" + (isFileSystemSocket ? "filesystem" : "abstract") +
                ")";
        }
    }



    /**
     * Check if API server is alive.
     *
     * @return Returns `true` if alive, `false` if killed, `null` if unknown or failed to get state.
     */
    @Nullable
    public static Boolean isApiServerAlive(@NonNull Context context, Intent intent, boolean logMessage) {
        // A `pid` and `starttime` combo can uniquely identify a process even if pid gets recycled.
        String outputSocketAddress = intent.getStringExtra(SOCKET_OUTPUT_EXTRA);
        boolean isFileSystemSocket = outputSocketAddress != null && outputSocketAddress.startsWith("/");

        int apiServerPid = intent.getIntExtra(API_SERVER_PID_EXTRA, -1);
        int apiServerUid = intent.getIntExtra(API_SERVER_UID_EXTRA, -1);
        long apiServerStartTime = intent.getLongExtra(API_SERVER_STARTTIME_EXTRA, -1);
        if (apiServerPid < 1 || apiServerUid < 0 || apiServerStartTime < 1) return null;

        ApplicationInfo applicationInfo = context.getApplicationInfo();
        if (applicationInfo == null) return null;

        String apiServerProcessLabel = getApiServerLabel(intent);

        // If the api server uid is different from current app process, like root user, then the
        // app uid will not be able to read its `/proc/<pid>/stat` file.
        if (apiServerUid != applicationInfo.uid) {
            // Even if the api server uid is different from current app process, it can still send
            // commands with a filesystem path socket, as only ownership of parent directory needs
            // to belong to current app process when creating socket file. This is done by
            // creating the socket file inside an existing Termux app data directory.
            if (isFileSystemSocket &&
                isPathInTermuxAppDataDirectory(context, "output socket address",
                    outputSocketAddress, /* `throwException` */ false)) {
                // If the filesystem path socket file has been deleted, then assume api server has
                // been killed.
                // The socket file could still exist if api server process was force killed without
                // it being able to stop the server and delete the socket file itself, so its
                // existence (`FileType.SOCKET`) cannot be used to check if server is alive.
                if (FileUtils.getFileType(outputSocketAddress, true) == FileType.NO_EXIST) {
                    if (logMessage) {
                        Logger.logError(LOG_TAG, "Api server " + apiServerProcessLabel + " has been killed (app_uid=" + applicationInfo.uid + ")");
                    }
                    return false;
                }
            }

            if (logMessage) {
                Logger.logError(LOG_TAG, "Api server " + apiServerProcessLabel + " alive state" +
                    " cannot be checked as its uid is different from current app process uid " + applicationInfo.uid);
            }
            return null;
        }

        // If `/proc/<pid>/stat` file exists, is accessible, and is a regular file.
        if (FileUtils.getFileType("/proc/" + apiServerPid + "/stat", false) == FileType.REGULAR) {
            long currentProcessStartTime = ProcessUtils.getProcessStartTime(LOG_TAG, "api server", apiServerPid, true);
            if (currentProcessStartTime < 1) {
                if (logMessage) {
                    Logger.logError(LOG_TAG, "Api server " + apiServerProcessLabel + " alive state" +
                        " cannot be checked as failed to get starttime for the process with its pid");
                }
                return null;
            }

            if (apiServerStartTime == currentProcessStartTime) {
                if (logMessage) {
                    Logger.logError(LOG_TAG, "Api server " + apiServerProcessLabel + " is still alive");
                }
                return true;
            } else {
                if (logMessage) {
                    Logger.logError(LOG_TAG, "Api server " + apiServerProcessLabel + " has been killed" +
                        " and replaced with a process with same pid but different starttime " + currentProcessStartTime);
                }
                return false;
            }
        } else {
            if (logMessage) {
                Logger.logError(LOG_TAG, "Api server " + apiServerProcessLabel + " has been killed");
            }
            return false;
        }
    }



}
