package com.picomirror.scrcpy;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Pure-Java byte-exact implementation of the scrcpy v5.1 binary wire protocol
 * (ControlMessages, DeviceMessages, Video Stream v5.1, Audio Stream v5.1).
 */
public final class ScrcpyProtocol {

    public static final String SCRCPY_VERSION = "5.1";
    public static final int DEVICE_NAME_FIELD_LENGTH = 64;
    public static final int PACKET_HEADER_SIZE = 12;
    public static final int PACKET_MAX_SIZE = 64 * 1024 * 1024; // 64 MiB

    public static final int CONTROL_MSG_MAX_SIZE = 1 << 18; // 256 KiB
    public static final int INJECT_TEXT_MAX_LENGTH = 300;
    public static final int CLIPBOARD_TEXT_MAX_LENGTH = CONTROL_MSG_MAX_SIZE - 14;
    public static final int START_APP_NAME_MAX_LENGTH = 255;
    public static final int SCAN_FILE_PATH_MAX_LENGTH = 256;
    public static final int UHID_NAME_MAX_LENGTH = 127;
    public static final int DEVICE_MSG_TEXT_MAX_LENGTH = (1 << 18) - 5;

    // Packet header flags (scrcpy 5.1)
    public static final long PACKET_FLAG_SESSION = 1L << 63;
    public static final long PACKET_FLAG_CONFIG = 1L << 62;
    public static final long PACKET_FLAG_KEY_FRAME = 1L << 61;
    public static final long PACKET_PTS_MASK = PACKET_FLAG_KEY_FRAME - 1L;

    // Well-known scrcpy pointer IDs
    public static final long POINTER_ID_MOUSE = -1L;
    public static final long POINTER_ID_GENERIC_FINGER = -2L;
    public static final long POINTER_ID_VIRTUAL_FINGER = -3L;

    // Codec IDs (big-endian ASCII 4CC)
    public static final int CODEC_ID_DISABLED = 0;
    public static final int CODEC_ID_ERROR = 1;
    public static final int CODEC_ID_H264 = 0x68323634; // "h264"
    public static final int CODEC_ID_H265 = 0x68323635; // "h265"
    public static final int CODEC_ID_AV1 = 0x00617631;  // "av1"
    public static final int CODEC_ID_VP8 = 0x00767038;  // "vp8"
    public static final int CODEC_ID_VP9 = 0x00767039;  // "vp9"
    public static final int CODEC_ID_OPUS = 0x6f707573; // "opus"
    public static final int CODEC_ID_AAC = 0x00616163;  // "aac"
    public static final int CODEC_ID_FLAC = 0x666c6163; // "flac"
    public static final int CODEC_ID_RAW = 0x00726177;  // "raw"

    // Control message types (Client -> Phone)
    public static final int TYPE_INJECT_KEYCODE = 0;
    public static final int TYPE_INJECT_TEXT = 1;
    public static final int TYPE_INJECT_TOUCH_EVENT = 2;
    public static final int TYPE_INJECT_SCROLL_EVENT = 3;
    public static final int TYPE_BACK_OR_SCREEN_ON = 4;
    public static final int TYPE_EXPAND_NOTIFICATION_PANEL = 5;
    public static final int TYPE_EXPAND_SETTINGS_PANEL = 6;
    public static final int TYPE_COLLAPSE_PANELS = 7;
    public static final int TYPE_GET_CLIPBOARD = 8;
    public static final int TYPE_SET_CLIPBOARD = 9;
    public static final int TYPE_SET_DISPLAY_POWER = 10;
    public static final int TYPE_ROTATE_DEVICE = 11;
    public static final int TYPE_UHID_CREATE = 12;
    public static final int TYPE_UHID_INPUT = 13;
    public static final int TYPE_UHID_DESTROY = 14;
    public static final int TYPE_OPEN_HARD_KEYBOARD_SETTINGS = 15;
    public static final int TYPE_START_APP = 16;
    public static final int TYPE_RESET_VIDEO = 17;
    public static final int TYPE_CAMERA_SET_TORCH = 18;
    public static final int TYPE_CAMERA_ZOOM_IN = 19;
    public static final int TYPE_CAMERA_ZOOM_OUT = 20;
    public static final int TYPE_RESIZE_DISPLAY = 21;
    public static final int TYPE_SCAN_FILE = 22;

    // Device message types (Phone -> Client)
    public static final int DEVICE_MSG_TYPE_CLIPBOARD = 0;
    public static final int DEVICE_MSG_TYPE_ACK_CLIPBOARD = 1;
    public static final int DEVICE_MSG_TYPE_UHID_OUTPUT = 2;

    // Android KeyEvent & MotionEvent action constants (pure Java mirrors)
    public static final int KEY_ACTION_DOWN = 0;
    public static final int KEY_ACTION_UP = 1;

    public static final int MOTION_ACTION_DOWN = 0;
    public static final int MOTION_ACTION_UP = 1;
    public static final int MOTION_ACTION_MOVE = 2;
    public static final int MOTION_ACTION_CANCEL = 3;
    public static final int MOTION_ACTION_POINTER_DOWN = 5;
    public static final int MOTION_ACTION_POINTER_UP = 6;

    public static final int COPY_KEY_NONE = 0;
    public static final int COPY_KEY_COPY = 1;
    public static final int COPY_KEY_CUT = 2;

    // Common Android KeyCodes (no android.view.KeyEvent dependency needed)
    public static final int KEYCODE_HOME = 3;
    public static final int KEYCODE_BACK = 4;
    public static final int KEYCODE_VOLUME_UP = 24;
    public static final int KEYCODE_VOLUME_DOWN = 25;
    public static final int KEYCODE_POWER = 26;
    public static final int KEYCODE_MENU = 82;
    public static final int KEYCODE_APP_SWITCH = 187;
    public static final int KEYCODE_SLEEP = 223;
    public static final int KEYCODE_WAKEUP = 224;

    private ScrcpyProtocol() {}

    public static String codecIdToName(int codecId) {
        switch (codecId) {
            case CODEC_ID_DISABLED: return "disabled";
            case CODEC_ID_ERROR: return "error";
            case CODEC_ID_H264: return "h264";
            case CODEC_ID_H265: return "h265";
            case CODEC_ID_AV1: return "av1";
            case CODEC_ID_VP8: return "vp8";
            case CODEC_ID_VP9: return "vp9";
            case CODEC_ID_OPUS: return "opus";
            case CODEC_ID_AAC: return "aac";
            case CODEC_ID_FLAC: return "flac";
            case CODEC_ID_RAW: return "raw";
            default: return null;
        }
    }

    public static String parseDeviceName(byte[] buf) {
        if (buf == null || buf.length == 0) return "";
        int limit = Math.min(buf.length, DEVICE_NAME_FIELD_LENGTH);
        int end = limit;
        for (int i = 0; i < limit; i++) {
            if (buf[i] == 0) {
                end = i;
                break;
            }
        }
        return new String(buf, 0, end, StandardCharsets.UTF_8).trim();
    }

    /**
     * Truncate text to at most maxBytes UTF-8 bytes without splitting multi-byte codepoints.
     */
    public static byte[] truncateUtf8(String text, int maxBytes) {
        byte[] bytes = (text == null ? "" : text).getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) {
            return bytes;
        }
        int len = maxBytes;
        while (len > 0 && (bytes[len] & 0xc0) == 0x80) {
            len--;
        }
        return Arrays.copyOf(bytes, len);
    }

    /**
     * True iff text is pure printable ASCII (0x20..0x7E) and <= 300 bytes.
     * Non-ASCII (Chinese/CJK/Emoji) or longer text must use SET_CLIPBOARD with paste=true.
     */
    public static boolean isDirectInjectableAscii(String text) {
        if (text == null || text.isEmpty() || text.length() > INJECT_TEXT_MAX_LENGTH) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < 0x20 || c > 0x7e) {
                return false;
            }
        }
        return true;
    }

    public static int floatToU16FP(float value) {
        float clamped = Float.isFinite(value) ? Math.min(1.0f, Math.max(0.0f, value)) : 0.0f;
        int v = Math.round(clamped * 0xffff);
        return Math.min(0xffff, Math.max(0, v));
    }

    public static short floatToI16FP(float value) {
        float clamped = Float.isFinite(value) ? Math.min(1.0f, Math.max(-1.0f, value)) : 0.0f;
        int v = Math.round(clamped * 32767.0f);
        return (short) Math.max(-32768, Math.min(32767, v));
    }

    // =========================================================================
    // Control Message Serializers (Client -> Phone, scrcpy v5.1)
    // =========================================================================

    /** Type 0: INJECT_KEYCODE (14 bytes) */
    public static byte[] serializeInjectKeycode(int action, int keycode, int repeat, int metaState) {
        ByteBuffer buf = ByteBuffer.allocate(14).order(ByteOrder.BIG_ENDIAN);
        buf.put((byte) TYPE_INJECT_KEYCODE);
        buf.put((byte) (action & 0xff));
        buf.putInt(keycode);
        buf.putInt(repeat);
        buf.putInt(metaState);
        return buf.array();
    }

    /** Type 1: INJECT_TEXT (5 + len bytes, max 300B UTF-8) */
    public static byte[] serializeInjectText(String text) {
        byte[] utf8 = truncateUtf8(text, INJECT_TEXT_MAX_LENGTH);
        ByteBuffer buf = ByteBuffer.allocate(5 + utf8.length).order(ByteOrder.BIG_ENDIAN);
        buf.put((byte) TYPE_INJECT_TEXT);
        buf.putInt(utf8.length);
        buf.put(utf8);
        return buf.array();
    }

    /** Type 2: INJECT_TOUCH_EVENT (32 bytes) */
    public static byte[] serializeInjectTouchEvent(
            int action,
            long pointerId,
            int x,
            int y,
            int width,
            int height,
            float pressure,
            int actionButton,
            int buttons
    ) {
        ByteBuffer buf = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN);
        buf.put((byte) TYPE_INJECT_TOUCH_EVENT);
        buf.put((byte) (action & 0xff));
        buf.putLong(pointerId);
        buf.putInt(x);
        buf.putInt(y);
        buf.putShort((short) (Math.max(0, Math.min(0xffff, width)) & 0xffff));
        buf.putShort((short) (Math.max(0, Math.min(0xffff, height)) & 0xffff));
        buf.putShort((short) (floatToU16FP(pressure) & 0xffff));
        buf.putInt(actionButton);
        buf.putInt(buttons);
        return buf.array();
    }

    /** Type 3: INJECT_SCROLL_EVENT (21 bytes; hScroll/vScroll in [-16, 16]) */
    public static byte[] serializeInjectScrollEvent(
            int x,
            int y,
            int width,
            int height,
            float hScroll,
            float vScroll,
            int buttons
    ) {
        float hNorm = Math.max(-1.0f, Math.min(1.0f, (Float.isFinite(hScroll) ? hScroll : 0.0f) / 16.0f));
        float vNorm = Math.max(-1.0f, Math.min(1.0f, (Float.isFinite(vScroll) ? vScroll : 0.0f) / 16.0f));

        ByteBuffer buf = ByteBuffer.allocate(21).order(ByteOrder.BIG_ENDIAN);
        buf.put((byte) TYPE_INJECT_SCROLL_EVENT);
        buf.putInt(x);
        buf.putInt(y);
        buf.putShort((short) (Math.max(0, Math.min(0xffff, width)) & 0xffff));
        buf.putShort((short) (Math.max(0, Math.min(0xffff, height)) & 0xffff));
        buf.putShort(floatToI16FP(hNorm));
        buf.putShort(floatToI16FP(vNorm));
        buf.putInt(buttons);
        return buf.array();
    }

    /** Type 4: BACK_OR_SCREEN_ON (2 bytes) */
    public static byte[] serializeBackOrScreenOn(int action) {
        return new byte[] { (byte) TYPE_BACK_OR_SCREEN_ON, (byte) (action & 0xff) };
    }

    /** Type 5: EXPAND_NOTIFICATION_PANEL (1 byte) */
    public static byte[] serializeExpandNotificationPanel() {
        return new byte[] { (byte) TYPE_EXPAND_NOTIFICATION_PANEL };
    }

    /** Type 6: EXPAND_SETTINGS_PANEL (1 byte) */
    public static byte[] serializeExpandSettingsPanel() {
        return new byte[] { (byte) TYPE_EXPAND_SETTINGS_PANEL };
    }

    /** Type 7: COLLAPSE_PANELS (1 byte) */
    public static byte[] serializeCollapsePanels() {
        return new byte[] { (byte) TYPE_COLLAPSE_PANELS };
    }

    /** Type 8: GET_CLIPBOARD (2 bytes) */
    public static byte[] serializeGetClipboard(int copyKey) {
        return new byte[] { (byte) TYPE_GET_CLIPBOARD, (byte) (copyKey & 0xff) };
    }

    /** Type 9: SET_CLIPBOARD (14 + len bytes) */
    public static byte[] serializeSetClipboard(long sequence, String text, boolean paste) {
        byte[] utf8 = truncateUtf8(text, CLIPBOARD_TEXT_MAX_LENGTH);
        ByteBuffer buf = ByteBuffer.allocate(14 + utf8.length).order(ByteOrder.BIG_ENDIAN);
        buf.put((byte) TYPE_SET_CLIPBOARD);
        buf.putLong(sequence);
        buf.put((byte) (paste ? 1 : 0));
        buf.putInt(utf8.length);
        buf.put(utf8);
        return buf.array();
    }

    /** Type 10: SET_DISPLAY_POWER (2 bytes) */
    public static byte[] serializeSetDisplayPower(boolean on) {
        return new byte[] { (byte) TYPE_SET_DISPLAY_POWER, (byte) (on ? 1 : 0) };
    }

    /** Type 11: ROTATE_DEVICE (1 byte) */
    public static byte[] serializeRotateDevice() {
        return new byte[] { (byte) TYPE_ROTATE_DEVICE };
    }

    /** Type 12: UHID_CREATE (10 + nameLen + descLen bytes) */
    public static byte[] serializeUhidCreate(
            int id,
            int vendorId,
            int productId,
            String name,
            byte[] reportDesc
    ) {
        byte[] nameUtf8 = truncateUtf8(name, UHID_NAME_MAX_LENGTH);
        byte[] desc = reportDesc != null ? reportDesc : new byte[0];
        int descLen = Math.min(desc.length, 0xffff);
        ByteBuffer buf = ByteBuffer.allocate(10 + nameUtf8.length + descLen).order(ByteOrder.BIG_ENDIAN);
        buf.put((byte) TYPE_UHID_CREATE);
        buf.putShort((short) (id & 0xffff));
        buf.putShort((short) (vendorId & 0xffff));
        buf.putShort((short) (productId & 0xffff));
        buf.put((byte) (nameUtf8.length & 0xff));
        buf.put(nameUtf8);
        buf.putShort((short) (descLen & 0xffff));
        if (descLen > 0) {
            buf.put(desc, 0, descLen);
        }
        return buf.array();
    }

    /** Type 13: UHID_INPUT (5 + dataLen bytes) */
    public static byte[] serializeUhidInput(int id, byte[] data) {
        byte[] payload = data != null ? data : new byte[0];
        int len = Math.min(payload.length, 0xffff);
        ByteBuffer buf = ByteBuffer.allocate(5 + len).order(ByteOrder.BIG_ENDIAN);
        buf.put((byte) TYPE_UHID_INPUT);
        buf.putShort((short) (id & 0xffff));
        buf.putShort((short) (len & 0xffff));
        if (len > 0) {
            buf.put(payload, 0, len);
        }
        return buf.array();
    }

    /** Type 14: UHID_DESTROY (3 bytes) */
    public static byte[] serializeUhidDestroy(int id) {
        ByteBuffer buf = ByteBuffer.allocate(3).order(ByteOrder.BIG_ENDIAN);
        buf.put((byte) TYPE_UHID_DESTROY);
        buf.putShort((short) (id & 0xffff));
        return buf.array();
    }

    /** Type 16: START_APP (2 + len bytes, 1B length prefix, max 255B UTF-8) */
    public static byte[] serializeStartApp(String name) {
        byte[] utf8 = truncateUtf8(name, START_APP_NAME_MAX_LENGTH);
        ByteBuffer buf = ByteBuffer.allocate(2 + utf8.length).order(ByteOrder.BIG_ENDIAN);
        buf.put((byte) TYPE_START_APP);
        buf.put((byte) (utf8.length & 0xff));
        buf.put(utf8);
        return buf.array();
    }

    /** Type 17: RESET_VIDEO (1 byte) */
    public static byte[] serializeResetVideo() {
        return new byte[] { (byte) TYPE_RESET_VIDEO };
    }

    /** Type 18: CAMERA_SET_TORCH (2 bytes) */
    public static byte[] serializeCameraSetTorch(boolean on) {
        return new byte[] { (byte) TYPE_CAMERA_SET_TORCH, (byte) (on ? 1 : 0) };
    }

    /** Type 19: CAMERA_ZOOM_IN (1 byte) */
    public static byte[] serializeCameraZoomIn() {
        return new byte[] { (byte) TYPE_CAMERA_ZOOM_IN };
    }

    /** Type 20: CAMERA_ZOOM_OUT (1 byte) */
    public static byte[] serializeCameraZoomOut() {
        return new byte[] { (byte) TYPE_CAMERA_ZOOM_OUT };
    }

    /** Type 21: RESIZE_DISPLAY (5 bytes) */
    public static byte[] serializeResizeDisplay(int width, int height) {
        ByteBuffer buf = ByteBuffer.allocate(5).order(ByteOrder.BIG_ENDIAN);
        buf.put((byte) TYPE_RESIZE_DISPLAY);
        buf.putShort((short) (Math.max(0, Math.min(0xffff, width)) & 0xffff));
        buf.putShort((short) (Math.max(0, Math.min(0xffff, height)) & 0xffff));
        return buf.array();
    }

    /** Type 22: SCAN_FILE (5 + len bytes, 4B length prefix, max 256B UTF-8) */
    public static byte[] serializeScanFile(String path) {
        byte[] utf8 = truncateUtf8(path, SCAN_FILE_PATH_MAX_LENGTH);
        ByteBuffer buf = ByteBuffer.allocate(5 + utf8.length).order(ByteOrder.BIG_ENDIAN);
        buf.put((byte) TYPE_SCAN_FILE);
        buf.putInt(utf8.length);
        buf.put(utf8);
        return buf.array();
    }

    // =========================================================================
    // Stream Deserializers (Phone -> Client, scrcpy v5.1)
    // =========================================================================

    public static final class DeviceMessage {
        public final int type;
        public final String clipboardText;
        public final long ackSequence;
        public final int uhidId;
        public final byte[] uhidData;

        private DeviceMessage(int type, String clipboardText, long ackSequence, int uhidId, byte[] uhidData) {
            this.type = type;
            this.clipboardText = clipboardText;
            this.ackSequence = ackSequence;
            this.uhidId = uhidId;
            this.uhidData = uhidData;
        }

        public static DeviceMessage clipboard(String text) {
            return new DeviceMessage(DEVICE_MSG_TYPE_CLIPBOARD, text, 0L, 0, null);
        }

        public static DeviceMessage ackClipboard(long sequence) {
            return new DeviceMessage(DEVICE_MSG_TYPE_ACK_CLIPBOARD, null, sequence, 0, null);
        }

        public static DeviceMessage uhidOutput(int id, byte[] data) {
            return new DeviceMessage(DEVICE_MSG_TYPE_UHID_OUTPUT, null, 0L, id, data);
        }
    }

    public static final class VideoEvent {
        public final boolean isSessionMeta;
        public final int width;
        public final int height;
        public final boolean clientResized;

        public final boolean isConfig;
        public final boolean isKeyFrame;
        public final long ptsUs;
        public final byte[] data;

        public static VideoEvent sessionMeta(int width, int height, boolean clientResized) {
            return new VideoEvent(true, width, height, clientResized, false, false, 0L, null);
        }

        public static VideoEvent mediaPacket(boolean isConfig, boolean isKeyFrame, long ptsUs, byte[] data) {
            return new VideoEvent(false, 0, 0, false, isConfig, isKeyFrame, ptsUs, data);
        }

        private VideoEvent(
                boolean isSessionMeta,
                int width,
                int height,
                boolean clientResized,
                boolean isConfig,
                boolean isKeyFrame,
                long ptsUs,
                byte[] data
        ) {
            this.isSessionMeta = isSessionMeta;
            this.width = width;
            this.height = height;
            this.clientResized = clientResized;
            this.isConfig = isConfig;
            this.isKeyFrame = isKeyFrame;
            this.ptsUs = ptsUs;
            this.data = data;
        }
    }

    public static final class AudioPacket {
        public final boolean isConfig;
        public final boolean isKeyFrame;
        public final long ptsUs;
        public final byte[] data;

        public AudioPacket(boolean isConfig, boolean isKeyFrame, long ptsUs, byte[] data) {
            this.isConfig = isConfig;
            this.isKeyFrame = isKeyFrame;
            this.ptsUs = ptsUs;
            this.data = data;
        }
    }

    /**
     * Read the 4-byte big-endian codecId at the start of a scrcpy 5.1 video or audio stream.
     */
    public static int readCodecId(InputStream in) throws IOException {
        byte[] buf = new byte[4];
        readFully(in, buf, 0, 4);
        return ByteBuffer.wrap(buf).order(ByteOrder.BIG_ENDIAN).getInt();
    }

    /**
     * Read the next 12-byte scrcpy 5.1 video header (+ payload if Media Packet).
     * Returns null on clean EOF between packets.
     */
    public static VideoEvent readVideoEvent(InputStream in) throws IOException {
        byte[] hdr = new byte[PACKET_HEADER_SIZE];
        int got = readFirstByteOrEof(in, hdr);
        if (got < 0) {
            return null;
        }
        readFully(in, hdr, 1, PACKET_HEADER_SIZE - 1);

        ByteBuffer bb = ByteBuffer.wrap(hdr).order(ByteOrder.BIG_ENDIAN);
        if ((hdr[0] & 0x80) != 0) {
            // Session Meta Packet (12 bytes total, NO payload)
            boolean clientResized = (hdr[3] & 1) != 0;
            int width = bb.getInt(4);
            int height = bb.getInt(8);
            return VideoEvent.sessionMeta(width, height, clientResized);
        }

        // Media Packet (12-byte header + size payload bytes)
        long ptsFlags = bb.getLong(0);
        int size = bb.getInt(8);
        if (size <= 0 || size > PACKET_MAX_SIZE) {
            throw new IOException("Invalid scrcpy video packet size: " + size);
        }

        boolean isConfig = (ptsFlags & PACKET_FLAG_CONFIG) != 0L;
        boolean isKeyFrame = !isConfig && (ptsFlags & PACKET_FLAG_KEY_FRAME) != 0L;
        long ptsUs = isConfig ? 0L : (ptsFlags & PACKET_PTS_MASK);

        byte[] payload = new byte[size];
        readFully(in, payload, 0, size);
        return VideoEvent.mediaPacket(isConfig, isKeyFrame, ptsUs, payload);
    }

    /**
     * Read the next 12-byte scrcpy 5.1 audio packet header + payload.
     * Returns null on clean EOF between packets.
     */
    public static AudioPacket readAudioPacket(InputStream in) throws IOException {
        byte[] hdr = new byte[PACKET_HEADER_SIZE];
        int got = readFirstByteOrEof(in, hdr);
        if (got < 0) {
            return null;
        }
        readFully(in, hdr, 1, PACKET_HEADER_SIZE - 1);

        ByteBuffer bb = ByteBuffer.wrap(hdr).order(ByteOrder.BIG_ENDIAN);
        long ptsFlags = bb.getLong(0);
        int size = bb.getInt(8);
        if (size <= 0 || size > PACKET_MAX_SIZE) {
            throw new IOException("Invalid scrcpy audio packet size: " + size);
        }

        boolean isConfig = (ptsFlags & PACKET_FLAG_CONFIG) != 0L;
        boolean isKeyFrame = !isConfig && (ptsFlags & PACKET_FLAG_KEY_FRAME) != 0L;
        long ptsUs = isConfig ? 0L : (ptsFlags & PACKET_PTS_MASK);

        byte[] payload = new byte[size];
        readFully(in, payload, 0, size);
        return new AudioPacket(isConfig, isKeyFrame, ptsUs, payload);
    }

    /**
     * Read the next DeviceMessage from scrcpy's control socket (Phone -> Client).
     * Returns null on clean EOF between messages.
     */
    public static DeviceMessage readDeviceMessage(InputStream in) throws IOException {
        int type = in.read();
        if (type < 0) {
            return null;
        }
        switch (type) {
            case DEVICE_MSG_TYPE_CLIPBOARD: {
                byte[] lenBuf = new byte[4];
                readFully(in, lenBuf, 0, 4);
                int len = ByteBuffer.wrap(lenBuf).order(ByteOrder.BIG_ENDIAN).getInt();
                if (len < 0 || len > DEVICE_MSG_TEXT_MAX_LENGTH) {
                    throw new IOException("Invalid clipboard length: " + len);
                }
                byte[] textBytes = new byte[len];
                if (len > 0) {
                    readFully(in, textBytes, 0, len);
                }
                return DeviceMessage.clipboard(new String(textBytes, StandardCharsets.UTF_8));
            }
            case DEVICE_MSG_TYPE_ACK_CLIPBOARD: {
                byte[] seqBuf = new byte[8];
                readFully(in, seqBuf, 0, 8);
                long seq = ByteBuffer.wrap(seqBuf).order(ByteOrder.BIG_ENDIAN).getLong();
                return DeviceMessage.ackClipboard(seq);
            }
            case DEVICE_MSG_TYPE_UHID_OUTPUT: {
                byte[] hdr = new byte[4];
                readFully(in, hdr, 0, 4);
                ByteBuffer bb = ByteBuffer.wrap(hdr).order(ByteOrder.BIG_ENDIAN);
                int id = bb.getShort(0) & 0xffff;
                int size = bb.getShort(2) & 0xffff;
                byte[] data = new byte[size];
                if (size > 0) {
                    readFully(in, data, 0, size);
                }
                return DeviceMessage.uhidOutput(id, data);
            }
            default:
                throw new IOException("Unknown scrcpy device message type: " + type);
        }
    }

    private static int readFirstByteOrEof(InputStream in, byte[] dst) throws IOException {
        int b = in.read();
        if (b < 0) return -1;
        dst[0] = (byte) b;
        return 1;
    }

    public static void readFully(InputStream in, byte[] buf, int offset, int length) throws IOException {
        int total = 0;
        while (total < length) {
            int r = in.read(buf, offset + total, length - total);
            if (r < 0) {
                throw new EOFException("Unexpected EOF on scrcpy stream (" + total + "/" + length + ")");
            }
            total += r;
        }
    }
}
