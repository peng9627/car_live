package dev.carlive;

import dev.carlive.Wire.Packet;
import dev.carlive.Wire.Proto;
import org.junit.BeforeClass;
import org.junit.Test;

import java.io.IOException;
import java.security.KeyPairGenerator;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import static org.junit.Assert.*;

public class SessionOrderingTest implements CarSession.Host {
    private static String publicKey;
    private final CarSession session = new CarSession(this, 34);
    private final List<Integer> sent = new ArrayList<>();
    private int syncs;
    private int buttons;

    @Override public void write(Packet packet) { sent.add(packet.id()); }
    @Override public void status(String message) { }
    @Override public boolean configure(int width, int height, int fps) { return true; }
    @Override public void syncFrame() { syncs++; }
    @Override public void touch(int action, int firstX, int firstY, int secondX, int secondY) { }
    @Override public void button(int code) { buttons++; }

    private void receive(int id, Proto data) throws IOException {
        session.receive(new Packet(id, 0, data.bytes()));
    }

    private void start(boolean defer) throws IOException {
        receive(0x18001, new Proto().number(1, 4).number(2, 1));
        if (defer) {
            receive(0x1804a, new Proto().number(1, 1));
            receive(0x18052, new Proto().message(2,
                    new Proto().string(1, "CONTENT_ENCRYPTION").number(2, 1).bytes()));
        }
        receive(0x18007, new Proto().number(1, 1280).number(2, 720).number(3, 30));
        receive(0x18009, new Proto());
        assertEquals(!defer, session.active());
    }

    @BeforeClass public static void prepareReceiverKey() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        publicKey = Base64.getEncoder().encodeToString(generator.generateKeyPair().getPublic().getEncoded());
    }

    private void finishHandshake() throws IOException {
        receive(0x1806b, new Proto().string(1, publicKey));
        receive(0x1806d, new Proto());
        assertTrue(sent.contains(0x1006e));
    }

    @Test public void pauseCancelsDeferredStartUntilExplicitResume() throws Exception {
        start(true);
        receive(0x1800a, new Proto());
        finishHandshake();
        assertTrue(sent.contains(0x10008));
        assertFalse(session.active());
        assertEquals(0, syncs);
        receive(0x18009, new Proto());
        assertTrue(session.active());
        assertEquals(1, syncs);
    }

    @Test public void newModeCancelsPreviousDeferredStartAndRate() throws Exception {
        start(true);
        receive(0x1800c, new Proto().number(1, 25));
        receive(0x18007, new Proto().number(1, 800).number(2, 480).number(3, 30));
        finishHandshake();
        assertTrue(sent.contains(0x10008));
        assertFalse(sent.contains(0x1000d));
        assertFalse(session.active());
    }

    @Test public void lateChannelRejectionStopsMediaAndControls() throws Exception {
        start(false);
        session.audio(new byte[4], 1);
        receive(0x18027, new Proto().string(4, "20000000"));
        assertFalse(session.active());
        assertTrue(sent.contains(0x30002));
        int count = sent.size();
        session.video(new byte[8], 2);
        session.audio(new byte[4], 2);
        receive(0x68008, new Proto().number(1, 14));
        assertEquals(0, buttons);
        assertEquals(count, sent.size());
        assertThrows(IOException.class, () -> receive(0x18009, new Proto()));
    }

    @Test public void lateChannelRejectionCancelsDeferredMode() throws Exception {
        start(true);
        receive(0x18027, new Proto().string(4, "20000000"));
        finishHandshake();
        assertFalse(sent.contains(0x10008));
        assertFalse(session.active());
    }

    @Test public void unknownLongStatisticsDoNotInterruptKnownValues() throws Exception {
        // 未使用的第 6 字段按 protobuf uint64 最大值编码，后面紧跟要读取的数字与文本。
        byte[] data = {48, -1, -1, -1, -1, -1, -1, -1, -1, -1, 1, 8, 4, 34, 1, 65};
        assertEquals(4, Proto.integer(data, 1));
        assertEquals(4, Proto.fields(data)[1]);
        assertEquals("A", Proto.string(data, 4));
        assertArrayEquals(new byte[]{65}, Proto.messages(data, 4).get(0));
        data[10] = 2;
        assertThrows(IOException.class, () -> Proto.string(data, 4));
        assertThrows(IOException.class, () -> Proto.fields(new byte[]{48, -1}));
    }
}
