package com.termux.terminal;

/** A circular byte buffer allowing one producer and one consumer thread. */
final class ByteQueue {

    private byte[] mBuffer;
    private final int mInitialCapacity;
    private final int mMaxCapacity;
    private int mHead;
    private int mStoredBytes;
    /** Capacity promised to admitted DOWN events, not a second byte queue. */
    private int mReservedBytes;
    private boolean mOpen = true;

    public ByteQueue(int size) {
        this(size, size);
    }

    ByteQueue(int initialCapacity, int maxCapacity) {
        if (initialCapacity <= 0 || maxCapacity < initialCapacity) throw new IllegalArgumentException();
        mInitialCapacity = initialCapacity;
        mBuffer = new byte[initialCapacity];
        mMaxCapacity = maxCapacity;
    }

    public synchronized void close() {
        mOpen = false;
        mReservedBytes = 0;
        notifyAll();
    }

    public synchronized int read(byte[] buffer, boolean block) {
        boolean interrupted = false;
        try {
            while (mStoredBytes == 0 && mOpen) {
                if (block) {
                    try {
                        wait();
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                } else {
                    return 0;
                }
            }
            if (!mOpen) return -1;

            int totalRead = 0;
            int bufferLength = mBuffer.length;
            boolean wasFull = mMaxCapacity == mStoredBytes + mReservedBytes;
            int length = buffer.length;
            int offset = 0;
            while (length > 0 && mStoredBytes > 0) {
                int oneRun = Math.min(bufferLength - mHead, mStoredBytes);
                int bytesToCopy = Math.min(length, oneRun);
                System.arraycopy(mBuffer, mHead, buffer, offset, bytesToCopy);
                mHead += bytesToCopy;
                if (mHead >= bufferLength) mHead = 0;
                mStoredBytes -= bytesToCopy;
                length -= bytesToCopy;
                offset += bytesToCopy;
                totalRead += bytesToCopy;
            }
            maybeShrinkLocked();
            if (wasFull && totalRead > 0) notifyAll();
            return totalRead;
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    enum WriteResult { ACCEPTED, FULL, CLOSED }

    /**
     * Admit an entire input event without waiting for the consumer. A rejected event writes
     * nothing, including when it would fit only partly or would wrap around the ring.
     */
    public synchronized WriteResult tryWrite(byte[] buffer, int offset, int length) {
        checkRange(buffer, offset, length);
        if (length == 0) return WriteResult.ACCEPTED;
        if (!mOpen) return WriteResult.CLOSED;
        if (length > mMaxCapacity - mStoredBytes - mReservedBytes) return WriteResult.FULL;
        append(buffer, offset, length, 0);
        return WriteResult.ACCEPTED;
    }

    /**
     * A single-use promise of ring capacity, owned and guarded by its queue.
     *
     * States move {@link State#AVAILABLE} (created, no capacity promised) to {@link State#HELD} when
     * it is bound to one admitted write, and from there to {@link State#SPENT} or
     * {@link State#CANCELLED}. Only {@code HELD} owns reserved bytes, so cancelling or spending twice
     * cannot return capacity twice.
     */
    static final class Reservation {
        private enum State { AVAILABLE, HELD, SPENT, CANCELLED }

        private final ByteQueue owner;
        private final int capacity;
        private State state = State.AVAILABLE;

        Reservation(ByteQueue owner, int capacity) {
            if (capacity <= 0) throw new IllegalArgumentException("Reservation must be positive");
            this.owner = owner;
            this.capacity = capacity;
        }

        private boolean isHeld() { return state == State.HELD; }
    }

    /** Admit DOWN and its future UP capacity in one critical section, or change nothing. */
    synchronized WriteResult tryWriteAndReserve(byte[] buffer, int offset, int length, Reservation reservation) {
        checkRange(buffer, offset, length);
        checkOwner(reservation);
        if (reservation.state != Reservation.State.AVAILABLE) throw new IllegalArgumentException("Reservation already used");
        if (!mOpen) return WriteResult.CLOSED;
        int available = mMaxCapacity - mStoredBytes - mReservedBytes;
        if (reservation.capacity > available || length > available - reservation.capacity) return WriteResult.FULL;
        append(buffer, offset, length, reservation.capacity);
        reservation.state = Reservation.State.HELD;
        return WriteResult.ACCEPTED;
    }

    /** Spend a promise once; unrelated writes cannot have consumed its space. */
    synchronized WriteResult tryWriteReserved(byte[] buffer, int offset, int length, Reservation reservation) {
        checkRange(buffer, offset, length);
        checkOwner(reservation);
        if (!mOpen || !reservation.isHeld()) return WriteResult.CLOSED;
        if (length > reservation.capacity) throw new IllegalArgumentException("Release exceeds reservation");
        append(buffer, offset, length, -reservation.capacity);
        reservation.state = Reservation.State.SPENT;
        maybeShrinkLocked();
        notifyAll(); // Also release any unused portion to a legacy blocking producer.
        return WriteResult.ACCEPTED;
    }

    synchronized void cancel(Reservation reservation) {
        checkOwner(reservation);
        if (!reservation.isHeld()) return;
        reservation.state = Reservation.State.CANCELLED;
        if (mOpen) mReservedBytes -= reservation.capacity;
        maybeShrinkLocked();
        notifyAll();
    }

    synchronized boolean isActive(Reservation reservation) {
        checkOwner(reservation);
        return mOpen && reservation.isHeld();
    }

    private void checkOwner(Reservation reservation) {
        if (reservation.owner != this) throw new IllegalArgumentException("Reservation belongs to another queue");
    }

    private void maybeShrinkLocked() {
        if (mStoredBytes == 0 && mReservedBytes == 0 && mBuffer.length > mInitialCapacity) {
            mBuffer = new byte[mInitialCapacity];
            mHead = 0;
        }
    }

    /** Called only with this locked and sufficient unreserved or promised capacity. */
    private void append(byte[] buffer, int offset, int length, int reservationDelta) {
        // Back promises with real storage at admission so a key release never needs to grow the ring.
        int reserved = mReservedBytes + reservationDelta;
        int needed = mStoredBytes + length + reserved;
        if (needed > mBuffer.length) {
            int capacity = mBuffer.length;
            while (capacity < needed)
                capacity = capacity > mMaxCapacity / 2 ? mMaxCapacity : capacity * 2;
            byte[] grown = new byte[capacity];
            int first = Math.min(mStoredBytes, mBuffer.length - mHead);
            System.arraycopy(mBuffer, mHead, grown, 0, first);
            System.arraycopy(mBuffer, 0, grown, first, mStoredBytes - first);
            mHead = 0;
            mBuffer = grown;
        }
        boolean wasEmpty = mStoredBytes == 0;
        int tail = mStoredBytes >= mBuffer.length - mHead
            ? mStoredBytes - (mBuffer.length - mHead)
            : mHead + mStoredBytes;
        int firstRun = Math.min(length, mBuffer.length - tail);
        System.arraycopy(buffer, offset, mBuffer, tail, firstRun);
        if (firstRun < length) System.arraycopy(buffer, offset + firstRun, mBuffer, 0, length - firstRun);
        mStoredBytes += length;
        mReservedBytes = reserved;
        if (wasEmpty && length > 0) notifyAll();
    }

    static void checkRange(byte[] buffer, int offset, int length) {
        if (offset < 0 || length < 0 || offset > buffer.length || length > buffer.length - offset)
            throw new IllegalArgumentException("Invalid offset or length");
    }

    /**
     * Attempt to write the specified portion of the provided buffer to the queue.
     * <p/>
     * Returns whether the output was totally written, false if it was closed before.
     */
    public boolean write(byte[] buffer, int offset, int lengthToWrite) {
        checkRange(buffer, offset, lengthToWrite);
        if (lengthToWrite == 0) {
            // A zero-length write is a no-op. This can happen when pasting text
            // that TerminalEmulator.paste() fully strips of escape/control
            // characters, which previously crashed the app (issue #5119).
            return true;
        }

        boolean interrupted = false;
        try {
            synchronized (this) {
                while (lengthToWrite > 0) {
                    while (mMaxCapacity == mStoredBytes + mReservedBytes && mOpen) {
                        try {
                            wait();
                        } catch (InterruptedException e) {
                            interrupted = true;
                        }
                    }
                    if (!mOpen) return false;
                    int count = Math.min(lengthToWrite, mMaxCapacity - mStoredBytes - mReservedBytes);
                    append(buffer, offset, count, 0);
                    offset += count;
                    lengthToWrite -= count;
                }
            }
            return true;
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
