package dev.carlive;

import java.io.IOException;
import java.security.PublicKey;

import dev.carlive.Wire.Packet;
import dev.carlive.Wire.Proto;

final class CarSession {
    interface Host {
        void write(Packet packet);
        void status(String message);
        boolean configure(int width, int height, int fps);
        void syncFrame();
        void touch(int action, int firstX, int firstY, int secondX, int secondY);
        void button(int code);
    }

    private static final String BRAND = "Car Live";
    private static final String MODEL = "Car Live";
    private static final String OS = "Android";
    private static final String CONTENT_ENCRYPTION = "CONTENT_ENCRYPTION";

    private final Host host;
    private final int sdk;
    private final String sdkText;
    private boolean matched;
    private boolean configured;
    private boolean running;
    private boolean playing;
    private boolean authAccepted;
    private boolean channelAdmitted;
    private boolean channelChecked;
    private boolean initialRequestsSent;
    private boolean encryptionRequested;
    private boolean handshakeStarted;
    private boolean encryptionEnabled;
    private boolean delayedVideoInit;
    private boolean delayedVideoStart;
    private boolean delayedFrameRate;
    private boolean delayedAudioStop;
    private int delayedRate;
    private long lastHeartbeat;
    private int width;
    private int height;
    private String protocol = "";
    private PublicKey rsaKey;
    private CarCrypto.ContentCipher pendingCipher;
    private CarCrypto.ContentCipher cipher;
    private int handshakeStage;

    private static final int WAIT_RSA_KEY = 1;
    private static final int WAIT_RSA_ACK = 2;

    CarSession(Host host, int sdk) {
        this.host = host;
        this.sdk = sdk;
        this.sdkText = String.valueOf(sdk);
    }

    private void send(int id, byte[] data) throws IOException {
        byte[] payload = data == null ? Wire.EMPTY : data;
        if (encryptionEnabled && payload.length > 0 && !handshakeMessage(id)) {
            payload = cipher.encrypt(payload);
        }
        host.write(new Packet(id, 0, payload));
    }

    private void sendRaw(int id, byte[] data) {
        host.write(new Packet(id, 0, data == null ? Wire.EMPTY : data));
    }

    private static boolean handshakeMessage(int id) {
        return id == 0x1006a || id == 0x1006c || id == 0x1006e;
    }

    private void clearCrypto() {
        if (cipher != null) cipher.clear();
        if (pendingCipher != null && pendingCipher != cipher) pendingCipher.clear();
        cipher = null;
        pendingCipher = null;
        rsaKey = null;
        handshakeStage = 0;
    }

    synchronized void reset() {
        running = false;
        configured = false;
        matched = false;
        playing = false;
        authAccepted = false;
        channelAdmitted = false;
        channelChecked = false;
        initialRequestsSent = false;
        encryptionRequested = false;
        handshakeStarted = false;
        encryptionEnabled = false;
        delayedVideoInit = false;
        delayedVideoStart = false;
        delayedFrameRate = false;
        delayedAudioStop = false;
        delayedRate = 0;
        lastHeartbeat = 0;
        width = 0;
        height = 0;
        protocol = "";
        clearCrypto();
    }

    synchronized boolean active() { return running; }

    synchronized String version() { return protocol; }

    synchronized void receive(Packet packet) throws IOException {
        if (packet == null || packet.data() == null) throw new IOException("车机报文为空");
        int id = packet.id();
        byte[] data = decodeInbound(id, packet.data());
        if (packet.channel() == Wire.TOUCH) {
            if (running) input(id, data);
            return;
        }
        if (id == 0x18001) {
            negotiate(data);
            return;
        }
        if (!matched) return;
        switch (id) {
            case 0x18003, 0x18027 -> statistic(id, data);
            case 0x18007 -> videoInit(data);
            case 0x18009 -> videoStart();
            case 0x1800a -> {
                pauseVideo();
                host.status("车机已暂停");
            }
            case 0x1800b -> {
                if (configured && (!encryptionRequested || encryptionEnabled)) host.syncFrame();
            }
            case 0x1800c -> frameRate(data);
            case 0x1800e -> { if (running) host.button(127); }
            case 0x1801d -> { if (running) host.button(1); }
            case 0x1801f -> { if (running) host.button(11); }
            case 0x18020 -> { if (running) host.button(9); }
            case 0x18025 -> send(0x1001b, Wire.EMPTY);
            case 0x18048 -> challenge(data);
            case 0x1804a -> authenticationResult(data);
            case 0x18052 -> featureConfig(data);
            case 0x1806b -> rsaPublicKey(data);
            case 0x1806d -> encryptionReady(data);
            case 0x18055 -> {
                String code = Proto.string(data, 1);
                throw new IOException("车机报告错误 " + String.valueOf(code));
            }
            default -> { }
        }
    }

    private byte[] decodeInbound(int id, byte[] data) throws IOException {
        if (!encryptionEnabled || data.length == 0 || id == 0x1806b || id == 0x1806d) return data;
        try {
            return cipher.decrypt(data);
        } catch (IOException failed) {
            reset();
            throw new IOException("车机报文解密失败 " + Integer.toHexString(id), failed);
        }
    }

    private void negotiate(byte[] data) throws IOException {
        int[] fields = Proto.fields(data);
        int major = fields[1];
        int minor = fields[2];
        reset();
        matched = major >= 1 && major <= 4;
        send(0x10002, new Proto().number(1, matched ? 1 : 2).bytes());
        if (!matched) {
            host.status("不支持的协议版本 " + major);
            return;
        }
        protocol = "  v" + major + "." + Math.max(0, minor);
        host.status("CarLife" + protocol + " · 等待视频参数");
        send(0x1001b, Wire.EMPTY);
        send(0x10018, Wire.EMPTY);
        send(0x10004, new Proto().string(1, OS).string(4, BRAND)
                .string(14, MODEL).string(20, sdkText).number(21, sdk).bytes());
    }

    private void statistic(int id, byte[] data) throws IOException {
        String channel = Proto.string(data, 4);
        if (channel != null) {
            channelChecked = true;
            channelAdmitted = CarCrypto.legalChannel(channel);
            send(0x1004b, new Proto().number(1, channelAdmitted ? 1 : 0).bytes());
            if (!channelAdmitted) clearVideoMode();
            host.status(channelAdmitted ? "通道已准入 · 等待功能配置" : "车机通道未准入");
        }
        if (!initialRequestsSent) {
            initialRequestsSent = true;
            send(0x10051, Wire.EMPTY);
            modules();
        }
        if (id == 0x18003 && channel == null) host.status("已收到车机统计 · 等待功能配置");
    }

    private void challenge(byte[] data) throws IOException {
        String challenge = Proto.string(data, 1);
        String nonce = CarCrypto.nonce(challenge);
        if (nonce == null) {
            host.status("车机使用未支持的认证挑战");
            return;
        }
        String answer = CarCrypto.authAnswer(BRAND, MODEL, sdkText, nonce);
        send(0x10049, new Proto().string(1, answer).bytes());
        host.status("CarLife 认证应答已发送");
    }

    private void authenticationResult(byte[] data) throws IOException {
        authAccepted = Proto.bool(data, 1);
        if (!authAccepted) {
            host.status("车机未接受认证，继续等待明文协商");
            return;
        }
        host.status("CarLife 认证通过");
        maybeStartEncryption();
    }

    private void featureConfig(byte[] data) throws IOException {
        for (byte[] entry : Proto.messages(data, 2)) {
            String key = Proto.string(entry, 1);
            int value = Proto.integer(entry, 2);
            if (CONTENT_ENCRYPTION.equals(key)) {
                if (encryptionEnabled || handshakeStarted) continue;
                encryptionRequested = value == 1;
                host.status(encryptionRequested ? "车机要求内容加密 · 等待认证" : "车机使用明文内容");
                if (encryptionRequested) {
                    if (configured) delayedVideoInit = true;
                    if (running) {
                        running = false;
                        delayedVideoStart = true;
                    }
                    if (playing) {
                        playing = false;
                        delayedAudioStop = true;
                    }
                }
                maybeStartEncryption();
            }
        }
    }

    private void maybeStartEncryption() {
        if (!authAccepted || !encryptionRequested || handshakeStarted || encryptionEnabled) return;
        handshakeStarted = true;
        handshakeStage = WAIT_RSA_KEY;
        sendRaw(0x1006a, Wire.EMPTY);
        host.status("等待车机 RSA 公钥");
    }

    private void rsaPublicKey(byte[] data) throws IOException {
        if (!handshakeStarted || handshakeStage != WAIT_RSA_KEY) {
            host.status("收到 RSA 公钥，但当前未请求加密");
            return;
        }
        String encoded = Proto.string(data, 1);
        rsaKey = CarCrypto.parsePublicKey(encoded);
        byte[] seed = CarCrypto.newSeed();
        pendingCipher = new CarCrypto.ContentCipher(seed);
        sendRaw(0x1006c, new Proto().string(1, CarCrypto.encryptSeed(rsaKey, seed)).bytes());
        handshakeStage = WAIT_RSA_ACK;
        host.status("RSA 密钥交换已发送");
    }

    private void encryptionReady(byte[] data) throws IOException {
        if (!handshakeStarted || handshakeStage != WAIT_RSA_ACK || data.length != 0) {
            throw new IOException("车机 AES 握手顺序无效");
        }
        sendRaw(0x1006e, Wire.EMPTY);
        if (pendingCipher == null) throw new IOException("AES 密钥不存在");
        cipher = pendingCipher;
        pendingCipher = null;
        encryptionEnabled = true;
        handshakeStage = 0;
        host.status("CarLife 内容加密已启用");
        releaseDelayedMedia();
    }

    private void releaseDelayedMedia() throws IOException {
        if (delayedAudioStop) {
            send(0x30002, Wire.EMPTY);
            delayedAudioStop = false;
        }
        if (delayedVideoInit) {
            send(0x10008, new Proto().number(1, width).number(2, height).number(3, delayedRate).bytes());
            delayedVideoInit = false;
        }
        if (delayedFrameRate) {
            send(0x1000d, new Proto().number(1, delayedRate).bytes());
            delayedFrameRate = false;
        }
        if (delayedVideoStart) {
            delayedVideoStart = false;
            running = true;
            host.syncFrame();
            host.status("正在投屏");
        }
    }

    private void pauseVideo() {
        running = false;
        delayedVideoStart = false;
        stopAudio();
    }

    private void clearVideoMode() {
        pauseVideo();
        configured = false;
        delayedVideoInit = false;
        delayedFrameRate = false;
    }

    private void videoInit(byte[] data) throws IOException {
        ensureChannelAllowed();
        clearVideoMode();
        int[] mode = Proto.fields(data);
        width = mode[1];
        height = mode[2];
        int rate = clampRate(mode[3]);
        if (width < 480 || height < 240 || width > 4096 || height > 2160
                || (width | height) % 2 != 0) throw new IOException("不支持的画幅 " + width + "×" + height);
        if (!host.configure(width, height, rate)) throw new IOException("编码器拒绝该画幅");
        configured = true;
        delayedRate = rate;
        if (encryptionRequested && !encryptionEnabled) {
            delayedVideoInit = true;
            host.status("画幅已准备 · 等待内容加密");
            return;
        }
        send(0x10008, new Proto().number(1, width).number(2, height).number(3, rate).bytes());
        host.status(width + " × " + height + " · 等待车机开始");
    }

    private void videoStart() throws IOException {
        ensureChannelAllowed();
        if (!configured) throw new IOException("车机未初始化视频");
        if (encryptionRequested && !encryptionEnabled) {
            delayedVideoStart = true;
            host.status("等待内容加密后开始视频");
            return;
        }
        running = true;
        host.syncFrame();
        host.status("正在投屏");
    }

    private void frameRate(byte[] data) throws IOException {
        int rate = clampRate(Proto.fields(data)[1]);
        if (!configured || !host.configure(width, height, rate)) return;
        delayedRate = rate;
        if (encryptionRequested && !encryptionEnabled) {
            delayedFrameRate = true;
            return;
        }
        send(0x1000d, new Proto().number(1, rate).bytes());
        host.syncFrame();
    }

    private static int clampRate(int rate) {
        return rate <= 0 ? 30 : Math.min(60, rate);
    }

    private void ensureChannelAllowed() throws IOException {
        if (channelChecked && !channelAdmitted) throw new IOException("车机通道未准入");
    }

    private void modules() {
        Proto status = new Proto().number(1, 5);
        for (int module : new int[]{1, 2, 3, 4, 6}) {
            status.message(2, new Proto().number(1, module)
                    .number(2, module == 3 && playing ? 1 : 0).bytes());
        }
        try {
            send(0x10026, status.bytes());
        } catch (IOException failed) {
            reset();
            host.status("模块状态发送失败");
        }
    }

    private void input(int id, byte[] data) throws IOException {
        int[] fields = Proto.fields(data);
        if (id == 0x68008) {
            host.button(fields[1]);
        } else if (id == 0x68001 && fields[1] >= 0 && fields[2] >= 0 && fields[3] >= 0
                && ((fields[4] >= 0 && fields[5] >= 0) || (fields[4] < 0 && fields[5] < 0))) {
            host.touch(fields[1], fields[2], fields[3],
                    fields[4] >= 0 ? fields[4] : -1, fields[5] >= 0 ? fields[5] : -1);
        } else if (id >= 0x68002 && id <= 0x68007 && fields[1] >= 0 && fields[2] >= 0) {
            int action = switch (id) {
                case 0x68002 -> 0;
                case 0x68003 -> 1;
                case 0x68004 -> 2;
                case 0x68005 -> 10;
                case 0x68006 -> 11;
                default -> 12;
            };
            host.touch(action, fields[1], fields[2], -1, -1);
        }
    }

    synchronized void tick(long now) {
        if (running && now - lastHeartbeat >= 1000) {
            try {
                send(0x20002, Wire.EMPTY);
                lastHeartbeat = now;
            } catch (IOException failed) {
                reset();
                host.status("心跳发送失败");
            }
        }
    }

    synchronized void video(byte[] bytes, int stamp) {
        if (!running || bytes == null || bytes.length == 0) return;
        if (encryptionRequested && !encryptionEnabled) return;
        try {
            byte[] payload = bytes;
            if (encryptionEnabled) payload = cipher.encrypt(bytes);
            host.write(new Packet(0x20001, stamp, payload));
        } catch (IOException failed) {
            reset();
            host.status("视频加密失败");
        }
    }

    synchronized void audio(byte[] pcm, int stamp) {
        if (!running || pcm == null || pcm.length == 0) return;
        if (encryptionRequested && !encryptionEnabled) return;
        if (!playing) {
            try {
                send(0x30001, new Proto().number(1, 48000).number(2, 2).number(3, 16).bytes());
            } catch (IOException failed) {
                reset();
                host.status("音频初始化失败");
                return;
            }
            playing = true;
            modules();
        }
        host.write(new Packet(0x30006, stamp, pcm));
    }

    synchronized void stopAudio() {
        if (playing) {
            if (encryptionRequested && !encryptionEnabled) {
                playing = false;
                delayedAudioStop = true;
                return;
            }
            try {
                send(0x30002, Wire.EMPTY);
            } catch (IOException failed) {
                reset();
                host.status("音频停止失败");
                return;
            }
            playing = false;
            modules();
        }
    }
}
