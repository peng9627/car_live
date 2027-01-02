package dev.carlive;

import dev.carlive.Wire.Packet;
import org.junit.After;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.*;

public class CableTest implements Cable.Listener {
    private static final Packet INIT = new Packet(0x30001, 0, new byte[]{8, 1});
    private static final Packet PCM = new Packet(0x30006, 1, new byte[4]);
    private static final Packet STOP = new Packet(0x30002, 0, Wire.EMPTY);
    private final Cable cable = new Cable(this);
    private int disconnects;

    private static final class Receiver extends Socket {
        final ByteArrayOutputStream received = new ByteArrayOutputStream();
        @Override public OutputStream getOutputStream() { return received; }
    }

    @Override public void opened(int channel) { }
    @Override public void receive(Packet packet, int generation) { }
    @Override public void disconnected(String reason) { disconnects++; }
    @After public void close() { cable.close(); }

    @Test public void replacedMediaSocketNeverReceivesOldData() throws Exception {
        Receiver first = new Receiver();
        int epoch = cable.register(Wire.MEDIA, first);
        assertTrue(cable.send(INIT, epoch));
        assertTrue(cable.send(PCM, epoch));
        first.close();
        assertFalse(cable.mediaConnected());

        Receiver second = new Receiver();
        assertEquals(epoch, cable.register(Wire.MEDIA, second));
        assertEquals(0, cable.queueStats().mediaBytes());
        assertEquals(0, cable.queueStats().packets());
        assertTrue(cable.mediaConnected());
        assertFalse(cable.send(PCM, epoch));
        assertFalse(cable.send(STOP, epoch));
        assertTrue(cable.send(INIT, epoch));
        while (cable.queued() > 0) cable.writeNext();
        assertArrayEquals(INIT.encode(false), second.received.toByteArray());
        assertTrue(cable.send(PCM, epoch));
    }

    @Test public void oldGenerationCannotEnqueueAfterReconnect() throws Exception {
        int old = cable.register(Wire.CMD, new Receiver());
        cable.register(Wire.MEDIA, new Receiver());
        assertTrue(cable.send(INIT, old));
        cable.suspend();
        assertEquals(1, disconnects);
        assertFalse(cable.mediaConnected());
        assertEquals(0, cable.queued());
        int current = cable.register(Wire.MEDIA, new Receiver());
        assertNotEquals(old, current);
        assertEquals(cable.generation(), current);
        assertFalse(cable.send(INIT, old));
        assertTrue(cable.send(INIT, current));
        cable.reset(old, "旧连接断开");
        assertTrue(cable.mediaConnected());
        assertEquals(1, cable.queued());
    }

    @Test public void pcmBacklogLeavesRoomForControlAndMediaRestart() throws Exception {
        int epoch = cable.register(Wire.CMD, new Receiver());
        cable.register(Wire.MEDIA, new Receiver());
        assertTrue(cable.send(INIT, epoch));
        for (int index = 0; index < 64; index++) cable.send(PCM, epoch);
        assertFalse(cable.send(PCM, epoch));
        assertTrue(cable.send(STOP, epoch));
        assertTrue(cable.send(new Packet(0x10026, 0, Wire.EMPTY), epoch));
        assertTrue(cable.send(INIT, epoch));
        assertEquals(0, disconnects);
        assertTrue(cable.current(epoch));
    }

    @Test public void queueSnapshotCountsFrameHeadersAndWaitWithoutCountingCommandsAsMedia() throws Exception {
        AtomicLong timeMs = new AtomicLong(10);
        try (Cable link = new Cable(this, () -> TimeUnit.MILLISECONDS.toNanos(timeMs.get()))) {
            int epoch = link.register(Wire.CMD, new Receiver());
            link.register(Wire.MEDIA, new Receiver());
            link.register(Wire.VIDEO, new Receiver());
            assertTrue(link.send(new Packet(0x10026, 0, Wire.EMPTY), epoch));
            timeMs.set(20);
            assertTrue(link.send(INIT, epoch));
            assertTrue(link.send(PCM, epoch));
            Packet video = new Packet(0x20001, 2, new byte[4000]);
            assertTrue(link.send(video, epoch));
            long bytes = INIT.encode(false).length + PCM.encode(false).length + video.encode(false).length;
            timeMs.set(35);
            assertEquals(new Cable.QueueStats(4, bytes, 25, 25), link.queueStats());
            link.writeNext();
            assertEquals(new Cable.QueueStats(3, bytes, 15, 25), link.queueStats());
            timeMs.set(120);
            while (link.queued() > 0) link.writeNext();
            assertEquals(new Cable.QueueStats(0, 0, 0, 100), link.queueStats());
            assertTrue(link.send(video, epoch));
            link.reset(epoch, "断线");
            assertEquals(new Cable.QueueStats(0, 0, 0, 0), link.queueStats());
        }
    }

    @Test public void droppedVideoDoesNotInflateQueuedBytes() throws Exception {
        int epoch = cable.register(Wire.VIDEO, new Receiver());
        Packet video = new Packet(0x20001, 123, new byte[1024]);
        for (int n = 0; n < 64; n++) cable.send(video, epoch);
        assertTrue(cable.droppedVideo() > 0);
        assertEquals((64 - cable.droppedVideo()) * video.encode(false).length,
                cable.queueStats().mediaBytes());
    }

    @Test public void closePreventsLateSocketRegistration() {
        cable.close();
        assertThrows(IOException.class, () -> cable.register(Wire.MEDIA, new Receiver()));
        assertFalse(cable.mediaConnected());
    }

    @Test public void stalledWriteIsInterruptedByServicePulse() throws Exception {
        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        Socket video = new Socket() {
            @Override public OutputStream getOutputStream() {
                return new OutputStream() {
                    @Override public void write(int value) throws IOException {
                        writing.countDown();
                        try {
                            if (!closed.await(5, TimeUnit.SECONDS)) throw new IOException("写入未能中断");
                        } catch (InterruptedException interrupted) {
                            throw new IOException(interrupted);
                        }
                    }
                };
            }
            @Override public void close() throws IOException {
                super.close();
                closed.countDown();
            }
        };
        int epoch = cable.register(Wire.VIDEO, video);
        assertTrue(cable.send(new Packet(0x20001, 1, new byte[4]), epoch));
        Thread writer = new Thread(() -> {
            try { cable.writeNext(); }
            catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        });
        writer.start();
        try {
            assertTrue(writing.await(5, TimeUnit.SECONDS));
            assertEquals(0, cable.queueStats().mediaBytes());
            cable.checkWriteTimeout(System.nanoTime());
            assertTrue(cable.current(epoch));
            cable.checkWriteTimeout(System.nanoTime() + TimeUnit.SECONDS.toNanos(11));
            assertFalse(cable.current(epoch));
            assertTrue(video.isClosed());
            assertEquals(1, disconnects);
            assertEquals(1, cable.sendFailures());
        } finally {
            cable.close();
            writer.join(5000);
        }
        assertFalse(writer.isAlive());
    }
}
