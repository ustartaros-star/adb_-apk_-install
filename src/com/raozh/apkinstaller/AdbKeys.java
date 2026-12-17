package com.raozh.apkinstaller;

import android.content.Context;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;

/** ADB key pair kept in app-private storage; adbd remembers it after the driver approves it once. (Port of DiPlay AdbKeys.kt) */
final class AdbKeys {
    private static final int KEY_BITS = 2048;
    private static final String NAME = " apkinstaller@headunit";

    // ADB signs the token as if it were a SHA-1 digest: the host prepends SHA-1's DigestInfo header.
    private static final byte[] SHA1_DIGEST_INFO = {
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14,
    };

    private static volatile KeyPair cached;

    private AdbKeys() {}

    static synchronized KeyPair load(Context context) {
        KeyPair pair = cached;
        if (pair != null) return pair;
        File dir = new File(context.getNoBackupFilesDir(), "adb");
        File privateFile = new File(dir, "adbkey.private");
        File publicFile = new File(dir, "adbkey.public");
        try {
            byte[] pub = readFile(publicFile);
            byte[] priv = readFile(privateFile);
            KeyFactory factory = KeyFactory.getInstance("RSA");
            pair = new KeyPair(
                    factory.generatePublic(new X509EncodedKeySpec(pub)),
                    factory.generatePrivate(new PKCS8EncodedKeySpec(priv)));
            cached = pair;
            return pair;
        } catch (Exception ignored) {
            // fall through and create a fresh key
        }
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(KEY_BITS);
            pair = generator.generateKeyPair();
            dir.mkdirs();
            writeFile(privateFile, pair.getPrivate().getEncoded());
            writeFile(publicFile, pair.getPublic().getEncoded());
            cached = pair;
            return pair;
        } catch (Exception e) {
            throw new RuntimeException("cannot create ADB key", e);
        }
    }

    static byte[] sign(byte[] token, PrivateKey key) throws Exception {
        Signature signature = Signature.getInstance("NONEwithRSA");
        signature.initSign(key);
        signature.update(SHA1_DIGEST_INFO);
        signature.update(token);
        return signature.sign();
    }

    /**
     * The public key in the format adbd stores (AOSP android_pubkey): modulus size in words,
     * n0inv = -1/n mod 2^32, the modulus and R^2 mod n (R = 2^2048) as little-endian numbers,
     * then the exponent; Base64, a name and a NUL.
     */
    static byte[] publicKeyMessage(PublicKey key) throws Exception {
        RSAPublicKey rsa = (RSAPublicKey) key;
        BigInteger n = rsa.getModulus();
        int words = KEY_BITS / 32;
        BigInteger r32 = BigInteger.ONE.shiftLeft(32);
        BigInteger n0inv = r32.subtract(n.mod(r32).modInverse(r32));
        BigInteger rr = BigInteger.ONE.shiftLeft(2 * KEY_BITS).mod(n);
        ByteBuffer buffer = ByteBuffer.allocate(8 + 2 * (KEY_BITS / 8) + 4)
                .order(ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(words);
        buffer.putInt(n0inv.intValue());
        buffer.put(littleEndian(n, KEY_BITS / 8));
        buffer.put(littleEndian(rr, KEY_BITS / 8));
        buffer.putInt(rsa.getPublicExponent().intValue());
        String encoded = Base64.encodeToString(buffer.array(), Base64.NO_WRAP);
        return (encoded + NAME + "\u0000").getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] littleEndian(BigInteger value, int size) {
        byte[] big = value.toByteArray();
        byte[] out = new byte[size];
        int start = Math.max(0, big.length - size);
        int len = Math.min(big.length - start, size);
        for (int i = 0; i < len; i++) {
            out[i] = big[big.length - 1 - i];
        }
        return out;
    }

    private static byte[] readFile(File file) throws Exception {
        try (FileInputStream in = new FileInputStream(file);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    private static void writeFile(File file, byte[] data) throws Exception {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(data);
        }
    }
}
