package dev.carlive;

import android.util.Log;

import org.lsposed.hiddenapibypass.HiddenApiBypass;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import javax.net.ssl.SSLSocket;

import moe.shizuku.manager.adb.PairingContext;

final class AdbPairingClient implements Closeable {
    private static final String TAG = "CarLiveWireless";
    private static final int PACKET_VERSION = 1;
    private static final int TYPE_SPAKE2 = 0;
    private static final int TYPE_PEER_INFO = 1;
    private static final int PEER_INFO_SIZE = 8192;
    private static final int MAX_PAYLOAD = PEER_INFO_SIZE * 2;
    private static final String KEY_LABEL = "adb-label\0";
    private static final int KEY_MATERIAL_SIZE = 64;

    static {
        try {
            HiddenApiBypass.setHiddenApiExemptions("");
        } catch (Throwable ignored) {
            // Android 11 及以上通常不再需要豁免；旧版本缺少依赖时由后续反射错误明确报告。
        }
        System.loadLibrary("adb");
    }

    private final String host;
    private final int port;
    private final String pairCode;
    private final AdbKey key;
    private Socket socket;
    private SSLSocket tlsSocket;
    private DataInputStream input;
    private DataOutputStream output;
    private PairingContext pairingContext;

    AdbPairingClient(String host, int port, String pairCode, AdbKey key) {
        this.host = host;
        this.port = port;
        this.pairCode = pairCode;
        this.key = key;
    }

    boolean start() throws Exception {
        try {
            setupTlsConnection();
            exchangeMessages();
            exchangePeerInfo();
            Log.i(TAG, "无线调试配对成功");
            return true;
        } finally {
            close();
        }
    }

    static void selfCheck() {
        PairingContext context = PairingContext.create(true, new byte[32]);
        if (context == null) throw new IllegalStateException("配对加密库初始化失败");
        try {
            byte[] message = context.msg();
            if (message == null || message.length == 0) {
                throw new IllegalStateException("配对加密库没有生成握手消息");
            }
        } finally {
            context.destroy();
        }
    }

    private void setupTlsConnection() throws Exception {
        socket = new Socket();
        socket.connect(new InetSocketAddress(host, port), 10_000);
        socket.setSoTimeout(15_000);
        socket.setTcpNoDelay(true);
        tlsSocket = key.wrapSocket(socket, host, port);
        input = new DataInputStream(tlsSocket.getInputStream());
        output = new DataOutputStream(tlsSocket.getOutputStream());

        byte[] keyMaterial = null;
        byte[] codeBytes = null;
        byte[] password = null;
        try {
            keyMaterial = exportKeyingMaterial(tlsSocket, KEY_LABEL, null, KEY_MATERIAL_SIZE);
            codeBytes = pairCode.getBytes(StandardCharsets.UTF_8);
            password = new byte[codeBytes.length + keyMaterial.length];
            System.arraycopy(codeBytes, 0, password, 0, codeBytes.length);
            System.arraycopy(keyMaterial, 0, password, codeBytes.length, keyMaterial.length);

            pairingContext = PairingContext.create(true, password);
            if (pairingContext == null) throw new IOException("无法创建配对上下文");
        } finally {
            wipe(keyMaterial);
            wipe(codeBytes);
            wipe(password);
        }
    }

    private void exchangeMessages() throws Exception {
        byte[] message = pairingContext.msg();
        if (message == null || message.length == 0) throw new IOException("没有可发送的配对握手消息");
        try {
            writePacket(TYPE_SPAKE2, message);

            PacketHeader header = readHeader();
            if (header.type != TYPE_SPAKE2) throw new IOException("配对端返回了意外的握手消息");
            byte[] theirMessage = readPayload(header.payload);
            try {
                if (!pairingContext.initCipher(theirMessage)) {
                    throw new IOException("无法处理配对端的握手消息");
                }
            } finally {
                wipe(theirMessage);
            }
        } finally {
            wipe(message);
        }
    }

    private void exchangePeerInfo() throws Exception {
        byte[] peerInfo = new byte[PEER_INFO_SIZE];
        peerInfo[0] = 0;
        byte[] publicKey = key.adbPublicKey();
        try {
            if (publicKey.length > PEER_INFO_SIZE - 1) throw new IOException("ADB 公钥过长");
            System.arraycopy(publicKey, 0, peerInfo, 1, publicKey.length);
        } finally {
            wipe(publicKey);
        }

        try {
            byte[] encrypted = pairingContext.encrypt(peerInfo);
            if (encrypted == null) throw new IOException("无法加密本机 ADB 公钥");
            try {
                writePacket(TYPE_PEER_INFO, encrypted);

                PacketHeader header = readHeader();
                if (header.type != TYPE_PEER_INFO) throw new IOException("配对端没有返回设备信息");
                byte[] theirEncrypted = readPayload(header.payload);
                try {
                    byte[] decrypted = pairingContext.decrypt(theirEncrypted);
                    if (decrypted == null) throw new InvalidPairingCodeException();
                    try {
                        if (decrypted.length != PEER_INFO_SIZE) {
                            throw new IOException("配对端设备信息长度异常: " + decrypted.length);
                        }
                    } finally {
                        wipe(decrypted);
                    }
                } finally {
                    wipe(theirEncrypted);
                }
            } finally {
                wipe(encrypted);
            }
        } finally {
            wipe(peerInfo);
        }
    }

    private void writePacket(int type, byte[] payload) throws IOException {
        if (type != TYPE_SPAKE2 && type != TYPE_PEER_INFO) {
            throw new IOException("未知的配对消息类型: " + type);
        }
        if (payload == null || payload.length == 0 || payload.length > MAX_PAYLOAD) {
            throw new IOException("配对消息长度异常");
        }
        output.writeByte(PACKET_VERSION);
        output.writeByte(type);
        output.writeInt(payload.length);
        output.write(payload);
        output.flush();
    }

    private PacketHeader readHeader() throws IOException {
        int version = input.readUnsignedByte();
        int type = input.readUnsignedByte();
        int payload = input.readInt();
        if (version != PACKET_VERSION) throw new IOException("不支持的配对协议版本: " + version);
        if (type != TYPE_SPAKE2 && type != TYPE_PEER_INFO) {
            throw new IOException("未知的配对消息类型: " + type);
        }
        if (payload <= 0 || payload > MAX_PAYLOAD) {
            throw new IOException("配对消息长度异常: " + payload);
        }
        return new PacketHeader(type, payload);
    }

    private byte[] readPayload(int length) throws IOException {
        byte[] payload = new byte[length];
        input.readFully(payload);
        return payload;
    }

    private static void wipe(byte[] value) {
        if (value != null) Arrays.fill(value, (byte) 0);
    }

    private static byte[] exportKeyingMaterial(SSLSocket socket, String label, byte[] context,
                                                int length) throws Exception {
        try {
            Class<?> conscrypt = Class.forName("com.android.org.conscrypt.Conscrypt");
            Method method = conscrypt.getMethod("exportKeyingMaterial", SSLSocket.class,
                    String.class, byte[].class, int.class);
            Object result = method.invoke(null, socket, label, context, length);
            if (!(result instanceof byte[]) || ((byte[]) result).length != length) {
                throw new IOException("系统没有导出有效的 TLS 配对材料");
            }
            return (byte[]) result;
        } catch (InvocationTargetException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            throw new IOException("无法导出 TLS 配对材料", cause);
        }
    }

    @Override public void close() {
        try { if (input != null) input.close(); } catch (Throwable ignored) { }
        try { if (output != null) output.close(); } catch (Throwable ignored) { }
        try { if (tlsSocket != null) tlsSocket.close(); } catch (Throwable ignored) { }
        try { if (socket != null) socket.close(); } catch (Throwable ignored) { }
        if (pairingContext != null) {
            pairingContext.destroy();
            pairingContext = null;
        }
    }

    static final class InvalidPairingCodeException extends Exception {
        InvalidPairingCodeException() {
            super("配对码不正确");
        }
    }

    private static final class PacketHeader {
        final int type;
        final int payload;

        PacketHeader(int type, int payload) {
            this.type = type;
            this.payload = payload;
        }
    }
}
