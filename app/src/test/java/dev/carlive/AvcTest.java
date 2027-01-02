package dev.carlive;

import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.*;

public class AvcTest {
    private static byte[] config(int width) {
        return new byte[]{1, 66, 0, 30, (byte) (0xfc | (width - 1)), (byte) 0xe1,
                0, 4, 0x67, 66, 0, 30, 1, 0, 2, 0x68, 7};
    }

    @Test public void normalizesAvcConfigurationForDecoderAndWire() {
        Avc avc = new Avc();
        assertTrue(avc.configure(config(2)));
        assertArrayEquals(new byte[]{0,0,0,1,0x67,66,0,30}, avc.sps());
        assertArrayEquals(new byte[]{0,0,0,1,0x68,7}, avc.pps());
        assertArrayEquals(new byte[]{0,0,0,1,0x67,66,0,30,0,0,0,1,0x68,7}, avc.headers());
        assertFalse(avc.configure(config(2)));
        assertFalse(avc.configure(avc.headers().clone()));
    }

    @Test public void multipleParameterSetsAndSeparateUpdates() {
        Avc avc = new Avc();
        assertTrue(avc.configure(new byte[]{0,0,1,0x67,1,0,0,0,1,0x67,2}));
        assertTrue(avc.configure(new byte[]{0x68,7}));
        assertArrayEquals(new byte[]{0,0,0,1,0x67,1,0,0,0,1,0x67,2,0,0,0,1,0x68,7}, avc.headers());
        assertTrue(avc.configure(new byte[]{0,0,0,2,0x68,8}));
        assertArrayEquals(new byte[]{0,0,0,1,0x68,8}, avc.pps());
        assertArrayEquals(new byte[]{0,0,0,1,0x67,1,0,0,0,1,0x67,2}, avc.sps());
    }

    @Test public void declaredWidthHandlesOneTwoOrFourByteLengths() {
        byte[] expected = {0,0,0,1,0x09,16,0,0,0,1,0x65,30};
        Avc avc = new Avc();
        avc.configure(config(1));
        assertArrayEquals(expected, avc.frame(new byte[]{2,0x09,16,2,0x65,30}));
        avc.configure(config(2));
        assertArrayEquals(expected, avc.frame(new byte[]{0,2,0x09,16,0,2,0x65,30}));
        avc.configure(config(4));
        assertArrayEquals(expected, avc.frame(new byte[]{0,0,0,2,0x09,16,0,0,0,2,0x65,30}));
        assertArrayEquals(expected, avc.frame(expected.clone()));
        assertTrue(Avc.isIdr(expected));
    }

    @Test public void lengthThatLooksLikeStartCodeRespectsDeclaredFraming() {
        // 00 00 01 65 可表示长度 357，也可表示带三字节起始码的 IDR。
        byte[] ambiguous = new byte[4 + 357];
        Arrays.fill(ambiguous, (byte) 42);
        ambiguous[0] = ambiguous[1] = 0;
        ambiguous[2] = 1;
        ambiguous[3] = 0x65;
        ambiguous[4] = 0x41;
        assertArrayEquals(ambiguous, Avc.annexB(ambiguous.clone()));
        Avc avc = new Avc();
        avc.configure(config(4));
        byte[] normalized = avc.frame(ambiguous.clone());
        assertArrayEquals(new byte[]{0,0,0,1,0x41}, Arrays.copyOf(normalized, 5));
        assertFalse(Avc.isIdr(normalized));
        Avc inferred = new Avc();
        inferred.frame(new byte[]{0,0,0,2,0x41,3});
        assertArrayEquals(normalized, inferred.frame(ambiguous.clone()));
    }

    @Test public void fourByteLengthWithInvalidAnnexHeaderIsUnambiguous() {
        byte[] packet = new byte[4 + 256];
        packet[2] = 1;
        packet[4] = 0x65;
        assertArrayEquals(new byte[]{0,0,0,1,0x65}, Arrays.copyOf(Avc.annexB(packet), 5));
    }

    @Test public void recognizesIdrBehindMetadataAndPreservesPaddedAnnexB() {
        byte[] frame = {0,0,0,0,1,0x67,66,0,0,1,0x68,2,0,0,1,6,1,0,0,3,1,0,0,1,0x65,14};
        byte[] copy = frame.clone();
        assertSame(frame, Avc.annexB(frame));
        assertArrayEquals(copy, frame);
        assertTrue(Avc.isIdr(frame));
        assertFalse(Avc.isIdr(new byte[]{0,0,1,0x41,0,0,3,1,0x65}));
        assertArrayEquals(new byte[]{0,0,0,1,0x65,14}, Avc.annexB(new byte[]{0x65,14}));
    }

    @Test public void rejectsTruncatedRecordsWithoutOverwritingLastConfiguration() {
        Avc avc = new Avc();
        avc.configure(config(1));
        byte[] headers = avc.headers().clone();
        byte[] changed = config(4);
        changed[11] = 32;
        for (int i = 0; i < changed.length; i++) {
            assertFalse(avc.configure(Arrays.copyOf(changed, i)));
        }
        assertFalse(avc.configure(config(3)));
        changed[15] = 0x67;
        assertFalse(avc.configure(changed));
        assertArrayEquals(headers, avc.headers());
        assertArrayEquals(new byte[]{0,0,0,1,0x65,30}, avc.frame(new byte[]{2,0x65,30}));
    }

    @Test public void neverRewritesPartOfAMalformedFrame() {
        byte[] data = {0,0,0,2,0x65,14,0,0,0,3,0x41,7};
        byte[] copy = data.clone();
        assertEquals(0, Avc.annexB(data).length);
        assertArrayEquals(copy, data);
        assertEquals(0, Avc.annexB(new byte[]{0,0,0,0}).length);
        assertEquals(0, Avc.annexB(new byte[]{(byte) 255,(byte) 255,(byte) 255,(byte) 255,0x65}).length);
    }

    @Test public void previewWaitsForAQueuedKeyAndThrottlesRequestsAfterDrops() {
        VideoPipe.PreviewSync sync = new VideoPipe.PreviewSync();
        sync.dropped();
        assertTrue(sync.request(0));
        assertFalse(sync.accepts(false));
        assertTrue(sync.accepts(true));
        sync.clearPreview();
        assertTrue(sync.accepts(false));
        sync.dropped();
        assertFalse(sync.accepts(false));
        assertFalse(sync.request(200));
        assertEquals(50L, sync.delay(200));
        assertTrue(sync.request(250));
        assertTrue(sync.accepts(true));
        sync.dropped();
        assertFalse(sync.accepts(false));
        assertTrue(sync.request(1000));
        sync.clearPreview();
        assertFalse(sync.waiting());
        assertTrue(sync.accepts(false));
    }

    @Test public void previewRecoveryCannotCancelPendingCarRequest() {
        VideoPipe.PreviewSync sync = new VideoPipe.PreviewSync();
        sync.dropped();
        assertTrue(sync.request(0));
        sync.requestForCar();
        assertFalse(sync.request(100));
        sync.requestForCar();
        assertFalse(sync.request(230));
        sync.clearPreview();
        assertTrue(sync.pending());
        assertEquals(20, sync.delay(230));
        assertTrue(sync.request(250));
        assertFalse(sync.pending());
        assertFalse(sync.request(500));
    }
}
