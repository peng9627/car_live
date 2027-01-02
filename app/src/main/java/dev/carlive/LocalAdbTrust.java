package dev.carlive;

import android.annotation.SuppressLint;

import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;

import javax.net.ssl.X509TrustManager;

/**
 * 仅绑定到这一次已连接的本机 ADB 套接字。系统无线调试使用动态自签证书，
 * 配对身份仍由配对协议验证。自签名本身不能证明对端是系统进程。
 */
@SuppressLint("CustomX509TrustManager")
final class LocalAdbTrust implements X509TrustManager {
    private final Socket transport;
    private final int port;

    LocalAdbTrust(Socket transport, int port) throws CertificateException {
        this.transport = transport;
        this.port = port;
        checkEndpoint();
    }

    private void checkEndpoint() throws CertificateException {
        if (transport == null || !transport.isConnected() || transport.isClosed()
                || transport.getInetAddress() == null || !transport.getInetAddress().isLoopbackAddress()
                || transport.getPort() != port) {
            throw new CertificateException("无线调试只接受已连接的本机端口");
        }
    }

    @Override public void checkClientTrusted(X509Certificate[] chain, String authType)
            throws CertificateException {
        throw new CertificateException("本机调试客户端不接受入站连接");
    }

    @Override public void checkServerTrusted(X509Certificate[] chain, String authType)
            throws CertificateException {
        checkEndpoint();
        if (chain == null || chain.length != 1 || chain[0] == null
                || authType == null || authType.isEmpty()) {
            throw new CertificateException("无线调试证书链无效");
        }
        X509Certificate leaf = chain[0];
        leaf.checkValidity();
        if (!leaf.getIssuerX500Principal().equals(leaf.getSubjectX500Principal())) {
            throw new CertificateException("本机无线调试需要自签证书");
        }
        try {
            leaf.verify(leaf.getPublicKey());
        } catch (GeneralSecurityException invalid) {
            throw new CertificateException("无线调试证书签名无效", invalid);
        }
    }

    @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
}
