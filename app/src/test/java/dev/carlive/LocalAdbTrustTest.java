package dev.carlive;

import org.junit.BeforeClass;
import org.junit.Test;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;

import static org.junit.Assert.assertThrows;

public class LocalAdbTrustTest {
    private static X509Certificate valid;
    private static X509Certificate mismatched;

    @BeforeClass public static void certificates() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair pair = generator.generateKeyPair();
        RSAPrivateKey key = (RSAPrivateKey) pair.getPrivate();
        valid = AdbKey.createCertificate(key, (RSAPublicKey) pair.getPublic());
        mismatched = AdbKey.createCertificate(key, (RSAPublicKey) generator.generateKeyPair().getPublic());
    }

    @Test public void onlyChecksTheLiveConnectionAndExpectedPort() throws Exception {
        try (ServerSocket local = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             Socket client = new Socket(local.getInetAddress(), local.getLocalPort());
             Socket peer = local.accept()) {
            assertThrows(CertificateException.class, () -> new LocalAdbTrust(client, 0));
            LocalAdbTrust trust = new LocalAdbTrust(client, local.getLocalPort());
            trust.checkServerTrusted(new X509Certificate[]{valid}, "RSA");
            client.close();
            assertThrows(CertificateException.class,
                    () -> trust.checkServerTrusted(new X509Certificate[]{valid}, "RSA"));
        }
    }

    @Test public void rejectsEmptyForeignAndInvalidChainsAndInboundClients() throws Exception {
        try (ServerSocket local = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             Socket client = new Socket(local.getInetAddress(), local.getLocalPort());
             Socket peer = local.accept()) {
            LocalAdbTrust trust = new LocalAdbTrust(client, local.getLocalPort());
            assertThrows(CertificateException.class, () -> trust.checkServerTrusted(null, "RSA"));
            assertThrows(CertificateException.class,
                    () -> trust.checkServerTrusted(new X509Certificate[]{valid, valid}, "RSA"));
            assertThrows(CertificateException.class,
                    () -> trust.checkServerTrusted(new X509Certificate[]{mismatched}, "RSA"));
            assertThrows(CertificateException.class,
                    () -> trust.checkClientTrusted(new X509Certificate[]{valid}, "RSA"));
        }
    }
}
