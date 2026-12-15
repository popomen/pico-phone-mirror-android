package com.picomirror.adb;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pure-Java BoringSSL-compatible SPAKE2 over Ed25519 + HKDF-SHA256 + AES-128-GCM
 * for Android 11+ ADB wireless debugging pairing (_adb-tls-pairing._tcp).
 *
 * Matches BoringSSL crypto/curve25519/spake25519.cc and AOSP adb pairing_auth/aes_128_gcm.cpp.
 */
public final class AdbSpake2 {

    public static final int ROLE_CLIENT = 0; // BoringSSL spake2_role_alice
    public static final int ROLE_SERVER = 1; // BoringSSL spake2_role_bob

    private static final String AES_KEY_HKDF_INFO = "adb pairing_auth aes-128-gcm key";

    // Ed25519 prime p = 2^255 - 19
    static final BigInteger P = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19));

    // Ed25519 prime-order subgroup order L = 2^252 + 27742317777372353535851937790883648493
    static final BigInteger L = BigInteger.ONE.shiftLeft(252)
            .add(new BigInteger("27742317777372353535851937790883648493"));

    // Twisted Edwards parameter d = -121665 * 121666^-1 mod p (with a = -1)
    static final BigInteger D = BigInteger.valueOf(-121665)
            .multiply(BigInteger.valueOf(121666).modInverse(P))
            .mod(P);
    private static final BigInteger TWO_D = D.shiftLeft(1).mod(P);
    private static final BigInteger SQRT_M1 = BigInteger.valueOf(2)
            .modPow(P.subtract(BigInteger.ONE).shiftRight(2), P);
    private static final BigInteger P_MINUS_5_OVER_8 = P.subtract(BigInteger.valueOf(5)).shiftRight(3);

    // BoringSSL SPAKE2-Ed25519 fixed compressed points M and N
    private static final String POINT_M_HEX = "5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e";
    private static final String POINT_N_HEX = "10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778";
    // Standard Ed25519 base point B (y = 4/5 mod p, positive even x)
    private static final String POINT_B_HEX = "5866666666666666666666666666666666666666666666666666666666666666";

    private static final Point IDENTITY = new Point(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO);
    private static final Point BASE_B;
    private static final Point POINT_M;
    private static final Point POINT_N;

    static {
        try {
            BASE_B = decodePoint(hexToBytes(POINT_B_HEX));
            POINT_M = decodePoint(hexToBytes(POINT_M_HEX));
            POINT_N = decodePoint(hexToBytes(POINT_N_HEX));
        } catch (GeneralSecurityException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /** Extended twisted Edwards coordinates (X, Y, Z, T) where x = X/Z, y = Y/Z, x*y = T/Z. */
    private static final class Point {
        final BigInteger x;
        final BigInteger y;
        final BigInteger z;
        final BigInteger t;

        Point(BigInteger x, BigInteger y, BigInteger z, BigInteger t) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.t = t;
        }
    }

    private final int role;
    private final byte[] myName;
    private final byte[] theirName;
    private final byte[] passwordHash;
    private final BigInteger passwordScalar;
    private final BigInteger privateKey;

    private byte[] myMsg;
    private boolean finalized;

    public AdbSpake2(int role, byte[] myName, byte[] theirName, byte[] password) {
        if (role != ROLE_CLIENT && role != ROLE_SERVER) {
            throw new IllegalArgumentException("Invalid SPAKE2 role: " + role);
        }
        if (password == null) {
            throw new IllegalArgumentException("password must not be null");
        }
        this.role = role;
        this.myName = myName != null ? myName.clone() : new byte[0];
        this.theirName = theirName != null ? theirName.clone() : new byte[0];

        // 1. Ephemeral private scalar: 8 * (rand64_le mod L)
        SecureRandom rng = new SecureRandom();
        byte[] rand64 = new byte[64];
        BigInteger priv;
        do {
            rng.nextBytes(rand64);
            priv = fromLittleEndianUnsigned(rand64).mod(L).shiftLeft(3);
        } while (priv.signum() == 0);
        this.privateKey = priv;

        // 2. Password hash (SHA-512) & BoringSSL cofactor-cleared password scalar
        this.passwordHash = sha512(password);
        BigInteger w = fromLittleEndianUnsigned(this.passwordHash).mod(L);
        // BoringSSL password_scalar hack: add L / 2L / 4L to clear bottom 3 bits (divisible by 8)
        if (w.testBit(0)) {
            w = w.add(L);
        }
        if (w.testBit(1)) {
            w = w.add(L.shiftLeft(1));
        }
        if (w.testBit(2)) {
            w = w.add(L.shiftLeft(2));
        }
        this.passwordScalar = w;
    }

    /**
     * Generate this party's 32-byte SPAKE2 message: P* = privateKey * B + passwordScalar * (M or N).
     */
    public synchronized byte[] generateMessage() {
        if (myMsg == null) {
            Point p = scalarMult(BASE_B, privateKey);
            Point mask = scalarMult(role == ROLE_CLIENT ? POINT_M : POINT_N, passwordScalar);
            Point pStar = add(p, mask);
            myMsg = encodePoint(pStar);
        }
        return myMsg.clone();
    }

    /**
     * Process the peer's 32-byte SPAKE2 message and return the 64-byte raw SHA-512 shared secret.
     */
    public synchronized byte[] processMessage(byte[] peerMsg) throws GeneralSecurityException {
        if (finalized) {
            throw new GeneralSecurityException("SPAKE2 session already finalized");
        }
        if (myMsg == null) {
            throw new GeneralSecurityException("generateMessage() must be called before processMessage()");
        }
        if (peerMsg == null || peerMsg.length != 32) {
            throw new GeneralSecurityException("Invalid SPAKE2 peer message length");
        }

        Point qStar = decodePoint(peerMsg);
        Point peerMask = scalarMult(role == ROLE_CLIENT ? POINT_N : POINT_M, passwordScalar);
        Point q = add(qStar, negate(peerMask));
        Point dh = scalarMult(q, privateKey);
        byte[] dhEncoded = encodePoint(dh);

        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-512");
        } catch (NoSuchAlgorithmException e) {
            throw new GeneralSecurityException("SHA-512 unavailable", e);
        }

        // Transcript order is always Alice (client) first, Bob (server) second
        if (role == ROLE_CLIENT) {
            updateLengthPrefixed(md, myName);
            updateLengthPrefixed(md, theirName);
            updateLengthPrefixed(md, myMsg);
            updateLengthPrefixed(md, peerMsg);
        } else {
            updateLengthPrefixed(md, theirName);
            updateLengthPrefixed(md, myName);
            updateLengthPrefixed(md, peerMsg);
            updateLengthPrefixed(md, myMsg);
        }
        updateLengthPrefixed(md, dhEncoded);
        updateLengthPrefixed(md, passwordHash);

        finalized = true;
        return md.digest();
    }

    /**
     * Derive the 16-byte AES-128-GCM key from the 64-byte SPAKE2 shared secret using HKDF-SHA256
     * (empty salt, info = "adb pairing_auth aes-128-gcm key", length = 16).
     */
    public static byte[] deriveAes128Key(byte[] sharedSecret) {
        if (sharedSecret == null || sharedSecret.length == 0) {
            throw new IllegalArgumentException("sharedSecret must not be empty");
        }
        try {
            // HKDF-Extract: salt is empty -> 32 zero bytes for SHA-256
            byte[] zeroSalt = new byte[32];
            byte[] prk = hmacSha256(zeroSalt, sharedSecret);

            // HKDF-Expand (single block T(1) since output length 16 <= 32)
            byte[] info = AES_KEY_HKDF_INFO.getBytes(StandardCharsets.UTF_8);
            byte[] expandInput = new byte[info.length + 1];
            System.arraycopy(info, 0, expandInput, 0, info.length);
            expandInput[info.length] = 0x01;

            byte[] okm = hmacSha256(prk, expandInput);
            return Arrays.copyOf(okm, 16);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HKDF-SHA256 failed", e);
        }
    }

    /**
     * Encrypt plaintext using AES-128-GCM (128-bit tag, 12-byte nonce = 8B LE sequence + 4 zero bytes).
     */
    public static byte[] aesGcmEncrypt(byte[] key16, long sequence, byte[] plaintext) throws GeneralSecurityException {
        if (key16 == null || key16.length != 16) {
            throw new GeneralSecurityException("AES-128 key must be 16 bytes");
        }
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key16, "AES"), new GCMParameterSpec(128, buildNonce(sequence)));
        return cipher.doFinal(plaintext != null ? plaintext : new byte[0]);
    }

    /**
     * Decrypt ciphertext (including trailing 16-byte GCM tag) using AES-128-GCM.
     */
    public static byte[] aesGcmDecrypt(byte[] key16, long sequence, byte[] ciphertext) throws GeneralSecurityException {
        if (key16 == null || key16.length != 16) {
            throw new GeneralSecurityException("AES-128 key must be 16 bytes");
        }
        if (ciphertext == null || ciphertext.length < 16) {
            throw new GeneralSecurityException("AES-GCM ciphertext too short");
        }
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key16, "AES"), new GCMParameterSpec(128, buildNonce(sequence)));
        return cipher.doFinal(ciphertext);
    }

    private static byte[] buildNonce(long sequence) {
        byte[] nonce = new byte[12];
        ByteBuffer.wrap(nonce).order(ByteOrder.LITTLE_ENDIAN).putLong(0, sequence);
        return nonce;
    }

    private static byte[] hmacSha256(byte[] key, byte[] data) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data);
    }

    private static byte[] sha512(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-512").digest(data);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-512 unavailable", e);
        }
    }

    private static void updateLengthPrefixed(MessageDigest md, byte[] data) {
        byte[] lenLe = new byte[8];
        long len = data.length;
        for (int i = 0; i < 8; i++) {
            lenLe[i] = (byte) (len & 0xffL);
            len >>>= 8;
        }
        md.update(lenLe);
        if (data.length > 0) {
            md.update(data);
        }
    }

    // -------------------------------------------------------------------------
    // Ed25519 complete unified extended twisted Edwards arithmetic (a = -1)
    // -------------------------------------------------------------------------

    private static Point add(Point p1, Point p2) {
        BigInteger a = p1.y.subtract(p1.x).multiply(p2.y.subtract(p2.x)).mod(P);
        BigInteger b = p1.y.add(p1.x).multiply(p2.y.add(p2.x)).mod(P);
        BigInteger c = p1.t.multiply(TWO_D).mod(P).multiply(p2.t).mod(P);
        BigInteger d = p1.z.multiply(p2.z).shiftLeft(1).mod(P);
        BigInteger e = b.subtract(a).mod(P);
        BigInteger f = d.subtract(c).mod(P);
        BigInteger g = d.add(c).mod(P);
        BigInteger h = b.add(a).mod(P);

        BigInteger x3 = e.multiply(f).mod(P);
        BigInteger y3 = g.multiply(h).mod(P);
        BigInteger t3 = e.multiply(h).mod(P);
        BigInteger z3 = f.multiply(g).mod(P);
        return new Point(x3, y3, z3, t3);
    }

    private static Point negate(Point p) {
        return new Point(p.x.negate().mod(P), p.y, p.z, p.t.negate().mod(P));
    }

    private static Point scalarMult(Point base, BigInteger scalar) {
        Point acc = IDENTITY;
        Point cur = base;
        int bits = scalar.bitLength();
        for (int i = 0; i < bits; i++) {
            if (scalar.testBit(i)) {
                acc = add(acc, cur);
            }
            cur = add(cur, cur);
        }
        return acc;
    }

    private static byte[] encodePoint(Point pt) {
        BigInteger zInv = pt.z.modInverse(P);
        BigInteger x = pt.x.multiply(zInv).mod(P);
        BigInteger y = pt.y.multiply(zInv).mod(P);

        byte[] out = toLittleEndian32(y);
        if (x.testBit(0)) {
            out[31] |= (byte) 0x80;
        }
        return out;
    }

    private static Point decodePoint(byte[] encoded) throws GeneralSecurityException {
        if (encoded == null || encoded.length != 32) {
            throw new GeneralSecurityException("Ed25519 point encoding must be 32 bytes");
        }
        byte[] copy = encoded.clone();
        boolean xOdd = (copy[31] & 0x80) != 0;
        copy[31] &= 0x7f;

        BigInteger y = fromLittleEndianUnsigned(copy);
        if (y.compareTo(P) >= 0) {
            throw new GeneralSecurityException("Invalid Ed25519 point: y >= p");
        }

        BigInteger y2 = y.multiply(y).mod(P);
        BigInteger u = y2.subtract(BigInteger.ONE).mod(P);
        BigInteger v = D.multiply(y2).add(BigInteger.ONE).mod(P);

        BigInteger v3 = v.multiply(v).mod(P).multiply(v).mod(P);
        BigInteger v7 = v3.multiply(v3).mod(P).multiply(v).mod(P);
        BigInteger x = u.multiply(v3).mod(P)
                .multiply(u.multiply(v7).mod(P).modPow(P_MINUS_5_OVER_8, P))
                .mod(P);

        BigInteger vx2 = v.multiply(x).mod(P).multiply(x).mod(P);
        if (!vx2.equals(u)) {
            if (vx2.equals(P.subtract(u).mod(P))) {
                x = x.multiply(SQRT_M1).mod(P);
            } else {
                throw new GeneralSecurityException("Invalid Ed25519 point: not on curve");
            }
        }

        if (x.signum() == 0 && xOdd) {
            throw new GeneralSecurityException("Invalid Ed25519 point: negative zero");
        }
        if (x.testBit(0) != xOdd) {
            x = P.subtract(x);
        }

        // Verify curve equation: (y^2 - x^2) == (1 + d*x^2*y^2) mod p
        BigInteger x2 = x.multiply(x).mod(P);
        BigInteger lhs = y2.subtract(x2).mod(P);
        BigInteger rhs = BigInteger.ONE.add(D.multiply(x2).mod(P).multiply(y2)).mod(P);
        if (!lhs.equals(rhs)) {
            throw new GeneralSecurityException("Invalid Ed25519 point: equation check failed");
        }

        return new Point(x, y, BigInteger.ONE, x.multiply(y).mod(P));
    }

    private static BigInteger fromLittleEndianUnsigned(byte[] le) {
        byte[] be = new byte[le.length];
        for (int i = 0; i < le.length; i++) {
            be[le.length - 1 - i] = le[i];
        }
        return new BigInteger(1, be);
    }

    private static byte[] toLittleEndian32(BigInteger value) {
        byte[] be = value.toByteArray();
        byte[] le = new byte[32];
        int start = (be.length > 32 && be[0] == 0) ? (be.length - 32) : 0;
        int count = Math.min(32, be.length - start);
        for (int i = 0; i < count; i++) {
            le[i] = be[be.length - 1 - i];
        }
        return le;
    }

    private static byte[] hexToBytes(String hex) {
        int len = hex.length();
        byte[] out = new byte[len / 2];
        for (int i = 0; i < len; i += 2) {
            out[i / 2] = (byte) ((Character.digit(hex.charAt(i), 16) << 4)
                    | Character.digit(hex.charAt(i + 1), 16));
        }
        return out;
    }
}
