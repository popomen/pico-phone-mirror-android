import com.picomirror.adb.AdbConnection;
import com.picomirror.adb.AdbKeyPair;
import com.picomirror.adb.AdbPairingClient;
import com.picomirror.adb.AdbProtocol;
import com.picomirror.adb.AdbSpake2;
import com.picomirror.adb.AdbSyncClient;
import com.picomirror.adb.AdbTransport;
import com.picomirror.scrcpy.DeviceStateParser;
import com.picomirror.scrcpy.LocalAgentBridgeServer;
import com.picomirror.scrcpy.NotificationParser;
import com.picomirror.scrcpy.RemoteAppInfo;
import com.picomirror.scrcpy.ScrcpyClient;
import com.picomirror.scrcpy.ScrcpyConfig;
import com.picomirror.scrcpy.ScrcpyProtocol;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.SocketFactory;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509ExtendedTrustManager;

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

        // ------------------------------------------------------------------
        // 7. v2.0.0 ADB TLS (A_STLS), X.509v3 cert, SPAKE2, Pairing, Transport & Sync
        // ------------------------------------------------------------------
        test("AdbProtocol.buildStls + AdbKeyPair X.509v3 cert verify/caching + AdbConnection TLSv1.3 A_STLS loopback", () -> {
            byte[] stlsBytes = AdbProtocol.buildStls();
            assertEquals(24, stlsBytes.length, "A_STLS packet length");
            AdbProtocol.Packet stlsPkt = AdbProtocol.readPacket(new OneByteInputStream(stlsBytes));
            assertEquals(AdbProtocol.A_STLS, stlsPkt.command, "A_STLS command");
            assertEquals(AdbProtocol.STLS_VERSION, stlsPkt.arg0, "A_STLS version");
            assertEquals(0, stlsPkt.arg1, "A_STLS arg1");
            assertEquals(0, stlsPkt.dataLength, "A_STLS payload len");
            assertTrue(stlsPkt.isMagicValid(), "A_STLS magic valid");

            AdbKeyPair clientKp = AdbKeyPair.generate("stls-client@pico");
            AdbKeyPair serverKp = AdbKeyPair.generate("stls-server@pico");

            X509Certificate cert = clientKp.createSelfSignedCertificate();
            assertTrue(cert != null, "self-signed cert created");
            assertEquals(3, cert.getVersion(), "X.509 version 3");
            assertTrue(cert.getSubjectX500Principal().getName().contains("CN=PicoPhoneMirror"), "cert subject CN");
            assertEquals(cert.getSubjectX500Principal(), cert.getIssuerX500Principal(), "self-signed issuer == subject");
            cert.checkValidity();
            cert.verify(clientKp.getPublicKey());
            assertTrue(clientKp.createSelfSignedCertificate() == cert, "X.509 certificate must be cached");

            SSLContext serverSslCtx = createServerSslContext(serverKp);
            AtomicBoolean clientCertVerified = new AtomicBoolean(false);
            AtomicReference<Throwable> serverErr = new AtomicReference<>();

            try (ServerSocket ss = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))) {
                Thread srv = new Thread(() -> {
                    try (Socket raw = ss.accept()) {
                        AdbProtocol.Packet cnxn = AdbProtocol.readPacket(raw.getInputStream());
                        assertEquals(AdbProtocol.A_CNXN, cnxn.command, "server received CNXN");
                        AdbProtocol.writePacket(raw.getOutputStream(), AdbProtocol.buildStls());

                        AdbProtocol.Packet clientStls = AdbProtocol.readPacket(raw.getInputStream());
                        assertEquals(AdbProtocol.A_STLS, clientStls.command, "server received client STLS");

                        SSLSocket tls = (SSLSocket) serverSslCtx.getSocketFactory()
                                .createSocket(raw, raw.getInetAddress().getHostAddress(), raw.getPort(), true);
                        tls.setUseClientMode(false);
                        tls.setNeedClientAuth(true);
                        tls.setEnabledProtocols(new String[] { "TLSv1.3" });
                        tls.startHandshake();

                        Certificate[] peerCerts = tls.getSession().getPeerCertificates();
                        if (peerCerts != null && peerCerts.length > 0
                                && Arrays.equals(peerCerts[0].getPublicKey().getEncoded(),
                                        clientKp.getPublicKey().getEncoded())) {
                            clientCertVerified.set(true);
                        }

                        InputStream tIn = tls.getInputStream();
                        OutputStream tOut = tls.getOutputStream();
                        byte[] banner = "device::ro.product.model=TLS-Mock;\0".getBytes(StandardCharsets.UTF_8);
                        AdbProtocol.writePacket(tOut, AdbProtocol.buildPacket(
                                AdbProtocol.A_CNXN, AdbProtocol.CONNECT_VERSION, AdbProtocol.MAXDATA, banner));

                        // Verify multiplexed shell command works over the upgraded TLSv1.3 stream
                        AdbProtocol.Packet openPkt = AdbProtocol.readPacket(tIn);
                        assertEquals(AdbProtocol.A_OPEN, openPkt.command, "TLS open cmd");
                        int clientLocalId = openPkt.arg0;
                        AdbProtocol.writePacket(tOut, AdbProtocol.buildOkay(99, clientLocalId));
                        byte[] reply = "tls-shell-ok\n".getBytes(StandardCharsets.UTF_8);
                        AdbProtocol.writePacket(tOut, AdbProtocol.buildWrite(99, clientLocalId, reply, 0, reply.length));
                        AdbProtocol.readPacket(tIn); // client A_OKAY
                        AdbProtocol.writePacket(tOut, AdbProtocol.buildClose(99, clientLocalId));
                        Thread.sleep(100);
                    } catch (Throwable t) {
                        serverErr.set(t);
                    }
                });
                srv.setDaemon(true);
                srv.start();

                try (AdbConnection conn = new AdbConnection("127.0.0.1", ss.getLocalPort(), clientKp)) {
                    conn.connect(4000, 4000);
                    assertTrue(conn.isConnected(), "connected over A_STLS TLSv1.3");
                    assertTrue(conn.getDeviceBanner().contains("TLS-Mock"), "received TLS CNXN banner");
                    String out = conn.execShell("echo tls-shell-ok", 3000);
                    assertEquals("tls-shell-ok\n", out, "execShell over TLSv1.3");
                }
                srv.join(3000);
                assertTrue(serverErr.get() == null, "TLS server error: " + serverErr.get());
                assertTrue(clientCertVerified.get(), "TLS server verified client X.509 pubkey");
            }
        });

        test("AdbSpake2: Ed25519 round-trip, wrong password mismatch, HKDF-SHA256 & AES-128-GCM tamper rejection", () -> {
            byte[] cName = "adb pair client\0".getBytes(StandardCharsets.UTF_8);
            byte[] sName = "adb pair server\0".getBytes(StandardCharsets.UTF_8);

            // 3 independent round-trips with varied passwords
            String[] passwords = { "123456", "987654-extra-key-material", "000000" };
            byte[] lastSecret = null;
            for (String pwStr : passwords) {
                byte[] pw = pwStr.getBytes(StandardCharsets.UTF_8);
                AdbSpake2 client = new AdbSpake2(AdbSpake2.ROLE_CLIENT, cName, sName, pw);
                AdbSpake2 server = new AdbSpake2(AdbSpake2.ROLE_SERVER, sName, cName, pw);

                byte[] cMsg = client.generateMessage();
                byte[] sMsg = server.generateMessage();
                assertEquals(32, cMsg.length, "SPAKE2 client msg len");
                assertEquals(32, sMsg.length, "SPAKE2 server msg len");

                byte[] cSecret = client.processMessage(sMsg);
                byte[] sSecret = server.processMessage(cMsg);
                assertEquals(64, cSecret.length, "SPAKE2 client secret len");
                assertEquals(64, sSecret.length, "SPAKE2 server secret len");
                assertArrayEquals(cSecret, sSecret, "SPAKE2 client/server 64B secrets must match");
                lastSecret = cSecret;
            }

            // Wrong password must produce mismatched secrets
            AdbSpake2 cBad = new AdbSpake2(AdbSpake2.ROLE_CLIENT, cName, sName, "111111".getBytes(StandardCharsets.UTF_8));
            AdbSpake2 sBad = new AdbSpake2(AdbSpake2.ROLE_SERVER, sName, cName, "222222".getBytes(StandardCharsets.UTF_8));
            byte[] cmBad = cBad.generateMessage();
            byte[] smBad = sBad.generateMessage();
            assertTrue(!Arrays.equals(cBad.processMessage(smBad), sBad.processMessage(cmBad)),
                    "Wrong SPAKE2 password must produce mismatched shared secrets");

            // Invalid peer point (y >= p) must fail cleanly
            AdbSpake2 invalidTest = new AdbSpake2(AdbSpake2.ROLE_CLIENT, cName, sName, "123456".getBytes(StandardCharsets.UTF_8));
            invalidTest.generateMessage();
            byte[] invalidPoint = new byte[32];
            Arrays.fill(invalidPoint, (byte) 0xff);
            boolean threwInvalid = false;
            try {
                invalidTest.processMessage(invalidPoint);
            } catch (GeneralSecurityException expected) {
                threwInvalid = true;
            }
            assertTrue(threwInvalid, "Invalid Ed25519 point must throw GeneralSecurityException");

            // HKDF-SHA256 verification against independent RFC 5869 calculation
            byte[] aesKey = AdbSpake2.deriveAes128Key(lastSecret);
            assertEquals(16, aesKey.length, "HKDF AES-128 key length");
            Mac extractMac = Mac.getInstance("HmacSHA256");
            extractMac.init(new SecretKeySpec(new byte[32], "HmacSHA256"));
            byte[] prk = extractMac.doFinal(lastSecret);
            Mac expandMac = Mac.getInstance("HmacSHA256");
            expandMac.init(new SecretKeySpec(prk, "HmacSHA256"));
            byte[] info = "adb pairing_auth aes-128-gcm key".getBytes(StandardCharsets.UTF_8);
            byte[] expandIn = concat(info, new byte[] { 0x01 });
            byte[] expectedKey = Arrays.copyOf(expandMac.doFinal(expandIn), 16);
            assertArrayEquals(expectedKey, aesKey, "deriveAes128Key must match RFC 5869 HKDF-SHA256");

            // AES-128-GCM round-trip + tamper/sequence rejection
            byte[] plain = "PicoPhone Mirror PeerInfo 测试 payload".getBytes(StandardCharsets.UTF_8);
            byte[] cipher0 = AdbSpake2.aesGcmEncrypt(aesKey, 0L, plain);
            assertEquals(plain.length + 16, cipher0.length, "AES-GCM ciphertext + 16B tag");
            assertArrayEquals(plain, AdbSpake2.aesGcmDecrypt(aesKey, 0L, cipher0), "AES-GCM seq 0 round-trip");

            byte[] cipher7 = AdbSpake2.aesGcmEncrypt(aesKey, 7L, plain);
            assertTrue(!Arrays.equals(cipher0, cipher7), "Different sequence numbers must produce distinct nonces");
            assertArrayEquals(plain, AdbSpake2.aesGcmDecrypt(aesKey, 7L, cipher7), "AES-GCM seq 7 round-trip");

            // Tampered ciphertext must throw GeneralSecurityException
            byte[] tampered = cipher0.clone();
            tampered[tampered.length - 1] ^= 0x01;
            boolean threwTamper = false;
            try {
                AdbSpake2.aesGcmDecrypt(aesKey, 0L, tampered);
            } catch (GeneralSecurityException expected) {
                threwTamper = true;
            }
            assertTrue(threwTamper, "Tampered AES-GCM ciphertext must be rejected");

            // Wrong sequence number must throw GeneralSecurityException
            boolean threwWrongSeq = false;
            try {
                AdbSpake2.aesGcmDecrypt(aesKey, 1L, cipher0);
            } catch (GeneralSecurityException expected) {
                threwWrongSeq = true;
            }
            assertTrue(threwWrongSeq, "Wrong AES-GCM sequence nonce must be rejected");
        });

        test("AdbPairingClient.pair: TLSv1.3 loopback with mock KeyingMaterialExporter (success + bad code)", () -> {
            AdbKeyPair clientKp = AdbKeyPair.generate("pair-client@pico");
            AdbKeyPair serverKp = AdbKeyPair.generate("pair-server@pico");
            SSLContext serverSslCtx = createServerSslContext(serverKp);

            byte[] mockEkm = new byte[64];
            for (int i = 0; i < 64; i++) mockEkm[i] = (byte) (0x30 + i);
            String pairingCode = "482913";

            // Case 1: Successful pairing
            AtomicReference<String> serverReceivedPubKey = new AtomicReference<>("");
            AtomicReference<Throwable> serverErr = new AtomicReference<>();
            try (ServerSocket ss = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))) {
                Thread srv = new Thread(() -> {
                    try (Socket raw = ss.accept()) {
                        SSLSocket tls = (SSLSocket) serverSslCtx.getSocketFactory()
                                .createSocket(raw, "127.0.0.1", raw.getPort(), true);
                        tls.setUseClientMode(false);
                        tls.setEnabledProtocols(new String[] { "TLSv1.3" });
                        tls.startHandshake();

                        byte[] pw = concat(pairingCode.getBytes(StandardCharsets.UTF_8), mockEkm);
                        AdbSpake2 spake = new AdbSpake2(
                                AdbSpake2.ROLE_SERVER,
                                "adb pair server\0".getBytes(StandardCharsets.UTF_8),
                                "adb pair client\0".getBytes(StandardCharsets.UTF_8),
                                pw
                        );
                        byte[] srvMsg = spake.generateMessage();

                        InputStream in = tls.getInputStream();
                        OutputStream out = tls.getOutputStream();

                        byte[] cliMsg = readPairingPacket(in, AdbPairingClient.PACKET_TYPE_SPAKE2_MSG);
                        writePairingPacket(out, AdbPairingClient.PACKET_TYPE_SPAKE2_MSG, srvMsg);

                        byte[] aesKey = AdbSpake2.deriveAes128Key(spake.processMessage(cliMsg));

                        byte[] cliEncPeer = readPairingPacket(in, AdbPairingClient.PACKET_TYPE_PEER_INFO);
                        byte[] cliPeerInfo = AdbSpake2.aesGcmDecrypt(aesKey, 0L, cliEncPeer);
                        assertEquals(AdbPairingClient.PEER_INFO_SIZE, cliPeerInfo.length, "client PeerInfo 8192B");
                        assertEquals((byte) AdbPairingClient.PEER_INFO_TYPE_ADB_RSA_PUB_KEY, cliPeerInfo[0], "client PeerInfo type");
                        int nul = 1;
                        while (nul < cliPeerInfo.length && cliPeerInfo[nul] != 0) nul++;
                        serverReceivedPubKey.set(new String(cliPeerInfo, 1, nul - 1, StandardCharsets.UTF_8));

                        byte[] srvPeerInfo = new byte[AdbPairingClient.PEER_INFO_SIZE];
                        srvPeerInfo[0] = (byte) AdbPairingClient.PEER_INFO_TYPE_ADB_DEVICE_GUID;
                        byte[] guidBytes = "adb-mock-guid-001\0".getBytes(StandardCharsets.UTF_8);
                        System.arraycopy(guidBytes, 0, srvPeerInfo, 1, guidBytes.length);
                        writePairingPacket(out, AdbPairingClient.PACKET_TYPE_PEER_INFO,
                                AdbSpake2.aesGcmEncrypt(aesKey, 0L, srvPeerInfo));
                    } catch (Throwable t) {
                        serverErr.set(t);
                    }
                });
                srv.setDaemon(true);
                srv.start();

                AtomicBoolean exporterCalled = new AtomicBoolean(false);
                AdbPairingClient.KeyingMaterialExporter exporter = (sock, label, ctx, len) -> {
                    assertEquals(AdbPairingClient.EXPORTED_KEY_LABEL, label, "EKM label");
                    assertEquals(64, len, "EKM length");
                    exporterCalled.set(true);
                    return mockEkm.clone();
                };

                AdbPairingClient.PairingResult res = AdbPairingClient.pair(
                        "127.0.0.1", ss.getLocalPort(), pairingCode, clientKp, null, exporter, 5000);
                srv.join(3000);
                assertTrue(serverErr.get() == null, "pairing server error: " + serverErr.get());
                assertTrue(exporterCalled.get(), "KeyingMaterialExporter invoked");
                assertEquals("adb-mock-guid-001", res.peerGuid, "returned peerGuid");
                assertTrue(serverReceivedPubKey.get().contains(clientKp.getAdbPublicKeyBase64()),
                        "server decrypted client ADB RSA public key");
            }

            // Case 2: Wrong pairing code fails GCM decryption with GeneralSecurityException
            try (ServerSocket ss = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))) {
                Thread srv = new Thread(() -> {
                    try (Socket raw = ss.accept()) {
                        SSLSocket tls = (SSLSocket) serverSslCtx.getSocketFactory()
                                .createSocket(raw, "127.0.0.1", raw.getPort(), true);
                        tls.setUseClientMode(false);
                        tls.setEnabledProtocols(new String[] { "TLSv1.3" });
                        tls.startHandshake();

                        byte[] pw = concat(pairingCode.getBytes(StandardCharsets.UTF_8), mockEkm);
                        AdbSpake2 spake = new AdbSpake2(
                                AdbSpake2.ROLE_SERVER,
                                "adb pair server\0".getBytes(StandardCharsets.UTF_8),
                                "adb pair client\0".getBytes(StandardCharsets.UTF_8),
                                pw
                        );
                        byte[] srvMsg = spake.generateMessage();
                        InputStream in = tls.getInputStream();
                        OutputStream out = tls.getOutputStream();

                        byte[] cliMsg = readPairingPacket(in, AdbPairingClient.PACKET_TYPE_SPAKE2_MSG);
                        writePairingPacket(out, AdbPairingClient.PACKET_TYPE_SPAKE2_MSG, srvMsg);
                        byte[] aesKey = AdbSpake2.deriveAes128Key(spake.processMessage(cliMsg));
                        readPairingPacket(in, AdbPairingClient.PACKET_TYPE_PEER_INFO);

                        byte[] srvPeerInfo = new byte[AdbPairingClient.PEER_INFO_SIZE];
                        srvPeerInfo[0] = (byte) AdbPairingClient.PEER_INFO_TYPE_ADB_DEVICE_GUID;
                        writePairingPacket(out, AdbPairingClient.PACKET_TYPE_PEER_INFO,
                                AdbSpake2.aesGcmEncrypt(aesKey, 0L, srvPeerInfo));
                    } catch (Throwable ignored) {}
                });
                srv.setDaemon(true);
                srv.start();

                boolean caughtBadCode = false;
                try {
                    AdbPairingClient.pair(
                            "127.0.0.1", ss.getLocalPort(), "000000", clientKp, null,
                            (sock, label, ctx, len) -> mockEkm.clone(), 5000);
                } catch (GeneralSecurityException expected) {
                    caughtBadCode = true;
                }
                assertTrue(caughtBadCode, "Wrong pairing code must fail with GeneralSecurityException");
            }
        });

        test("AdbConnection(AdbTransport) + enableTcpip(5555) + AdbSyncClient.list/recv", () -> {
            AdbKeyPair kp = AdbKeyPair.generate("transport@pico");
            byte[] fileData = concat(
                    "Hello from remote phone photo ".getBytes(StandardCharsets.UTF_8),
                    new byte[4096]
            );
            for (int i = 30; i < fileData.length; i++) fileData[i] = (byte) (i & 0xff);

            AtomicReference<Throwable> serverErr = new AtomicReference<>();
            try (ServerSocket ss = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))) {
                Thread srv = new Thread(() -> {
                    try (Socket s = ss.accept()) {
                        InputStream in = s.getInputStream();
                        OutputStream out = s.getOutputStream();

                        AdbProtocol.Packet cnxn = AdbProtocol.readPacket(in);
                        assertEquals(AdbProtocol.A_CNXN, cnxn.command, "transport CNXN");
                        byte[] banner = "device::ro.product.model=USB-Mock;\0".getBytes(StandardCharsets.UTF_8);
                        AdbProtocol.writePacket(out, AdbProtocol.buildPacket(
                                AdbProtocol.A_CNXN, AdbProtocol.CONNECT_VERSION, AdbProtocol.MAXDATA, banner));

                        int nextRemoteId = 100;
                        while (true) {
                            AdbProtocol.Packet pkt;
                            try {
                                pkt = AdbProtocol.readPacket(in);
                            } catch (IOException eof) {
                                break;
                            }
                            if (pkt.command == AdbProtocol.A_OPEN) {
                                int cliLocalId = pkt.arg0;
                                int remId = nextRemoteId++;
                                String dest = new String(pkt.payload, StandardCharsets.UTF_8).replace("\0", "");
                                AdbProtocol.writePacket(out, AdbProtocol.buildOkay(remId, cliLocalId));

                                if ("tcpip:5555".equals(dest)) {
                                    byte[] msg = "restarting in TCP mode port: 5555\n".getBytes(StandardCharsets.UTF_8);
                                    AdbProtocol.writePacket(out, AdbProtocol.buildWrite(remId, cliLocalId, msg, 0, msg.length));
                                    AdbProtocol.readPacket(in); // A_OKAY
                                    AdbProtocol.writePacket(out, AdbProtocol.buildClose(remId, cliLocalId));
                                } else if ("sync:".equals(dest)) {
                                    handleMockSyncStream(in, out, remId, cliLocalId, fileData);
                                }
                            }
                        }
                    } catch (Throwable t) {
                        serverErr.set(t);
                    }
                });
                srv.setDaemon(true);
                srv.start();

                Socket rawClient = new Socket("127.0.0.1", ss.getLocalPort());
                AdbTransport mockTransport = new AdbTransport() {
                    @Override public InputStream getInputStream() throws IOException { return rawClient.getInputStream(); }
                    @Override public OutputStream getOutputStream() throws IOException { return rawClient.getOutputStream(); }
                    @Override public void setSoTimeout(int timeoutMs) throws IOException { rawClient.setSoTimeout(timeoutMs); }
                    @Override public boolean supportsTlsUpgrade() { return false; }
                    @Override public String getDisplayTarget() { return "USB:MockPhone"; }
                    @Override public void close() throws IOException { rawClient.close(); }
                };

                try (AdbConnection conn = new AdbConnection(mockTransport, kp, null)) {
                    conn.connect(3000, 3000);
                    assertTrue(conn.isConnected(), "connected via custom AdbTransport");
                    assertEquals("USB:MockPhone", conn.getHost(), "transport display target");
                    assertTrue(conn.getDeviceBanner().contains("USB-Mock"), "transport device banner");

                    // enableTcpip(5555)
                    String tcpipResp = conn.enableTcpip(5555, 3000);
                    assertEquals("restarting in TCP mode port: 5555", tcpipResp, "enableTcpip reply");

                    // AdbSyncClient.list
                    List<AdbSyncClient.RemoteFile> files = AdbSyncClient.list(conn, "/sdcard/DCIM/Camera/");
                    assertEquals(3, files.size(), "LIST must skip . and .. and return 3 entries");
                    assertEquals("SubFolder", files.get(0).name, "directory sorted first");
                    assertTrue(files.get(0).isDirectory, "SubFolder isDirectory");
                    assertEquals("/sdcard/DCIM/Camera/SubFolder", files.get(0).fullPath, "normalized dir fullPath");
                    assertEquals("new.jpg", files.get(1).name, "newer file sorted before older");
                    assertEquals(2048L, files.get(1).size, "new.jpg size");
                    assertEquals(false, files.get(1).isDirectory, "new.jpg is not dir");
                    assertEquals("old.jpg", files.get(2).name, "older file last");

                    // AdbSyncClient.recv (multi-chunk + progress callback)
                    ByteArrayOutputStream recvOut = new ByteArrayOutputStream();
                    AtomicLong lastProgress = new AtomicLong(0L);
                    long received = AdbSyncClient.recv(conn, "/sdcard/DCIM/Camera/new.jpg", recvOut,
                            (got, total) -> lastProgress.set(got));
                    assertEquals((long) fileData.length, received, "recv byte count");
                    assertEquals((long) fileData.length, lastProgress.get(), "recv progress callback");
                    assertArrayEquals(fileData, recvOut.toByteArray(), "recv payload integrity");

                    // AdbSyncClient.recv FAIL handling
                    boolean threwFail = false;
                    try {
                        AdbSyncClient.recv(conn, "/sdcard/missing.bin", new ByteArrayOutputStream(), null);
                    } catch (IOException expected) {
                        threwFail = expected.getMessage() != null && expected.getMessage().contains("No such file");
                    }
                    assertTrue(threwFail, "recv FAIL must throw IOException with reason");
                }
                srv.join(3000);
                assertTrue(serverErr.get() == null, "mock transport server error: " + serverErr.get());
            }
        });

        // ------------------------------------------------------------------
        // 8. v2.0.0 ScrcpyConfig, ScrcpyClient.buildServerCommand & ScrcpyProtocol
        // ------------------------------------------------------------------
        test("ScrcpyConfig new fields & ScrcpyClient.buildServerCommand (main / virtual display / camera)", () -> {
            AdbKeyPair kp = AdbKeyPair.generate("cmd-test@pico");

            // Defaults
            ScrcpyConfig defCfg = ScrcpyConfig.builder("192.168.1.100").build();
            assertEquals("display", defCfg.videoSource, "default videoSource");
            assertEquals("back", defCfg.cameraFacing, "default cameraFacing");
            assertEquals("", defCfg.cameraSize, "default cameraSize");
            assertEquals("output", defCfg.audioSource, "default audioSource");
            assertEquals("", defCfg.newDisplay, "default newDisplay");
            assertEquals(true, defCfg.vdDestroyContent, "default vdDestroyContent");
            assertEquals("", defCfg.launchApp, "default launchApp");

            // Main display mode with H.265 + playback audio
            ScrcpyConfig mainCfg = ScrcpyConfig.builder("192.168.1.100")
                    .videoCodec("h265")
                    .audioSource("playback")
                    .stayAwake(true)
                    .build();
            ScrcpyClient mainClient = new ScrcpyClient(kp, null, 0, mainCfg, null);
            String mainCmd = mainClient.buildServerCommand("1234abcd");
            assertTrue(mainCmd.contains("com.genymobile.scrcpy.Server 5.1 scid=1234abcd"), "main server version+scid");
            assertTrue(mainCmd.contains("video_codec=h265"), "main h265");
            assertTrue(mainCmd.contains("audio_source=playback"), "main playback audio");
            assertTrue(mainCmd.contains("stay_awake=true"), "main stay_awake");
            assertTrue(!mainCmd.contains("video_source=camera"), "main must not set camera source");
            assertTrue(!mainCmd.contains("new_display="), "main must not set new_display");

            // Virtual display mode
            ScrcpyConfig vdCfg = ScrcpyConfig.builder("192.168.1.100")
                    .newDisplay("1280x720/240")
                    .vdDestroyContent(false)
                    .launchApp("com.tencent.mm")
                    .audioSource("output")
                    .build();
            assertEquals("1280x720/240", vdCfg.newDisplay, "vd newDisplay");
            assertEquals(false, vdCfg.vdDestroyContent, "vd vdDestroyContent");
            assertEquals("com.tencent.mm", vdCfg.launchApp, "vd launchApp");
            String vdCmd = new ScrcpyClient(kp, null, 0, vdCfg, null).buildServerCommand("deadbeef");
            assertTrue(vdCmd.contains("new_display=1280x720/240"), "vd new_display arg");
            assertTrue(vdCmd.contains("vd_destroy_content=false"), "vd destroy_content arg");
            assertTrue(!vdCmd.contains("max_size="), "explicit new_display must not be downscaled by max_size");
            assertTrue(!vdCmd.contains("audio_source="), "default output audio_source omitted");
            assertTrue(!vdCmd.contains("video_source=camera"), "vd not camera");

            // Camera mode (must skip stay_awake and new_display)
            ScrcpyConfig camCfg = ScrcpyConfig.builder("192.168.1.100")
                    .videoSource("camera")
                    .cameraFacing("front")
                    .cameraSize("1280x720")
                    .audioSource("mic")
                    .stayAwake(true)
                    .newDisplay("1280x720/240")
                    .build();
            assertEquals("camera", camCfg.videoSource, "cam videoSource");
            assertEquals("front", camCfg.cameraFacing, "cam facing");
            assertEquals("1280x720", camCfg.cameraSize, "cam size");
            assertEquals("mic", camCfg.audioSource, "cam mic audio");
            String camCmd = new ScrcpyClient(kp, null, 0, camCfg, null).buildServerCommand("cafebabe");
            assertTrue(camCmd.contains("video_source=camera"), "cam video_source");
            assertTrue(camCmd.contains("camera_facing=front"), "cam camera_facing");
            assertTrue(camCmd.contains("camera_size=1280x720"), "cam camera_size");
            assertTrue(camCmd.contains("audio_source=mic"), "cam audio_source=mic");
            assertTrue(!camCmd.contains("stay_awake="), "cam skips stay_awake");
            assertTrue(!camCmd.contains("new_display="), "cam skips new_display");
            assertTrue(!camCmd.contains("vd_destroy_content="), "cam skips vd_destroy_content");
        });

        test("ScrcpyProtocol: UHID (CREATE/INPUT/DESTROY) and Camera (TORCH/ZOOM_IN/ZOOM_OUT) serializers", () -> {
            byte[] reportDesc = new byte[] { 0x05, 0x01, 0x09, 0x06, (byte) 0xA1, 0x01, (byte) 0xC0 };
            byte[] create = ScrcpyProtocol.serializeUhidCreate(1, 0x1234, 0x5678, "PicoKB", reportDesc);
            assertEquals(10 + 6 + reportDesc.length, create.length, "UHID_CREATE len");
            ByteBuffer cb = ByteBuffer.wrap(create).order(ByteOrder.BIG_ENDIAN);
            assertEquals((byte) ScrcpyProtocol.TYPE_UHID_CREATE, cb.get(0), "UHID_CREATE type");
            assertEquals(1, cb.getShort(1) & 0xffff, "UHID_CREATE id");
            assertEquals(0x1234, cb.getShort(3) & 0xffff, "UHID_CREATE vendorId");
            assertEquals(0x5678, cb.getShort(5) & 0xffff, "UHID_CREATE productId");
            assertEquals(6, cb.get(7) & 0xff, "UHID_CREATE nameLen");
            assertEquals("PicoKB", new String(create, 8, 6, StandardCharsets.UTF_8), "UHID_CREATE name");
            assertEquals(reportDesc.length, cb.getShort(14) & 0xffff, "UHID_CREATE descLen");
            assertArrayEquals(reportDesc, Arrays.copyOfRange(create, 16, create.length), "UHID_CREATE reportDesc");

            // UHID name truncation to <= 127 bytes without breaking UTF-8
            StringBuilder longName = new StringBuilder();
            for (int i = 0; i < 60; i++) longName.append("键"); // 180 bytes
            byte[] createTrunc = ScrcpyProtocol.serializeUhidCreate(2, 0, 0, longName.toString(), new byte[0]);
            int truncLen = createTrunc[7] & 0xff;
            assertTrue(truncLen <= 127 && truncLen % 3 == 0, "UHID name UTF-8 safe truncation <= 127B");

            byte[] report = new byte[] { 0x02, 0x00, 0x04, 0x00, 0x00, 0x00, 0x00, 0x00 };
            byte[] input = ScrcpyProtocol.serializeUhidInput(1, report);
            assertEquals(5 + 8, input.length, "UHID_INPUT len");
            ByteBuffer ib = ByteBuffer.wrap(input).order(ByteOrder.BIG_ENDIAN);
            assertEquals((byte) ScrcpyProtocol.TYPE_UHID_INPUT, ib.get(0), "UHID_INPUT type");
            assertEquals(1, ib.getShort(1) & 0xffff, "UHID_INPUT id");
            assertEquals(8, ib.getShort(3) & 0xffff, "UHID_INPUT dataLen");
            assertArrayEquals(report, Arrays.copyOfRange(input, 5, 13), "UHID_INPUT report");

            assertArrayEquals(new byte[] { (byte) 14, 0x00, 0x01 },
                    ScrcpyProtocol.serializeUhidDestroy(1), "UHID_DESTROY");
            assertArrayEquals(new byte[] { (byte) 18, 0x01 },
                    ScrcpyProtocol.serializeCameraSetTorch(true), "CAMERA_SET_TORCH on");
            assertArrayEquals(new byte[] { (byte) 18, 0x00 },
                    ScrcpyProtocol.serializeCameraSetTorch(false), "CAMERA_SET_TORCH off");
            assertArrayEquals(new byte[] { (byte) 19 },
                    ScrcpyProtocol.serializeCameraZoomIn(), "CAMERA_ZOOM_IN");
            assertArrayEquals(new byte[] { (byte) 20 },
                    ScrcpyProtocol.serializeCameraZoomOut(), "CAMERA_ZOOM_OUT");
        });

        // ------------------------------------------------------------------
        // 9. v2.0.0 NotificationParser & RemoteAppInfo
        // ------------------------------------------------------------------
        test("NotificationParser: dumpsys parsing & Chinese/English OTP extraction with false-positive rejection", () -> {
            String dumpsys = "Notification Manager State:\n"
                    + "  Notification List:\n"
                    + "    NotificationRecord(0x111111: pkg=com.android.mms user=UserHandle{0} id=101 key=0|com.android.mms|101|null|10001: Notification(channel=sms flags=0x00000010))\n"
                    + "      postTime=1700000002000\n"
                    + "      extras={\n"
                    + "        android.title=String (短信服务)\n"
                    + "        android.text=String (【示例平台】您的登录验证码是 684219，5分钟内有效。)\n"
                    + "      }\n"
                    + "    NotificationRecord(0x222222: pkg=com.tencent.mm user=UserHandle{0} id=202 key=0|com.tencent.mm|202|null|10002: Notification(channel=msg flags=0x00000010))\n"
                    + "      postTime=1700000005000\n"
                    + "      extras={\n"
                    + "        android.title=String (好友)\n"
                    + "        android.text=SpannableString (晚上一起吃饭吗？\n7点老地方见)\n"
                    + "      }\n"
                    + "    NotificationRecord(0x333333: pkg=com.android.systemui user=UserHandle{0} id=1 key=0|com.android.systemui|1|null|1000: Notification(flags=0x00000002))\n"
                    + "      postTime=1700000009000\n"
                    + "      extras={\n"
                    + "        android.title=String (正在充电)\n"
                    + "        android.text=String (电量 88%)\n"
                    + "      }\n"
                    + "    NotificationRecord(0x444444: pkg=com.example.music user=UserHandle{0} id=3 key=0|com.example.music|3|null|10055: Notification(flags=0x00000042))\n"
                    + "      postTime=1700000008000\n"
                    + "      extras={\n"
                    + "        android.title=String (正在播放)\n"
                    + "        android.text=String (轻音乐)\n"
                    + "      }\n"
                    + "  Historical Notifications:\n"
                    + "    NotificationRecord(0x999999: pkg=com.android.mms user=UserHandle{0} id=999 key=0|com.android.mms|999|null|10001: Notification(flags=0x0))\n"
                    + "      postTime=1700000099000\n"
                    + "      extras={\n"
                    + "        android.title=String (历史短信)\n"
                    + "        android.text=String (旧验证码 111222)\n"
                    + "      }\n";

            List<NotificationParser.PhoneNotification> list = NotificationParser.parseDumpsysNotification(dumpsys);
            assertEquals(2, list.size(), "must keep 2 active non-noise records and stop before Historical section");
            // Sorted descending by postTime
            assertEquals("com.tencent.mm", list.get(0).packageName, "newest notification first");
            assertTrue(list.get(0).text.contains("7点老地方见"), "multiline SpannableString parsed");
            assertEquals("", list.get(0).otpCode, "chat message has no OTP");

            assertEquals("com.android.mms", list.get(1).packageName, "second notification is SMS");
            assertEquals("684219", list.get(1).otpCode, "SMS OTP extracted");

            // OTP extraction edge cases
            assertEquals("504921", NotificationParser.extractOtpCode(
                    "银行提醒", "您尾号8812的银行卡于2026年03月15日申请动态码：504921，客服热线400-800-1234"),
                    "Chinese OTP ignoring card tail, year, and hotline");
            assertEquals("654321", NotificationParser.extractOtpCode(
                    "Google", "Your verification code is G-654321. Do not share."),
                    "English OTP with letter-hyphen prefix");
            assertEquals("7391", NotificationParser.extractOtpCode(
                    "Security Passcode", "Use 7391 to sign in within 5 minutes"),
                    "Keyword in title + 4-digit code in body");

            // False-positive rejection
            assertEquals("", NotificationParser.extractOtpCode("系统通知", "2026年度验证码服务升级公告"),
                    "must reject year 2026");
            assertEquals("", NotificationParser.extractOtpCode("客服", "验证码发送失败，请致电 400-888-9999 或 010-66668888"),
                    "must reject hyphenated phone/hotline numbers");
            assertEquals("", NotificationParser.extractOtpCode("支付", "确认码订单金额 ￥1999 元"),
                    "must reject currency amounts");
            assertEquals("", NotificationParser.extractOtpCode("快递", "包裹已放入丰巢柜，取件柜编号 849201"),
                    "must reject digits when no OTP keyword is present");
        });

        test("RemoteAppInfo.parsePackageList: known app mapping, fallback formatting, dedup & sort", () -> {
            String pmOut = "package:com.example.my_notes.android\n"
                    + "package:com.tencent.mm\n"
                    + "package:/data/app/~~abc/tv.danmaku.bili/base.apk=tv.danmaku.bili\n"
                    + "package:com.tencent.mm\n"
                    + "package:com.android.chrome\n"
                    + "package:invalidpkg\n"
                    + "random noise line\n";

            List<RemoteAppInfo> apps = RemoteAppInfo.parsePackageList(pmOut);
            assertEquals(4, apps.size(), "4 unique valid packages parsed");

            // Known apps come before unknown apps
            boolean sawUnknown = false;
            boolean foundWechat = false;
            boolean foundBili = false;
            boolean foundChrome = false;
            boolean foundNotes = false;
            for (RemoteAppInfo app : apps) {
                if ("com.tencent.mm".equals(app.packageName)) {
                    assertEquals("微信", app.label, "WeChat label");
                    assertTrue(!sawUnknown, "known app sorted before unknown");
                    foundWechat = true;
                } else if ("tv.danmaku.bili".equals(app.packageName)) {
                    assertEquals("哔哩哔哩", app.label, "Bilibili label (-f format)");
                    assertTrue(!sawUnknown, "known app sorted before unknown");
                    foundBili = true;
                } else if ("com.android.chrome".equals(app.packageName)) {
                    assertEquals("Chrome", app.label, "Chrome label");
                    assertTrue(!sawUnknown, "known app sorted before unknown");
                    foundChrome = true;
                } else if ("com.example.my_notes.android".equals(app.packageName)) {
                    assertEquals("My Notes", app.label, "fallback segment formatting");
                    sawUnknown = true;
                    foundNotes = true;
                }
            }
            assertTrue(foundWechat && foundBili && foundChrome && foundNotes, "all expected apps present");
        });

        // ------------------------------------------------------------------
        // 10. v2.0.0 LocalAgentBridgeServer live 127.0.0.1 HTTP/1.1 + MCP test
        // ------------------------------------------------------------------
        test("LocalAgentBridgeServer: 127.0.0.1 /health, Bearer auth, REST (/tap /text /notifications) & MCP JSON-RPC 2.0", () -> {
            final String testToken = "test-bridge-token-0123456789";
            final byte[] mockPng = new byte[] { (byte) 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0x01, 0x02 };
            final List<String> recordedCalls = Collections.synchronizedList(new ArrayList<>());

            LocalAgentBridgeServer.Delegate delegate = new LocalAgentBridgeServer.Delegate() {
                @Override public boolean isConnected() { return true; }
                @Override public String getDeviceName() { return "MockPhone"; }
                @Override public int getVideoWidth() { return 1080; }
                @Override public int getVideoHeight() { return 2400; }
                @Override public byte[] capturePng() { return mockPng; }
                @Override public String dumpUiXml() { return "<hierarchy><node text=\"OK\"/></hierarchy>"; }
                @Override public void tap(int x, int y) { recordedCalls.add("tap:" + x + "," + y); }
                @Override public void swipe(int x1, int y1, int x2, int y2, int durationMs) {
                    recordedCalls.add("swipe:" + x1 + "," + y1 + "," + x2 + "," + y2 + "," + durationMs);
                }
                @Override public void sendText(String text) { recordedCalls.add("text:" + text); }
                @Override public void sendAction(String action) { recordedCalls.add("action:" + action); }
                @Override public void sendKey(int keycode) { recordedCalls.add("key:" + keycode); }
                @Override public void startApp(String pkg) { recordedCalls.add("app:" + pkg); }
                @Override public List<NotificationParser.PhoneNotification> getRecentNotifications() {
                    return Collections.singletonList(new NotificationParser.PhoneNotification(
                            "k1", "com.android.mms", "验证码", "您的验证码为 482910", "482910", 1700000000000L));
                }
            };

            LocalAgentBridgeServer server = new LocalAgentBridgeServer(0, testToken, delegate);
            server.start();
            try {
                assertTrue(server.isRunning(), "bridge server running");
                int port = server.getPort();
                assertTrue(port > 0, "ephemeral loopback port bound");
                String base = "http://127.0.0.1:" + port;

                // 1. /health works unauthenticated
                HttpResult health = httpRequest("GET", base + "/health", null, null);
                assertEquals(200, health.status, "/health status");
                assertTrue(health.body.contains("\"ok\":true"), "/health ok");
                assertTrue(health.body.contains("\"connected\":true"), "/health connected");
                assertTrue(health.body.contains("\"version\":\"2.0.0\""), "/health version");

                // 2. Bearer auth check (401 without token or wrong token, 200 with valid Bearer / query token)
                HttpResult noAuth = httpRequest("GET", base + "/notifications", null, null);
                assertEquals(401, noAuth.status, "/notifications without token must return 401");
                HttpResult badAuth = httpRequest("GET", base + "/notifications", "wrong-token", null);
                assertEquals(401, badAuth.status, "/notifications wrong token must return 401");

                HttpResult notifOk = httpRequest("GET", base + "/notifications", testToken, null);
                assertEquals(200, notifOk.status, "/notifications with Bearer token");
                assertTrue(notifOk.body.contains("\"otpCode\":\"482910\""), "/notifications OTP payload");

                HttpResult queryAuth = httpRequest("GET", base + "/notifications?token=" + testToken, null, null);
                assertEquals(200, queryAuth.status, "/notifications with ?token= auth");

                // 3. REST /tap and /text
                HttpResult tapRes = httpRequest("POST", base + "/tap", testToken, "{\"x\":540,\"y\":1200}");
                assertEquals(200, tapRes.status, "POST /tap status");
                assertTrue(recordedCalls.contains("tap:540,1200"), "REST /tap delegated");

                HttpResult textRes = httpRequest("POST", base + "/text", testToken, "{\"text\":\"你好 PICO\"}");
                assertEquals(200, textRes.status, "POST /text status");
                assertTrue(recordedCalls.contains("text:你好 PICO"), "REST /text delegated");

                // 4. MCP JSON-RPC 2.0: initialize, tools/list, tools/call
                HttpResult mcpInit = httpRequest("POST", base + "/mcp", testToken,
                        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}");
                assertEquals(200, mcpInit.status, "MCP initialize HTTP 200");
                assertTrue(mcpInit.body.contains("\"protocolVersion\":\"2024-11-05\""), "MCP protocolVersion");
                assertTrue(mcpInit.body.contains("\"name\":\"picophone-mirror\""), "MCP serverInfo");

                HttpResult mcpList = httpRequest("POST", base + "/mcp", testToken,
                        "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}");
                assertEquals(200, mcpList.status, "MCP tools/list HTTP 200");
                for (String tool : new String[] {
                        "phone_info", "phone_screenshot", "phone_ui_tree",
                        "phone_tap", "phone_swipe", "phone_text",
                        "phone_action", "phone_start_app", "phone_notifications"
                }) {
                    assertTrue(mcpList.body.contains("\"" + tool + "\""), "MCP tools/list contains " + tool);
                }

                HttpResult mcpTap = httpRequest("POST", base + "/mcp", testToken,
                        "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\","
                                + "\"params\":{\"name\":\"phone_tap\",\"arguments\":{\"x\":320,\"y\":640}}}");
                assertEquals(200, mcpTap.status, "MCP tools/call phone_tap HTTP 200");
                assertTrue(recordedCalls.contains("tap:320,640"), "MCP phone_tap delegated");

                HttpResult mcpShot = httpRequest("POST", base + "/mcp", testToken,
                        "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\","
                                + "\"params\":{\"name\":\"phone_screenshot\",\"arguments\":{}}}");
                assertEquals(200, mcpShot.status, "MCP tools/call phone_screenshot HTTP 200");
                assertTrue(mcpShot.body.contains("\"mimeType\":\"image/png\""), "MCP screenshot mimeType");
                assertTrue(mcpShot.body.contains(Base64.getEncoder().encodeToString(mockPng)),
                        "MCP screenshot base64 payload");

                HttpResult mcpNotifs = httpRequest("POST", base + "/mcp", testToken,
                        "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"tools/call\","
                                + "\"params\":{\"name\":\"phone_notifications\",\"arguments\":{}}}");
                assertEquals(200, mcpNotifs.status, "MCP tools/call phone_notifications HTTP 200");
                assertTrue(mcpNotifs.body.contains("482910"), "MCP phone_notifications contains OTP");
            } finally {
                server.stop();
                assertTrue(!server.isRunning(), "bridge server stopped cleanly");
            }
        });

        System.out.println("");
        System.out.println("UnitTests Summary: " + passed + " passed, " + failed + " failed.");
        if (failed > 0) {
            System.exit(1);
        }
    }

    private static SSLContext createServerSslContext(AdbKeyPair serverKp) throws GeneralSecurityException {
        final X509Certificate cert = serverKp.createSelfSignedCertificate();
        final X509Certificate[] chain = new X509Certificate[] { cert };
        final String alias = "adb-server";

        X509ExtendedKeyManager km = new X509ExtendedKeyManager() {
            @Override public String[] getClientAliases(String kt, Principal[] iss) { return null; }
            @Override public String chooseClientAlias(String[] kt, Principal[] iss, Socket s) { return null; }
            @Override public String[] getServerAliases(String kt, Principal[] iss) { return new String[] { alias }; }
            @Override public String chooseServerAlias(String kt, Principal[] iss, Socket s) { return alias; }
            @Override public String chooseEngineServerAlias(String kt, Principal[] iss, SSLEngine e) { return alias; }
            @Override public X509Certificate[] getCertificateChain(String a) { return alias.equals(a) ? chain.clone() : null; }
            @Override public PrivateKey getPrivateKey(String a) { return alias.equals(a) ? serverKp.getPrivateKey() : null; }
        };

        X509ExtendedTrustManager tm = new X509ExtendedTrustManager() {
            @Override public void checkClientTrusted(X509Certificate[] c, String a) {}
            @Override public void checkServerTrusted(X509Certificate[] c, String a) {}
            @Override public void checkClientTrusted(X509Certificate[] c, String a, Socket s) {}
            @Override public void checkServerTrusted(X509Certificate[] c, String a, Socket s) {}
            @Override public void checkClientTrusted(X509Certificate[] c, String a, SSLEngine e) {}
            @Override public void checkServerTrusted(X509Certificate[] c, String a, SSLEngine e) {}
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        };

        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(new KeyManager[] { km }, new TrustManager[] { tm }, new SecureRandom());
        return ctx;
    }

    private static void writePairingPacket(OutputStream out, int type, byte[] payload) throws IOException {
        ByteBuffer hdr = ByteBuffer.allocate(6).order(ByteOrder.BIG_ENDIAN);
        hdr.put((byte) AdbPairingClient.PACKET_VERSION);
        hdr.put((byte) type);
        hdr.putInt(payload.length);
        out.write(hdr.array());
        out.write(payload);
        out.flush();
    }

    private static byte[] readPairingPacket(InputStream in, int expectedType) throws IOException {
        byte[] hdr = new byte[6];
        AdbProtocol.readFully(in, hdr, 0, 6);
        ByteBuffer bb = ByteBuffer.wrap(hdr).order(ByteOrder.BIG_ENDIAN);
        int ver = bb.get() & 0xff;
        int type = bb.get() & 0xff;
        int len = bb.getInt();
        assertEquals(AdbPairingClient.PACKET_VERSION, ver, "pairing pkt version");
        assertEquals(expectedType, type, "pairing pkt type");
        byte[] payload = new byte[len];
        AdbProtocol.readFully(in, payload, 0, len);
        return payload;
    }

    private static void handleMockSyncStream(
            InputStream in,
            OutputStream out,
            int remId,
            int cliLocalId,
            byte[] fileData
    ) throws IOException {
        while (true) {
            AdbProtocol.Packet pkt = AdbProtocol.readPacket(in);
            if (pkt.command == AdbProtocol.A_OKAY) {
                continue;
            }
            if (pkt.command == AdbProtocol.A_CLSE) {
                return;
            }
            if (pkt.command != AdbProtocol.A_WRTE) {
                continue;
            }
            AdbProtocol.writePacket(out, AdbProtocol.buildOkay(remId, cliLocalId));
            byte[] req = pkt.payload;
            if (req.length < 8) {
                continue;
            }
            String cmd = new String(req, 0, 4, StandardCharsets.US_ASCII);
            int argLen = ByteBuffer.wrap(req, 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
            String path = (argLen > 0 && req.length >= 8 + argLen)
                    ? new String(req, 8, argLen, StandardCharsets.UTF_8) : "";

            if ("QUIT".equals(cmd)) {
                AdbProtocol.writePacket(out, AdbProtocol.buildClose(remId, cliLocalId));
                return;
            } else if ("LIST".equals(cmd)) {
                ByteArrayOutputStream resp = new ByteArrayOutputStream();
                writeDent(resp, 0040755, 0, 100, ".");
                writeDent(resp, 0040755, 0, 100, "..");
                writeDent(resp, 0100644, 100, 1000, "old.jpg");
                writeDent(resp, 0100644, 2048, 2000, "new.jpg");
                writeDent(resp, 0040755, 0, 500, "SubFolder");
                resp.write("DONE".getBytes(StandardCharsets.US_ASCII));
                resp.write(new byte[16]); // 20B dent_v1 DONE
                byte[] bytes = resp.toByteArray();
                AdbProtocol.writePacket(out, AdbProtocol.buildWrite(remId, cliLocalId, bytes, 0, bytes.length));
            } else if ("RECV".equals(cmd)) {
                ByteArrayOutputStream resp = new ByteArrayOutputStream();
                if (path.contains("missing")) {
                    byte[] msg = "No such file".getBytes(StandardCharsets.UTF_8);
                    resp.write("FAIL".getBytes(StandardCharsets.US_ASCII));
                    resp.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(msg.length).array());
                    resp.write(msg);
                } else {
                    int split = 1024;
                    writeSyncData(resp, fileData, 0, split);
                    writeSyncData(resp, fileData, split, fileData.length - split);
                    resp.write("DONE".getBytes(StandardCharsets.US_ASCII));
                    resp.write(new byte[4]);
                }
                byte[] bytes = resp.toByteArray();
                AdbProtocol.writePacket(out, AdbProtocol.buildWrite(remId, cliLocalId, bytes, 0, bytes.length));
            }
        }
    }

    private static void writeDent(ByteArrayOutputStream out, int mode, int size, int mtime, String name) throws IOException {
        byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
        ByteBuffer bb = ByteBuffer.allocate(20 + nameBytes.length).order(ByteOrder.LITTLE_ENDIAN);
        bb.put("DENT".getBytes(StandardCharsets.US_ASCII));
        bb.putInt(mode);
        bb.putInt(size);
        bb.putInt(mtime);
        bb.putInt(nameBytes.length);
        bb.put(nameBytes);
        out.write(bb.array());
    }

    private static void writeSyncData(ByteArrayOutputStream out, byte[] data, int off, int len) throws IOException {
        ByteBuffer hdr = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
        hdr.put("DATA".getBytes(StandardCharsets.US_ASCII));
        hdr.putInt(len);
        out.write(hdr.array());
        out.write(data, off, len);
    }

    private static final class HttpResult {
        final int status;
        final String body;
        HttpResult(int status, String body) {
            this.status = status;
            this.body = body;
        }
    }

    private static HttpResult httpRequest(String method, String urlStr, String bearerToken, String jsonBody)
            throws IOException {
        HttpURLConnection conn = (HttpURLConnection) URI.create(urlStr).toURL().openConnection();
        conn.setConnectTimeout(3000);
        conn.setReadTimeout(3000);
        conn.setRequestMethod(method);
        if (bearerToken != null) {
            conn.setRequestProperty("Authorization", "Bearer " + bearerToken);
        }
        if (jsonBody != null) {
            byte[] bytes = jsonBody.getBytes(StandardCharsets.UTF_8);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(bytes);
            }
        }
        int code = conn.getResponseCode();
        InputStream stream = (code >= 400) ? conn.getErrorStream() : conn.getInputStream();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        if (stream != null) {
            try (InputStream is = stream) {
                byte[] buf = new byte[4096];
                int r;
                while ((r = is.read(buf)) != -1) {
                    baos.write(buf, 0, r);
                }
            }
        }
        conn.disconnect();
        return new HttpResult(code, new String(baos.toByteArray(), StandardCharsets.UTF_8));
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
