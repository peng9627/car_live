package dev.carlive;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

import java.io.ByteArrayInputStream;
import java.math.BigInteger;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAKeyGenParameterSpec;
import java.security.spec.RSAPublicKeySpec;
import java.util.Date;
import java.util.Locale;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.spec.GCMParameterSpec;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509ExtendedTrustManager;

final class AdbKey {
    private static final String PREFS = "wireless_adb";
    private static final String PREF_KEY = "adbkey";
    private static final String PREF_PAIRED = "paired";
    private static final String ANDROID_KEYSTORE = "AndroidKeyStore";
    private static final String ENCRYPTION_KEY_ALIAS = "_carlive_adbkey_encryption_key_";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int IV_LENGTH = 12;
    private static final int TAG_BITS = 128;
    private static final int ADB_KEY_SIZE = 2048;
    private static final int ADB_MODULUS_WORDS = ADB_KEY_SIZE / 32;
    private static final int ADB_PUBLIC_KEY_SIZE = 524;
    private static final int ADB_AUTH_TOKEN_SIZE = 20;
    private static final byte[] PADDING = buildPadding();

    private final SharedPreferences preferences;
    private final Key encryptionKey;
    private final RSAPrivateKey privateKey;
    private final RSAPublicKey publicKey;
    private final X509Certificate certificate;
    private volatile byte[] adbPublicKey;
    private volatile SSLContext sslContext;

    AdbKey(Context context) {
        preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        try {
            encryptionKey = getOrCreateEncryptionKey();
            privateKey = getOrCreatePrivateKey();
            publicKey = (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(
                    new RSAPublicKeySpec(privateKey.getModulus(), BigInteger.valueOf(65537)));
            certificate = createCertificate(privateKey, publicKey);
        } catch (Exception failure) {
            throw new IllegalStateException("无法创建本机 ADB 密钥", failure);
        }
    }

    static boolean isPaired(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(PREF_PAIRED, false);
    }

    static void markPaired(Context context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(PREF_PAIRED, true).apply();
    }

    static void clearPaired(Context context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().remove(PREF_PAIRED).apply();
    }

    byte[] adbPublicKey() {
        byte[] cached = adbPublicKey;
        if (cached == null) {
            cached = adbEncodePublicKey(publicKey, "carlive");
            adbPublicKey = cached;
        }
        return cached.clone();
    }

    byte[] sign(byte[] data) throws GeneralSecurityException {
        if (data == null) throw new IllegalArgumentException("ADB 签名数据不能为空");
        if (data.length != ADB_AUTH_TOKEN_SIZE) {
            throw new GeneralSecurityException("ADB 认证 token 长度无效: " + data.length);
        }
        Cipher cipher = Cipher.getInstance("RSA/ECB/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, privateKey);
        cipher.update(PADDING);
        return cipher.doFinal(data);
    }

    SSLSocket wrapSocket(Socket socket, String host, int port) throws Exception {
        if (!"127.0.0.1".equals(host)) {
            throw new GeneralSecurityException("ADB 连接只允许本机回环地址");
        }
        SSLSocket tls = (SSLSocket) sslContext().getSocketFactory()
                .createSocket(socket, host, port, true);
        tls.setEnabledProtocols(new String[]{"TLSv1.3"});
        tls.setSoTimeout(15_000);
        tls.startHandshake();
        return tls;
    }

    private SSLContext sslContext() throws Exception {
        SSLContext cached = sslContext;
        if (cached != null) return cached;
        synchronized (this) {
            cached = sslContext;
            if (cached != null) return cached;
            SSLContext context = SSLContext.getInstance("TLSv1.3");
            context.init(new KeyManager[]{new ClientKeyManager()},
                    new TrustManager[]{new LocalTrustManager()}, new SecureRandom());
            sslContext = context;
            return context;
        }
    }

    private Key getOrCreateEncryptionKey() throws Exception {
        KeyStore keyStore = KeyStore.getInstance(ANDROID_KEYSTORE);
        keyStore.load(null);
        Key existing = keyStore.getKey(ENCRYPTION_KEY_ALIAS, null);
        if (existing != null) return existing;
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,
                ANDROID_KEYSTORE);
        generator.init(new KeyGenParameterSpec.Builder(ENCRYPTION_KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return generator.generateKey();
    }

    private RSAPrivateKey getOrCreatePrivateKey() throws Exception {
        byte[] aad = keyAad();
        try {
            String stored = preferences.getString(PREF_KEY, null);
            if (stored != null) {
                byte[] encrypted = null;
                byte[] plain = null;
                try {
                    encrypted = Base64.decode(stored, Base64.NO_WRAP);
                    plain = decrypt(encrypted, aad);
                    if (plain != null) {
                        return (RSAPrivateKey) KeyFactory.getInstance("RSA")
                                .generatePrivate(new PKCS8EncodedKeySpec(plain));
                    }
                } catch (RuntimeException | GeneralSecurityException ignored) {
                    // 密钥损坏或系统密钥变化时重新生成，旧的无线调试配对需要重新进行。
                } finally {
                    wipe(encrypted);
                    wipe(plain);
                }
            }

            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(new RSAKeyGenParameterSpec(ADB_KEY_SIZE, RSAKeyGenParameterSpec.F4));
            KeyPair pair = generator.generateKeyPair();
            RSAPrivateKey generated = (RSAPrivateKey) pair.getPrivate();
            byte[] encoded = generated.getEncoded();
            byte[] encrypted = null;
            try {
                encrypted = encrypt(encoded, aad);
                preferences.edit().putString(PREF_KEY,
                        Base64.encodeToString(encrypted, Base64.NO_WRAP))
                        .remove(PREF_PAIRED).apply();
            } finally {
                wipe(encoded);
                wipe(encrypted);
            }
            return generated;
        } finally {
            wipe(aad);
        }
    }

    private byte[] encrypt(byte[] plain, byte[] aad) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(Cipher.ENCRYPT_MODE, encryptionKey);
        cipher.updateAAD(aad);
        byte[] encrypted = cipher.doFinal(plain);
        byte[] iv = cipher.getIV();
        if (iv == null || iv.length != IV_LENGTH) {
            throw new GeneralSecurityException("AES-GCM IV 长度异常");
        }
        byte[] result = new byte[IV_LENGTH + encrypted.length];
        System.arraycopy(iv, 0, result, 0, IV_LENGTH);
        System.arraycopy(encrypted, 0, result, IV_LENGTH, encrypted.length);
        return result;
    }

    private byte[] decrypt(byte[] encrypted, byte[] aad) throws GeneralSecurityException {
        if (encrypted.length < IV_LENGTH + TAG_BITS / 8) return null;
        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(Cipher.DECRYPT_MODE, encryptionKey,
                new GCMParameterSpec(TAG_BITS, encrypted, 0, IV_LENGTH));
        cipher.updateAAD(aad);
        return cipher.doFinal(encrypted, IV_LENGTH, encrypted.length - IV_LENGTH);
    }

    private static byte[] keyAad() {
        byte[] aad = new byte[16];
        byte[] name = "adbkey".getBytes(StandardCharsets.UTF_8);
        System.arraycopy(name, 0, aad, 0, name.length);
        return aad;
    }

    private static void wipe(byte[] value) {
        if (value != null) java.util.Arrays.fill(value, (byte) 0);
    }

    private static X509Certificate createCertificate(RSAPrivateKey privateKey,
                                                       RSAPublicKey publicKey) throws Exception {
        X500Name name = new X500Name("CN=00");
        X509v3CertificateBuilder builder = new X509v3CertificateBuilder(
                name, BigInteger.ONE, new Date(0), new Date(2461449600L * 1000L),
                Locale.ROOT, name, SubjectPublicKeyInfo.getInstance(publicKey.getEncoded()));
        ContentSigner signer = new JcaContentSignerBuilder("SHA256withRSA").build(privateKey);
        X509CertificateHolder holder = builder.build(signer);
        return (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(holder.getEncoded()));
    }

    static byte[] adbEncodePublicKey(RSAPublicKey key, String name) {
        BigInteger modulus = key.getModulus();
        if (modulus.bitLength() > ADB_KEY_SIZE) {
            throw new IllegalArgumentException("ADB 公钥必须是 2048 位 RSA 密钥");
        }
        BigInteger twoTo32 = BigInteger.ONE.shiftLeft(32);
        BigInteger n0inv = modulus.remainder(twoTo32).modInverse(twoTo32).negate();
        BigInteger r = BigInteger.ONE.shiftLeft(ADB_KEY_SIZE);
        BigInteger rr = r.modPow(BigInteger.valueOf(2), modulus);

        ByteBuffer buffer = ByteBuffer.allocate(ADB_PUBLIC_KEY_SIZE)
                .order(ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(ADB_MODULUS_WORDS);
        buffer.putInt(n0inv.intValue());
        putAdbInteger(buffer, modulus);
        putAdbInteger(buffer, rr);
        buffer.putInt(key.getPublicExponent().intValue());

        String encoded = java.util.Base64.getEncoder().encodeToString(buffer.array());
        byte[] suffix = (" " + name + "\0").getBytes(StandardCharsets.UTF_8);
        byte[] result = new byte[encoded.length() + suffix.length];
        byte[] encodedBytes = encoded.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(encodedBytes, 0, result, 0, encodedBytes.length);
        System.arraycopy(suffix, 0, result, encodedBytes.length, suffix.length);
        return result;
    }

    private static void putAdbInteger(ByteBuffer buffer, BigInteger value) {
        BigInteger twoTo32 = BigInteger.ONE.shiftLeft(32);
        BigInteger remaining = value;
        for (int index = 0; index < ADB_MODULUS_WORDS; index++) {
            BigInteger[] quotientAndRemainder = remaining.divideAndRemainder(twoTo32);
            buffer.putInt(quotientAndRemainder[1].intValue());
            remaining = quotientAndRemainder[0];
        }
    }

    private static byte[] buildPadding() {
        byte[] padding = new byte[236];
        padding[0] = 0x00;
        padding[1] = 0x01;
        for (int index = 2; index < 220; index++) padding[index] = (byte) 0xff;
        padding[220] = 0x00;
        byte[] digestInfo = {
                0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e,
                0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14
        };
        System.arraycopy(digestInfo, 0, padding, 221, digestInfo.length);
        return padding;
    }

    private final class ClientKeyManager extends X509ExtendedKeyManager {
        private static final String ALIAS = "carlive-adb";

        @Override public String chooseClientAlias(String[] keyTypes, Principal[] issuers,
                                                   Socket socket) {
            return choose(keyTypes);
        }

        @Override public String chooseEngineClientAlias(String[] keyTypes, Principal[] issuers,
                                                         SSLEngine engine) {
            return choose(keyTypes);
        }

        private String choose(String[] keyTypes) {
            if (keyTypes == null) return null;
            for (String type : keyTypes) {
                if ("RSA".equals(type) || "RSASSA-PSS".equals(type)) return ALIAS;
            }
            return null;
        }

        @Override public String[] getClientAliases(String keyType, Principal[] issuers) {
            return null;
        }

        @Override public String[] getServerAliases(String keyType, Principal[] issuers) {
            return null;
        }

        @Override public String chooseServerAlias(String keyType, Principal[] issuers,
                                                   Socket socket) {
            return null;
        }

        @Override public X509Certificate[] getCertificateChain(String alias) {
            return ALIAS.equals(alias) ? new X509Certificate[]{certificate} : null;
        }

        @Override public PrivateKey getPrivateKey(String alias) {
            return ALIAS.equals(alias) ? privateKey : null;
        }
    }

    @SuppressLint("TrustAllX509TrustManager")
    private static final class LocalTrustManager extends X509ExtendedTrustManager {
        @Override public void checkClientTrusted(X509Certificate[] chain, String authType,
                                                  Socket socket) { }

        @Override public void checkClientTrusted(X509Certificate[] chain, String authType,
                                                  SSLEngine engine) { }

        @Override public void checkClientTrusted(X509Certificate[] chain, String authType) { }

        @Override public void checkServerTrusted(X509Certificate[] chain, String authType,
                                                  Socket socket) { }

        @Override public void checkServerTrusted(X509Certificate[] chain, String authType,
                                                  SSLEngine engine) { }

        @Override public void checkServerTrusted(X509Certificate[] chain, String authType) { }

        @Override public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }
}
