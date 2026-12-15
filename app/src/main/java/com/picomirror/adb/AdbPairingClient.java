package com.picomirror.adb;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import javax.net.SocketFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

/**
 * Pure-Java Android 11+ ADB Wireless Debugging pairing client (_adb-tls-pairing._tcp).
 *
 * Implements the AOSP pairing_connection protocol:
 * TCP -> TLSv1.3 (client cert from AdbKeyPair) -> ExportKeyingMaterial("adb-label\0", 64B)
 * -> SPAKE2-Ed25519 (password = pairingCode || exportedKeyMaterial)
 * -> AES-128-GCM encrypted 8192-byte PeerInfo exchange.
 */
public final class AdbPairingClient {

    public static final int PACKET_VERSION = 1;
    public static final int PACKET_TYPE_SPAKE2_MSG = 0;
    public static final int PACKET_TYPE_PEER_INFO = 1;

    public static final int PEER_INFO_SIZE = 8192;
    public static final int PEER_INFO_TYPE_ADB_RSA_PUB_KEY = 0;
    public static final int PEER_INFO_TYPE_ADB_DEVICE_GUID = 1;

    public static final String EXPORTED_KEY_LABEL = "adb-label\0";
    public static final int EXPORTED_KEY_LENGTH = 64;

    private static final int HEADER_SIZE = 6; // version(1) + type(1) + payloadSize BE(4)
    private static final int MAX_PAYLOAD_SIZE = PEER_INFO_SIZE * 2;

    // AOSP pairing_auth.cpp passes sizeof("adb pair client") / sizeof("adb pair server") including trailing NUL
    private static final byte[] SPAKE2_CLIENT_NAME = "adb pair client\0".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SPAKE2_SERVER_NAME = "adb pair server\0".getBytes(StandardCharsets.UTF_8);

    public interface KeyingMaterialExporter {
        byte[] exportKeyingMaterial(SSLSocket socket, String label, byte[] context, int length) throws IOException;
    }

    public static final class PairingResult {
        public final String peerGuid;
        public final String peerPublicKey;

        public PairingResult(String peerGuid, String peerPublicKey) {
            this.peerGuid = peerGuid != null ? peerGuid : "";
            this.peerPublicKey = peerPublicKey != null ? peerPublicKey : "";
        }
    }

    private AdbPairingClient() {}

    /**
     * Pair with an Android 11+ device listening on _adb-tls-pairing._tcp.
     */
    public static PairingResult pair(
            String host,
            int port,
            String pairingCode,
            AdbKeyPair keyPair,
            SocketFactory socketFactory,
            KeyingMaterialExporter exporter,
            int timeoutMs
    ) throws IOException, GeneralSecurityException {
        if (host == null || host.trim().isEmpty()) {
            throw new IllegalArgumentException("host must not be empty");
        }
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Invalid pairing port: " + port);
        }
        if (pairingCode == null || pairingCode.trim().isEmpty()) {
            throw new IllegalArgumentException("pairingCode must not be empty");
        }
        if (keyPair == null) {
            throw new IllegalArgumentException("keyPair must not be null");
        }
        if (exporter == null) {
            throw new IllegalArgumentException("exporter must not be null");
        }

        String trimmedHost = host.trim();
        String trimmedCode = pairingCode.trim();
        SocketFactory sf = socketFactory != null ? socketFactory : SocketFactory.getDefault();
        int effTimeout = timeoutMs > 0 ? timeoutMs : 15_000;

        Socket rawSocket = null;
        SSLSocket sslSocket = null;
        try {
            // 1. TCP connect
            rawSocket = sf.createSocket();
            rawSocket.connect(new InetSocketAddress(trimmedHost, port), effTimeout);
            rawSocket.setTcpNoDelay(true);
            rawSocket.setSoTimeout(effTimeout);

            // 2. TLS 1.3 handshake using self-signed X.509 certificate backed by keyPair
            SSLContext sslContext = keyPair.createClientSslContext();
            sslSocket = (SSLSocket) sslContext.getSocketFactory()
                    .createSocket(rawSocket, trimmedHost, port, true);
            sslSocket.setUseClientMode(true);
            sslSocket.setEnabledProtocols(new String[] { "TLSv1.3" });
            sslSocket.setSoTimeout(effTimeout);
            sslSocket.startHandshake();

            // 3. Export 64B TLS keying material (label = "adb-label\0")
            byte[] exportedKeyMaterial = exporter.exportKeyingMaterial(
                    sslSocket, EXPORTED_KEY_LABEL, null, EXPORTED_KEY_LENGTH);
            if (exportedKeyMaterial == null || exportedKeyMaterial.length != EXPORTED_KEY_LENGTH) {
                throw new IOException("TLS keying material export failed (expected 64 bytes)");
            }

            // 4. Initialize SPAKE2 with password = pairingCode || exportedKeyMaterial
            byte[] codeBytes = trimmedCode.getBytes(StandardCharsets.UTF_8);
            byte[] password = new byte[codeBytes.length + exportedKeyMaterial.length];
            System.arraycopy(codeBytes, 0, password, 0, codeBytes.length);
            System.arraycopy(exportedKeyMaterial, 0, password, codeBytes.length, exportedKeyMaterial.length);

            AdbSpake2 spake2 = new AdbSpake2(
                    AdbSpake2.ROLE_CLIENT,
                    SPAKE2_CLIENT_NAME,
                    SPAKE2_SERVER_NAME,
                    password
            );
            byte[] ourSpakeMsg = spake2.generateMessage();

            InputStream in = sslSocket.getInputStream();
            OutputStream out = sslSocket.getOutputStream();

            // 5. Exchange SPAKE2_MSG packets
            writePacket(out, PACKET_TYPE_SPAKE2_MSG, ourSpakeMsg);
            byte[] peerSpakeMsg = readPacket(in, PACKET_TYPE_SPAKE2_MSG);

            byte[] sharedSecret = spake2.processMessage(peerSpakeMsg);
            byte[] aesKey = AdbSpake2.deriveAes128Key(sharedSecret);

            // 6. Build 8192-byte PeerInfo (type=0 ADB_RSA_PUB_KEY + null-padded pubkey)
            byte[] ourPeerInfo = new byte[PEER_INFO_SIZE];
            ourPeerInfo[0] = (byte) PEER_INFO_TYPE_ADB_RSA_PUB_KEY;
            byte[] pubKeyBytes = keyPair.getAdbPublicKeyBytes();
            int copyLen = Math.min(pubKeyBytes.length, PEER_INFO_SIZE - 1);
            System.arraycopy(pubKeyBytes, 0, ourPeerInfo, 1, copyLen);

            // 7. Encrypt & exchange PEER_INFO packets (enc_sequence = 0, dec_sequence = 0)
            byte[] encryptedPeerInfo = AdbSpake2.aesGcmEncrypt(aesKey, 0L, ourPeerInfo);
            writePacket(out, PACKET_TYPE_PEER_INFO, encryptedPeerInfo);

            byte[] peerEncryptedInfo = readPacket(in, PACKET_TYPE_PEER_INFO);
            byte[] peerPlainInfo;
            try {
                peerPlainInfo = AdbSpake2.aesGcmDecrypt(aesKey, 0L, peerEncryptedInfo);
            } catch (GeneralSecurityException e) {
                throw new GeneralSecurityException("配对验证失败：配对码错误或已过期", e);
            }

            if (peerPlainInfo.length < 1) {
                throw new IOException("Empty PeerInfo received from device");
            }

            int peerType = peerPlainInfo[0] & 0xff;
            String peerValue = decodeNullTerminatedUtf8(peerPlainInfo, 1, peerPlainInfo.length - 1);
            if (peerType == PEER_INFO_TYPE_ADB_DEVICE_GUID) {
                return new PairingResult(peerValue, "");
            } else if (peerType == PEER_INFO_TYPE_ADB_RSA_PUB_KEY) {
                return new PairingResult("", peerValue);
            } else {
                return new PairingResult(peerValue, "");
            }
        } finally {
            if (sslSocket != null) {
                try {
                    sslSocket.close();
                } catch (IOException ignored) {}
            } else if (rawSocket != null) {
                try {
                    rawSocket.close();
                } catch (IOException ignored) {}
            }
        }
    }

    private static void writePacket(OutputStream out, int type, byte[] payload) throws IOException {
        ByteBuffer hdr = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.BIG_ENDIAN);
        hdr.put((byte) PACKET_VERSION);
        hdr.put((byte) type);
        hdr.putInt(payload.length);
        out.write(hdr.array());
        out.write(payload);
        out.flush();
    }

    private static byte[] readPacket(InputStream in, int expectedType) throws IOException {
        byte[] hdrBytes = new byte[HEADER_SIZE];
        AdbProtocol.readFully(in, hdrBytes, 0, HEADER_SIZE);

        ByteBuffer hdr = ByteBuffer.wrap(hdrBytes).order(ByteOrder.BIG_ENDIAN);
        int version = hdr.get() & 0xff;
        int type = hdr.get() & 0xff;
        int payloadSize = hdr.getInt();

        if (version != PACKET_VERSION) {
            throw new IOException("Unsupported ADB pairing packet version: " + version);
        }
        if (type != expectedType) {
            throw new IOException("Unexpected ADB pairing packet type: expected=" + expectedType + " actual=" + type);
        }
        if (payloadSize <= 0 || payloadSize > MAX_PAYLOAD_SIZE) {
            throw new IOException("Invalid ADB pairing payload size: " + payloadSize);
        }

        byte[] payload = new byte[payloadSize];
        AdbProtocol.readFully(in, payload, 0, payloadSize);
        return payload;
    }

    private static String decodeNullTerminatedUtf8(byte[] data, int offset, int maxLen) {
        int end = offset;
        int limit = Math.min(data.length, offset + maxLen);
        while (end < limit && data[end] != 0) {
            end++;
        }
        return new String(data, offset, end - offset, StandardCharsets.UTF_8);
    }
}
