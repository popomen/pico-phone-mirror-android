package com.picomirror.adb;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.Cipher;

/**
 * Pure-Java Android ADB RSA-2048 keypair manager.
 *
 * Supports:
 * - Generating & persisting RSA-2048 keys in keyDir/adbkey (PKCS#8 PEM) + keyDir/adbkey.pub
 * - Loading existing PKCS#8 PEM, PKCS#1 PEM, or raw DER adbkey files (e.g. ~/.android/adbkey)
 * - Encoding the exact 524-byte Android little-endian RSAPublicKey struct for AUTH_RSAPUBLICKEY
 * - Exact PKCS#1 v1.5 SHA-1 DigestInfo raw RSA signing of ADB's 20-byte AUTH_TOKEN
 */
public final class AdbKeyPair {

    public static final int KEY_LENGTH_BITS = 2048;
    public static final int KEY_LENGTH_BYTES = KEY_LENGTH_BITS / 8; // 256
    public static final int KEY_LENGTH_WORDS = KEY_LENGTH_BYTES / 4; // 64
    public static final int ANDROID_PUBKEY_STRUCT_SIZE = 4 + 4 + KEY_LENGTH_BYTES + KEY_LENGTH_BYTES + 4; // 524

    public static final String DEFAULT_COMMENT = "picomirror@pico";

    // ASN.1 DER DigestInfo prefix for SHA-1 (15 bytes)
    private static final byte[] SHA1_DIGEST_INFO_PREFIX = new byte[] {
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e,
            0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14
    };

    private static final String PKCS8_HEADER = "-----BEGIN PRIVATE KEY-----";
    private static final String PKCS8_FOOTER = "-----END PRIVATE KEY-----";
    private static final String PKCS1_HEADER = "-----BEGIN RSA PRIVATE KEY-----";
    private static final String PKCS1_FOOTER = "-----END RSA PRIVATE KEY-----";

    private final RSAPrivateCrtKey privateKey;
    private final RSAPublicKey publicKey;
    private final String comment;

    public AdbKeyPair(RSAPrivateCrtKey privateKey, RSAPublicKey publicKey, String comment) {
        if (privateKey == null || publicKey == null) {
            throw new IllegalArgumentException("Keys must not be null");
        }
        this.privateKey = privateKey;
        this.publicKey = publicKey;
        this.comment = (comment == null || comment.isEmpty()) ? DEFAULT_COMMENT : comment;
    }

    public RSAPrivateCrtKey getPrivateKey() {
        return privateKey;
    }

    public RSAPublicKey getPublicKey() {
        return publicKey;
    }

    /**
     * Load an existing keypair from keyDir/adbkey, or generate & persist a new RSA-2048 keypair.
     */
    public static AdbKeyPair loadOrCreate(File keyDir) throws IOException, GeneralSecurityException {
        return loadOrCreate(keyDir, DEFAULT_COMMENT);
    }

    public static AdbKeyPair loadOrCreate(File keyDir, String comment) throws IOException, GeneralSecurityException {
        if (keyDir == null) {
            throw new IllegalArgumentException("keyDir must not be null");
        }
        if (!keyDir.exists() && !keyDir.mkdirs()) {
            throw new IOException("Failed to create key directory: " + keyDir);
        }
        File privFile = new File(keyDir, "adbkey");
        File pubFile = new File(keyDir, "adbkey.pub");

        if (privFile.isFile() && privFile.length() > 0) {
            AdbKeyPair loaded = loadFromFile(privFile, comment);
            if (!pubFile.isFile() || pubFile.length() == 0) {
                writePublicKeyFile(pubFile, loaded);
            }
            return loaded;
        }

        AdbKeyPair generated = generate(comment);
        writePrivateKeyPem(privFile, generated.privateKey);
        writePublicKeyFile(pubFile, generated);
        return generated;
    }

    /**
     * Generate an ephemeral RSA-2048 ADB keypair in memory.
     */
    public static AdbKeyPair generate() throws GeneralSecurityException {
        return generate(DEFAULT_COMMENT);
    }

    public static AdbKeyPair generate(String comment) throws GeneralSecurityException {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(KEY_LENGTH_BITS);
        KeyPair kp = kpg.generateKeyPair();
        return new AdbKeyPair((RSAPrivateCrtKey) kp.getPrivate(), (RSAPublicKey) kp.getPublic(), comment);
    }

    /**
     * Load an existing private key from a PKCS#8 PEM, PKCS#1 PEM, or DER file (e.g. ~/.android/adbkey).
     */
    public static AdbKeyPair loadFromFile(File privateKeyFile) throws IOException, GeneralSecurityException {
        return loadFromFile(privateKeyFile, DEFAULT_COMMENT);
    }

    public static AdbKeyPair loadFromFile(File privateKeyFile, String comment)
            throws IOException, GeneralSecurityException {
        byte[] raw = readAllBytes(privateKeyFile);
        String text = new String(raw, StandardCharsets.US_ASCII).trim();

        byte[] pkcs8Der;
        if (text.contains(PKCS8_HEADER)) {
            String b64 = extractPemBody(text, PKCS8_HEADER, PKCS8_FOOTER);
            pkcs8Der = Base64.getDecoder().decode(b64);
        } else if (text.contains(PKCS1_HEADER)) {
            String b64 = extractPemBody(text, PKCS1_HEADER, PKCS1_FOOTER);
            byte[] pkcs1Der = Base64.getDecoder().decode(b64);
            pkcs8Der = wrapPkcs1InPkcs8(pkcs1Der);
        } else {
            // Treat as raw PKCS#8 DER
            pkcs8Der = raw;
        }

        KeyFactory kf = KeyFactory.getInstance("RSA");
        PrivateKey priv = kf.generatePrivate(new PKCS8EncodedKeySpec(pkcs8Der));
        if (!(priv instanceof RSAPrivateCrtKey)) {
            throw new GeneralSecurityException("Private key is not an RSAPrivateCrtKey");
        }
        RSAPrivateCrtKey crt = (RSAPrivateCrtKey) priv;
        RSAPublicKeySpec pubSpec = new RSAPublicKeySpec(crt.getModulus(), crt.getPublicExponent());
        PublicKey pub = kf.generatePublic(pubSpec);
        return new AdbKeyPair(crt, (RSAPublicKey) pub, comment);
    }

    /**
     * Build the exact 524-byte Android RSAPublicKey binary struct (little-endian):
     * - uint32 modulus_size_words (64)
     * - uint32 n0inv = (-1 / N[0]) mod 2^32
     * - uint8[256] modulus (little-endian)
     * - uint8[256] rr = (2^2048)^2 mod N (little-endian)
     * - uint32 exponent
     */
    public byte[] encodeAndroidPublicKeyStruct() {
        BigInteger n = publicKey.getModulus();
        BigInteger e = publicKey.getPublicExponent();

        BigInteger r32 = BigInteger.ONE.shiftLeft(32);
        BigInteger n0 = n.mod(r32);
        int n0inv = r32.subtract(n0.modInverse(r32)).intValue();

        BigInteger r = BigInteger.ONE.shiftLeft(KEY_LENGTH_BITS);
        BigInteger rr = r.multiply(r).mod(n);

        ByteBuffer buf = ByteBuffer.allocate(ANDROID_PUBKEY_STRUCT_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(KEY_LENGTH_WORDS);
        buf.putInt(n0inv);
        buf.put(toLittleEndianFixed(n, KEY_LENGTH_BYTES));
        buf.put(toLittleEndianFixed(rr, KEY_LENGTH_BYTES));
        buf.putInt(e.intValue());
        return buf.array();
    }

    /**
     * Base64 representation of the 524-byte Android RSAPublicKey struct (without comment or NUL).
     */
    public String getAdbPublicKeyBase64() {
        return Base64.getEncoder().encodeToString(encodeAndroidPublicKeyStruct());
    }

    /**
     * Full payload for A_AUTH(AUTH_RSAPUBLICKEY): "<base64> <comment>\0".
     */
    public byte[] getAdbPublicKeyPayload() {
        String s = getAdbPublicKeyBase64() + " " + comment + "\0";
        return s.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Build the 256-byte PKCS#1 v1.5 block for ADB's 20-byte AUTH_TOKEN:
     * 00 01 [FF ... FF] 00 [15B SHA-1 DigestInfo] [token]
     */
    public byte[] buildTokenSignBlock(byte[] token) {
        if (token == null || token.length == 0) {
            throw new IllegalArgumentException("ADB auth token must not be empty");
        }
        int padLen = KEY_LENGTH_BYTES - 3 - SHA1_DIGEST_INFO_PREFIX.length - token.length;
        if (padLen < 8) {
            throw new IllegalArgumentException("Token too long for RSA-2048 block: " + token.length);
        }
        byte[] block = new byte[KEY_LENGTH_BYTES];
        block[0] = 0x00;
        block[1] = 0x01;
        Arrays.fill(block, 2, 2 + padLen, (byte) 0xff);
        int pos = 2 + padLen;
        block[pos++] = 0x00;
        System.arraycopy(SHA1_DIGEST_INFO_PREFIX, 0, block, pos, SHA1_DIGEST_INFO_PREFIX.length);
        pos += SHA1_DIGEST_INFO_PREFIX.length;
        System.arraycopy(token, 0, block, pos, token.length);
        return block;
    }

    /**
     * Sign ADB's 20-byte AUTH_TOKEN using raw RSA private exponentiation (RSA/ECB/NoPadding),
     * with a deterministic pure-BigInteger CRT fallback for JCE provider safety across Android ROMs.
     */
    public byte[] signToken(byte[] token) throws GeneralSecurityException {
        byte[] block = buildTokenSignBlock(token);
        try {
            Cipher cipher = Cipher.getInstance("RSA/ECB/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, privateKey);
            return normalizeSignatureBytes(cipher.doFinal(block));
        } catch (GeneralSecurityException | RuntimeException primaryErr) {
            return signTokenBigInteger(token);
        }
    }

    /**
     * Provider-independent raw RSA private exponentiation via CRT (Garner's formula).
     */
    public byte[] signTokenBigInteger(byte[] token) {
        byte[] block = buildTokenSignBlock(token);
        BigInteger m = new BigInteger(1, block);
        BigInteger p = privateKey.getPrimeP();
        BigInteger q = privateKey.getPrimeQ();
        BigInteger dP = privateKey.getPrimeExponentP();
        BigInteger dQ = privateKey.getPrimeExponentQ();
        BigInteger qInv = privateKey.getCrtCoefficient();

        BigInteger sigInt;
        if (p != null && q != null && dP != null && dQ != null && qInv != null) {
            BigInteger m1 = m.modPow(dP, p);
            BigInteger m2 = m.modPow(dQ, q);
            BigInteger h = qInv.multiply(m1.subtract(m2)).mod(p);
            sigInt = m2.add(h.multiply(q));
        } else {
            sigInt = m.modPow(privateKey.getPrivateExponent(), privateKey.getModulus());
        }
        return normalizeSignatureBytes(sigInt.toByteArray());
    }

    private static byte[] normalizeSignatureBytes(byte[] sig) {
        if (sig.length == KEY_LENGTH_BYTES) {
            return sig;
        }
        byte[] fixed = new byte[KEY_LENGTH_BYTES];
        if (sig.length > KEY_LENGTH_BYTES) {
            System.arraycopy(sig, sig.length - KEY_LENGTH_BYTES, fixed, 0, KEY_LENGTH_BYTES);
        } else {
            System.arraycopy(sig, 0, fixed, KEY_LENGTH_BYTES - sig.length, sig.length);
        }
        return fixed;
    }

    private static byte[] toLittleEndianFixed(BigInteger value, int length) {
        byte[] be = value.toByteArray();
        byte[] le = new byte[length];
        int start = 0;
        if (be.length > length && be[0] == 0) {
            start = be.length - length;
        }
        int count = Math.min(length, be.length - start);
        for (int i = 0; i < count; i++) {
            le[i] = be[be.length - 1 - i];
        }
        return le;
    }

    private static String extractPemBody(String pem, String header, String footer) throws IOException {
        int start = pem.indexOf(header);
        int end = pem.indexOf(footer);
        if (start < 0 || end < 0 || end <= start) {
            throw new IOException("Malformed PEM file");
        }
        return pem.substring(start + header.length(), end).replaceAll("\\s+", "");
    }

    /**
     * Wrap a PKCS#1 RSAPrivateKey DER sequence into a PKCS#8 PrivateKeyInfo DER sequence.
     */
    private static byte[] wrapPkcs1InPkcs8(byte[] pkcs1Der) {
        // AlgorithmIdentifier for rsaEncryption (OID 1.2.840.113549.1.1.1) + NULL
        byte[] algId = new byte[] {
                0x30, 0x0d,
                0x06, 0x09, 0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01, 0x01, 0x01,
                0x05, 0x00
        };
        byte[] version = new byte[] { 0x02, 0x01, 0x00 };
        byte[] octHeader = encodeDerTagAndLength(0x04, pkcs1Der.length);
        int innerLen = version.length + algId.length + octHeader.length + pkcs1Der.length;
        byte[] seqHeader = encodeDerTagAndLength(0x30, innerLen);

        ByteArrayOutputStream out = new ByteArrayOutputStream(seqHeader.length + innerLen);
        out.write(seqHeader, 0, seqHeader.length);
        out.write(version, 0, version.length);
        out.write(algId, 0, algId.length);
        out.write(octHeader, 0, octHeader.length);
        out.write(pkcs1Der, 0, pkcs1Der.length);
        return out.toByteArray();
    }

    private static byte[] encodeDerTagAndLength(int tag, int length) {
        if (length < 0x80) {
            return new byte[] { (byte) tag, (byte) length };
        } else if (length < 0x100) {
            return new byte[] { (byte) tag, (byte) 0x81, (byte) length };
        } else if (length < 0x10000) {
            return new byte[] { (byte) tag, (byte) 0x82, (byte) (length >> 8), (byte) length };
        } else {
            return new byte[] {
                    (byte) tag, (byte) 0x83,
                    (byte) (length >> 16), (byte) (length >> 8), (byte) length
            };
        }
    }

    private static void writePrivateKeyPem(File file, PrivateKey privateKey) throws IOException {
        byte[] der = privateKey.getEncoded();
        String b64 = Base64.getMimeEncoder(64, new byte[] { '\n' }).encodeToString(der);
        String pem = PKCS8_HEADER + "\n" + b64 + "\n" + PKCS8_FOOTER + "\n";
        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(pem.getBytes(StandardCharsets.US_ASCII));
        }
        // Best-effort owner-only permissions
        file.setReadable(false, false);
        file.setReadable(true, true);
        file.setWritable(false, false);
        file.setWritable(true, true);
    }

    private static void writePublicKeyFile(File file, AdbKeyPair keyPair) throws IOException {
        String content = keyPair.getAdbPublicKeyBase64() + " " + keyPair.comment + "\n";
        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static byte[] readAllBytes(File file) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(file.length(), 65536));
        byte[] buf = new byte[4096];
        try (FileInputStream fis = new FileInputStream(file)) {
            int r;
            while ((r = fis.read(buf)) != -1) {
                out.write(buf, 0, r);
            }
        }
        return out.toByteArray();
    }
}
