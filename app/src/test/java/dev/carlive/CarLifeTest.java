package dev.carlive;

import dev.carlive.Wire.Packet;
import dev.carlive.Wire.Proto;

import org.junit.Test;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.ArrayList;
import java.util.List;
import java.util.Base64;

import javax.crypto.Cipher;

import static org.junit.Assert.*;

public class CarLifeTest implements CarSession.Host {
    private final List<Packet> output = new ArrayList<>();
    private final CarSession session = new CarSession(this, 34);
    private int sync, key, events;
    private int[] last;
    private boolean canConfigure = true;

    @Override public void write(Packet packet) { output.add(packet); }
    @Override public void status(String status) { }
    @Override public void button(int code) { key = code; }
    @Override public void syncFrame() { sync++; }
    @Override public boolean configure(int width, int height, int fps) { return canConfigure; }

    @Override public void touch(int action, int firstX, int firstY, int secondX, int secondY) {
        events++;
        last = new int[]{action, firstX, firstY, secondX, secondY};
    }

    private void send(int message, int... values) throws IOException {
        Proto proto = new Proto();
        for (int index = 0; index < values.length; index++) proto.number(index + 1, values[index]);
        session.receive(new Packet(message, 0, proto.bytes()));
    }

    private void start() throws IOException {
        send(0x18001, 1, 0);
        send(0x18007, 1280, 720, 30);
        send(0x18009);
    }

    private Packet latest() { return output.get(output.size() - 1); }

    private Packet packet(int id) {
        for (int index = output.size() - 1; index >= 0; index--) {
            if (output.get(index).id() == id) return output.get(index);
        }
        return null;
    }

    private static Packet read(int channel, byte[] bytes) throws IOException {
        return Wire.read(new DataInputStream(new ByteArrayInputStream(bytes) {
            @Override public synchronized int read(byte[] data, int offset, int length) {
                return super.read(data, offset, Math.min(2, length));
            }
        }), channel);
    }

    @Test public void usbHeaderMatchesReceiver() throws Exception {
        byte[] golden = {0,0,0,1, 0,0,0,12, 0,4,0,0, 0,1,(byte)128,1, 8,1,16,0};
        Packet packet = read(0, golden);
        assertEquals(0x18001, packet.id());
        assertArrayEquals(golden, packet.encode(true));
        assertArrayEquals(new byte[]{0,4,0,0,0,1,(byte)128,1,8,1,16,0}, packet.encode(false));
    }

    @Test public void streamHasIndependentClockAndLength() throws Exception {
        byte[] frame = {0,0,0,1,103,77,0,30};
        for (boolean aoa : new boolean[]{false, true}) {
            Packet video = new Packet(0x20001, 550, frame);
            Packet result = read(aoa ? 0 : 2, video.encode(aoa));
            assertEquals(550, result.timestamp());
            assertArrayEquals(frame, result.data());
        }
    }

    @Test public void invalidAndTruncatedMessagesAreRejected() {
        assertThrows(IOException.class, () -> read(0, new byte[]{0,0,0,1,-1,-1,-1,-1}));
        assertThrows(IOException.class, () -> read(1, new byte[]{0,1,0,0,0,1,0,1}));
        assertThrows(IOException.class, () -> read(1, new Packet(0x68001, 0, Wire.EMPTY).encode(false)));
        assertThrows(IOException.class, () -> Proto.fields(new byte[]{8, -1, -1, -1, -1, -1, 0}));
        assertThrows(IOException.class, () -> Proto.fields(new byte[]{18, 12, 1}));
    }

    @Test public void negotiationRequiresSupportedVersionAndValidGeometry() throws Exception {
        send(0x68008, 15);
        assertEquals(0, key);
        send(0x18001, 5, 0);
        assertArrayEquals(new byte[]{8,2}, latest().data());
        send(0x18009);
        assertFalse(session.active());
        send(0x18001, 2, 0);
        assertThrows(IOException.class, () -> send(0x18009));
        assertThrows(IOException.class, () -> send(0x18007, 601, 300, 30));
        assertThrows(IOException.class, () -> send(0x18007, 6000, 300, 30));
        canConfigure = false;
        assertThrows(IOException.class, () -> send(0x18007, 800, 480, 30));
        assertFalse(session.active());
    }

    @Test public void videoPausesResumesAndRequestsSync() throws Exception {
        start();
        assertEquals(0x10008, latest().id());
        assertArrayEquals(new byte[]{8,(byte)128,10,16,(byte)208,5,24,30}, latest().data());
        session.video(new byte[]{1}, 3);
        assertEquals(0x20001, latest().id());
        send(0x1800a);
        session.tick(1000);
        session.video(new byte[]{2}, 4);
        assertEquals(3, latest().timestamp());
        send(0x18009);
        send(0x1800b);
        assertEquals(3, sync);
        session.tick(2200);
        assertEquals(0x20002, latest().id());
        send(0x1800c, 120);
        assertArrayEquals(new byte[]{8,60}, latest().data());
        session.reset();
        assertFalse(session.active());
    }

    @Test public void authChallengeAndResultKeepSessionAlive() throws Exception {
        start();
        session.receive(new Packet(0x18048, 0,
                new Proto().string(1, "2.0;test-nonce").bytes()));
        Packet answer = latest();
        assertEquals(0x10049, answer.id());
        assertEquals(CarCrypto.authAnswer("Car Live", "Car Live", "34", "test-nonce"),
                Proto.string(answer.data(), 1));
        send(0x1804a, 1);
        session.video(new byte[]{1}, 3);
        assertEquals(0x20001, latest().id());
        send(0x1804a, 0);
        assertTrue(session.active());
        session.receive(new Packet(0x18048, 0,
                new Proto().string(1, "legacy-rsa-challenge").bytes()));
        assertTrue(session.active());
        assertEquals(0x20001, latest().id());
    }

    @Test public void deviceInfoUsesTheSameIdentityAsAuthentication() throws Exception {
        send(0x18001, 2, 0);
        Packet info = packet(0x10004);
        assertNotNull(info);
        assertEquals("Android", Proto.string(info.data(), 1));
        assertEquals("Car Live", Proto.string(info.data(), 4));
        assertEquals("Car Live", Proto.string(info.data(), 14));
        assertEquals("34", Proto.string(info.data(), 20));
        assertEquals(34, Proto.integer(info.data(), 21));
        session.receive(new Packet(0x18048, 0,
                new Proto().string(1, "2.0;same-values").bytes()));
        assertEquals(CarCrypto.authAnswer(Proto.string(info.data(), 4), Proto.string(info.data(), 14),
                Proto.string(info.data(), 20), "same-values"),
                Proto.string(latest().data(), 1));
    }

    @Test public void channelAdmissionAndInitialRequestsAreSentOnce() throws Exception {
        send(0x18001, 3, 2);
        session.receive(new Packet(0x18027, 0,
                new Proto().string(4, "20772104").bytes()));
        assertEquals(0x10026, latest().id());
        assertTrue(Proto.bool(output.get(output.size() - 3).data(), 1));
        int count = output.size();
        session.receive(new Packet(0x18027, 0,
                new Proto().string(4, "20772104").bytes()));
        assertEquals(count + 1, output.size());
        assertEquals(0x1004b, latest().id());
    }

    @Test public void rejectedChannelCannotStartVideo() throws Exception {
        send(0x18001, 1, 0);
        session.receive(new Packet(0x18027, 0,
                new Proto().string(4, "20000000").bytes()));
        assertThrows(IOException.class, () -> send(0x18007, 1280, 720, 30));
        assertFalse(session.active());
    }

    @Test public void encryptionFeatureWaitsForAuthenticationAndParsesNestedEntries() throws Exception {
        send(0x18001, 4, 1);
        Proto feature = new Proto().number(1, 2)
                .message(2, new Proto().string(1, "MULTI_TOUCH").number(2, 1).bytes())
                .message(2, new Proto().string(1, "CONTENT_ENCRYPTION").number(2, 1).bytes());
        session.receive(new Packet(0x18052, 0, feature.bytes()));
        assertFalse(output.stream().anyMatch(packet -> packet.id() == 0x1006a));
        send(0x1804a, 1);
        assertEquals(0x1006a, latest().id());
        assertEquals(0, latest().data().length);
    }

    private CarCrypto.ContentCipher enableEncryptionWithVideo() throws Exception {
        send(0x18001, 4, 1);
        send(0x1804a, 1);
        Proto feature = new Proto().number(1, 1)
                .message(2, new Proto().string(1, "CONTENT_ENCRYPTION").number(2, 1).bytes());
        session.receive(new Packet(0x18052, 0, feature.bytes()));
        send(0x18007, 1280, 720, 30);
        send(0x18009);
        assertFalse(session.active());
        assertNull(packet(0x10008));

        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair pair = generator.generateKeyPair();
        String publicKey = Base64.getEncoder().encodeToString(pair.getPublic().getEncoded());
        session.receive(new Packet(0x1806b, 0, new Proto().string(1, publicKey).bytes()));
        Packet seedPacket = latest();
        assertEquals(0x1006c, seedPacket.id());
        String encryptedSeed = Proto.string(seedPacket.data(), 1);
        Cipher rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        rsa.init(Cipher.DECRYPT_MODE, pair.getPrivate());
        byte[] seed = rsa.doFinal(Base64.getDecoder().decode(encryptedSeed));
        CarCrypto.ContentCipher content = new CarCrypto.ContentCipher(seed);
        session.receive(new Packet(0x1806d, 0, Wire.EMPTY));
        assertTrue(session.active());
        return content;
    }

    @Test public void rsaAesHandshakeEncryptsMediaAndKeepsPcmRaw() throws Exception {
        CarCrypto.ContentCipher content = enableEncryptionWithVideo();
        int ready = -1;
        for (int index = 0; index < output.size(); index++) {
            if (output.get(index).id() == 0x1006e) ready = index;
        }
        assertTrue(ready >= 0);
        assertEquals(0x10008, output.get(ready + 1).id());
        assertArrayEquals(new byte[]{8, (byte) 128, 10, 16, (byte) 208, 5, 24, 30},
                content.decrypt(output.get(ready + 1).data()));

        session.video(new byte[]{1, 2, 3}, 9);
        assertArrayEquals(new byte[]{1, 2, 3}, content.decrypt(latest().data()));

        byte[] pcm = {4, 5, 6, 7, 8};
        session.audio(pcm, 10);
        Packet mediaInit = packet(0x30001);
        assertNotNull(mediaInit);
        assertArrayEquals(new int[]{-1, 48000, 2, 16, -1, -1},
                Proto.fields(content.decrypt(mediaInit.data())));
        assertEquals(0x30006, latest().id());
        assertArrayEquals(pcm, latest().data());
    }

    @Test public void invalidEncryptedInboundClearsSession() throws Exception {
        enableEncryptionWithVideo();
        IOException failure = assertThrows(IOException.class,
                () -> session.receive(new Packet(0x18048, 0, new byte[]{1, 2, 3})));
        assertTrue(failure.getMessage().contains("解密失败"));
        assertFalse(session.active());
        assertTrue(session.version().isEmpty());
        session.video(new byte[]{1}, 1);
        assertEquals(0x10008, packet(0x10008).id());
    }

    @Test public void controlsOnlyAffectActiveSession() throws Exception {
        start();
        send(0x68001, 261, 101, 202, 201, 305);
        assertArrayEquals(new int[]{261,101,202,201,305}, last);
        send(0x68005, 120, 500);
        assertArrayEquals(new int[]{10,120,500,-1,-1}, last);
        send(0x68008, 14);
        assertEquals(14, key);
        send(0x1800a);
        send(0x68001, 0, 0, 0);
        send(0x68008, 31);
        assertEquals(2, events);
        assertEquals(14, key);
    }

    @Test public void partialSecondTouchIsIgnored() throws Exception {
        start();
        send(0x68001, 0, 100, 200, 300);
        assertEquals(0, events);
    }

    @Test public void pcmIsAnnouncedBeforeDataAndOnReconnect() throws Exception {
        start();
        int count = output.size();
        session.audio(new byte[32], 88);
        assertEquals(0x30001, output.get(count).id());
        int[] format = Proto.fields(output.get(count).data());
        assertArrayEquals(new int[]{-1,48000,2,16,-1,-1}, format);
        assertEquals(0x30006, latest().id());
        assertEquals(88, latest().timestamp());
        session.stopAudio();
        assertEquals(0x30002, output.get(output.size() - 2).id());
        session.reset();
        start();
        count = output.size();
        session.audio(new byte[32], 100);
        assertEquals(0x30001, output.get(count).id());
    }

    @Test public void phonePortraitCoverCropsAndMapsCenter() {
        assertArrayEquals(new float[]{25.3125f, 1200}, Geometry.mirror(30, 360, 1280, 720, 1080, 2400), .01f);
        assertArrayEquals(new float[]{540,1200}, Geometry.mirror(640,360,1280,720,1080,2400), .01f);
        assertArrayEquals(new float[]{0,896.25f}, Geometry.mirror(0, 0, 1280, 720, 1080, 2400), .01f);
        assertNull(Geometry.mirror(0, 0, 1280, 720, 0, 0));
        assertNull(Geometry.mirror(10, 10, 0, 0, 1080, 2400));
        assertNull(Geometry.mirror(Float.NaN, 10, 1280, 720, 1080, 2400));
        assertNull(Geometry.mirror(1280, 360, 1280, 720, 1080, 2400));
        assertFalse(Geometry.fit(0, 2400, 1280, 720).map(1, 1, new float[2]));
        assertEquals(1919, Geometry.scaled(10000, 1920, true), 0);
        assertEquals(959.5, Geometry.scaled(5000, 1920, true), .01);
    }

    @Test public void splitUsesFullDesktopUnderFloatingControls() {
        assertEquals(768, Geometry.split(1280, 60));
        assertEquals(640, Geometry.split(1280, 50));
        assertEquals(480, Geometry.split(800, 60));
        assertEquals(960, Geometry.split(1921, 50));
    }

    @Test public void mirrorCaptureKeepsPhoneAspectWithinEncodeLimit() {
        assertArrayEquals(new int[]{864, 1920}, Geometry.captureSize(1080, 2400, 1920));
        assertArrayEquals(new int[]{1920, 864}, Geometry.captureSize(2400, 1080, 1920));
        assertArrayEquals(new int[]{720, 1600}, Geometry.captureSize(720, 1600, 1920));
        assertArrayEquals(new int[]{0, 0}, Geometry.captureSize(0, 2400, 1920));
        assertArrayEquals(new int[]{0, 0}, Geometry.captureSize(1080, 2400, 0));
    }

    @Test public void landscapePhoneCoverFillsCarFrame() {
        Geometry.Cover cover = Geometry.cover(2400, 1080, 1280, 720);
        assertEquals(2f / 3f, cover.scale, .0001f);
        assertEquals(-160f, cover.offsetX, .01f);
        assertEquals(0f, cover.offsetY, .01f);
        float[] point = new float[2];
        assertTrue(cover.map(640, 360, point));
        assertEquals(1200f, point[0], .01f);
        assertEquals(540f, point[1], .01f);
        assertTrue(cover.map(0, 0, point));
        assertEquals(240f, point[0], .01f);
        assertEquals(0f, point[1], .01f);
        assertTrue(cover.map(1279, 719, point));
        assertEquals(2158.5f, point[0], .01f);
        assertEquals(1078.5f, point[1], .01f);
    }

    @Test public void fitPreservesAspectRatioAndCentersLetterbox() {
        Geometry.Fit wide = Geometry.fit(1080, 2400, 1280, 720);
        assertEquals(0.3f, wide.scale, .0001f);
        assertEquals(478f, wide.offsetX, .01f);
        assertEquals(0f, wide.offsetY, .01f);
        float[] point = new float[2];
        assertTrue(wide.map(478, 0, point));
        assertEquals(0f, point[0], .01f);
        assertEquals(0f, point[1], .01f);
        assertTrue(wide.map(801.99f, 719.99f, point));
        assertEquals(1079.97f, point[0], .05f);
        assertEquals(2399.97f, point[1], .05f);
        assertFalse(wide.map(477.9f, 0, point));
        assertFalse(wide.map(802.1f, 0, point));

        Geometry.Fit landscape = Geometry.fit(1920, 720, 800, 480);
        assertEquals(0.4167f, landscape.scale, .0002f);
        assertEquals(0f, landscape.offsetX, .01f);
        assertEquals(90f, landscape.offsetY, .01f);
        assertFalse(landscape.map(0, 89.9f, point));
        assertTrue(landscape.map(0, 90, point));
        assertEquals(0f, point[1], .01f);
    }

    @Test public void wireRejectsUnencodablePacketsBeforeQueueing() {
        assertTrue(new Packet(0x10001, 0, Wire.EMPTY).fits(false));
        assertTrue(new Packet(0x20001, 0, new byte[1024]).fits(true));
        assertFalse(new Packet(0x10001, 0, new byte[65536]).fits(false));
        assertFalse(new Packet(0x20001, 0, new byte[Wire.MAX_PACKET]).fits(true));
        assertFalse(new Packet(0x00001, 0, Wire.EMPTY).fits(false));
        assertFalse(new Packet(0x80001, 0, Wire.EMPTY).fits(false));
        assertFalse(new Packet(0x10001, 0, null).fits(false));
        assertThrows(IllegalArgumentException.class,
                () -> new Packet(0x10001, 0, new byte[65536]).encode(false));
        assertEquals(16, new Packet(0x10001, 0, Wire.EMPTY).encodedSize(true));
        assertEquals(20, new Packet(0x20001, 0, Wire.EMPTY).encodedSize(true));
        assertEquals(12, new Packet(0x20001, 0, Wire.EMPTY).encodedSize(false));
    }

    @Test public void pauseClosesMediaBeforeNextStream() throws Exception {
        start();
        session.audio(new byte[64], 400);
        send(0x1800a);
        assertEquals(0x30002, output.get(output.size() - 2).id());
        int afterPause = output.size();
        session.audio(new byte[64], 410);
        assertEquals(afterPause, output.size());
        send(0x18009);
        session.audio(new byte[64], 430);
        assertEquals(0x30001, output.get(afterPause).id());
        assertEquals(0x30006, latest().id());
    }

    @Test public void versionAndModeFollowTheCurrentConnection() throws Exception {
        start();
        assertTrue(session.version().contains("1.0"));
        send(0x1801d);
        assertEquals(1, key);
        send(0x1801f);
        assertEquals(11, key);
        session.reset();
        assertTrue(session.version().isEmpty());
        send(0x18020);
        assertEquals(11, key);
    }

    @Test public void avcLengthPrefixesAreConverted() {
        byte[] frame = {0,0,0,2,103,3,0,0,0,2,104,5};
        byte[] expected = {0,0,0,1,103,3,0,0,0,1,104,5};
        assertArrayEquals(expected, Avc.annexB(frame));
        assertArrayEquals(expected, Avc.annexB(expected));
    }
}
