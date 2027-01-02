package dev.carlive;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

final class Wire {
    static final int CMD = 1, VIDEO = 2, MEDIA = 3, TTS = 4, VOICE = 5, TOUCH = 6;
    static final int[] PORTS = {0, 7240, 8240, 9240, 9241, 9242, 9340};
    static final byte[] EMPTY = new byte[0];
    static final int MAX_PACKET = 4 * 1024 * 1024;

    record Packet(int id, int timestamp, byte[] data) {
        int channel() { return id >>> 16; }

        int encodedSize(boolean accessory) {
            return headerSize(channel()) + data.length + (accessory ? 8 : 0);
        }

        boolean fits(boolean accessory) {
            int channel = channel();
            if (channel < 1 || channel > 7 || data == null) return false;
            int header = headerSize(channel);
            return data.length <= MAX_PACKET - header
                    && (header != 8 || data.length <= 65535)
                    && (!accessory || encodedSize(true) <= MAX_PACKET);
        }

        byte[] encode(boolean accessory) {
            int channel = channel();
            if (data == null) throw new IllegalArgumentException("帧内容为空");
            int header = headerSize(channel);
            if (channel < 1 || channel > 7 || !fits(accessory)) {
                throw new IllegalArgumentException("帧超长");
            }
            int size = header + data.length;
            ByteBuffer out = ByteBuffer.allocate(size + (accessory ? 8 : 0));
            if (accessory) out.putInt(channel).putInt(size);
            if (header == 8) out.putShort((short) data.length).putShort((short) 0);
            else out.putInt(data.length).putInt(timestamp);
            return out.putInt(id).put(data).array();
        }
    }

    private static int headerSize(int channel) {
        return channel == CMD || channel == TOUCH ? 8 : 12;
    }

    static Packet read(DataInputStream input, int channel) throws IOException {
        boolean accessory = channel == 0;
        if (accessory) channel = input.readInt();
        if (channel < 1 || channel > 7) throw new IOException("未知通道");
        int header = headerSize(channel);
        int outer = accessory ? input.readInt() : 0;
        if (accessory && (outer < header || outer > MAX_PACKET)) throw new IOException("USB 长度无效");
        int length = header == 8 ? input.readUnsignedShort() : input.readInt();
        int stamp = header == 8 ? input.readUnsignedShort() : input.readInt();
        int id = input.readInt();
        if ((id >>> 16) != channel || length < 0 || length > MAX_PACKET - header
                || (accessory && length + header != outer)
                || (header == 8 && length > 65535)) throw new IOException("通道或长度无效");
        byte[] data = new byte[length];
        input.readFully(data);
        return new Packet(id, stamp, data);
    }

    static final class Proto {
        private final ByteArrayOutputStream output = new ByteArrayOutputStream();

        private void varint(int value) {
            while ((value & ~127) != 0) {
                output.write((value & 127) | 128);
                value >>>= 7;
            }
            output.write(value);
        }

        Proto number(int field, int value) {
            varint(field << 3);
            varint(value);
            return this;
        }

        Proto string(int field, String value) {
            return message(field, value.getBytes(StandardCharsets.UTF_8));
        }

        Proto message(int field, byte[] value) {
            varint((field << 3) | 2);
            varint(value.length);
            output.write(value, 0, value.length);
            return this;
        }

        byte[] bytes() { return output.toByteArray(); }

        private static int next(ByteBuffer buffer) throws IOException {
            int value = 0;
            for (int shift = 0; shift < 35 && buffer.hasRemaining(); shift += 7) {
                int part = buffer.get() & 255;
                if (shift == 28 && part > 15) throw new IOException("字段溢出");
                value |= (part & 127) << shift;
                if ((part & 128) == 0) return value;
            }
            throw new IOException("字段被截断");
        }

        private static void skip(ByteBuffer buffer, int length) throws IOException {
            if (length < 0 || length > buffer.remaining()) throw new IOException("字段长度无效");
            buffer.position(buffer.position() + length);
        }

        // 未使用的整数字段可能是 64 位，标签、长度和已知数值仍按 32 位校验。
        private static void skipVarint(ByteBuffer buffer) throws IOException {
            for (int index = 0; index < 10 && buffer.hasRemaining(); index++) {
                int part = buffer.get() & 255;
                if (index == 9 && part > 1) throw new IOException("字段溢出");
                if ((part & 128) == 0) return;
            }
            throw new IOException("字段被截断");
        }

        static int[] fields(byte[] data) throws IOException {
            int[] fields = {-1, -1, -1, -1, -1, -1};
            ByteBuffer buffer = ByteBuffer.wrap(data);
            while (buffer.hasRemaining()) {
                int tag = next(buffer);
                int field = tag >>> 3;
                if (field == 0) throw new IOException("无效字段");
                if ((tag & 7) == 0) {
                    if (field < fields.length) fields[field] = next(buffer);
                    else skipVarint(buffer);
                    continue;
                }
                switch (tag & 7) {
                    case 1 -> skip(buffer, 8);
                    case 2 -> skip(buffer, next(buffer));
                    case 5 -> skip(buffer, 4);
                    default -> throw new IOException("未知字段类型");
                }
            }
            return fields;
        }

        static int integer(byte[] data, int target) throws IOException {
            int result = -1;
            ByteBuffer buffer = ByteBuffer.wrap(data);
            while (buffer.hasRemaining()) {
                int tag = next(buffer);
                int field = tag >>> 3;
                if (field == 0) throw new IOException("无效字段");
                switch (tag & 7) {
                    case 0 -> {
                        if (field == target) result = next(buffer);
                        else skipVarint(buffer);
                    }
                    case 1 -> skip(buffer, 8);
                    case 2 -> skip(buffer, next(buffer));
                    case 5 -> skip(buffer, 4);
                    default -> throw new IOException("未知字段类型");
                }
            }
            return result;
        }

        static boolean bool(byte[] data, int target) throws IOException {
            int value = integer(data, target);
            return value != -1 && value != 0;
        }

        static String string(byte[] data, int target) throws IOException {
            String result = null;
            ByteBuffer buffer = ByteBuffer.wrap(data);
            while (buffer.hasRemaining()) {
                int tag = next(buffer);
                int field = tag >>> 3;
                if (field == 0) throw new IOException("无效字段");
                switch (tag & 7) {
                    case 0 -> skipVarint(buffer);
                    case 1 -> skip(buffer, 8);
                    case 2 -> {
                        int length = next(buffer);
                        if (length < 0 || length > buffer.remaining()) throw new IOException("字段长度无效");
                        if (field == target) {
                            ByteBuffer slice = buffer.slice();
                            slice.limit(length);
                            try {
                                result = StandardCharsets.UTF_8.newDecoder()
                                        .onMalformedInput(CodingErrorAction.REPORT)
                                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                                        .decode(slice).toString();
                            } catch (CharacterCodingException invalid) {
                                throw new IOException("字段文本无效", invalid);
                            }
                        }
                        buffer.position(buffer.position() + length);
                    }
                    case 5 -> skip(buffer, 4);
                    default -> throw new IOException("未知字段类型");
                }
            }
            return result;
        }

        static List<byte[]> messages(byte[] data, int target) throws IOException {
            List<byte[]> result = new ArrayList<>();
            ByteBuffer buffer = ByteBuffer.wrap(data);
            while (buffer.hasRemaining()) {
                int tag = next(buffer);
                int field = tag >>> 3;
                if (field == 0) throw new IOException("无效字段");
                switch (tag & 7) {
                    case 0 -> skipVarint(buffer);
                    case 1 -> skip(buffer, 8);
                    case 2 -> {
                        int length = next(buffer);
                        if (length < 0 || length > buffer.remaining()) throw new IOException("字段长度无效");
                        if (field == target) {
                            byte[] value = new byte[length];
                            buffer.get(value);
                            result.add(value);
                        } else {
                            buffer.position(buffer.position() + length);
                        }
                    }
                    case 5 -> skip(buffer, 4);
                    default -> throw new IOException("未知字段类型");
                }
            }
            return result;
        }
    }
}
