package dev.carlive;

import java.io.BufferedInputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.LongSupplier;

final class Cable implements Closeable {
    interface Listener {
        void receive(Wire.Packet packet, int generation);
        void disconnected(String reason);
        void opened(int channel);
    }

    private final ServerSocket[] servers = new ServerSocket[7];
    private final AtomicReferenceArray<Socket> clients = new AtomicReferenceArray<>(7);
    private final AtomicInteger generation = new AtomicInteger();
    private final Listener listener;
    private final LongSupplier clock;
    private final ArrayBlockingQueue<Pending> out = new ArrayBlockingQueue<>(32);
    private volatile boolean closed;
    private final AtomicBoolean videoLost = new AtomicBoolean();
    private volatile OutputStream accessory;
    private FileInputStream accessoryInput;
    private boolean mediaStarted;
    private volatile long writeStartedNanos;
    private long peakWaitNanos;
    private final Thread writer = new Thread(this::drain, "CarLife-write");
    private final AtomicInteger sendFailures = new AtomicInteger();
    private final AtomicInteger droppedVideo = new AtomicInteger();
    private record Pending(int generation, Socket client, Wire.Packet packet, long queuedAt) {}
    record QueueStats(int packets, long mediaBytes, long oldestMillis, long peakMillis) {}

    Cable(Listener listener) { this(listener, System::nanoTime); }

    Cable(Listener listener, LongSupplier clock) {
        this.listener = listener;
        this.clock = clock;
    }

    void start(FileDescriptor usb) throws IOException {
        if (usb != null) {
            FileOutputStream output = null;
            FileInputStream inputStream = null;
            try {
                output = new FileOutputStream(usb);
                inputStream = new FileInputStream(usb);
                DataInputStream input = new DataInputStream(new BufferedInputStream(inputStream, 65536));
                accessory = output;
                accessoryInput = inputStream;
                int epoch = generation.get();
                new Thread(() -> read(input, 0, epoch), "CarLife-AOA").start();
            } catch (RuntimeException failed) {
                quietlyClose(output);
                quietlyClose(inputStream);
                throw failed;
            }
        } else {
            try {
                for (int channel = 1; channel <= 6; channel++) {
                    ServerSocket server = new ServerSocket();
                    servers[channel] = server;
                    server.setReuseAddress(true);
                    server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), Wire.PORTS[channel]), 1);
                }
            } catch (IOException error) {
                close();
                throw new IOException("端口占用，请退出其他 CarLife 客户端", error);
            }
            for (int index = 1; index <= 6; index++) {
                int channel = index;
                new Thread(() -> accept(channel), "CarLife-" + channel).start();
            }
        }
        try {
            writer.start();
        } catch (RuntimeException failed) {
            close();
            throw failed;
        }
    }

    boolean current(int epoch) { return !closed && generation.get() == epoch; }

    int generation() { return generation.get(); }

    boolean mediaConnected() {
        Socket media = clients.get(Wire.MEDIA);
        return !closed && (accessory != null || (media != null && !media.isClosed()));
    }

    String channels() {
        int connected = 0;
        for (int index = 1; index <= 6; index++) if (clients.get(index) != null) connected++;
        return connected + "/6 通道";
    }

    synchronized void suspend() {
        if (clients.get(Wire.CMD) != null || accessory != null) reset(generation.get(), "USB 已断开");
        else {
            generation.incrementAndGet();
            disconnectClients();
        }
    }

    private void accept(int channel) {
        while (!closed) {
            try (Socket socket = servers[channel].accept();
                 DataInputStream input = new DataInputStream(new BufferedInputStream(socket.getInputStream()))) {
                socket.setTcpNoDelay(true);
                try {
                    int epoch = register(channel, socket);
                    read(input, channel, epoch);
                } finally {
                    unregister(channel, socket);
                }
            } catch (IOException | RuntimeException error) {
                if (closed || servers[channel].isClosed()) break;
                try { Thread.sleep(50); } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    synchronized int register(int channel, Socket socket) throws IOException {
        if (closed) throw new IOException("连接已关闭");
        int epoch = generation.get();
        Socket previous = clients.getAndSet(channel, socket);
        if (previous != null && previous != socket) out.removeIf(item -> item.client() == previous);
        if (channel == Wire.MEDIA) mediaStarted = false;
        listener.opened(channel);
        return epoch;
    }

    private synchronized void unregister(int channel, Socket socket) {
        if (clients.compareAndSet(channel, socket, null)) out.removeIf(item -> item.client() == socket);
    }

    private void read(DataInputStream input, int channel, int epoch) {
        try {
            while (current(epoch)) {
                Wire.Packet packet = Wire.read(input, channel);
                if (channel == 0 || channel == Wire.CMD || channel == Wire.TOUCH) {
                    listener.receive(packet, epoch);
                }
            }
        } catch (IOException | RuntimeException error) {
            if (channel <= Wire.CMD) reset(epoch, "连接断开");
        }
    }

    synchronized void reset(int epoch, String reason) {
        if (!current(epoch)) return;
        generation.incrementAndGet();
        disconnectClients();
        listener.disconnected(reason);
    }

    private void disconnectClients() {
        out.clear();
        writeStartedNanos = 0;
        peakWaitNanos = 0;
        mediaStarted = false;
        videoLost.set(false);
        for (int index = 1; index <= 6; index++) quietlyClose(clients.getAndSet(index, null));
    }

    // 所有通道共用一个写线程。由服务心跳检查，写线程本身可能正阻塞在系统调用中。
    synchronized void checkWriteTimeout(long nowNanos) {
        long started = writeStartedNanos;
        if (started != 0 && nowNanos - started >= TimeUnit.SECONDS.toNanos(10)) {
            fail(generation.get(), "车机接收超时");
        }
    }

    synchronized boolean send(Wire.Packet packet, int epoch) {
        if (!current(epoch)) return false;
        int channel = packet == null ? -1 : packet.channel();
        if (channel < Wire.CMD || channel > Wire.TOUCH) {
            sendFailures.incrementAndGet();
            return false;
        }
        Socket client = clients.get(channel);
        if (accessory == null && (client == null || client.isClosed())) return false;
        boolean pcm = packet.id() == 0x30006;
        if ((pcm || packet.id() == 0x30002) && !mediaStarted) return false;
        // 音视频共用发送队列，给协商命令和音频格式、停止消息保留空间。
        if (!packet.fits(accessory != null)
                || ((channel == Wire.VIDEO || pcm) && out.remainingCapacity() < 6)) {
            if (channel == Wire.VIDEO) {
                droppedVideo.incrementAndGet();
                videoLost.set(true);
            } else {
                sendFailures.incrementAndGet();
            }
            return false;
        }
        if (out.offer(new Pending(epoch, client, packet, clock.getAsLong()))) {
            if (packet.id() == 0x30001) mediaStarted = true;
            if (packet.id() == 0x30002) mediaStarted = false;
            return true;
        }
        sendFailures.incrementAndGet();
        if (channel == Wire.CMD || channel == Wire.MEDIA) reset(epoch, "车机接收超时");
        return false;
    }

    boolean needSync() {
        return videoLost.get() && out.size() <= 4 && videoLost.compareAndSet(true, false);
    }

    int droppedVideo() { return droppedVideo.get(); }

    int sendFailures() { return sendFailures.get(); }

    int queued() { return out.size(); }

    // 用同一份快照计算队列长度、音视频报文长度（含协议头）和队首等待时间，排除正在写入的包。
    synchronized QueueStats queueStats() {
        Pending[] pending = out.toArray(new Pending[0]);
        long bytes = 0;
        for (Pending item : pending) {
            Wire.Packet packet = item.packet();
            if (packet.channel() == Wire.VIDEO || packet.channel() == Wire.MEDIA) {
                bytes += packet.encodedSize(item.client() == null);
            }
        }
        long oldest = pending.length == 0 ? 0 : clock.getAsLong() - pending[0].queuedAt();
        peakWaitNanos = Math.max(peakWaitNanos, oldest);
        return new QueueStats(pending.length, bytes, TimeUnit.NANOSECONDS.toMillis(oldest),
                TimeUnit.NANOSECONDS.toMillis(peakWaitNanos));
    }

    String queueSummary() {
        QueueStats stats = queueStats();
        return "队列 " + stats.packets() + " 包 · 音视频待发 " + stats.mediaBytes()
                + " B · 队首 " + stats.oldestMillis() + " ms · 峰值 " + stats.peakMillis() + " ms";
    }

    private void fail(int epoch, String reason) {
        sendFailures.incrementAndGet();
        reset(epoch, reason);
    }

    private void drain() {
        while (!closed) {
            try {
                writeNext();
            } catch (InterruptedException interrupted) {
                return;
            }
        }
    }

    void writeNext() throws InterruptedException {
        Pending next = out.take();
        Wire.Packet packet = next.packet();
        Socket client = next.client();
        synchronized (this) {
            if (!current(next.generation()) || clients.get(packet.channel()) != client) return;
            writeStartedNanos = clock.getAsLong();
            peakWaitNanos = Math.max(peakWaitNanos, writeStartedNanos - next.queuedAt());
        }
        OutputStream usb = accessory;
        try {
            if (usb != null) {
                byte[] data = packet.encode(true);
                for (int at = 0; at < data.length; at += 16384) {
                    if (!current(next.generation())) return;
                    usb.write(data, at, Math.min(16384, data.length - at));
                }
            } else if (client != null) {
                client.getOutputStream().write(packet.encode(false));
            }
        } catch (IOException | RuntimeException error) {
            if (!current(next.generation())) return;
            if (usb != null || packet.channel() == Wire.CMD) fail(next.generation(), "车机写入失败");
            else {
                sendFailures.incrementAndGet();
                quietlyClose(client);
            }
        } finally {
            writeStartedNanos = 0;
        }
    }

    private static void quietlyClose(Closeable item) {
        if (item == null) return;
        try { item.close(); } catch (IOException ignored) { }
    }

    @Override public synchronized void close() {
        closed = true;
        writer.interrupt();
        for (ServerSocket server : servers) quietlyClose(server);
        disconnectClients();
        quietlyClose(accessory);
        accessory = null;
        quietlyClose(accessoryInput);
        accessoryInput = null;
    }
}
