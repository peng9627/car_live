package dev.carlive;

import android.util.Log;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Arrays;
import java.util.function.Consumer;

import javax.net.ssl.SSLSocket;

final class AdbClient implements Closeable {
    private static final String TAG = "CarLiveWireless";

    static final class KeyRejectedException extends IOException {
        KeyRejectedException() {
            super("ADB 拒绝本机无线调试密钥");
        }
    }

    private final String host;
    private final int port;
    private final AdbKey key;
    private Socket socket;
    private SSLSocket tlsSocket;
    private DataInputStream plainInput;
    private DataOutputStream plainOutput;
    private DataInputStream tlsInput;
    private DataOutputStream tlsOutput;
    private boolean useTls;

    AdbClient(String host, int port, AdbKey key) {
        this.host = host;
        this.port = port;
        this.key = key;
    }

    void connect() throws Exception {
        socket = new Socket();
        socket.connect(new InetSocketAddress(host, port), 8_000);
        socket.setSoTimeout(15_000);
        socket.setTcpNoDelay(true);
        plainInput = new DataInputStream(socket.getInputStream());
        plainOutput = new DataOutputStream(socket.getOutputStream());

        write(AdbProtocol.A_CNXN, AdbProtocol.A_VERSION, AdbProtocol.A_MAXDATA, "host::");
        boolean sentSignature = false;
        boolean sentPublicKey = false;

        for (int step = 0; step < 8; step++) {
            AdbMessage message = read();
            try {
                if (message.command == AdbProtocol.A_STLS) {
                    if (useTls) throw new IOException("ADB 重复请求 TLS 升级");
                    write(AdbProtocol.A_STLS, AdbProtocol.A_STLS_VERSION, 0, (byte[]) null);
                    tlsSocket = key.wrapSocket(socket, host, port);
                    tlsInput = new DataInputStream(tlsSocket.getInputStream());
                    tlsOutput = new DataOutputStream(tlsSocket.getOutputStream());
                    useTls = true;
                    continue;
                }
                if (message.command == AdbProtocol.A_AUTH) {
                    if (message.arg0 != AdbProtocol.ADB_AUTH_TOKEN) {
                        throw new IOException("ADB 返回了无法识别的认证请求");
                    }
                    if (!sentSignature) {
                        byte[] signature = key.sign(message.data);
                        try {
                            write(AdbProtocol.A_AUTH, AdbProtocol.ADB_AUTH_SIGNATURE, 0, signature);
                        } finally {
                            Arrays.fill(signature, (byte) 0);
                        }
                        sentSignature = true;
                        continue;
                    }
                    if (!sentPublicKey) {
                        byte[] publicKey = key.adbPublicKey();
                        try {
                            write(AdbProtocol.A_AUTH, AdbProtocol.ADB_AUTH_RSAPUBLICKEY, 0,
                                    publicKey);
                        } finally {
                            Arrays.fill(publicKey, (byte) 0);
                        }
                        sentPublicKey = true;
                        continue;
                    }
                    throw new KeyRejectedException();
                }
                if (message.command == AdbProtocol.A_CNXN) {
                    Log.i(TAG, "已连接本机无线调试");
                    return;
                }
                throw new IOException("ADB 握手返回未知消息: " + commandName(message.command));
            } finally {
                Arrays.fill(message.data, (byte) 0);
            }
        }
        throw new IOException("ADB 握手次数过多");
    }

    void shellCommand(String command, Consumer<byte[]> listener) throws Exception {
        int localId = 1;
        write(AdbProtocol.A_OPEN, localId, 0, "shell:" + command);
        AdbMessage message = read();
        if (message.command == AdbProtocol.A_CLSE) {
            write(AdbProtocol.A_CLSE, localId, message.arg0, (byte[]) null);
            throw new IOException("ADB 无法打开 shell 通道");
        }
        if (message.command != AdbProtocol.A_OKAY) {
            throw new IOException("ADB 打开 shell 返回: " + commandName(message.command));
        }
        int remoteId = message.arg0;
        while (true) {
            message = read();
            if (message.command == AdbProtocol.A_WRTE) {
                if (message.data.length > 0 && listener != null) listener.accept(message.data);
                write(AdbProtocol.A_OKAY, localId, remoteId, (byte[]) null);
            } else if (message.command == AdbProtocol.A_CLSE) {
                write(AdbProtocol.A_CLSE, localId, remoteId, (byte[]) null);
                return;
            } else {
                throw new IOException("ADB shell 返回: " + commandName(message.command));
            }
        }
    }

    private void write(int command, int arg0, int arg1, byte[] data) throws IOException {
        new AdbMessage(command, arg0, arg1, data).writeTo(output());
    }

    private void write(int command, int arg0, int arg1, String text) throws IOException {
        new AdbMessage(command, arg0, arg1, text).writeTo(output());
    }

    private AdbMessage read() throws IOException {
        return AdbMessage.read(input());
    }

    private DataInputStream input() throws IOException {
        if (useTls) {
            if (tlsInput == null) throw new IOException("ADB TLS 输入流尚未建立");
            return tlsInput;
        }
        if (plainInput == null) throw new IOException("ADB 输入流尚未建立");
        return plainInput;
    }

    private DataOutputStream output() throws IOException {
        if (useTls) {
            if (tlsOutput == null) throw new IOException("ADB TLS 输出流尚未建立");
            return tlsOutput;
        }
        if (plainOutput == null) throw new IOException("ADB 输出流尚未建立");
        return plainOutput;
    }

    private static String commandName(int command) {
        switch (command) {
            case AdbProtocol.A_SYNC: return "A_SYNC";
            case AdbProtocol.A_CNXN: return "A_CNXN";
            case AdbProtocol.A_AUTH: return "A_AUTH";
            case AdbProtocol.A_OPEN: return "A_OPEN";
            case AdbProtocol.A_OKAY: return "A_OKAY";
            case AdbProtocol.A_CLSE: return "A_CLSE";
            case AdbProtocol.A_WRTE: return "A_WRTE";
            case AdbProtocol.A_STLS: return "A_STLS";
            default: return "0x" + Integer.toHexString(command);
        }
    }

    @Override public void close() {
        try { if (tlsInput != null) tlsInput.close(); } catch (Throwable ignored) { }
        try { if (tlsOutput != null) tlsOutput.close(); } catch (Throwable ignored) { }
        try { if (tlsSocket != null) tlsSocket.close(); } catch (Throwable ignored) { }
        try { if (plainInput != null) plainInput.close(); } catch (Throwable ignored) { }
        try { if (plainOutput != null) plainOutput.close(); } catch (Throwable ignored) { }
        try { if (socket != null) socket.close(); } catch (Throwable ignored) { }
    }
}
