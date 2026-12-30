package dev.carlive;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

final class AdbMessage {
    static final int HEADER_LENGTH = 24;
    static final int MAX_PAYLOAD = AdbProtocol.A_MAXDATA;

    final int command;
    final int arg0;
    final int arg1;
    final int dataLength;
    final int checksum;
    final int magic;
    final byte[] data;

    AdbMessage(int command, int arg0, int arg1, byte[] data) {
        this.command = command;
        this.arg0 = arg0;
        this.arg1 = arg1;
        this.data = data == null ? new byte[0] : data;
        this.dataLength = this.data.length;
        this.checksum = checksum(this.data);
        this.magic = ~command;
    }

    AdbMessage(int command, int arg0, int arg1, String text) {
        this(command, arg0, arg1, (text + "\0").getBytes(StandardCharsets.UTF_8));
    }

    private AdbMessage(int command, int arg0, int arg1, int dataLength,
                       int checksum, int magic, byte[] data) {
        this.command = command;
        this.arg0 = arg0;
        this.arg1 = arg1;
        this.dataLength = dataLength;
        this.checksum = checksum;
        this.magic = magic;
        this.data = data;
    }

    static AdbMessage read(DataInputStream input) throws IOException {
        byte[] header = new byte[HEADER_LENGTH];
        input.readFully(header);
        ByteBuffer buffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
        int command = buffer.getInt();
        int arg0 = buffer.getInt();
        int arg1 = buffer.getInt();
        int length = buffer.getInt();
        int checksum = buffer.getInt();
        int magic = buffer.getInt();
        if (length < 0 || length > MAX_PAYLOAD) {
            throw new IOException("ADB 消息长度无效: " + length);
        }
        byte[] data = new byte[length];
        try {
            input.readFully(data);
            AdbMessage message = new AdbMessage(command, arg0, arg1, length, checksum, magic, data);
            message.validate();
            return message;
        } catch (IOException failure) {
            Arrays.fill(data, (byte) 0);
            throw failure;
        }
    }

    void writeTo(DataOutputStream output) throws IOException {
        if (dataLength > MAX_PAYLOAD) {
            throw new IOException("ADB 消息长度无效: " + dataLength);
        }
        ByteBuffer header = ByteBuffer.allocate(HEADER_LENGTH).order(ByteOrder.LITTLE_ENDIAN);
        header.putInt(command);
        header.putInt(arg0);
        header.putInt(arg1);
        header.putInt(dataLength);
        header.putInt(checksum);
        header.putInt(magic);
        output.write(header.array());
        if (data.length > 0) output.write(data);
        output.flush();
    }

    void validate() throws IOException {
        if (magic != ~command) throw new IOException("ADB 消息 magic 不匹配");
        if (dataLength != data.length) throw new IOException("ADB 消息长度不匹配");
        if (checksum != checksum(data)) {
            throw new IOException("ADB 消息校验和不匹配");
        }
    }

    private static int checksum(byte[] data) {
        if (data == null) return 0;
        int sum = 0;
        for (byte value : data) sum += value & 0xff;
        return sum;
    }
}
