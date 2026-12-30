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
import java.util.concurrent.atomic.AtomicBoolean;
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
    private final AtomicBoolean videoLost = new AtomicBoolean();
    private OutputStream accessory;
    private FileInputStream accessoryInput;
    private final Thread writer = new Thread(this::drain, "CarLife-write");
    private final AtomicInteger sendFailures = new AtomicInteger();
    private final AtomicInteger droppedVideo = new AtomicInteger();
    private record Pending(int generation, Wire.Packet packet) {}

    Cable(Listener listener) { this.listener = listener; }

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
                new Thread(() -> read(input, 0, null), "CarLife-AOA").start();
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

    String channels() {
        int connected = 0;
        for (int index = 1; index <= 6; index++) if (clients.get(index) != null) connected++;
        return connected + "/6 通道";
    }

    synchronized void suspend() {
        if (clients.get(Wire.CMD) != null || accessory != null) reset(generation.get(), "USB 已断开");
        else disconnectClients();
    }

    private void accept(int channel) {
        while (!closed) {
            Socket socket = null;
            try {
                socket = servers[channel].accept();
                if (closed) {
                    socket.close();
                    continue;
                }
                socket.setTcpNoDelay(true);
                Socket previous = clients.getAndSet(channel, socket);
                if (previous != null && previous != socket) quietlyClose(previous);
                try {
                    listener.opened(channel);
                    try {
                        try (Socket connection = socket; DataInputStream input = new DataInputStream(
                                new BufferedInputStream(connection.getInputStream()))) {
                            read(input, channel, connection);
                        }
                    } finally {
                        clients.compareAndSet(channel, socket, null);
                    }
                } finally {
                    clients.compareAndSet(channel, socket, null);
                    quietlyClose(socket);
                }
            } catch (IOException error) {
                quietlyClose(socket);
                if (closed || servers[channel].isClosed()) break;
                try { Thread.sleep(50); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); break; }
            } catch (RuntimeException error) {
                quietlyClose(socket);
                if (closed || servers[channel].isClosed()) break;
                try { Thread.sleep(50); } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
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
        } catch (IOException | RuntimeException error) {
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
        int channel = packet == null ? -1 : packet.channel();
        if (channel < Wire.CMD || channel > Wire.TOUCH) {
            sendFailures.incrementAndGet();
            return false;
        }
        if (closed || (accessory == null && clients.get(channel) == null)) return false;
        if (!packet.fits(accessory != null)) {
            if (channel == Wire.VIDEO) {
                droppedVideo.incrementAndGet();
                videoLost.set(true);
            } else {
                sendFailures.incrementAndGet();
            }
            return false;
        }
        if (channel == Wire.VIDEO && (out.remainingCapacity() < 6 || !packet.fits(accessory != null))) {
            droppedVideo.incrementAndGet();
            videoLost.set(true);
            return false;
        }
        if (out.offer(new Pending(generation.get(), packet))) return true;
        sendFailures.incrementAndGet();
        if (channel == Wire.CMD) reset(generation.get(), "车机接收超时");
        return false;
    }

    boolean needSync() {
        return videoLost.get() && out.size() <= 4 && videoLost.compareAndSet(true, false);
    }

    int droppedVideo() { return droppedVideo.get(); }

    int sendFailures() { return sendFailures.get(); }

    int queued() { return out.size(); }

    private void fail(int epoch, String reason) {
        sendFailures.incrementAndGet();
        reset(epoch, reason);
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
                } catch (IOException | RuntimeException error) {
                    if (accessory != null || packet.channel() == Wire.CMD) fail(next.generation(), "车机写入失败");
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
        quietlyClose(accessory);
        accessory = null;
        quietlyClose(accessoryInput);
        accessoryInput = null;
    }
}
