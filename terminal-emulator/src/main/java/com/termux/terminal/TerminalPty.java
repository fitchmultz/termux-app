package com.termux.terminal;

import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;

import java.io.Closeable;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.IOException;

/**
 * Owns the master descriptor and the reader's process-exit wakeup pipe. Streams borrow the same
 * FileDescriptor; closing the PFD invalidates it. The exit pipe wakes the reader after shell
 * exit, independently of cross-thread close behavior. API 24/28 invalidate in native close;
 * current IoUtils.close additionally signals blocked-I/O monitors. Do not assume the latter
 * wakeup mechanism exists on every supported Android release.
 * https://android.googlesource.com/platform/libcore/+/android-7.0.0_r1/luni/src/main/native/libcore_io_Posix.cpp#791
 * https://android.googlesource.com/platform/libcore/+/android-9.0.0_r1/luni/src/main/native/libcore_io_Linux.cpp#1086
 * https://android.googlesource.com/platform/libcore/+/refs/heads/main/luni/src/main/java/libcore/io/IoUtils.java#179
 */
final class TerminalPty implements Closeable {
    private final ParcelFileDescriptor master;
    private ParcelFileDescriptor[] processExitPipe;
    private boolean processHasExited;
    private boolean readerStarted;
    private boolean closed;
    private boolean resourcesClosed;
    private final StructPollfd terminal = new StructPollfd();
    private final StructPollfd exit = new StructPollfd();
    private final StructPollfd[] pollDescriptors = { terminal, exit };

    TerminalPty(int descriptor) {
        master = ParcelFileDescriptor.adoptFd(descriptor);
    }

    synchronized void prepareReader() throws IOException {
        if (closed) throw new IOException("Terminal PTY already closed");
        processExitPipe = ParcelFileDescriptor.createPipe();
        terminal.fd = getFileDescriptor();
        terminal.events = (short) OsConstants.POLLIN;
        exit.fd = processExitPipe[0].getFileDescriptor();
        exit.events = (short) OsConstants.POLLIN;
    }

    synchronized void markReaderStarted() throws IOException {
        if (closed) throw new IOException("Terminal PTY already closed");
        readerStarted = true;
    }

    FileDescriptor getFileDescriptor() {
        return master.getFileDescriptor();
    }

    synchronized void setWindowSize(int rows, int cols, int cellWidth, int cellHeight) {
        if (closed) return;
        JNI.setPtyWindowSize(master.getFd(), rows, cols, cellWidth, cellHeight);
    }

    /** The waiter closes only the wakeup writer, never the PTY being read. */
    synchronized void processExited() throws IOException {
        if (processExitPipe != null && !resourcesClosed) processExitPipe[1].close();
    }

    private synchronized boolean isClosed() {
        return closed;
    }

    /**
     * One reader owns this method. After shell exit, read while the PTY is ready without
     * waiting for inherited slave holders to reach EOF. Active descendant output can continue
     * while readable. Poll again after every read: FIONREAD only counts the line discipline's
     * current buffer, whereas n_tty_poll flushes pending flip-buffer work when that buffer empties.
     * https://github.com/torvalds/linux/blob/v6.18/drivers/tty/n_tty.c#L2445-L2460
     * https://github.com/torvalds/linux/blob/v6.18/drivers/tty/n_tty.c#L2500-L2511
     */
    int read(FileInputStream input, byte[] buffer) throws IOException {
        if (isClosed()) return -1;
        try {
            if (!processHasExited) {
                Os.poll(pollDescriptors, -1);
                processHasExited = exit.revents != 0;
            }
            if (isClosed()) return -1;
            // The first poll may have inspected the PTY before the exit pipe became ready.
            if (processHasExited) Os.poll(pollDescriptors, 0);
        } catch (ErrnoException e) {
            throw new IOException(e.getMessage(), e);
        }
        if (isClosed()) return -1;
        if ((terminal.revents & OsConstants.POLLIN) == 0) return -1;
        return input.read(buffer);
    }

    private void closeOwnedResources() throws IOException {
        if (resourcesClosed) return;
        resourcesClosed = true;
        IOException failure = null;
        failure = closeQuietly(master, failure);
        if (processExitPipe != null) {
            failure = closeQuietly(processExitPipe[0], failure);
            failure = closeQuietly(processExitPipe[1], failure);
        }
        if (failure != null) throw failure;
    }

    private static IOException closeQuietly(ParcelFileDescriptor fd, IOException prior) {
        if (fd == null) return prior;
        try {
            fd.close();
        } catch (IOException e) {
            if (prior == null) return e;
            prior.addSuppressed(e);
        }
        return prior;
    }

    @Override
    public synchronized void close() throws IOException {
        closed = true;
        if (readerStarted) {
            if (processExitPipe != null && !resourcesClosed) processExitPipe[1].close();
            return;
        }
        closeOwnedResources();
    }

    synchronized void releaseReader() throws IOException {
        readerStarted = false;
        if (closed) closeOwnedResources();
    }
}
