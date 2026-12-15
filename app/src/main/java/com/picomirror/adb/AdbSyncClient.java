package com.picomirror.adb;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java implementation of the ADB "sync:" file transfer protocol (STAT + SEND + LIST + RECV).
 */
public final class AdbSyncClient {

    public static final int SYNC_DATA_MAX = 64 * 1024; // 64 KiB max per DATA chunk
    public static final int DEFAULT_FILE_MODE = 0100644; // S_IFREG | 0644 (33188 decimal)

    private static final int S_IFMT = 0170000;
    private static final int S_IFDIR = 0040000;

    private static final byte[] ID_STAT = ascii("STAT");
    private static final byte[] ID_SEND = ascii("SEND");
    private static final byte[] ID_LIST = ascii("LIST");
    private static final byte[] ID_DENT = ascii("DENT");
    private static final byte[] ID_RECV = ascii("RECV");
    private static final byte[] ID_DATA = ascii("DATA");
    private static final byte[] ID_DONE = ascii("DONE");
    private static final byte[] ID_OKAY = ascii("OKAY");
    private static final byte[] ID_FAIL = ascii("FAIL");
    private static final byte[] ID_QUIT = ascii("QUIT");

    public interface ProgressListener {
        void onProgress(long sentBytes, long totalBytes);
    }

    public static final class FileStat {
        public final int mode;
        public final long size;
        public final long mtime;
        public final boolean exists;

        public FileStat(int mode, long size, long mtime) {
            this.mode = mode;
            this.size = size;
            this.mtime = mtime;
            this.exists = (mode != 0 || size != 0 || mtime != 0);
        }
    }

    public static final class RemoteFile {
        public final String name;
        public final String fullPath;
        public final int mode;
        public final long size;
        public final long mtime;
        public final boolean isDirectory;

        public RemoteFile(String name, String fullPath, int mode, long size, long mtime, boolean isDirectory) {
            this.name = name;
            this.fullPath = fullPath;
            this.mode = mode;
            this.size = size;
            this.mtime = mtime;
            this.isDirectory = isDirectory;
        }
    }

    private AdbSyncClient() {}

    /**
     * Stat a remote path via ADB sync: STAT.
     */
    public static FileStat stat(AdbConnection connection, String remotePath) throws IOException {
        try (AdbStream sync = connection.open("sync:", 8000)) {
            FileStat result = statOnStream(sync, remotePath);
            sendQuitQuietly(sync);
            return result;
        }
    }

    /**
     * Push a stream to remotePath via ADB sync: SEND.
     */
    public static long send(
            AdbConnection connection,
            InputStream in,
            long totalSize,
            String remotePath,
            int unixMode,
            ProgressListener progress
    ) throws IOException {
        try (AdbStream sync = connection.open("sync:", 8000)) {
            long sent = sendOnStream(sync, in, totalSize, remotePath, unixMode, progress);
            sendQuitQuietly(sync);
            return sent;
        }
    }

    /**
     * Check STAT first; only push if the remote file is missing or its size differs from expectedSize.
     * Returns true if the file was pushed, false if skipped because it already matched.
     */
    public static boolean pushIfNeeded(
            AdbConnection connection,
            InputStream in,
            long expectedSize,
            String remotePath,
            int unixMode,
            ProgressListener progress
    ) throws IOException {
        try (AdbStream sync = connection.open("sync:", 8000)) {
            if (expectedSize > 0) {
                FileStat existing = statOnStream(sync, remotePath);
                if (existing.exists && existing.size == expectedSize) {
                    if (progress != null) {
                        progress.onProgress(expectedSize, expectedSize);
                    }
                    sendQuitQuietly(sync);
                    return false;
                }
            }
            sendOnStream(sync, in, expectedSize, remotePath, unixMode, progress);
            sendQuitQuietly(sync);
            return true;
        }
    }

    public static boolean pushIfNeeded(
            AdbConnection connection,
            byte[] data,
            String remotePath,
            int unixMode,
            ProgressListener progress
    ) throws IOException {
        return pushIfNeeded(connection, new ByteArrayInputStream(data), data.length, remotePath, unixMode, progress);
    }

    /**
     * List directory entries via ADB sync: LIST (DENT* -> DONE), skipping "." and "..",
     * sorted with directories first and then by mtime descending.
     */
    public static List<RemoteFile> list(AdbConnection connection, String remoteDir) throws IOException {
        String dir = normalizeRemoteDir(remoteDir);
        try (AdbStream sync = connection.open("sync:", 8000)) {
            List<RemoteFile> entries = listOnStream(sync, dir);
            sendQuitQuietly(sync);
            return entries;
        }
    }

    /**
     * Pull a remote file to {@code out} via ADB sync: RECV (DATA* -> DONE).
     * Returns total bytes received.
     */
    public static long recv(
            AdbConnection connection,
            String remotePath,
            OutputStream out,
            ProgressListener progress
    ) throws IOException {
        if (remotePath == null || remotePath.trim().isEmpty()) {
            throw new IllegalArgumentException("remotePath must not be empty");
        }
        if (out == null) {
            throw new IllegalArgumentException("out must not be null");
        }
        try (AdbStream sync = connection.open("sync:", 8000)) {
            long received = recvOnStream(sync, remotePath, out, progress);
            sendQuitQuietly(sync);
            return received;
        }
    }

    private static FileStat statOnStream(AdbStream sync, String remotePath) throws IOException {
        byte[] pathBytes = remotePath.getBytes(StandardCharsets.UTF_8);
        ByteBuffer req = ByteBuffer.allocate(8 + pathBytes.length).order(ByteOrder.LITTLE_ENDIAN);
        req.put(ID_STAT);
        req.putInt(pathBytes.length);
        req.put(pathBytes);
        sync.write(req.array());

        byte[] resp = new byte[16];
        sync.readFully(resp, 0, 16);
        if (!matchesId(resp, ID_STAT)) {
            String tag = new String(resp, 0, 4, StandardCharsets.US_ASCII);
            throw new IOException("Unexpected ADB sync STAT response: " + tag);
        }
        ByteBuffer bb = ByteBuffer.wrap(resp).order(ByteOrder.LITTLE_ENDIAN);
        bb.position(4);
        int mode = bb.getInt();
        long size = Integer.toUnsignedLong(bb.getInt());
        long mtime = Integer.toUnsignedLong(bb.getInt());
        return new FileStat(mode, size, mtime);
    }

    private static long sendOnStream(
            AdbStream sync,
            InputStream in,
            long totalSize,
            String remotePath,
            int unixMode,
            ProgressListener progress
    ) throws IOException {
        // Ensure S_IFREG bit is set and serialize in DECIMAL (AOSP file_sync_service uses strtoul base 10)
        int mode = (unixMode & 0170000) == 0 ? (0100000 | (unixMode & 07777)) : unixMode;
        String spec = remotePath + "," + mode;
        byte[] specBytes = spec.getBytes(StandardCharsets.UTF_8);

        ByteBuffer sendReq = ByteBuffer.allocate(8 + specBytes.length).order(ByteOrder.LITTLE_ENDIAN);
        sendReq.put(ID_SEND);
        sendReq.putInt(specBytes.length);
        sendReq.put(specBytes);
        sync.write(sendReq.array());

        byte[] packetBuf = new byte[8 + SYNC_DATA_MAX];
        System.arraycopy(ID_DATA, 0, packetBuf, 0, 4);

        long totalSent = 0;
        int read;
        while ((read = in.read(packetBuf, 8, SYNC_DATA_MAX)) != -1) {
            if (read == 0) continue;
            putIntLE(packetBuf, 4, read);
            sync.write(packetBuf, 0, 8 + read);
            totalSent += read;
            if (progress != null) {
                progress.onProgress(totalSent, totalSize);
            }
        }

        // Send DONE with current epoch seconds as mtime
        int mtimeSec = (int) (System.currentTimeMillis() / 1000L);
        ByteBuffer doneReq = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
        doneReq.put(ID_DONE);
        doneReq.putInt(mtimeSec);
        sync.write(doneReq.array());

        // Read OKAY or FAIL
        byte[] resp = new byte[8];
        sync.readFully(resp, 0, 8);
        if (matchesId(resp, ID_OKAY)) {
            return totalSent;
        }
        if (matchesId(resp, ID_FAIL)) {
            int msgLen = ByteBuffer.wrap(resp, 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
            String reason = "";
            if (msgLen > 0 && msgLen < 65536) {
                byte[] msgBytes = new byte[msgLen];
                sync.readFully(msgBytes, 0, msgLen);
                reason = new String(msgBytes, StandardCharsets.UTF_8);
            }
            throw new IOException("ADB sync SEND failed for " + remotePath + ": " + reason);
        }
        String tag = new String(resp, 0, 4, StandardCharsets.US_ASCII);
        throw new IOException("Unexpected ADB sync response: " + tag);
    }

    private static List<RemoteFile> listOnStream(AdbStream sync, String remoteDir) throws IOException {
        byte[] pathBytes = remoteDir.getBytes(StandardCharsets.UTF_8);
        ByteBuffer req = ByteBuffer.allocate(8 + pathBytes.length).order(ByteOrder.LITTLE_ENDIAN);
        req.put(ID_LIST);
        req.putInt(pathBytes.length);
        req.put(pathBytes);
        sync.write(req.array());

        List<RemoteFile> result = new ArrayList<>();
        byte[] idBuf = new byte[4];
        byte[] dentFields = new byte[16];

        while (true) {
            sync.readFully(idBuf, 0, 4);
            if (matchesId(idBuf, ID_DONE)) {
                // LIST DONE carries a full 20-byte dent_v1 struct (4B id + 16B zeros)
                sync.readFully(dentFields, 0, 16);
                break;
            }
            if (matchesId(idBuf, ID_DENT)) {
                sync.readFully(dentFields, 0, 16);
                ByteBuffer bb = ByteBuffer.wrap(dentFields).order(ByteOrder.LITTLE_ENDIAN);
                int mode = bb.getInt();
                long size = Integer.toUnsignedLong(bb.getInt());
                long mtime = Integer.toUnsignedLong(bb.getInt());
                int nameLen = bb.getInt();
                if (nameLen < 0 || nameLen > 65536) {
                    throw new IOException("Invalid ADB sync DENT name length: " + nameLen);
                }
                byte[] nameBytes = new byte[nameLen];
                if (nameLen > 0) {
                    sync.readFully(nameBytes, 0, nameLen);
                }
                String name = new String(nameBytes, StandardCharsets.UTF_8);
                if (".".equals(name) || "..".equals(name) || name.isEmpty()) {
                    continue;
                }
                String fullPath = "/".equals(remoteDir) ? ("/" + name) : (remoteDir + "/" + name);
                boolean isDir = (mode & S_IFMT) == S_IFDIR;
                result.add(new RemoteFile(name, fullPath, mode, size, mtime, isDir));
            } else if (matchesId(idBuf, ID_FAIL)) {
                String reason = readSyncFailReason(sync);
                throw new IOException("ADB sync LIST failed for " + remoteDir + ": " + reason);
            } else {
                String tag = new String(idBuf, 0, 4, StandardCharsets.US_ASCII);
                throw new IOException("Unexpected ADB sync LIST response: " + tag);
            }
        }

        result.sort((a, b) -> {
            if (a.isDirectory != b.isDirectory) {
                return a.isDirectory ? -1 : 1;
            }
            int cmp = Long.compare(b.mtime, a.mtime);
            if (cmp != 0) {
                return cmp;
            }
            return a.name.compareToIgnoreCase(b.name);
        });
        return result;
    }

    private static long recvOnStream(
            AdbStream sync,
            String remotePath,
            OutputStream out,
            ProgressListener progress
    ) throws IOException {
        byte[] pathBytes = remotePath.getBytes(StandardCharsets.UTF_8);
        ByteBuffer req = ByteBuffer.allocate(8 + pathBytes.length).order(ByteOrder.LITTLE_ENDIAN);
        req.put(ID_RECV);
        req.putInt(pathBytes.length);
        req.put(pathBytes);
        sync.write(req.array());

        byte[] hdr = new byte[8];
        byte[] buf = new byte[SYNC_DATA_MAX];
        long totalReceived = 0L;

        while (true) {
            sync.readFully(hdr, 0, 8);
            int chunkLen = ByteBuffer.wrap(hdr, 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();

            if (matchesId(hdr, ID_DATA)) {
                if (chunkLen < 0 || chunkLen > 4 * 1024 * 1024) {
                    throw new IOException("Invalid ADB sync DATA length: " + chunkLen);
                }
                int remaining = chunkLen;
                while (remaining > 0) {
                    int toRead = Math.min(remaining, buf.length);
                    sync.readFully(buf, 0, toRead);
                    out.write(buf, 0, toRead);
                    remaining -= toRead;
                    totalReceived += toRead;
                }
                if (progress != null) {
                    progress.onProgress(totalReceived, -1L);
                }
            } else if (matchesId(hdr, ID_DONE)) {
                break;
            } else if (matchesId(hdr, ID_FAIL)) {
                String reason = "";
                if (chunkLen > 0 && chunkLen < 65536) {
                    byte[] msgBytes = new byte[chunkLen];
                    sync.readFully(msgBytes, 0, chunkLen);
                    reason = new String(msgBytes, StandardCharsets.UTF_8);
                }
                throw new IOException("ADB sync RECV failed for " + remotePath + ": " + reason);
            } else {
                String tag = new String(hdr, 0, 4, StandardCharsets.US_ASCII);
                throw new IOException("Unexpected ADB sync RECV response: " + tag);
            }
        }

        out.flush();
        return totalReceived;
    }

    private static String readSyncFailReason(AdbStream sync) throws IOException {
        byte[] lenBuf = new byte[4];
        sync.readFully(lenBuf, 0, 4);
        int msgLen = ByteBuffer.wrap(lenBuf).order(ByteOrder.LITTLE_ENDIAN).getInt();
        if (msgLen > 0 && msgLen < 65536) {
            byte[] msgBytes = new byte[msgLen];
            sync.readFully(msgBytes, 0, msgLen);
            return new String(msgBytes, StandardCharsets.UTF_8);
        }
        return "";
    }

    private static String normalizeRemoteDir(String remoteDir) {
        if (remoteDir == null || remoteDir.trim().isEmpty()) {
            return "/";
        }
        String d = remoteDir.trim();
        while (d.length() > 1 && d.endsWith("/")) {
            d = d.substring(0, d.length() - 1);
        }
        return d;
    }

    private static void sendQuitQuietly(AdbStream sync) {
        try {
            ByteBuffer quit = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
            quit.put(ID_QUIT);
            quit.putInt(0);
            sync.write(quit.array());
        } catch (IOException ignored) {
            // Best effort
        }
    }

    private static void putIntLE(byte[] buf, int offset, int value) {
        buf[offset] = (byte) (value & 0xff);
        buf[offset + 1] = (byte) ((value >>> 8) & 0xff);
        buf[offset + 2] = (byte) ((value >>> 16) & 0xff);
        buf[offset + 3] = (byte) ((value >>> 24) & 0xff);
    }

    private static boolean matchesId(byte[] buf, byte[] id) {
        return buf.length >= 4
                && buf[0] == id[0]
                && buf[1] == id[1]
                && buf[2] == id[2]
                && buf[3] == id[3];
    }

    private static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }
}
