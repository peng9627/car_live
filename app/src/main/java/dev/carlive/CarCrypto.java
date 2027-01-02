package dev.carlive;

import android.annotation.SuppressLint;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

final class CarCrypto {
    private static final int AES_BLOCK = 16;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final char[] SEED_ALPHABET =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789".toCharArray();

    private CarCrypto() { }

    static String nonce(String challenge) {
        if (challenge == null) return null;
        String[] parts = challenge.split(";", -1);
        if (parts.length != 2 || !"2.0".equals(parts[0]) || parts[1].isEmpty()) return null;
        return parts[1];
    }

    static String authAnswer(String brand, String model, String sdk, String nonce) {
        try {
            MessageDigest digest = MessageDigest.getInstance("MD5");
            digest.update("CARLIFE".getBytes(StandardCharsets.UTF_8));
            digest.update(brand.getBytes(StandardCharsets.UTF_8));
            digest.update(model.getBytes(StandardCharsets.UTF_8));
            digest.update(sdk.getBytes(StandardCharsets.UTF_8));
            digest.update(nonce.getBytes(StandardCharsets.UTF_8));
            byte[] bytes = digest.digest();
            char[] hex = new char[bytes.length * 2];
            char[] digits = "0123456789abcdef".toCharArray();
            for (int index = 0; index < bytes.length; index++) {
                int value = bytes[index] & 255;
                hex[index * 2] = digits[value >>> 4];
                hex[index * 2 + 1] = digits[value & 15];
            }
            return new String(hex);
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("系统不支持 MD5", unavailable);
        }
    }

    static String md5Response(String brand, String model, String sdk, String nonce) {
        return authAnswer(brand, model, sdk, nonce);
    }

    static boolean legalChannel(String channel) {
        if (channel == null) return false;
        String value = channel;
        if (value.length() != 8 || value.charAt(0) != '2') return false;
        for (int index = 0; index < value.length(); index++) {
            char digit = value.charAt(index);
            if (digit < '0' || digit > '9') return false;
        }
        return !"20000000".equals(value) && !"20000001".equals(value);
    }

    static byte[] newSeed() {
        byte[] seed = new byte[16];
        for (int index = 0; index < seed.length; index++) {
            seed[index] = (byte) SEED_ALPHABET[RANDOM.nextInt(SEED_ALPHABET.length)];
        }
        return seed;
    }

    static PublicKey parsePublicKey(String encoded) throws IOException {
        if (encoded == null || encoded.isEmpty()) throw new IOException("车机 RSA 公钥为空");
        try {
            byte[] der = Base64.getDecoder().decode(stripWhitespace(encoded));
            return KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(der));
        } catch (IllegalArgumentException | GeneralSecurityException invalid) {
            throw new IOException("车机 RSA 公钥无效", invalid);
        }
    }

    static byte[] rsaEncrypt(PublicKey key, byte[] plaintext) throws IOException {
        try {
            Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
            cipher.init(Cipher.ENCRYPT_MODE, key);
            return cipher.doFinal(plaintext);
        } catch (GeneralSecurityException unavailable) {
            throw new IOException("AES seed 加密失败", unavailable);
        }
    }

    static String encryptSeed(PublicKey key, byte[] seed) throws IOException {
        return Base64.getEncoder().encodeToString(rsaEncrypt(key, seed));
    }

    private static String stripWhitespace(String value) {
        StringBuilder clean = new StringBuilder(value.length());
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (!Character.isWhitespace(character)) clean.append(character);
        }
        return clean.toString();
    }

    static final class ContentCipher {
        private final byte[] key;

        ContentCipher(byte[] key) throws IOException {
            int length = key == null ? 0 : key.length;
            if (length != 16 && length != 24 && length != 32) {
                throw new IOException("AES 密钥长度无效");
            }
            this.key = Arrays.copyOf(key, length);
        }

        byte[] encrypt(byte[] plaintext) throws IOException {
            if (plaintext == null) throw new IOException("待加密内容为空");
            if (plaintext.length == 0) return new byte[0];
            int padding = AES_BLOCK - plaintext.length % AES_BLOCK;
            byte[] padded = Arrays.copyOf(plaintext, plaintext.length + padding);
            Arrays.fill(padded, plaintext.length, padded.length, (byte) padding);
            return crypt(padded, Cipher.ENCRYPT_MODE);
        }

        byte[] decrypt(byte[] ciphertext) throws IOException {
            if (ciphertext == null) throw new IOException("待解密内容为空");
            if (ciphertext.length == 0) return new byte[0];
            if (ciphertext.length % AES_BLOCK != 0) throw new IOException("AES 密文长度无效");
            byte[] plain = crypt(ciphertext, Cipher.DECRYPT_MODE);
            int padding = plain[plain.length - 1] & 255;
            if (padding < 1 || padding > AES_BLOCK || padding > plain.length) {
                throw new IOException("AES 填充无效");
            }
            int invalid = 0;
            for (int index = 0; index < AES_BLOCK; index++) {
                int mask = index < padding ? -1 : 0;
                invalid |= (plain[plain.length - 1 - index] ^ padding) & mask;
            }
            if (invalid != 0) throw new IOException("AES 填充无效");
            return Arrays.copyOf(plain, plain.length - padding);
        }

        void clear() {
            Arrays.fill(key, (byte) 0);
        }

        // 仅限原有 CarLife 4.1 的线上格式。改变分组模式会破坏车机互通，不能用于其他数据。
        @SuppressLint("GetInstance")
        private byte[] crypt(byte[] data, int mode) throws IOException {
            try {
                Cipher cipher = Cipher.getInstance("AES/ECB/NoPadding");
                cipher.init(mode, new SecretKeySpec(key, "AES"));
                return cipher.doFinal(data);
            } catch (GeneralSecurityException unavailable) {
                throw new IOException("AES 处理失败", unavailable);
            }
        }
    }
}
