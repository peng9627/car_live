package dev.carlive;

import dev.carlive.Wire.Packet;
import dev.carlive.Wire.Proto;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.*;

public class ProtocolBoundaryTest {
    @Test public void wireRejectsUnknownChannelsAndMismatchedPacketIds() {
        assertThrows(IOException.class, () -> Wire.read(new DataInputStream(
                new ByteArrayInputStream(new byte[8])), 7));

        byte[] mismatched = new Packet(0x20001, 0, Wire.EMPTY).encode(false);
        assertThrows(IOException.class, () -> Wire.read(new DataInputStream(
                new ByteArrayInputStream(mismatched)), Wire.CMD));
    }

    @Test public void protobufRejectsInvalidUtf8AndVarintOverflow() {
        byte[] invalidUtf8 = {10, 1, (byte) 0xff};
        assertThrows(IOException.class, () -> Proto.string(invalidUtf8, 1));

        byte[] overflow = {8, (byte) 0x80, (byte) 0x80, (byte) 0x80,
                (byte) 0x80, 0x10};
        assertThrows(IOException.class, () -> Proto.fields(overflow));
    }

    @Test public void protobufIgnoresUnknownFieldsWhenReadingKnownValues() throws Exception {
        byte[] data = new Proto().number(1, 9)
                .string(2, "Car Live")
                .number(99, 42)
                .bytes();

        assertEquals(9, Proto.integer(data, 1));
        assertEquals("Car Live", Proto.string(data, 2));
    }

    @Test public void cryptoAcceptsOnlySupportedChallengesAndChannels() {
        assertEquals("nonce", CarCrypto.nonce("2.0;nonce"));
        assertNull(CarCrypto.nonce(null));
        assertNull(CarCrypto.nonce("1.0;nonce"));
        assertNull(CarCrypto.nonce("2.0;"));
        assertNull(CarCrypto.nonce("2.0;nonce;extra"));

        assertTrue(CarCrypto.legalChannel("20772104"));
        assertFalse(CarCrypto.legalChannel(null));
        assertFalse(CarCrypto.legalChannel("20000000"));
        assertFalse(CarCrypto.legalChannel("2077210x"));
        assertFalse(CarCrypto.legalChannel("2077210"));
    }

    @Test public void contentCipherRejectsBadPaddingAndClearsKey() throws Exception {
        CarCrypto.ContentCipher cipher = new CarCrypto.ContentCipher(
                "0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
        byte[] encrypted = cipher.encrypt("hello".getBytes(StandardCharsets.UTF_8));
        assertArrayEquals("hello".getBytes(StandardCharsets.UTF_8), cipher.decrypt(encrypted));

        encrypted[encrypted.length - 1] ^= 1;
        assertThrows(IOException.class, () -> cipher.decrypt(encrypted));
        cipher.clear();
        assertThrows(IOException.class, () -> cipher.decrypt(new byte[16]));
    }
}
