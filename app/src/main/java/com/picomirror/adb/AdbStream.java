package com.picomirror.adb;

import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * A single multiplexed stream over an {@link AdbConnection}.
 *
 * Thread-safe:
 * - Reader thread delivers incoming A_WRTE payloads via {@link #onWrite(byte[])}
 * - Consumer reads sequentially via {@link #getInputStream()} or {@link #readFully(byte[], int, int)}
 * - Writes honor ADB flow-control (A_OKAY gating) and split payloads to <= peerMaxData
 */
public final class AdbStream implements Closeable {

    private static final byte[] EOF_SENTINEL = new byte[0];
    private static final int FLOW_HIGH_WATERMARK = 64;
    private static final int FLOW_LOW_WATERMARK = 32;

    private final AdbConnection connection;
    private final int localId;
    private final String destination;

    private final Object stateLock = new Object();
    private volatile int remoteId = 0;
    private volatile boolean open = false;
    private volatile boolean openRejected = false;
    private volatile boolean writeReady = false;
    private volatile boolean closed = false;
    private volatile boolean localCloseSent = false;

    private final Object okayLock = new Object();
    private boolean pendingOkay = false;

    private final LinkedBlockingQueue<byte[]> rxQueue = new LinkedBlockingQueue<>();
    private final StreamInputStream inputStream = new StreamInputStream();

    AdbStream(AdbConnection connection, int localId, String destination) {
        this.connection = connection;
        this.localId = localId;
        this.destination = destination;
    }

    public int getLocalId() {
        return localId;
    }

    public int getRemoteId() {
        return remoteId;
    }

    public String getDestination() {
        return destination;
    }

    public boolean isClosed() {
        return closed;
    }

    public InputStream getInputStream() {
        return inputStream;
    }

    void awaitOpen(int timeoutMs) throws IOException {
        long deadline = System.currentTimeMillis() + Math.max(100, timeoutMs);
        synchronized (stateLock) {
            while (!open && !openRejected && !closed) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    close();
                    throw new IOException("Timed out opening ADB stream: " + destination);
                }
                try {
                    stateLock.wait(remaining);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    close();
                    throw new IOException("Interrupted opening ADB stream: " + destination, e);
                }
            }
            if (openRejected || !open) {
                throw new IOException("ADB stream open rejected: " + destination);
            }
        }
    }

    void onOkay(int remoteStreamId) {
        synchronized (stateLock) {
            if (!open) {
                this.remoteId = remoteStreamId;
                this.open = true;
            }
            this.writeReady = true;
            stateLock.notifyAll();
        }
    }

    void onWrite(byte[] payload) {
        if (closed) {
            return;
        }
        int rid = this.remoteId;
        boolean sendOkayNow;
        synchronized (okayLock) {
            if (payload != null && payload.length > 0) {
                rxQueue.offer(payload);
            }
            if (rxQueue.size() < FLOW_HIGH_WATERMARK) {
                sendOkayNow = true;
            } else {
                pendingOkay = true;
                sendOkayNow = false;
            }
        }
        if (sendOkayNow && rid != 0) {
            try {
                connection.sendOkay(localId, rid);
            } catch (IOException ignored) {
                // Connection closing
            }
        }
    }

    void onRemoteClose() {
        int rid;
        boolean shouldReplyClose;
        synchronized (stateLock) {
            if (!open) {
                openRejected = true;
            }
            rid = this.remoteId;
            shouldReplyClose = !localCloseSent && rid != 0;
            localCloseSent = true;
            closed = true;
            stateLock.notifyAll();
        }
        rxQueue.offer(EOF_SENTINEL);
        if (shouldReplyClose) {
            try {
                connection.sendClose(localId, rid);
            } catch (IOException ignored) {
                // Best effort
            }
        }
    }

    void onConnectionError() {
        synchronized (stateLock) {
            if (!open) {
                openRejected = true;
            }
            closed = true;
            localCloseSent = true;
            stateLock.notifyAll();
        }
        rxQueue.offer(EOF_SENTINEL);
    }

    /**
     * Write bytes to the remote ADB stream, chunking at peerMaxData and respecting A_OKAY flow control.
     */
    public void write(byte[] data) throws IOException {
        write(data, 0, data.length);
    }

    public void write(byte[] data, int offset, int length) throws IOException {
        if (data == null || length == 0) {
            return;
        }
        int maxChunk = Math.max(4096, connection.getPeerMaxData());
        int pos = offset;
        int end = offset + length;

        while (pos < end) {
            int rid;
            synchronized (stateLock) {
                while (!writeReady && !closed) {
                    try {
                        stateLock.wait(500);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("Interrupted writing to ADB stream", e);
                    }
                }
                if (closed || !open) {
                    throw new IOException("ADB stream is closed: " + destination);
                }
                writeReady = false;
                rid = this.remoteId;
            }

            int chunkLen = Math.min(maxChunk, end - pos);
            connection.sendWrite(localId, rid, data, pos, chunkLen);
            pos += chunkLen;
        }
    }

    /**
     * Read exact number of bytes from this stream (throws EOFException on premature EOF).
     */
    public void readFully(byte[] buf, int offset, int length) throws IOException {
        AdbProtocol.readFully(inputStream, buf, offset, length);
    }

    /**
     * Read 1 byte with timeout (used for scrcpy-server 1-byte dummy handshake).
     * Returns -1 on EOF.
     */
    public int readByteWithTimeout(long timeoutMs) throws IOException {
        return inputStream.readByteWithTimeout(timeoutMs);
    }

    @Override
    public void close() {
        int rid;
        boolean shouldSendClose;
        synchronized (stateLock) {
            if (closed && localCloseSent) {
                return;
            }
            rid = this.remoteId;
            shouldSendClose = !localCloseSent && rid != 0;
            localCloseSent = true;
            closed = true;
            stateLock.notifyAll();
        }
        rxQueue.offer(EOF_SENTINEL);
        connection.unregisterStream(localId, this);
        if (shouldSendClose) {
            try {
                connection.sendClose(localId, rid);
            } catch (IOException ignored) {
                // Ignore cleanup error
            }
        }
    }

    private void maybeFlushDeferredOkay() {
        boolean sendNow = false;
        int rid = this.remoteId;
        synchronized (okayLock) {
            if (pendingOkay && rxQueue.size() < FLOW_LOW_WATERMARK && !closed) {
                pendingOkay = false;
                sendNow = true;
            }
        }
        if (sendNow && rid != 0) {
            try {
                connection.sendOkay(localId, rid);
            } catch (IOException ignored) {
                // Ignore
            }
        }
    }

    private final class StreamInputStream extends InputStream {
        private byte[] currentChunk = null;
        private int currentPos = 0;
        private boolean eof = false;

        private boolean ensureChunk(long timeoutMs) throws IOException {
            if (eof) return false;
            if (currentChunk != null && currentPos < currentChunk.length) {
                return true;
            }
            while (true) {
                byte[] next;
                try {
                    if (timeoutMs > 0) {
                        next = rxQueue.poll(timeoutMs, TimeUnit.MILLISECONDS);
                        if (next == null) {
                            throw new IOException("Timed out reading from ADB stream: " + destination);
                        }
                    } else {
                        next = rxQueue.take();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted reading from ADB stream: " + destination, e);
                }

                maybeFlushDeferredOkay();

                if (next == EOF_SENTINEL) {
                    eof = true;
                    currentChunk = null;
                    return false;
                }
                if (next.length > 0) {
                    currentChunk = next;
                    currentPos = 0;
                    return true;
                }
            }
        }

        int readByteWithTimeout(long timeoutMs) throws IOException {
            if (!ensureChunk(timeoutMs)) {
                return -1;
            }
            return currentChunk[currentPos++] & 0xff;
        }

        @Override
        public int read() throws IOException {
            if (!ensureChunk(0)) {
                return -1;
            }
            return currentChunk[currentPos++] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (b == null) throw new NullPointerException();
            if (off < 0 || len < 0 || off + len > b.length) throw new IndexOutOfBoundsException();
            if (len == 0) return 0;
            if (!ensureChunk(0)) {
                return -1;
            }
            int avail = currentChunk.length - currentPos;
            int toCopy = Math.min(len, avail);
            System.arraycopy(currentChunk, currentPos, b, off, toCopy);
            currentPos += toCopy;
            return toCopy;
        }

        @Override
        public void close() {
            AdbStream.this.close();
        }
    }
}
