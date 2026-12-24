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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;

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
    private final ArrayBlockingQueue<Pending> out = new ArrayBlockingQueue<>(32);
    private volatile boolean closed;
    private volatile boolean videoLost;
    private OutputStream accessory;
    private final Thread writer = new Thread(this::drain, "CarLife-write");
    private record Pending(int generation, Wire.Packet packet) {}

    Cable(Listener listener) { this.listener = listener; }

    void start(FileDescriptor usb) throws IOException {
        if (usb != null) {
            accessory = new FileOutputStream(usb);
            DataInputStream input = new DataInputStream(new BufferedInputStream(new FileInputStream(usb), 65536));
            new Thread(() -> read(input, 0, null), "CarLife-AOA").start();
        } else {
            try {
                for (int channel = 1; channel <= 6; channel++) {
                    ServerSocket server = servers[channel] = new ServerSocket();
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
        writer.start();
    }

    boolean current(int epoch) { return !closed && generation.get() == epoch; }

    String channels() {
        int connected = 0;
        for (int index = 1; index <= 6; index++) if (clients.get(index) != null) connected++;
        return connected + "/6 通道";
    }

    synchronized void suspend() {
        if (clients.get(Wire.CMD) != null) reset(generation.get(), "USB 已断开");
        else disconnectClients();
    }

    private void accept(int channel) {
        while (!closed) {
            try {
                Socket socket = servers[channel].accept();
                if (closed || !clients.compareAndSet(channel, null, socket)) {
                    socket.close();
                    continue;
                }
                socket.setTcpNoDelay(true);
                listener.opened(channel);
                try (socket; DataInputStream input = new DataInputStream(
                        new BufferedInputStream(socket.getInputStream()))) {
                    read(input, channel, socket);
                } finally {
                    clients.compareAndSet(channel, socket, null);
                }
            } catch (IOException error) {
                if (!closed && servers[channel].isClosed()) break;
            }
        }
    }

    private void read(DataInputStream input, int channel, Socket owner) {
        int epoch = generation.get();
        try {
            while (current(epoch)) {
                Wire.Packet packet = Wire.read(input, channel);
                if (channel == 0 || channel == Wire.CMD || channel == Wire.TOUCH) {
                    listener.receive(packet, epoch);
                }
            }
        } catch (IOException error) {
            if (channel <= Wire.CMD && (owner == null || clients.get(channel) == owner)) {
                reset(epoch, "连接断开");
            }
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
        for (int index = 1; index <= 6; index++) quietlyClose(clients.getAndSet(index, null));
    }

    boolean send(Wire.Packet packet) {
        if (closed || (accessory == null && clients.get(packet.channel()) == null)) return false;
        if (packet.channel() == Wire.VIDEO && (out.remainingCapacity() < 6
                || packet.data().length > Wire.MAX_PACKET - 12)) {
            videoLost = true;
            return false;
        }
        if (out.offer(new Pending(generation.get(), packet))) return true;
        if (packet.channel() == Wire.CMD) reset(generation.get(), "车机接收超时");
        return false;
    }

    boolean needSync() {
        if (!videoLost || out.size() > 4) return false;
        videoLost = false;
        return true;
    }

    private void drain() {
        while (!closed) {
            try {
                Pending next = out.take();
                Wire.Packet packet = next.packet();
                Socket client = clients.get(packet.channel());
                if (!current(next.generation())) continue;
                try {
                    if (accessory != null) {
                        byte[] data = packet.encode(true);
                        for (int at = 0; at < data.length; at += 16384) {
                            accessory.write(data, at, Math.min(16384, data.length - at));
                        }
                    } else if (client != null) {
                        client.getOutputStream().write(packet.encode(false));
                    }
                } catch (IOException error) {
                    if (accessory != null || packet.channel() == Wire.CMD) reset(next.generation(), "车机写入失败");
                    else quietlyClose(client);
                }
            } catch (InterruptedException interrupted) {
                return;
            }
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
    }
}
