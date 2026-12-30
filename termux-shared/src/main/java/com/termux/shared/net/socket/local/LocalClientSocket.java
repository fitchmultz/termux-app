package com.termux.shared.net.socket.local;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.data.DataUtils;
import com.termux.shared.errors.Error;
import com.termux.shared.jni.models.JniResult;
import com.termux.shared.logger.Logger;
import com.termux.shared.markdown.MarkdownUtils;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/** The client socket for {@link LocalSocketManager}. */
public class LocalClientSocket implements Closeable {

    public static final String LOG_TAG = "LocalClientSocket";

    /** The {@link LocalSocketManager} instance for the local socket. */
    @NonNull protected final LocalSocketManager mLocalSocketManager;

    /** The {@link LocalSocketRunConfig} containing run config for the {@link LocalClientSocket}. */
    @NonNull protected final LocalSocketRunConfig mLocalSocketRunConfig;

    /**
     * The {@link LocalClientSocket} file descriptor.
     * Value will be `>= 0` if socket has been connected and `-1` if closed.
     */
    protected volatile int mFD;
    private int mInFlight;

    /** Cached JNI log title (`<defaultTag>.<title> (client)`). */
    @NonNull protected final String mLogTitle;

    /** The creation time of {@link LocalClientSocket}. This is also used for deadline. */
    protected final long mCreationTime;

    /** The {@link PeerCred} of the {@link LocalClientSocket} containing info of client/peer. */
    @NonNull protected final PeerCred mPeerCred;

    /** The {@link OutputStream} implementation for the {@link LocalClientSocket}. */
    @NonNull protected final SocketOutputStream mOutputStream;

    /** Persistent UTF-8 {@link OutputStreamWriter} shared across non-closing sends. */
    private OutputStreamWriter mOutputStreamWriter;

    /** The {@link InputStream} implementation for the {@link LocalClientSocket}. */
    @NonNull protected final SocketInputStream mInputStream;

    /** Persistent UTF-8 {@link InputStreamReader} shared across non-closing reads. */
    private InputStreamReader mInputStreamReader;

    /**
     * Create an new instance of {@link LocalClientSocket}.
     *
     * @param localSocketManager The {@link #mLocalSocketManager} value.
     * @param fd The {@link #mFD} value.
     * @param peerCred The {@link #mPeerCred} value.
     */
    LocalClientSocket(@NonNull LocalSocketManager localSocketManager, int fd, @NonNull PeerCred peerCred) {
        mLocalSocketManager = localSocketManager;
        mLocalSocketRunConfig = localSocketManager.getLocalSocketRunConfig();
        mLogTitle = mLocalSocketRunConfig.getLogTitle() + " (client)";
        mCreationTime = System.currentTimeMillis();
        mOutputStream = new SocketOutputStream();
        mInputStream = new SocketInputStream();
        mPeerCred = peerCred;

        mFD = Math.max(fd, -1);
        mPeerCred.fillPeerCred(localSocketManager.getContext());
    }


    /** Close client socket. */
    public synchronized Error closeClientSocket(boolean logErrorMessage) {
        try {
            close();
        } catch (IOException e) {
            Error error = LocalSocketErrno.ERRNO_CLOSE_CLIENT_SOCKET_FAILED_WITH_EXCEPTION.getError(e, mLocalSocketRunConfig.getTitle(), e.getMessage());
            if (logErrorMessage && Logger.getLogLevel() >= Logger.LOG_LEVEL_NORMAL)
                Logger.logErrorExtended(LOG_TAG, error.getErrorLogString());
            return error;
        }

        return null;
    }

    /** Release a raw descriptor after setup failure or the final outstanding I/O operation. */
    public static void closeClientSocket(@NonNull LocalSocketManager localSocketManager, int fd) {
        if (fd < 0) return;
        JniResult result = LocalSocketManager.closeSocket(
            localSocketManager.getLocalSocketRunConfig().getLogTitle() + " (client)", fd);
        if (result == null || result.retval != 0)
            Logger.logError(LOG_TAG, JniResult.getErrorString(result));
    }

    @Override
    public synchronized void close() throws IOException {
        mInputStream.close();
        mInputStreamReader = null;
        mOutputStream.close();
        if (mFD < 0) return;
        // Linux releases the descriptor even if close reports an I/O error. Never retry its number.
        int fd = mFD;
        mFD = -1;
        if (mInFlight != 0) {
            // Wake blocked I/O, but keep the number reserved until the last JNI call returns.
            JniResult shutdown = LocalSocketManager.shutdownSocket(mLogTitle, fd);
            if (shutdown == null || shutdown.retval != 0)
                throw new IOException(JniResult.getErrorString(shutdown));
            return;
        }
        JniResult result = LocalSocketManager.closeSocket(mLogTitle, fd);
        if (result == null || result.retval != 0)
            throw new IOException(JniResult.getErrorString(result));
        if (Logger.getLogLevel() >= Logger.LOG_LEVEL_VERBOSE)
            Logger.logVerbose(LOG_TAG, "Client socket close for \"" + mLocalSocketRunConfig.getTitle() + "\" server: " + getPeerCred().getMinimalString());
    }


    private synchronized int beginIO() {
        if (mFD >= 0) mInFlight++;
        return mFD;
    }

    private synchronized void endIO(int fd) {
        if (--mInFlight == 0 && mFD < 0) closeClientSocket(mLocalSocketManager, fd);
    }

    /**
     * Attempts to read up to data buffer length bytes from file descriptor into the data buffer.
     * On success, the number of bytes read is returned (zero indicates end of file) in bytesRead.
     * It is not an error if bytesRead is smaller than the number of bytes requested; this may happen
     * for example because fewer bytes are actually available right now (maybe because we were close
     * to end-of-file, or because we are reading from a pipe), or because read() was interrupted by
     * a signal.
     *
     * If while reading the {@link #mCreationTime} + the milliseconds returned by
     * {@link LocalSocketRunConfig#getDeadline()} elapses but all the data has not been read, an
     * error would be returned.
     *
     * This is a wrapper for {@link LocalSocketManager#read(String, int, byte[], long)}, which can
     * be called instead if you want to get access to errno int value instead of {@link JniResult}
     * error {@link String}.
     *
     * @param data The data buffer to read bytes into.
     * @param bytesRead The actual bytes read.
     * @return Returns the {@code error} if reading was not successful containing {@link JniResult}
     * error {@link String}, otherwise {@code null}.
     */
    public Error read(@NonNull byte[] data, MutableInt bytesRead) {
        return read(data, 0, data.length, true, bytesRead);
    }

    private Error read(byte[] data, int offset, int length, boolean readAll, MutableInt bytesRead) {
        bytesRead.value = 0;

        int fd = beginIO();
        if (fd < 0) {
            return LocalSocketErrno.ERRNO_USING_CLIENT_SOCKET_WITH_INVALID_FD.getError(fd,
                mLocalSocketRunConfig.getTitle());
        }

        JniResult result;
        try {
            result = LocalSocketManager.read(mLogTitle,
                fd, data, offset, length, deadline(), readAll);
        } finally {
            endIO(fd);
        }
        if (result == null || result.retval != 0) {
            if (result != null && result.intData > 0) {
                bytesRead.value = result.intData;
            }
            return LocalSocketErrno.ERRNO_READ_DATA_FROM_CLIENT_SOCKET_FAILED.getError(
                mLocalSocketRunConfig.getTitle(), JniResult.getErrorString(result));
        }

        bytesRead.value = result.intData;
        return null;
    }

    /**
     * Attempts to send data buffer to the file descriptor.
     *
     * If while sending the {@link #mCreationTime} + the milliseconds returned by
     * {@link LocalSocketRunConfig#getDeadline()} elapses but all the data has not been sent, an
     * error would be returned.
     *
     * This is a wrapper for {@link LocalSocketManager#send(String, int, byte[], long)}, which can
     * be called instead if you want to get access to errno int value instead of {@link JniResult}
     * error {@link String}.
     *
     * @param data The data buffer containing bytes to send.
     * @return Returns the {@code error} if sending was not successful containing {@link JniResult}
     * error {@link String}, otherwise {@code null}.
     */
    public Error send(@NonNull byte[] data) {
        return send(data, 0, data.length, null);
    }

    /**
     * Attempts to send data buffer to the file descriptor and records how many bytes were sent
     * (including partial progress on timeout or error) in {@code bytesSent} when non-null.
     *
     * @param data The data buffer containing bytes to send.
     * @param bytesSent Optional holder updated with the number of bytes sent.
     * @return Returns the {@code error} if sending was not successful, otherwise {@code null}.
     */
    public Error send(@NonNull byte[] data, @Nullable MutableInt bytesSent) {
        return send(data, 0, data.length, bytesSent);
    }

    private long deadline() {
        long rem = mLocalSocketRunConfig.getDeadline();
        if (rem <= 0) return 0;
        return rem > Long.MAX_VALUE - mCreationTime ? Long.MAX_VALUE : mCreationTime + rem;
    }

    private Error send(byte[] data, int offset, int length) {
        return send(data, offset, length, null);
    }

    private Error send(byte[] data, int offset, int length, @Nullable MutableInt bytesSent) {
        if (bytesSent != null) bytesSent.value = 0;
        if (mOutputStream.isClosed()) {
            return LocalSocketErrno.ERRNO_SEND_DATA_TO_CLIENT_SOCKET_FAILED.getError(
                mLocalSocketRunConfig.getTitle(), "Output stream is closed");
        }
        int fd = beginIO();
        if (fd < 0) {
            return LocalSocketErrno.ERRNO_USING_CLIENT_SOCKET_WITH_INVALID_FD.getError(fd,
                mLocalSocketRunConfig.getTitle());
        }

        JniResult result;
        try {
            result = LocalSocketManager.send(mLogTitle,
                fd, data, offset, length, deadline());
        } finally {
            endIO(fd);
        }
        if (result == null || result.retval != 0) {
            if (bytesSent != null && result != null && result.intData > 0) {
                bytesSent.value = result.intData;
            }
            return LocalSocketErrno.ERRNO_SEND_DATA_TO_CLIENT_SOCKET_FAILED.getError(
                mLocalSocketRunConfig.getTitle(), JniResult.getErrorString(result));
        }

        if (bytesSent != null) {
            bytesSent.value = result.intData;
        }
        return null;
    }

    /**
     * Attempts to read all the bytes available on {@link SocketInputStream} and appends them to
     * {@code data} {@link StringBuilder}.
     *
     * This is a wrapper for {@link #read(byte[], MutableInt)} called via {@link SocketInputStream#read()}.
     *
     * @param data The data {@link StringBuilder} to append the bytes read into.
     * @param closeStreamOnFinish If set to {@code true}, then underlying input stream will closed
     *                            and further attempts to read from socket will fail.
     * @return Returns the {@code error} if reading was not successful containing {@link JniResult}
     * error {@link String}, otherwise {@code null}.
     */
    public Error readDataOnInputStream(@NonNull StringBuilder data, boolean closeStreamOnFinish) {
        InputStreamReader inputStreamReader = getInputStreamReader();
        try {
            if (closeStreamOnFinish && inputStreamReader.getClass() == InputStreamReader.class) {
                char[] buffer = new char[8192];
                int count;
                while ((count = inputStreamReader.read(buffer, 0, buffer.length)) != -1) {
                    for (int i = 0; i < count; i++) {
                        if (buffer[i] == '\0') {
                            if (i > 0) data.append(buffer, 0, i);
                            return null;
                        }
                    }
                    if (count > 0) data.append(buffer, 0, count);
                }
            } else {
                int c;
                while ((c = inputStreamReader.read()) > 0) {
                    data.append((char) c);
                }
            }
        } catch (IOException e) {
            // The SocketInputStream.read() throws the Error message in an IOException,
            // so just read the exception message and not the stack trace, otherwise it would result
            // in a messy nested error message.
            return LocalSocketErrno.ERRNO_READ_DATA_FROM_INPUT_STREAM_OF_CLIENT_SOCKET_FAILED_WITH_EXCEPTION.getError(
                mLocalSocketRunConfig.getTitle(), DataUtils.getSpaceIndentedString(e.getMessage(), 1));
        } catch (Exception e) {
            return LocalSocketErrno.ERRNO_READ_DATA_FROM_INPUT_STREAM_OF_CLIENT_SOCKET_FAILED_WITH_EXCEPTION.getError(
                e, mLocalSocketRunConfig.getTitle(), e.getMessage());
        } finally {
            if (closeStreamOnFinish) {
                try { inputStreamReader.close();
                } catch (IOException e) {
                    // Ignore
                }
            }
        }

        return null;
    }

    /**
     * Attempts to send all the bytes passed to {@link SocketOutputStream} .
     *
     * This is a wrapper for {@link #send(byte[])} called via {@link SocketOutputStream#write(int)}.
     *
     * @param data The {@link String} bytes to send.
     * @param closeStreamOnFinish If set to {@code true}, then underlying output stream will closed
     *                            and further attempts to send to socket will fail.
     * @return Returns the {@code error} if sending was not successful containing {@link JniResult}
     * error {@link String}, otherwise {@code null}.
     */
    public Error sendDataToOutputStream(@NonNull String data, boolean closeStreamOnFinish) {

        OutputStreamWriter outputStreamWriter = getOutputStreamWriter();
        boolean closed = false;

        try {
            if (mOutputStream.isClosed() || mFD < 0) {
                throw new IOException("Output stream is closed");
            }
            outputStreamWriter.write(data);
            outputStreamWriter.flush();
            if (closeStreamOnFinish) {
                closed = true;
                outputStreamWriter.close();
            }
        } catch (IOException e) {
            // The SocketOutputStream.write() throws the Error message in an IOException,
            // so just read the exception message and not the stack trace, otherwise it would result
            // in a messy nested error message.
            return LocalSocketErrno.ERRNO_SEND_DATA_TO_OUTPUT_STREAM_OF_CLIENT_SOCKET_FAILED_WITH_EXCEPTION.getError(
                mLocalSocketRunConfig.getTitle(), DataUtils.getSpaceIndentedString(e.getMessage(), 1));
        } catch (Exception e) {
            return LocalSocketErrno.ERRNO_SEND_DATA_TO_OUTPUT_STREAM_OF_CLIENT_SOCKET_FAILED_WITH_EXCEPTION.getError(
                e, mLocalSocketRunConfig.getTitle(), e.getMessage());
        } finally {
            if (closeStreamOnFinish && !closed) {
                try {
                    outputStreamWriter.close();
                } catch (IOException e) {
                    // Ignore
                }
            }
        }

        return null;
    }

    /** Wrapper for {@link #available(MutableInt, boolean)} that checks deadline. The
     * {@link SocketInputStream} calls this. */
    public Error available(MutableInt available) {
        return available(available, true);
    }

    /**
     * Get available bytes on {@link #mInputStream} and optionally check if value returned by
     * {@link LocalSocketRunConfig#getDeadline()} has passed.
     */
    public synchronized Error available(MutableInt available, boolean checkDeadline) {
        available.value = 0;

        if (mFD < 0) {
            return LocalSocketErrno.ERRNO_USING_CLIENT_SOCKET_WITH_INVALID_FD.getError(mFD,
                mLocalSocketRunConfig.getTitle());
        }

        long deadline = deadline();
        if (checkDeadline && deadline > 0 && System.currentTimeMillis() > deadline) {
            return null;
        }

        JniResult result = LocalSocketManager.available(mLogTitle, mFD);
        if (result == null || result.retval != 0) {
            return LocalSocketErrno.ERRNO_CHECK_AVAILABLE_DATA_ON_CLIENT_SOCKET_FAILED.getError(
                mLocalSocketRunConfig.getTitle(), JniResult.getErrorString(result));
        }

        available.value = result.intData;
        return null;
    }



    /** Set {@link LocalClientSocket} receiving (SO_RCVTIMEO) timeout to value returned by {@link LocalSocketRunConfig#getReceiveTimeout()}. */
    public synchronized Error setReadTimeout() {
        if (mFD >= 0) {
            JniResult result = LocalSocketManager.setSocketReadTimeout(mLogTitle,
                mFD, mLocalSocketRunConfig.getReceiveTimeout());
            if (result == null || result.retval != 0) {
                return LocalSocketErrno.ERRNO_SET_CLIENT_SOCKET_READ_TIMEOUT_FAILED.getError(
                    mLocalSocketRunConfig.getTitle(), mLocalSocketRunConfig.getReceiveTimeout(), JniResult.getErrorString(result));
            }
        }
        return null;
    }

    /** Set {@link LocalClientSocket} sending (SO_SNDTIMEO) timeout to value returned by {@link LocalSocketRunConfig#getSendTimeout()}. */
    public synchronized Error setWriteTimeout() {
        if (mFD >= 0) {
            JniResult result = LocalSocketManager.setSocketSendTimeout(mLogTitle,
                mFD, mLocalSocketRunConfig.getSendTimeout());
            if (result == null || result.retval != 0) {
                return LocalSocketErrno.ERRNO_SET_CLIENT_SOCKET_SEND_TIMEOUT_FAILED.getError(
                    mLocalSocketRunConfig.getTitle(), mLocalSocketRunConfig.getSendTimeout(), JniResult.getErrorString(result));
            }
        }
        return null;
    }



    /** Get {@link #mFD} for the client socket. */
    public int getFD() {
        return mFD;
    }


    /** Get {@link #mPeerCred} for the client socket. */
    public PeerCred getPeerCred() {
        return mPeerCred;
    }

    /** Get {@link #mCreationTime} for the client socket. */
    public long getCreationTime() {
        return mCreationTime;
    }

    /** Get {@link #mOutputStream} for the client socket. The stream will automatically close when client socket is closed. */
    public OutputStream getOutputStream() {
        return mOutputStream;
    }

    /** Get {@link OutputStreamWriter} for {@link #mOutputStream} for the client socket. The stream will automatically close when client socket is closed. */
    @NonNull
    public synchronized OutputStreamWriter getOutputStreamWriter() {
        if (mOutputStreamWriter == null) {
            mOutputStreamWriter = new OutputStreamWriter(getOutputStream(), StandardCharsets.UTF_8);
        }
        return mOutputStreamWriter;
    }

    /** Get {@link #mInputStream} for the client socket. The stream will automatically close when client socket is closed. */
    public InputStream getInputStream() {
        return mInputStream;
    }

    /** Get {@link InputStreamReader} for {@link #mInputStream} for the client socket. The stream will automatically close when client socket is closed. */
    @NonNull
    public synchronized InputStreamReader getInputStreamReader() {
        if (mInputStreamReader == null) {
            mInputStreamReader = new InputStreamReader(getInputStream(), StandardCharsets.UTF_8);
        }
        return mInputStreamReader;
    }



    /** Get a log {@link String} for the {@link LocalClientSocket}. */
    @NonNull
    public String getLogString() {
        StringBuilder logString = new StringBuilder();

        logString.append("Client Socket:");
        logString.append("\n").append(Logger.getSingleLineLogStringEntry("FD", mFD, "-"));
        logString.append("\n").append(Logger.getSingleLineLogStringEntry("Creation Time", mCreationTime, "-"));
        logString.append("\n\n\n");

        logString.append(mPeerCred.getLogString());

        return logString.toString();
    }

    /** Get a markdown {@link String} for the {@link LocalClientSocket}. */
    @NonNull
    public String getMarkdownString() {
        StringBuilder markdownString = new StringBuilder();

        markdownString.append("## ").append("Client Socket");
        markdownString.append("\n").append(MarkdownUtils.getSingleLineMarkdownStringEntry("FD", mFD, "-"));
        markdownString.append("\n").append(MarkdownUtils.getSingleLineMarkdownStringEntry("Creation Time", mCreationTime, "-"));
        markdownString.append("\n\n\n");

        markdownString.append(mPeerCred.getMarkdownString());

        return markdownString.toString();
    }





    /** Wrapper class to allow pass by reference of int values. */
    public static final class MutableInt {
        public int value;

        public MutableInt(int value) {
            this.value = value;
        }
    }



    /** The {@link InputStream} implementation for the {@link LocalClientSocket}. */
    protected class SocketInputStream extends InputStream {
        private final byte[] mBytes = new byte[1];
        private volatile boolean mClosed;

        @Override
        public int read() throws IOException {
            if (mClosed) {
                throw new IOException("Stream closed");
            }
            return read(mBytes, 0, 1) < 0 ? -1 : mBytes[0] & 0xff;
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, bytes.length);
            if (mClosed) {
                throw new IOException("Stream closed");
            }
            if (length == 0) return 0;

            // A peer may wait for our reply without closing its write end.
            MutableInt count = new MutableInt(0);
            Error error = LocalClientSocket.this.read(bytes, offset, length, false, count);
            if (error != null) throw new IOException(error.getErrorMarkdownString());
            return count.value == 0 ? -1 : count.value;
        }

        @Override
        public int available() throws IOException {
            if (mClosed) {
                throw new IOException("Stream closed");
            }
            MutableInt available = new MutableInt(0);
            Error error = LocalClientSocket.this.available(available);
            if (error != null) {
                throw new IOException(error.getErrorMarkdownString());
            }
            return available.value;
        }

        boolean isClosed() {
            return mClosed;
        }

        @Override
        public void close() throws IOException {
            mClosed = true;
        }
    }



    /** The {@link OutputStream} implementation for the {@link LocalClientSocket}. */
    protected class SocketOutputStream extends OutputStream {
        private final byte[] mBytes = new byte[1];
        private volatile boolean mClosed;

        @Override
        public void write(int b) throws IOException {
            mBytes[0] = (byte) b;

            write(mBytes, 0, 1);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, bytes.length);
            if (mClosed) {
                throw new IOException("Output stream is closed");
            }
            if (length == 0) return;
            Error error = LocalClientSocket.this.send(bytes, offset, length);
            if (error != null) {
                throw new IOException(error.getErrorMarkdownString());
            }
        }

        boolean isClosed() {
            return mClosed;
        }

        @Override
        public void flush() throws IOException {
            if (mClosed || mFD < 0) {
                throw new IOException("Output stream is closed");
            }
        }

        @Override
        public void close() throws IOException {
            mClosed = true;
        }
    }

}
