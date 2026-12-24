package dev.carlive;

import java.io.IOException;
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

    private final Host host;
    private boolean matched, configured;
    private volatile boolean running;
    private long lastHeartbeat;
    private int width, height;
    private boolean playing;
    private String protocol = "";
    private final int sdk;

    CarSession(Host host, int sdk) {
        this.host = host;
        this.sdk = sdk;
    }

    private void send(int id, byte[] data) { host.write(new Packet(id, 0, data)); }

    void reset() {
        running = false;
        configured = matched = playing = false;
        protocol = "";
        lastHeartbeat = 0;
    }

    boolean active() { return running; }
    String version() { return protocol; }

    void receive(Packet packet) throws IOException {
        int id = packet.id();
        byte[] data = packet.data();
        if (id == 0x18001) {
            int[] version = Proto.fields(data);
            reset();
            matched = version[1] == 1 || version[1] == 2;
            send(0x10002, new Proto().number(1, matched ? 1 : 2).bytes());
            if (!matched) {
                host.status("不支持的协议版本 " + version[1]);
                return;
            }
            protocol = "  v" + version[1] + "." + Math.max(0, version[2]);
            host.status("CarLife" + protocol + " · 等待视频参数");
            send(0x1001b, Wire.EMPTY);
            send(0x10004, new Proto().string(1, "Android").string(4, "Car Live")
                    .string(14, "Car Live").string(20, String.valueOf(sdk)).number(21, sdk).bytes());
            return;
        }
        if (!matched) return;
        if (packet.channel() == Wire.TOUCH) {
            if (running) input(id, data);
            return;
        }
        switch (id) {
            case 0x18003, 0x18027 -> {
                send(0x10051, Wire.EMPTY);
                modules();
            }
            case 0x18007 -> {
                stopAudio();
                running = configured = false;
                int[] mode = Proto.fields(data);
                width = mode[1];
                height = mode[2];
                int rate = clampRate(mode[3]);
                if (width < 480 || height < 240 || width > 4096 || height > 2160
                        || (width | height) % 2 != 0) throw new IOException("不支持的画幅 " + width + "×" + height);
                configured = host.configure(width, height, rate);
                if (!configured) throw new IOException("编码器拒绝该画幅");
                send(0x10008, new Proto().number(1, width).number(2, height).number(3, rate).bytes());
                host.status(width + " × " + height + " · 等待车机开始");
            }
            case 0x18009 -> {
                if (!configured) throw new IOException("车机未初始化视频");
                running = true;
                host.syncFrame();
                host.status("正在投屏");
            }
            case 0x1800a -> {
                running = false;
                stopAudio();
                host.status("车机已暂停");
            }
            case 0x1800b -> {
                if (configured) host.syncFrame();
            }
            case 0x1800c -> {
                int rate = clampRate(Proto.fields(data)[1]);
                if (configured && host.configure(width, height, rate)) {
                    send(0x1000d, new Proto().number(1, rate).bytes());
                    host.syncFrame();
                }
            }
            case 0x1800e -> { if (running) host.button(127); }
            case 0x1801d -> { if (running) host.button(1); }
            case 0x1801f -> { if (running) host.button(11); }
            case 0x18020 -> { if (running) host.button(9); }
            case 0x18025 -> send(0x1001b, Wire.EMPTY);
            case 0x18048, 0x1804a, 0x1806b, 0x1806d -> {
                reset();
                throw new IOException("车机要求专用认证或加密，当前无法接入");
            }
            case 0x18055 -> throw new IOException("车机报告错误 " + Proto.fields(data)[1]);
            default -> { }
        }
    }

    private static int clampRate(int rate) {
        return rate <= 0 ? 30 : Math.min(60, rate);
    }

    private void modules() {
        Proto status = new Proto().number(1, 5);
        for (int module : new int[]{1, 2, 3, 4, 6}) {
            status.message(2, new Proto().number(1, module)
                    .number(2, module == 3 && playing ? 1 : 0).bytes());
        }
        send(0x10026, status.bytes());
    }

    private void input(int id, byte[] data) throws IOException {
        int[] fields = Proto.fields(data);
        if (id == 0x68008) {
            host.button(fields[1]);
        } else if (id == 0x68001 && fields[1] >= 0 && fields[2] >= 0 && fields[3] >= 0) {
            host.touch(fields[1], fields[2], fields[3], fields[4], fields[5]);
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

    void tick(long now) {
        if (running && now - lastHeartbeat >= 1000) {
            send(0x20002, Wire.EMPTY);
            lastHeartbeat = now;
        }
    }

    void video(byte[] bytes, int stamp) {
        if (running) host.write(new Packet(0x20001, stamp, bytes));
    }

    void audio(byte[] pcm, int stamp) {
        if (!running) return;
        if (!playing) {
            send(0x30001, new Proto().number(1, 48000).number(2, 2).number(3, 16).bytes());
            playing = true;
            modules();
        }
        host.write(new Packet(0x30006, stamp, pcm));
    }

    void stopAudio() {
        if (playing) {
            send(0x30002, Wire.EMPTY);
            playing = false;
            modules();
        }
    }
}
