package dev.carlive;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.RSAKeyGenParameterSpec;
import java.util.Base64;

import static org.junit.Assert.*;

public class AdbWirelessTest {
    @Test public void adbMessageRoundTripUsesLittleEndianHeaderAndUnsignedChecksum() throws Exception {
        AdbMessage original = new AdbMessage(AdbProtocol.A_CNXN, AdbProtocol.A_VERSION,
                AdbProtocol.A_MAXDATA, "host::");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        original.writeTo(new DataOutputStream(bytes));
        byte[] wire = bytes.toByteArray();

        assertEquals(AdbMessage.HEADER_LENGTH + 7, wire.length);
        ByteBuffer header = ByteBuffer.wrap(wire).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(AdbProtocol.A_CNXN, header.getInt());
        assertEquals(AdbProtocol.A_VERSION, header.getInt());
        assertEquals(AdbProtocol.A_MAXDATA, header.getInt());
        assertEquals(7, header.getInt());
        assertEquals(checksum("host::\0".getBytes(StandardCharsets.UTF_8)), header.getInt());
        assertEquals(~AdbProtocol.A_CNXN, header.getInt());

        AdbMessage parsed = AdbMessage.read(new DataInputStream(new ByteArrayInputStream(wire)));
        assertEquals(AdbProtocol.A_CNXN, parsed.command);
        assertEquals("host::\0", new String(parsed.data, StandardCharsets.UTF_8));
    }

    @Test public void adbMessageRejectsCorruptHeaders() throws Exception {
        byte[] valid = toBytes(new AdbMessage(AdbProtocol.A_CNXN, 1, 2, new byte[]{1, 2, 3}));
        byte[] badMagic = valid.clone();
        badMagic[20] ^= 0x01;
        assertThrows(IOException.class, () -> AdbMessage.read(
                new DataInputStream(new ByteArrayInputStream(badMagic))));

        byte[] badChecksum = valid.clone();
        badChecksum[16] ^= 0x01;
        assertThrows(IOException.class, () -> AdbMessage.read(
                new DataInputStream(new ByteArrayInputStream(badChecksum))));

        byte[] oversized = new byte[AdbMessage.HEADER_LENGTH];
        ByteBuffer header = ByteBuffer.wrap(oversized).order(ByteOrder.LITTLE_ENDIAN);
        header.putInt(AdbProtocol.A_CNXN);
        header.putInt(0);
        header.putInt(0);
        header.putInt(Integer.MAX_VALUE);
        header.putInt(0);
        header.putInt(~AdbProtocol.A_CNXN);
        assertThrows(IOException.class, () -> AdbMessage.read(
                new DataInputStream(new ByteArrayInputStream(oversized))));

        byte[] emptyWithChecksum = toBytes(new AdbMessage(AdbProtocol.A_CNXN, 0, 0, Wire.EMPTY));
        ByteBuffer.wrap(emptyWithChecksum).order(ByteOrder.LITTLE_ENDIAN).putInt(16, 1);
        assertThrows(IOException.class, () -> AdbMessage.read(
                new DataInputStream(new ByteArrayInputStream(emptyWithChecksum))));

        byte[] oversizedByProtocol = new byte[AdbMessage.HEADER_LENGTH];
        ByteBuffer protocolHeader = ByteBuffer.wrap(oversizedByProtocol)
                .order(ByteOrder.LITTLE_ENDIAN);
        protocolHeader.putInt(AdbProtocol.A_CNXN);
        protocolHeader.putInt(0);
        protocolHeader.putInt(0);
        protocolHeader.putInt(AdbMessage.MAX_PAYLOAD + 1);
        protocolHeader.putInt(0);
        protocolHeader.putInt(~AdbProtocol.A_CNXN);
        assertThrows(IOException.class, () -> AdbMessage.read(
                new DataInputStream(new ByteArrayInputStream(oversizedByProtocol))));
    }

    @Test public void adbMessageRejectsOversizedOutgoingPayload() {
        AdbMessage message = new AdbMessage(AdbProtocol.A_WRTE, 1, 2,
                new byte[AdbMessage.MAX_PAYLOAD + 1]);
        assertThrows(IOException.class, () -> message.writeTo(new DataOutputStream(
                new ByteArrayOutputStream())));
    }

    @Test public void embeddedLauncherProvidesRawAndComputerCommands() {
        String raw = EmbeddedLauncher.shellCommand();
        assertTrue(raw.startsWith("pkill -x carlive_panels"));
        assertTrue(raw.contains("APK=$(pm path dev.carlive"));
        assertTrue(raw.contains("CLASSPATH=\"$APK\" setsid /system/bin/app_process"));
        assertTrue(raw.contains("-Djava.class.path=\"$APK\""));
        assertTrue(raw.endsWith("</dev/null >/dev/null 2>&1 & sleep 1"));

        String computer = EmbeddedLauncher.command();
        assertTrue(computer.startsWith("adb shell \""));
        assertTrue(computer.contains("pkill -x carlive_panels"));
        assertTrue(computer.contains("APK=\\$(pm path dev.carlive"));
        assertTrue(computer.contains("CLASSPATH=\\\"\\$APK\\\""));
        assertTrue(computer.endsWith("2>&1 & sleep 1\""));
    }

    @Test public void adbPublicKeyMatchesAndroidStructLayout() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(new RSAKeyGenParameterSpec(2048, RSAKeyGenParameterSpec.F4));
        KeyPair pair = generator.generateKeyPair();
        RSAPublicKey key = (RSAPublicKey) pair.getPublic();
        byte[] encoded = AdbKey.adbEncodePublicKey(key, "carlive");
        int space = -1;
        for (int index = 0; index < encoded.length; index++) {
            if (encoded[index] == ' ') {
                space = index;
                break;
            }
        }
        assertTrue(space > 0);
        byte[] structure = Base64.getDecoder().decode(
                new String(encoded, 0, space, StandardCharsets.US_ASCII));
        assertEquals(524, structure.length);
        ByteBuffer buffer = ByteBuffer.wrap(structure).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(64, buffer.getInt());
        buffer.getInt();
        for (int index = 0; index < 128; index++) buffer.getInt();
        assertEquals(65537, buffer.getInt());
        assertEquals(" carlive\0", new String(encoded, space,
                encoded.length - space, StandardCharsets.UTF_8));
    }

    private static byte[] toBytes(AdbMessage message) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        message.writeTo(new DataOutputStream(bytes));
        return bytes.toByteArray();
    }

    private static int checksum(byte[] data) {
        int sum = 0;
        for (byte value : data) sum += value & 0xff;
        return sum;
    }
}
