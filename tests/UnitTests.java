import com.picomirror.adb.AdbConnection;
import com.picomirror.adb.AdbKeyPair;
import com.picomirror.adb.AdbProtocol;
import com.picomirror.scrcpy.DeviceStateParser;
import com.picomirror.scrcpy.ScrcpyConfig;
import com.picomirror.scrcpy.ScrcpyProtocol;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.SocketFactory;

/**
 * Pure-JVM unit test suite for PicoPhone Mirror native Android core
 * (AdbKeyPair, AdbProtocol, ScrcpyProtocol v5.1, ScrcpyConfig, DeviceStateParser).
 */
public final class UnitTests {

    private static int passed = 0;
    private static int failed = 0;

    @FunctionalInterface
    interface TestCase {
        void run() throws Exception;
    }

    private static void test(String name, TestCase tc) {
        long t0 = System.nanoTime();
        try {
            tc.run();
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            System.out.println("  [PASS] " + name + " (" + ms + " ms)");
            passed++;
        } catch (Throwable e) {
            System.err.println("  [FAIL] " + name + ": " + e);
            e.printStackTrace(System.err);
            failed++;
        }
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static void assertEquals(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }

    private static void assertArrayEquals(byte[] expected, byte[] actual, String msg) {
        if (!Arrays.equals(expected, actual)) {
            throw new AssertionError(msg
                    + " (expected len=" + (expected == null ? -1 : expected.length)
                    + ", actual len=" + (actual == null ? -1 : actual.length) + ")");
        }
    }

    /** Wraps an InputStream to deliver at most 1 byte per read() call to stress streaming parsers. */
    private static final class OneByteInputStream extends InputStream {
        private final byte[] data;
        private int pos = 0;

        OneByteInputStream(byte[] data) {
            this.data = data;
        }

        @Override
        public int read() {
            return (pos < data.length) ? (data[pos++] & 0xff) : -1;
        }

        @Override
        public int read(byte[] b, int off, int len) {
            if (pos >= data.length) return -1;
            if (len <= 0) return 0;
            b[off] = data[pos++];
            return 1;
        }
    }

    private static BigInteger fromLittleEndianUnsigned(byte[] le) {
        byte[] be = new byte[le.length + 1];
        for (int i = 0; i < le.length; i++) {
            be[le.length - i] = le[i];
        }
        return new BigInteger(be);
    }

    private static byte[] buildVideoSessionMeta(int width, int height, boolean clientResized) {
        ByteBuffer bb = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN);
        bb.put((byte) 0x80);
        bb.put((byte) 0x00);
        bb.put((byte) 0x00);
        bb.put((byte) (clientResized ? 1 : 0));
        bb.putInt(width);
        bb.putInt(height);
        return bb.array();
    }

    private static byte[] buildMediaPacket(long pts, boolean config, boolean keyFrame, byte[] payload) {
        long ptsFlags = config
                ? ScrcpyProtocol.PACKET_FLAG_CONFIG
                : (pts | (keyFrame ? ScrcpyProtocol.PACKET_FLAG_KEY_FRAME : 0L));
        ByteBuffer bb = ByteBuffer.allocate(12 + payload.length).order(ByteOrder.BIG_ENDIAN);
        bb.putLong(ptsFlags);
        bb.putInt(payload.length);
        bb.put(payload);
        return bb.array();
    }

    private static byte[] concat(byte[]... parts) {
        int total = 0;
        for (byte[] p : parts) total += p.length;
        byte[] out = new byte[total];
        int off = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, off, p.length);
            off += p.length;
        }
        return out;
    }

    public static void main(String[] args) {
        System.out.println("=== PicoPhone Mirror Native Pure-JVM Unit Tests ===");

        // ------------------------------------------------------------------
        // 1. AdbKeyPair tests
        // ------------------------------------------------------------------
        test("AdbKeyPair: 524B Android RSAPublicKey struct + n0inv + rr + PKCS#1 v1.5 token signature", () -> {
            AdbKeyPair kp = AdbKeyPair.generate("picomirror@pico");
            byte[] struct = kp.encodeAndroidPublicKeyStruct();
            assertEquals(524, struct.length, "Android RSAPublicKey struct must be 524 bytes");

            ByteBuffer bb = ByteBuffer.wrap(struct).order(ByteOrder.LITTLE_ENDIAN);
            int words = bb.getInt(0);
            int n0inv = bb.getInt(4);
            byte[] modLe = Arrays.copyOfRange(struct, 8, 8 + 256);
            byte[] rrLe = Arrays.copyOfRange(struct, 264, 264 + 256);
            int exp = bb.getInt(520);

            assertEquals(64, words, "modulus_size_words must be 64");
            assertEquals(kp.getPublicKey().getPublicExponent().intValue(), exp, "public exponent mismatch");

            BigInteger n = kp.getPublicKey().getModulus();
            assertEquals(n, fromLittleEndianUnsigned(modLe), "LE modulus must match RSA public modulus");

            BigInteger r32 = BigInteger.ONE.shiftLeft(32);
            BigInteger n0 = n.mod(r32);
            BigInteger n0invUnsigned = BigInteger.valueOf(n0inv & 0xffffffffL);
            BigInteger prod = n0.multiply(n0invUnsigned).mod(r32);
            assertEquals(r32.subtract(BigInteger.ONE), prod, "n0 * n0inv mod 2^32 must equal 2^32 - 1 (-1)");

            BigInteger r = BigInteger.ONE.shiftLeft(2048);
            BigInteger expectedRr = r.multiply(r).mod(n);
            assertEquals(expectedRr, fromLittleEndianUnsigned(rrLe), "LE rr must equal (2^2048)^2 mod N");

            // Payload must end with " picomirror@pico\0"
            byte[] payload = kp.getAdbPublicKeyPayload();
            String payloadStr = new String(payload, StandardCharsets.UTF_8);
            assertTrue(payloadStr.endsWith(" picomirror@pico\0"), "Pubkey payload must end with comment + NUL");

            // Raw RSA signature verification: sig^e mod N == buildTokenSignBlock(token)
            byte[] token = new byte[20];
            for (int i = 0; i < 20; i++) token[i] = (byte) (i + 0x11);
            byte[] expectedBlock = kp.buildTokenSignBlock(token);
            assertEquals(256, expectedBlock.length, "PKCS#1 block must be 256 bytes");
            assertEquals((byte) 0x00, expectedBlock[0], "block[0]");
            assertEquals((byte) 0x01, expectedBlock[1], "block[1]");
            assertEquals((byte) 0xff, expectedBlock[219], "block[219] last 0xFF pad byte (218 bytes of 0xFF)");
            assertEquals((byte) 0x00, expectedBlock[220], "block[220] 0x00 separator");
            assertEquals((byte) 0x30, expectedBlock[221], "block[221] SHA-1 DigestInfo DER sequence");
            assertEquals((byte) 0x11, expectedBlock[236], "block[236] first token byte");

            byte[] sig = kp.signToken(token);
            assertEquals(256, sig.length, "RSA-2048 signature must be 256 bytes");

            BigInteger recovered = new BigInteger(1, sig).modPow(kp.getPublicKey().getPublicExponent(), n);
            byte[] recBytes = recovered.toByteArray();
            byte[] paddedRec = new byte[256];
            int srcPos = Math.max(0, recBytes.length - 256);
            int copyLen = Math.min(256, recBytes.length);
            System.arraycopy(recBytes, srcPos, paddedRec, 256 - copyLen, copyLen);
            assertArrayEquals(expectedBlock, paddedRec, "sig^e mod N must exactly match ADB DigestInfo block");
        });

        test("AdbKeyPair: loadOrCreate persists PEM & pubkey and reloads identically", () -> {
            File tmpRoot = new File(System.getProperty("java.io.tmpdir"), "adbkey-test-" + System.nanoTime());
            try {
                AdbKeyPair kp1 = AdbKeyPair.loadOrCreate(tmpRoot);
                assertTrue(new File(tmpRoot, "adbkey").isFile(), "adbkey file created");
                assertTrue(new File(tmpRoot, "adbkey.pub").isFile(), "adbkey.pub file created");

                AdbKeyPair kp2 = AdbKeyPair.loadOrCreate(tmpRoot);
                assertEquals(kp1.getAdbPublicKeyBase64(), kp2.getAdbPublicKeyBase64(), "Reloaded pubkey mismatch");

                byte[] token = new byte[20];
                Arrays.fill(token, (byte) 0x5a);
                assertArrayEquals(kp1.signToken(token), kp2.signToken(token), "Reloaded signature mismatch");
            } finally {
                new File(tmpRoot, "adbkey").delete();
                new File(tmpRoot, "adbkey.pub").delete();
                tmpRoot.delete();
            }
        });

        test("AdbKeyPair: existing ~/.android/adbkey matches ~/.android/adbkey.pub byte-for-byte", () -> {
            File priv = new File(System.getProperty("user.home"), ".android/adbkey");
            File pub = new File(System.getProperty("user.home"), ".android/adbkey.pub");
            if (!priv.isFile() || !pub.isFile()) {
                System.out.println("    (skipped: ~/.android/adbkey not present)");
                return;
            }
            AdbKeyPair loaded = AdbKeyPair.loadFromFile(priv);
            String pubText = new String(Files.readAllBytes(pub.toPath()), StandardCharsets.UTF_8).trim();
            String expectedB64 = pubText.split("\\s+")[0];
            assertEquals(expectedB64, loaded.getAdbPublicKeyBase64(),
                    "Computed Android RSAPublicKey Base64 must match ~/.android/adbkey.pub");
        });

        // ------------------------------------------------------------------
        // 2. AdbProtocol framing tests
        // ------------------------------------------------------------------
        test("AdbProtocol: 24B LE header framing, checksum, magic validation, and round-trip", () -> {
            byte[] cnxn = AdbProtocol.buildConnect();
            assertEquals(24 + 7, cnxn.length, "CNXN packet length");
            AdbProtocol.Packet pCnxn = AdbProtocol.readPacket(new OneByteInputStream(cnxn));
            assertEquals(AdbProtocol.A_CNXN, pCnxn.command, "CNXN cmd");
            assertEquals(AdbProtocol.CONNECT_VERSION, pCnxn.arg0, "CNXN version");
            assertEquals(AdbProtocol.MAXDATA, pCnxn.arg1, "CNXN maxdata");
            assertTrue(pCnxn.isMagicValid(), "CNXN magic valid");
            assertEquals("host::\0", new String(pCnxn.payload, StandardCharsets.UTF_8), "CNXN identity");

            byte[] open = AdbProtocol.buildOpen(7, "localabstract:scrcpy_12345678");
            AdbProtocol.Packet pOpen = AdbProtocol.readPacket(new ByteArrayInputStream(open));
            assertEquals(AdbProtocol.A_OPEN, pOpen.command, "OPEN cmd");
            assertEquals(7, pOpen.arg0, "OPEN localId");
            assertEquals("localabstract:scrcpy_12345678\0", new String(pOpen.payload, StandardCharsets.UTF_8), "OPEN dest");

            byte[] wrtePayload = new byte[] { 1, 2, (byte) 0xff, (byte) 0x80 };
            byte[] wrte = AdbProtocol.buildWrite(3, 9, wrtePayload, 0, wrtePayload.length);
            AdbProtocol.Packet pWrte = AdbProtocol.readPacket(new OneByteInputStream(wrte));
            assertEquals(AdbProtocol.A_WRTE, pWrte.command, "WRTE cmd");
            assertEquals(3, pWrte.arg0, "WRTE localId");
            assertEquals(9, pWrte.arg1, "WRTE remoteId");
            assertEquals(1 + 2 + 255 + 128, pWrte.dataCheck, "WRTE unsigned byte-sum checksum");
            assertArrayEquals(wrtePayload, pWrte.payload, "WRTE payload");

            // Corrupted magic must throw IOException
            byte[] bad = AdbProtocol.buildOkay(1, 2);
            bad[20] ^= 0x01;
            boolean threw = false;
            try {
                AdbProtocol.readPacket(new ByteArrayInputStream(bad));
            } catch (IOException expected) {
                threw = true;
            }
            assertTrue(threw, "Corrupted ADB magic must throw IOException");
        });

        // ------------------------------------------------------------------
        // 3. ScrcpyProtocol v5.1 ControlMessages
        // ------------------------------------------------------------------
        test("ScrcpyProtocol: INJECT_KEYCODE, INJECT_TEXT (UTF-8 truncation), INJECT_TOUCH, INJECT_SCROLL", () -> {
            // Keycode (14B)
            byte[] key = ScrcpyProtocol.serializeInjectKeycode(ScrcpyProtocol.KEY_ACTION_DOWN, 66, 2, 0x1001);
            assertEquals(14, key.length, "INJECT_KEYCODE len");
            ByteBuffer kbb = ByteBuffer.wrap(key).order(ByteOrder.BIG_ENDIAN);
            assertEquals((byte) 0, kbb.get(0), "key type");
            assertEquals((byte) 0, kbb.get(1), "key action");
            assertEquals(66, kbb.getInt(2), "keycode");
            assertEquals(2, kbb.getInt(6), "repeat");
            assertEquals(0x1001, kbb.getInt(10), "metaState");

            // Text (4B len + UTF-8 + 300B UTF-8 safe boundary)
            byte[] txt = ScrcpyProtocol.serializeInjectText("Hello PICO!");
            assertEquals(5 + 11, txt.length, "INJECT_TEXT len");
            assertEquals(11, ByteBuffer.wrap(txt).order(ByteOrder.BIG_ENDIAN).getInt(1), "text len field");

            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 299; i++) sb.append('a');
            sb.append('中'); // 3-byte char starting at byte 299 -> must truncate to 299 bytes!
            byte[] trunc = ScrcpyProtocol.serializeInjectText(sb.toString());
            assertEquals(299, ByteBuffer.wrap(trunc).order(ByteOrder.BIG_ENDIAN).getInt(1), "UTF-8 safe truncation");
            assertTrue(ScrcpyProtocol.isDirectInjectableAscii("Hello 123!"), "ASCII direct injectable");
            assertTrue(!ScrcpyProtocol.isDirectInjectableAscii("你好 PICO"), "CJK must use clipboard paste");

            // Touch (32B)
            byte[] touch = ScrcpyProtocol.serializeInjectTouchEvent(
                    ScrcpyProtocol.MOTION_ACTION_DOWN,
                    ScrcpyProtocol.POINTER_ID_GENERIC_FINGER,
                    540, 1200, 1080, 2400, 1.0f, 0, 0);
            assertEquals(32, touch.length, "INJECT_TOUCH_EVENT len");
            ByteBuffer tbb = ByteBuffer.wrap(touch).order(ByteOrder.BIG_ENDIAN);
            assertEquals((byte) 2, tbb.get(0), "touch type");
            assertEquals((byte) 0, tbb.get(1), "touch action");
            assertEquals(-2L, tbb.getLong(2), "touch pointerId");
            assertEquals(540, tbb.getInt(10), "touch x");
            assertEquals(1200, tbb.getInt(14), "touch y");
            assertEquals(1080, tbb.getShort(18) & 0xffff, "touch w");
            assertEquals(2400, tbb.getShort(20) & 0xffff, "touch h");
            assertEquals(0xffff, tbb.getShort(22) & 0xffff, "touch pressure 1.0");

            // Scroll (21B, [-16, 16] i16fp scaling)
            byte[] scroll = ScrcpyProtocol.serializeInjectScrollEvent(540, 1200, 1080, 2400, 16f, -16f, 0);
            assertEquals(21, scroll.length, "INJECT_SCROLL_EVENT len");
            ByteBuffer sbb = ByteBuffer.wrap(scroll).order(ByteOrder.BIG_ENDIAN);
            assertEquals((byte) 3, sbb.get(0), "scroll type");
            assertEquals((short) 32767, sbb.getShort(13), "hScroll +16 -> 32767");
            assertTrue(sbb.getShort(15) <= -32767, "vScroll -16 -> -32767..-32768");
        });

        test("ScrcpyProtocol: SET_CLIPBOARD (Chinese+Emoji), SET_DISPLAY_POWER, ROTATE, START_APP, RESIZE, SCAN_FILE", () -> {
            String clipText = "你好 PICO 空间镜像 🚀";
            byte[] clipUtf8 = clipText.getBytes(StandardCharsets.UTF_8);
            byte[] setClip = ScrcpyProtocol.serializeSetClipboard(0x0102030405060708L, clipText, true);
            assertEquals(14 + clipUtf8.length, setClip.length, "SET_CLIPBOARD len");
            ByteBuffer cbb = ByteBuffer.wrap(setClip).order(ByteOrder.BIG_ENDIAN);
            assertEquals((byte) 9, cbb.get(0), "SET_CLIPBOARD type");
            assertEquals(0x0102030405060708L, cbb.getLong(1), "SET_CLIPBOARD seq");
            assertEquals((byte) 1, cbb.get(9), "SET_CLIPBOARD paste");
            assertEquals(clipUtf8.length, cbb.getInt(10), "SET_CLIPBOARD byte len");
            assertEquals(clipText, new String(setClip, 14, clipUtf8.length, StandardCharsets.UTF_8), "SET_CLIPBOARD utf8");

            assertArrayEquals(new byte[] { 4, 0 }, ScrcpyProtocol.serializeBackOrScreenOn(0), "BACK_OR_SCREEN_ON down");
            assertArrayEquals(new byte[] { 5 }, ScrcpyProtocol.serializeExpandNotificationPanel(), "EXPAND_NOTIF");
            assertArrayEquals(new byte[] { 7 }, ScrcpyProtocol.serializeCollapsePanels(), "COLLAPSE");
            assertArrayEquals(new byte[] { 10, 0 }, ScrcpyProtocol.serializeSetDisplayPower(false), "POWER_OFF");
            assertArrayEquals(new byte[] { 10, 1 }, ScrcpyProtocol.serializeSetDisplayPower(true), "POWER_ON");
            assertArrayEquals(new byte[] { 11 }, ScrcpyProtocol.serializeRotateDevice(), "ROTATE");
            assertArrayEquals(new byte[] { 17 }, ScrcpyProtocol.serializeResetVideo(), "RESET_VIDEO");

            // START_APP: 1-byte length prefix
            byte[] app = ScrcpyProtocol.serializeStartApp("com.tencent.mm");
            assertEquals(2 + 14, app.length, "START_APP len");
            assertEquals((byte) 16, app[0], "START_APP type");
            assertEquals((byte) 14, app[1], "START_APP 1B len");

            // RESIZE_DISPLAY: 5 bytes
            byte[] resize = ScrcpyProtocol.serializeResizeDisplay(1440, 2560);
            assertEquals(5, resize.length, "RESIZE_DISPLAY len");
            assertEquals(1440, ByteBuffer.wrap(resize).order(ByteOrder.BIG_ENDIAN).getShort(1) & 0xffff, "resize w");
            assertEquals(2560, ByteBuffer.wrap(resize).order(ByteOrder.BIG_ENDIAN).getShort(3) & 0xffff, "resize h");

            // SCAN_FILE: 4-byte length prefix
            String remotePath = "/sdcard/Download/测试照片.png";
            byte[] pathBytes = remotePath.getBytes(StandardCharsets.UTF_8);
            byte[] scan = ScrcpyProtocol.serializeScanFile(remotePath);
            assertEquals(5 + pathBytes.length, scan.length, "SCAN_FILE len");
            assertEquals((byte) 22, scan[0], "SCAN_FILE type");
            assertEquals(pathBytes.length, ByteBuffer.wrap(scan).order(ByteOrder.BIG_ENDIAN).getInt(1), "SCAN_FILE 4B len");
        });

        // ------------------------------------------------------------------
        // 4. ScrcpyProtocol v5.1 Video / Audio / DeviceMessage stream parsers
        // ------------------------------------------------------------------
        test("ScrcpyProtocol: Video v5.1 (4B codecId + 12B Session Meta + rotation + Media Packets) 1B-chunked", () -> {
            byte[] codecHdr = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(ScrcpyProtocol.CODEC_ID_H264).array();
            byte[] spsPps = new byte[] { 0, 0, 0, 1, 0x67, 0x64, 0x00, 0x2a, 0, 0, 0, 1, 0x68, (byte) 0xee };
            byte[] idr = new byte[] { 0, 0, 0, 1, 0x65, (byte) 0x88, 0x11 };
            byte[] delta = new byte[] { 0, 0, 0, 1, 0x41, (byte) 0x9a, 0x22 };

            byte[] wire = concat(
                    codecHdr,
                    buildVideoSessionMeta(1080, 2400, false),
                    buildMediaPacket(0L, true, false, spsPps),
                    buildMediaPacket(33333L, false, true, idr),
                    buildMediaPacket(50000L, false, false, delta),
                    buildVideoSessionMeta(2400, 1080, true)
            );

            InputStream in = new OneByteInputStream(wire);
            int codecId = ScrcpyProtocol.readCodecId(in);
            assertEquals(ScrcpyProtocol.CODEC_ID_H264, codecId, "H264 codecId");
            assertEquals("h264", ScrcpyProtocol.codecIdToName(codecId), "codec name");

            ScrcpyProtocol.VideoEvent e1 = ScrcpyProtocol.readVideoEvent(in);
            assertTrue(e1.isSessionMeta, "event 1 session meta");
            assertEquals(1080, e1.width, "w1");
            assertEquals(2400, e1.height, "h1");
            assertEquals(false, e1.clientResized, "resized1");

            ScrcpyProtocol.VideoEvent e2 = ScrcpyProtocol.readVideoEvent(in);
            assertTrue(!e2.isSessionMeta && e2.isConfig && !e2.isKeyFrame, "event 2 config");
            assertEquals(0L, e2.ptsUs, "config pts=0");
            assertArrayEquals(spsPps, e2.data, "spsPps payload");

            ScrcpyProtocol.VideoEvent e3 = ScrcpyProtocol.readVideoEvent(in);
            assertTrue(!e3.isSessionMeta && !e3.isConfig && e3.isKeyFrame, "event 3 keyframe");
            assertEquals(33333L, e3.ptsUs, "keyframe pts");
            assertArrayEquals(idr, e3.data, "idr payload");

            ScrcpyProtocol.VideoEvent e4 = ScrcpyProtocol.readVideoEvent(in);
            assertTrue(!e4.isSessionMeta && !e4.isConfig && !e4.isKeyFrame, "event 4 delta");
            assertEquals(50000L, e4.ptsUs, "delta pts");
            assertArrayEquals(delta, e4.data, "delta payload");

            ScrcpyProtocol.VideoEvent e5 = ScrcpyProtocol.readVideoEvent(in);
            assertTrue(e5.isSessionMeta && e5.clientResized, "event 5 rotated session meta");
            assertEquals(2400, e5.width, "w2");
            assertEquals(1080, e5.height, "h2");

            assertEquals(null, ScrcpyProtocol.readVideoEvent(in), "clean EOF returns null");
        });

        test("ScrcpyProtocol: Audio v5.1 & DeviceMessage (CLIPBOARD, ACK_CLIPBOARD, UHID_OUTPUT) 1B-chunked", () -> {
            byte[] opusCodec = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(ScrcpyProtocol.CODEC_ID_OPUS).array();
            byte[] opusHead = "OpusHead12345678901".getBytes(StandardCharsets.US_ASCII);
            byte[] audioFrame = new byte[] { (byte) 0xfc, (byte) 0xff, 0x01, 0x02 };
            InputStream aIn = new OneByteInputStream(concat(
                    opusCodec,
                    buildMediaPacket(0L, true, false, opusHead),
                    buildMediaPacket(20000L, false, false, audioFrame)
            ));
            assertEquals("opus", ScrcpyProtocol.codecIdToName(ScrcpyProtocol.readCodecId(aIn)), "opus codec");
            ScrcpyProtocol.AudioPacket ap1 = ScrcpyProtocol.readAudioPacket(aIn);
            assertTrue(ap1.isConfig, "opus config");
            assertArrayEquals(opusHead, ap1.data, "opusHead bytes");
            ScrcpyProtocol.AudioPacket ap2 = ScrcpyProtocol.readAudioPacket(aIn);
            assertTrue(!ap2.isConfig && ap2.ptsUs == 20000L, "opus frame pts");
            assertArrayEquals(audioFrame, ap2.data, "opus frame bytes");
            assertEquals(null, ScrcpyProtocol.readAudioPacket(aIn), "audio EOF");

            // DeviceMessages
            String clip = "来自 Motorola 的剪贴板 📱";
            byte[] clipBytes = clip.getBytes(StandardCharsets.UTF_8);
            ByteArrayOutputStream dmOut = new ByteArrayOutputStream();
            dmOut.write(ScrcpyProtocol.DEVICE_MSG_TYPE_CLIPBOARD);
            dmOut.write(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(clipBytes.length).array());
            dmOut.write(clipBytes);
            dmOut.write(ScrcpyProtocol.DEVICE_MSG_TYPE_ACK_CLIPBOARD);
            dmOut.write(ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(0x1122334455667788L).array());
            dmOut.write(ScrcpyProtocol.DEVICE_MSG_TYPE_UHID_OUTPUT);
            dmOut.write(new byte[] { 0, 7, 0, 3, 0x0a, 0x0b, 0x0c });

            InputStream dIn = new OneByteInputStream(dmOut.toByteArray());
            ScrcpyProtocol.DeviceMessage m1 = ScrcpyProtocol.readDeviceMessage(dIn);
            assertEquals(ScrcpyProtocol.DEVICE_MSG_TYPE_CLIPBOARD, m1.type, "m1 type");
            assertEquals(clip, m1.clipboardText, "m1 text");

            ScrcpyProtocol.DeviceMessage m2 = ScrcpyProtocol.readDeviceMessage(dIn);
            assertEquals(ScrcpyProtocol.DEVICE_MSG_TYPE_ACK_CLIPBOARD, m2.type, "m2 type");
            assertEquals(0x1122334455667788L, m2.ackSequence, "m2 seq");

            ScrcpyProtocol.DeviceMessage m3 = ScrcpyProtocol.readDeviceMessage(dIn);
            assertEquals(ScrcpyProtocol.DEVICE_MSG_TYPE_UHID_OUTPUT, m3.type, "m3 type");
            assertEquals(7, m3.uhidId, "m3 id");
            assertArrayEquals(new byte[] { 0x0a, 0x0b, 0x0c }, m3.uhidData, "m3 data");
            assertEquals(null, ScrcpyProtocol.readDeviceMessage(dIn), "device msg EOF");
        });

        // ------------------------------------------------------------------
        // 5. DeviceStateParser & ScrcpyConfig tests
        // ------------------------------------------------------------------
        test("DeviceStateParser: lock/bouncer/pocket/battery/patternBounds parsing", () -> {
            // Bouncer open on awake locked Motorola Android 16
            String bouncerOut = "  deviceLocked=1\n"
                    + "  mIsShowing=true\n"
                    + "  interactiveState=INTERACTIVE_STATE_AWAKE\n"
                    + "  ty=NOTIFICATION_SHADE fl=NOT_TOUCH_MODAL SECURE HARDWARE_ACCELERATED\n"
                    + "POCKET_VISIBLE=false\n";
            DeviceStateParser.LockState ls1 = DeviceStateParser.parseLockState(bouncerOut);
            assertEquals(Boolean.TRUE, ls1.locked, "ls1 locked");
            assertEquals(true, ls1.bouncerOpen, "ls1 bouncerOpen");
            assertEquals(false, ls1.pocketMode, "ls1 pocketMode");

            // Pocket mode active blocks bouncerOpen
            String pocketOut = "  deviceLocked=1\n"
                    + "  showing=true\n"
                    + "  interactiveState=INTERACTIVE_STATE_AWAKE\n"
                    + "  fl=SECURE\n"
                    + "POCKET_VISIBLE=true\n";
            DeviceStateParser.LockState ls2 = DeviceStateParser.parseLockState(pocketOut);
            assertEquals(Boolean.TRUE, ls2.locked, "ls2 locked");
            assertEquals(true, ls2.pocketMode, "ls2 pocketMode");
            assertEquals(false, ls2.bouncerOpen, "ls2 bouncerOpen must be false in pocket mode");

            // Unlocked
            DeviceStateParser.LockState ls3 = DeviceStateParser.parseLockState(
                    "  deviceLocked=0\n  showing=false\n  mIsShowing=false\n");
            assertEquals(Boolean.FALSE, ls3.locked, "ls3 unlocked");
            assertEquals(false, ls3.bouncerOpen, "ls3 bouncerOpen=false");

            // Empty
            DeviceStateParser.LockState ls4 = DeviceStateParser.parseLockState("");
            assertEquals(null, ls4.locked, "ls4 unknown locked");

            // Battery
            DeviceStateParser.BatteryState bs = DeviceStateParser.parseBattery(
                    "  AC powered: false\n  USB powered: true\n  status: 2\n  level: 78\n");
            assertEquals(78, bs.level, "battery level");
            assertEquals(true, bs.charging, "battery charging");

            // Pattern bounds (verified 1080x2376 Android 16 geometry: [108,888][972,1752] -> 55.6%, 80.0%)
            String boundsOut = "Physical size: 1080x2376\n"
                    + "resource-id=\"com.android.systemui:id/lockPatternView\" bounds=\"[108,888][972,1752]\"\n";
            DeviceStateParser.PatternBounds pb = DeviceStateParser.parsePatternBounds(boundsOut);
            assertTrue(pb != null, "pattern bounds parsed");
            assertEquals(55.6f, pb.yPct, "pattern yPct");
            assertEquals(80.0f, pb.sizePct, "pattern sizePct");

            // ScrcpyConfig defaults
            ScrcpyConfig cfg = ScrcpyConfig.builder("192.168.1.100").build();
            assertEquals("192.168.1.100", cfg.host, "cfg host");
            assertEquals(5555, cfg.port, "cfg port");
            assertEquals(true, cfg.stayAwake, "cfg stayAwake default");
            assertEquals(false, cfg.turnScreenOff, "cfg turnScreenOff default");
        });

        // ------------------------------------------------------------------
        // 6. AdbKeyPair CRT fallback + AdbConnection EOF / VPN-bypass / retry tests
        // ------------------------------------------------------------------
        test("AdbKeyPair: pure-BigInteger CRT signing matches Cipher RSA/ECB/NoPadding", () -> {
            AdbKeyPair kp = AdbKeyPair.generate("crt-test@pico");
            byte[] token = new byte[20];
            for (int i = 0; i < 20; i++) token[i] = (byte) (0xa0 + i);
            byte[] sigPrimary = kp.signToken(token);
            byte[] sigCrt = kp.signTokenBigInteger(token);
            assertArrayEquals(sigPrimary, sigCrt, "CRT signature equals Cipher signature");
        });

        test("AdbConnection: primary factory early EOF falls back to secondary SocketFactory", () -> {
            AdbKeyPair kp = AdbKeyPair.generate("fallback@pico");
            try (ServerSocket eofServer = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"));
                 ServerSocket okServer = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))) {
                final int eofPort = eofServer.getLocalPort();
                final int okPort = okServer.getLocalPort();

                Thread tEof = new Thread(() -> {
                    try (Socket s = eofServer.accept()) {
                        AdbProtocol.readPacket(s.getInputStream());
                        // Simulate TUN proxy closing immediately with 0 bytes returned
                    } catch (IOException ignored) {}
                });
                tEof.setDaemon(true);
                tEof.start();

                Thread tOk = new Thread(() -> {
                    try (Socket s = okServer.accept()) {
                        AdbProtocol.Packet p = AdbProtocol.readPacket(s.getInputStream());
                        if (p.command == AdbProtocol.A_CNXN) {
                            byte[] banner = "device::ro.product.model=XT2771-1;\0".getBytes(StandardCharsets.UTF_8);
                            AdbProtocol.writePacket(s.getOutputStream(),
                                    AdbProtocol.buildPacket(AdbProtocol.A_CNXN, AdbProtocol.CONNECT_VERSION, AdbProtocol.MAXDATA, banner));
                            Thread.sleep(500);
                        }
                    } catch (Exception ignored) {}
                });
                tOk.setDaemon(true);
                tOk.start();

                SocketFactory redirectToEof = redirectSocketFactory(eofPort);
                SocketFactory redirectToOk = redirectSocketFactory(okPort);

                try (AdbConnection conn = new AdbConnection(
                        "127.0.0.1", eofPort, kp, null, redirectToEof, redirectToOk, true)) {
                    conn.connect(3000, 3000);
                    assertTrue(conn.isConnected(), "connected via fallback socket factory");
                    assertTrue(conn.getDeviceBanner().contains("XT2771-1"), "received device banner");
                }
            }
        });

        test("AdbConnection: transient first-CNXN EOF retries once and connects", () -> {
            AdbKeyPair kp = AdbKeyPair.generate("retry@pico");
            AtomicInteger accepts = new AtomicInteger(0);
            try (ServerSocket ss = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))) {
                Thread srv = new Thread(() -> {
                    for (int i = 0; i < 2; i++) {
                        try (Socket s = ss.accept()) {
                            int n = accepts.incrementAndGet();
                            AdbProtocol.readPacket(s.getInputStream());
                            if (n == 1) {
                                // Drop first attempt immediately (simulates adbd tearing down stale transport)
                                continue;
                            }
                            byte[] banner = "device::retry-ok\0".getBytes(StandardCharsets.UTF_8);
                            AdbProtocol.writePacket(s.getOutputStream(),
                                    AdbProtocol.buildPacket(AdbProtocol.A_CNXN, AdbProtocol.CONNECT_VERSION, AdbProtocol.MAXDATA, banner));
                            Thread.sleep(500);
                        } catch (Exception ignored) {}
                    }
                });
                srv.setDaemon(true);
                srv.start();

                try (AdbConnection conn = new AdbConnection("127.0.0.1", ss.getLocalPort(), kp)) {
                    conn.connect(3000, 3000);
                    assertTrue(conn.isConnected(), "connected after transient retry");
                    assertEquals(2, accepts.get(), "accepted twice");
                }
            }
        });

        test("AdbConnection: classifies VPN-intercepted EOF and auth-cancelled EOF clearly", () -> {
            AdbKeyPair kp = AdbKeyPair.generate("diag@pico");

            // Case 1: Persistent early EOF with vpnActiveHint=true
            try (ServerSocket ss = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))) {
                Thread srv = new Thread(() -> {
                    for (int i = 0; i < 2; i++) {
                        try (Socket s = ss.accept()) {
                            AdbProtocol.readPacket(s.getInputStream());
                        } catch (IOException ignored) {}
                    }
                });
                srv.setDaemon(true);
                srv.start();

                boolean caught = false;
                try (AdbConnection conn = new AdbConnection(
                        "127.0.0.1", ss.getLocalPort(), kp, null, SocketFactory.getDefault(), null, true)) {
                    conn.connect(2000, 2000);
                } catch (AdbConnection.AdbHandshakeException ex) {
                    caught = true;
                    assertEquals(AdbConnection.HandshakeStage.AWAITING_CNXN_OR_AUTH, ex.stage, "vpn eof stage");
                    assertTrue(ex.getMessage().contains("VPN"), "friendly VPN hint present");
                    assertTrue(!ex.getMessage().contains("read 0/24"), "no raw read 0/24 leaked");
                }
                assertTrue(caught, "expected AdbHandshakeException for VPN EOF");
            }

            // Case 2: User cancels authorization dialog (EOF after AUTH_RSAPUBLICKEY)
            try (ServerSocket ss = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))) {
                Thread srv = new Thread(() -> {
                    try (Socket s = ss.accept()) {
                        InputStream in = s.getInputStream();
                        OutputStream out = s.getOutputStream();
                        AdbProtocol.readPacket(in); // CNXN
                        byte[] token = new byte[20];
                        AdbProtocol.writePacket(out, AdbProtocol.buildAuth(AdbProtocol.AUTH_TOKEN, token));
                        AdbProtocol.readPacket(in); // AUTH_SIGNATURE
                        AdbProtocol.writePacket(out, AdbProtocol.buildAuth(AdbProtocol.AUTH_TOKEN, token));
                        AdbProtocol.readPacket(in); // AUTH_RSAPUBLICKEY
                        // Close immediately to simulate user tapping Cancel on phone dialog
                    } catch (IOException ignored) {}
                });
                srv.setDaemon(true);
                srv.start();

                boolean caught = false;
                try (AdbConnection conn = new AdbConnection("127.0.0.1", ss.getLocalPort(), kp)) {
                    conn.connect(2000, 2000);
                } catch (AdbConnection.AdbHandshakeException ex) {
                    caught = true;
                    assertEquals(AdbConnection.HandshakeStage.AWAITING_USER_APPROVAL, ex.stage, "auth cancel stage");
                    assertTrue(ex.getMessage().contains("授权"), "friendly auth cancel hint present");
                }
                assertTrue(caught, "expected AdbHandshakeException for auth cancel");
            }
        });

        System.out.println("");
        System.out.println("UnitTests Summary: " + passed + " passed, " + failed + " failed.");
        if (failed > 0) {
            System.exit(1);
        }
    }

    private static SocketFactory redirectSocketFactory(final int targetPort) {
        return new SocketFactory() {
            @Override
            public Socket createSocket() {
                return new Socket() {
                    @Override
                    public void connect(SocketAddress endpoint, int timeout) throws IOException {
                        super.connect(new java.net.InetSocketAddress("127.0.0.1", targetPort), timeout);
                    }
                };
            }

            @Override public Socket createSocket(String host, int port) throws IOException { return new Socket("127.0.0.1", targetPort); }
            @Override public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException { return new Socket("127.0.0.1", targetPort, localHost, localPort); }
            @Override public Socket createSocket(InetAddress host, int port) throws IOException { return new Socket("127.0.0.1", targetPort); }
            @Override public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) throws IOException { return new Socket("127.0.0.1", targetPort, localAddress, localPort); }
        };
    }
}
