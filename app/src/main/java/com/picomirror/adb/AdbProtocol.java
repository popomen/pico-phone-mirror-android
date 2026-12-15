package com.picomirror.adb;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * Pure-Java ADB wire protocol framing (24-byte little-endian header + payload).
 */
public final class AdbProtocol {

    public static final int HEADER_SIZE = 24;

    public static final int A_SYNC = 0x434e5953;
    public static final int A_CNXN = 0x4e584e43;
    public static final int A_AUTH = 0x48545541;
    public static final int A_OPEN = 0x4e45504f;
    public static final int A_OKAY = 0x59414b4f;
    public static final int A_CLSE = 0x45534c43;
    public static final int A_WRTE = 0x45545257;
    public static final int A_STLS = 0x534c5453;

    public static final int STLS_VERSION = 0x01000000;

    public static final int AUTH_TOKEN = 1;
    public static final int AUTH_SIGNATURE = 2;
    public static final int AUTH_RSAPUBLICKEY = 3;

    public static final int CONNECT_VERSION = 0x01000000;
    public static final int MAXDATA = 256 * 1024; // 256 KiB

    // Simple host identity without shell_v2 so shell: streams deliver raw unframed bytes
    public static final byte[] CONNECT_PAYLOAD = "host::\0".getBytes(StandardCharsets.UTF_8);

    private AdbProtocol() {}

    public static final class Packet {
        public final int command;
        public final int arg0;
        public final int arg1;
        public final int dataLength;
        public final int dataCheck;
        public final int magic;
        public final byte[] payload;

        public Packet(int command, int arg0, int arg1, int dataLength, int dataCheck, int magic, byte[] payload) {
            this.command = command;
            this.arg0 = arg0;
            this.arg1 = arg1;
            this.dataLength = dataLength;
            this.dataCheck = dataCheck;
            this.magic = magic;
            this.payload = payload != null ? payload : new byte[0];
        }

        public boolean isMagicValid() {
            return magic == (command ^ 0xffffffff);
        }
    }

    public static int payloadChecksum(byte[] data, int offset, int length) {
        int sum = 0;
        if (data != null) {
            for (int i = 0; i < length; i++) {
                sum += (data[offset + i] & 0xff);
            }
        }
        return sum;
    }

    public static int payloadChecksum(byte[] data) {
        return data == null ? 0 : payloadChecksum(data, 0, data.length);
    }

    public static byte[] buildPacket(int command, int arg0, int arg1, byte[] payload) {
        return buildPacket(command, arg0, arg1, payload, 0, payload != null ? payload.length : 0);
    }

    public static byte[] buildPacket(int command, int arg0, int arg1, byte[] payload, int offset, int length) {
        int len = (payload == null) ? 0 : length;
        int checksum = payloadChecksum(payload, offset, len);
        ByteBuffer buf = ByteBuffer.allocate(HEADER_SIZE + len).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(command);
        buf.putInt(arg0);
        buf.putInt(arg1);
        buf.putInt(len);
        buf.putInt(checksum);
        buf.putInt(command ^ 0xffffffff);
        if (len > 0) {
            buf.put(payload, offset, len);
        }
        return buf.array();
    }

    public static byte[] buildConnect() {
        return buildPacket(A_CNXN, CONNECT_VERSION, MAXDATA, CONNECT_PAYLOAD);
    }

    public static byte[] buildAuth(int authType, byte[] data) {
        return buildPacket(A_AUTH, authType, 0, data);
    }

    public static byte[] buildOpen(int localId, String destination) {
        byte[] destBytes = (destination + "\0").getBytes(StandardCharsets.UTF_8);
        return buildPacket(A_OPEN, localId, 0, destBytes);
    }

    public static byte[] buildOkay(int localId, int remoteId) {
        return buildPacket(A_OKAY, localId, remoteId, null);
    }

    public static byte[] buildClose(int localId, int remoteId) {
        return buildPacket(A_CLSE, localId, remoteId, null);
    }

    public static byte[] buildWrite(int localId, int remoteId, byte[] data, int offset, int length) {
        return buildPacket(A_WRTE, localId, remoteId, data, offset, length);
    }

    public static byte[] buildStls() {
        return buildPacket(A_STLS, STLS_VERSION, 0, null);
    }

    public static void writePacket(OutputStream out, byte[] packetBytes) throws IOException {
        out.write(packetBytes);
        out.flush();
    }

    public static Packet readPacket(InputStream in) throws IOException {
        byte[] header = new byte[HEADER_SIZE];
        readFully(in, header, 0, HEADER_SIZE);

        ByteBuffer bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
        int command = bb.getInt();
        int arg0 = bb.getInt();
        int arg1 = bb.getInt();
        int dataLength = bb.getInt();
        int dataCheck = bb.getInt();
        int magic = bb.getInt();

        if (magic != (command ^ 0xffffffff)) {
            throw new IOException(String.format(
                    "Invalid ADB packet magic: cmd=0x%08x magic=0x%08x", command, magic));
        }
        if (dataLength < 0 || dataLength > (4 * 1024 * 1024)) {
            throw new IOException("Invalid ADB packet payload length: " + dataLength);
        }

        byte[] payload = new byte[dataLength];
        if (dataLength > 0) {
            readFully(in, payload, 0, dataLength);
        }

        return new Packet(command, arg0, arg1, dataLength, dataCheck, magic, payload);
    }

    public static void readFully(InputStream in, byte[] buf, int offset, int length) throws IOException {
        int total = 0;
        while (total < length) {
            int r = in.read(buf, offset + total, length - total);
            if (r < 0) {
                throw new EOFException("Unexpected EOF on ADB stream (read " + total + "/" + length + ")");
            }
            total += r;
        }
    }

    public static String commandName(int command) {
        switch (command) {
            case A_SYNC: return "SYNC";
            case A_CNXN: return "CNXN";
            case A_AUTH: return "AUTH";
            case A_OPEN: return "OPEN";
            case A_OKAY: return "OKAY";
            case A_CLSE: return "CLSE";
            case A_WRTE: return "WRTE";
            case A_STLS: return "STLS";
            default: return String.format("0x%08x", command);
        }
    }
}
