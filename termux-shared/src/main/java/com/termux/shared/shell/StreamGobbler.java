/*
 * Copyright (C) 2012-2019 Jorrit "Chainfire" Jongma
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.termux.shared.shell;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.function.LongConsumer;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;

import com.termux.shared.logger.Logger;

/**
 * Thread utility class continuously reading from an InputStream
 *
 * https://github.com/Chainfire/libsuperuser/blob/1.1.0.201907261845/libsuperuser/src/eu/chainfire/libsuperuser/Shell.java#L141
 * https://github.com/Chainfire/libsuperuser/blob/1.1.0.201907261845/libsuperuser/src/eu/chainfire/libsuperuser/StreamGobbler.java
 */
@SuppressWarnings({"WeakerAccess"})
public class StreamGobbler extends Thread {
    private static int threadCounter = 0;
    private static int incThreadCounter() {
        synchronized (StreamGobbler.class) {
            int ret = threadCounter;
            threadCounter++;
            return ret;
        }
    }

    /**
     * Line callback interface
     */
    public interface OnLineListener {
        /**
         * <p>Line callback</p>
         *
         * <p>This callback should process the line as quickly as possible.
         * Delays in this callback may pause the native process or even
         * result in a deadlock</p>
         *
         * @param line String that was gobbled
         */
        void onLine(String line);
    }

    /**
     * Stream closed callback interface
     */
    public interface OnStreamClosedListener {
        /**
         * <p>Stream closed callback</p>
         */
        void onStreamClosed();
    }

    @NonNull
    private final String shell;
    @NonNull
    private final InputStream inputStream;
    @Nullable
    private final List<String> listWriter;
    @Nullable
    private final StringBuilder stringWriter;
    @Nullable
    private final OnLineListener lineListener;
    @Nullable
    private final OnStreamClosedListener streamClosedListener;
    @Nullable
    private final Integer mLogLevel;
    private final int maxRetainedChars;
    @Nullable
    private final LongConsumer totalCharsConsumer;
    /** Total characters read into the string capture, guarded with stringWriter by this monitor. */
    private long totalChars;
    /** Whether the gobbler is consuming its stream or parked for another reader. */
    private enum Gobbling { RUNNING, SUSPENDED }
    private Gobbling gobbling = Gobbling.RUNNING;
    /** Set in {@link #run()} finally so {@link #waitForSuspend()} never hangs after EOF. */
    private boolean finished;
    /** The close notification is claimable once, whichever of the two paths reaches it first. */
    private boolean closeNotified;
    /** Thread currently executing {@link OnStreamClosedListener#onStreamClosed()}, if any. */
    @Nullable
    private volatile Thread closeCallbackThread;

    private static final int READ_BUFFER_CHARS = 8192;
    private static final int MAX_LOG_LINE_LENGTH = 4096;
    private static final String LOG_TAG = "StreamGobbler";

    /**
     * <p>StreamGobbler constructor</p>
     *
     * <p>We use this class because shell STDOUT and STDERR should be read as quickly as
     * possible to prevent a deadlock from occurring, or Process.waitFor() never
     * returning (as the buffer is full, pausing the native process)</p>
     *
     * @param shell Name of the shell
     * @param inputStream InputStream to read from
     * @param outputList {@literal List<String>} to write to, or null
     * @param logLevel The custom log level to use for logging the command output. If set to
     *                 {@code null}, then {@link Logger#LOG_LEVEL_VERBOSE} will be used.
     */
    @AnyThread
    public StreamGobbler(@NonNull String shell, @NonNull InputStream inputStream,
                         @Nullable List<String> outputList,
                         @Nullable Integer logLevel) {
        super("Gobbler#" + incThreadCounter());
        this.shell = shell;
        this.inputStream = inputStream;
        streamClosedListener = null;

        listWriter = outputList;
        stringWriter = null;
        lineListener = null;

        mLogLevel = logLevel;
        maxRetainedChars = 0;
        totalCharsConsumer = null;
    }

    /**
     * <p>StreamGobbler constructor</p>
     *
     * <p>We use this class because shell STDOUT and STDERR should be read as quickly as
     * possible to prevent a deadlock from occurring, or Process.waitFor() never
     * returning (as the buffer is full, pausing the native process)</p>
     * Do not use this for concurrent reading for STDOUT and STDERR for the same StringBuilder since
     * its not synchronized.
     *
     * @param shell Name of the shell
     * @param inputStream InputStream to read from
     * @param outputString {@literal StringBuilder} to write to, or null
     * @param logLevel The custom log level to use for logging the command output. If set to
     *                 {@code null}, then {@link Logger#LOG_LEVEL_VERBOSE} will be used.
     */
    @AnyThread
    public StreamGobbler(@NonNull String shell, @NonNull InputStream inputStream,
                         @Nullable StringBuilder outputString,
                         @Nullable Integer logLevel) {
        this(shell, inputStream, outputString, logLevel, 0, null);
    }

    /**
     * <p>StreamGobbler constructor with optional retained character cap for {@code outputString}.</p>
     *
     * @param shell Name of the shell
     * @param inputStream InputStream to read from
     * @param outputString {@literal StringBuilder} to write to, or null
     * @param logLevel The custom log level to use for logging the command output. If set to
     *                 {@code null}, then {@link Logger#LOG_LEVEL_VERBOSE} will be used.
     * @param maxRetainedChars Maximum trailing UTF-16 chars to retain in {@code outputString},
     *                         or {@code <= 0} for unbounded retention.
     * @param totalCharsConsumer Optional callback receiving the exact total UTF-16 char count
     *                           read from {@code inputStream} before stream close completes.
     */
    @AnyThread
    public StreamGobbler(@NonNull String shell, @NonNull InputStream inputStream,
                         @Nullable StringBuilder outputString,
                         @Nullable Integer logLevel,
                         int maxRetainedChars,
                         @Nullable LongConsumer totalCharsConsumer) {
        super("Gobbler#" + incThreadCounter());
        this.shell = shell;
        this.inputStream = inputStream;
        streamClosedListener = null;

        listWriter = null;
        stringWriter = outputString;
        lineListener = null;

        mLogLevel = logLevel;
        this.maxRetainedChars = Math.max(0, maxRetainedChars);
        this.totalCharsConsumer = totalCharsConsumer;
    }

    /**
     * <p>StreamGobbler constructor</p>
     *
     * <p>We use this class because shell STDOUT and STDERR should be read as quickly as
     * possible to prevent a deadlock from occurring, or Process.waitFor() never
     * returning (as the buffer is full, pausing the native process)</p>
     *
     * @param shell Name of the shell
     * @param inputStream InputStream to read from
     * @param onLineListener OnLineListener callback
     * @param onStreamClosedListener OnStreamClosedListener callback
     * @param logLevel The custom log level to use for logging the command output. If set to
     *                 {@code null}, then {@link Logger#LOG_LEVEL_VERBOSE} will be used.
     */
    @AnyThread
    public StreamGobbler(@NonNull String shell, @NonNull InputStream inputStream,
                         @Nullable OnLineListener onLineListener,
                         @Nullable OnStreamClosedListener onStreamClosedListener,
                         @Nullable Integer logLevel) {
        super("Gobbler#" + incThreadCounter());
        this.shell = shell;
        this.inputStream = inputStream;
        streamClosedListener = onStreamClosedListener;

        listWriter = null;
        stringWriter = null;
        lineListener = onLineListener;

        mLogLevel = logLevel;
        maxRetainedChars = 0;
        totalCharsConsumer = null;
    }

    @Override
    public void run() {
        String defaultLogTag = Logger.getDefaultLogTag();
        boolean loggingEnabled = Logger.shouldEnableLoggingForCustomLogLevel(mLogLevel);
        if (loggingEnabled)
            Logger.logVerbose(LOG_TAG, "Using custom log level: " + mLogLevel + ", current log level: " + Logger.getLogLevel());

        try {
            if (!loggingEnabled && stringWriter == null && listWriter == null && lineListener == null) {
                // readLine() would still accumulate an entire unterminated line.
                try (InputStream stream = inputStream) {
                    stream.transferTo(OutputStream.nullOutputStream());
                } catch (IOException ignored) {
                    // Cancellation closes the process pipes.
                }
                return;
            }

            if (listWriter == null && lineListener == null) {
                runChunkedReader(defaultLogTag, loggingEnabled);
                return;
            }

            // keep reading the InputStream until it ends (or an error occurs)
            // optionally pausing when a command is executed that consumes the InputStream itself
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(inputStream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (loggingEnabled)
                        Logger.logVerboseForce(defaultLogTag + "Command", String.format(Locale.ROOT, "[%s] %s", shell, line)); // This will get truncated by LOGGER_ENTRY_MAX_LEN, likely 4KB

                    if (listWriter != null) listWriter.add(line);
                    if (lineListener != null) lineListener.onLine(line);
                    waitWhileSuspended();
                }
            } catch (IOException ignored) {
                // reader probably closed, expected exit condition
            }
        } finally {
            try {
                synchronized (this) {
                    if (stringWriter != null && maxRetainedChars > 0)
                        trimCappedStringWriter();
                }
                if (totalCharsConsumer != null) {
                    totalCharsConsumer.accept(totalChars);
                }
            } finally {
                synchronized (this) {
                    finished = true;
                    notifyAll();
                }
                notifyStreamClosed();
            }
        }
    }

    private void runChunkedReader(String defaultLogTag, boolean loggingEnabled) {
        char[] buffer = new char[READ_BUFFER_CHARS];
        StringBuilder logLine = loggingEnabled ? new StringBuilder() : null;
        boolean pendingCr = false;
        try (InputStreamReader reader = new InputStreamReader(inputStream, StandardCharsets.UTF_8)) {
            int read;
            while ((read = reader.read(buffer)) != -1) {
                if (stringWriter != null) {
                    synchronized (this) {
                        totalChars += read;
                        appendToStringWriter(buffer, read);
                    }
                }
                if (loggingEnabled) {
                    pendingCr = emitLogLines(defaultLogTag, logLine, buffer, read, pendingCr);
                }
                waitWhileSuspended();
            }
            if (loggingEnabled && logLine.length() > 0) {
                Logger.logVerboseForce(defaultLogTag + "Command",
                    String.format(Locale.ROOT, "[%s] %s", shell, logLine));
                logLine.setLength(0);
            }
        } catch (IOException ignored) {
            // reader probably closed, expected exit condition
        }
    }

    /** Append a stable snapshot, returning the original length even when capture was capped. */
    public synchronized long copyCapturedOutputTo(@NonNull StringBuilder output) {
        if (stringWriter == null) return 0;
        if (maxRetainedChars > 0) trimCappedStringWriter();
        output.append(stringWriter);
        return totalChars;
    }

    private boolean emitLogLines(String defaultLogTag, StringBuilder logLine, char[] buffer, int read, boolean pendingCr) {
        for (int i = 0; i < read; i++) {
            char c = buffer[i];
            if (c == '\r') {
                Logger.logVerboseForce(defaultLogTag + "Command",
                    String.format(Locale.ROOT, "[%s] %s", shell, logLine));
                logLine.setLength(0);
                pendingCr = true;
            } else if (c == '\n') {
                if (pendingCr) {
                    pendingCr = false;
                } else {
                    Logger.logVerboseForce(defaultLogTag + "Command",
                        String.format(Locale.ROOT, "[%s] %s", shell, logLine));
                    logLine.setLength(0);
                }
            } else {
                pendingCr = false;
                if (logLine.length() < MAX_LOG_LINE_LENGTH) {
                    logLine.append(c);
                }
            }
        }
        return pendingCr;
    }

    private void appendToStringWriter(char[] buffer, int read) {
        assert stringWriter != null;
        if (maxRetainedChars <= 0) {
            stringWriter.append(buffer, 0, read);
            return;
        }
        if (read >= maxRetainedChars) {
            int start = read - maxRetainedChars;
            if (start > 0) {
                if (Character.isLowSurrogate(buffer[start]) && Character.isHighSurrogate(buffer[start - 1])) {
                    start++;
                }
            } else if (stringWriter.length() > 0 &&
                Character.isLowSurrogate(buffer[0]) &&
                Character.isHighSurrogate(stringWriter.charAt(stringWriter.length() - 1))) {
                start++;
            }
            stringWriter.setLength(0);
            stringWriter.append(buffer, start, read - start);
            return;
        }
        stringWriter.append(buffer, 0, read);
        if (stringWriter.length() - maxRetainedChars >= maxRetainedChars) {
            trimCappedStringWriter();
        }
    }

    private void trimCappedStringWriter() {
        assert stringWriter != null;
        int excess = stringWriter.length() - maxRetainedChars;
        if (excess <= 0) return;
        if (Character.isLowSurrogate(stringWriter.charAt(excess)) && Character.isHighSurrogate(stringWriter.charAt(excess - 1))) {
            excess++;
        }
        stringWriter.delete(0, excess);
    }

    private void waitWhileSuspended() {
        boolean interrupted = false;
        synchronized (this) {
            while (gobbling == Gobbling.SUSPENDED) {
                try {
                    this.wait(128);
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * <p>Resume consuming the input from the stream</p>
     */
    @AnyThread
    public void resumeGobbling() {
        synchronized (this) {
            gobbling = Gobbling.RUNNING;
            this.notifyAll();
        }
    }

    /**
     * <p>Suspend gobbling, so other code may read from the InputStream instead</p>
     *
     * <p>This should <i>only</i> be called from the OnLineListener callback!</p>
     */
    @AnyThread
    public void suspendGobbling() {
        synchronized (this) {
            gobbling = Gobbling.SUSPENDED;
            this.notifyAll();
        }
    }

    /**
     * <p>Wait for gobbling to be suspended</p>
     *
     * <p>Obviously this cannot be called from the same thread as {@link #suspendGobbling()}</p>
     */
    @WorkerThread
    public void waitForSuspend() {
        boolean interrupted = false;
        synchronized (this) {
            while (gobbling == Gobbling.RUNNING && !finished) {
                try {
                    this.wait(32);
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * <p>Is gobbling suspended ?</p>
     *
     * @return is gobbling suspended?
     */
    @AnyThread
    public boolean isSuspended() {
        synchronized (this) {
            return gobbling == Gobbling.SUSPENDED;
        }
    }

    /** Tell the listener that the stream ended, exactly once, outside the lock. */
    private void notifyStreamClosed() {
        synchronized (this) {
            if (closeNotified || streamClosedListener == null) return;
            closeNotified = true;
            closeCallbackThread = Thread.currentThread();
        }
        try {
            streamClosedListener.onStreamClosed();
        } finally {
            closeCallbackThread = null;
        }
    }

    /**
     * <p>Get current source InputStream</p>
     *
     * @return source InputStream
     */
    @NonNull
    @AnyThread
    public InputStream getInputStream() {
        return inputStream;
    }

    /**
     * <p>Get current OnLineListener</p>
     *
     * @return OnLineListener
     */
    @Nullable
    @AnyThread
    public OnLineListener getOnLineListener() {
        return lineListener;
    }

    void conditionalJoin() throws InterruptedException {
        Thread current = Thread.currentThread();
        if (current == this || current == closeCallbackThread) return; // can't join self or from inside close callback
        join();
    }
}
