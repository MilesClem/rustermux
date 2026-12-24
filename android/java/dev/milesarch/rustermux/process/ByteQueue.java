package dev.milesarch.rustermux.process;

import java.util.Objects;

/** A bounded circular buffer with a producer and a consumer. Closing preserves accepted bytes. */
final class ByteQueue {

    private byte[] mBuffer;
    private int mHead;
    private int mStoredBytes;
    private boolean mOpen = true;

    ByteQueue(int size) {
        if (size <= 0) throw new IllegalArgumentException("Queue capacity must be positive");
        mBuffer = new byte[size];
    }

    synchronized void close() {
        mOpen = false;
        notifyAll();
    }

    /** Close and release all bytes once the consumer can no longer use them. */
    synchronized void discard() {
        close();
        mStoredBytes = 0;
        mBuffer = null;
    }

    /** Stops producers and collects queued bytes in the same critical section. */
    synchronized int closeAndRead(byte[] buffer) {
        close();
        return read(buffer, false);
    }

    synchronized int read(byte[] buffer, boolean block) {
        if (buffer.length == 0) return 0;
        while (mStoredBytes == 0 && mOpen) {
            if (!block) return 0;
            try {
                wait();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return -1;
            }
        }
        if (mStoredBytes == 0) return -1;

        int length = Math.min(buffer.length, mStoredBytes);
        int first = Math.min(length, mBuffer.length - mHead);
        System.arraycopy(mBuffer, mHead, buffer, 0, first);
        System.arraycopy(mBuffer, 0, buffer, first, length - first);
        mHead = (mHead + length) % mBuffer.length;
        mStoredBytes -= length;
        notifyAll();
        return length;
    }

    /** Waits for space while the queue is open. Used by the background PTY reader. */
    synchronized boolean write(byte[] buffer, int offset, int length) {
        Objects.checkFromIndexSize(offset, length, buffer.length);
        while (length > 0) {
            while (mStoredBytes == mBuffer.length && mOpen) {
                try {
                    wait();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            if (!mOpen) return false;
            int count = Math.min(length, mBuffer.length - mStoredBytes);
            append(buffer, offset, count);
            offset += count;
            length -= count;
        }
        return mOpen;
    }

    /** Accepts all bytes or leaves the queue unchanged without waiting for a consumer. */
    synchronized boolean tryWrite(byte[] buffer, int offset, int length) {
        Objects.checkFromIndexSize(offset, length, buffer.length);
        if (!mOpen || length > mBuffer.length - mStoredBytes) return false;
        append(buffer, offset, length);
        return true;
    }

    private void append(byte[] buffer, int offset, int length) {
        int tail = (mHead + mStoredBytes) % mBuffer.length;
        int first = Math.min(length, mBuffer.length - tail);
        System.arraycopy(buffer, offset, mBuffer, tail, first);
        System.arraycopy(buffer, offset + first, mBuffer, 0, length - first);
        mStoredBytes += length;
        notifyAll();
    }
}
