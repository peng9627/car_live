package dev.carlive;

import java.nio.ByteBuffer;
import java.util.Arrays;

final class Avc {
    static byte[] annexB(byte[] data) {
        if (data.length < 4 || (data[0] == 0 && data[1] == 0
                && (data[2] == 1 || (data[2] == 0 && data[3] == 1)))) return data;
        ByteBuffer buffer = ByteBuffer.wrap(data);
        int offset = 0;
        while (offset + 4 <= data.length) {
            int size = buffer.getInt(offset);
            if (size < 1 || size > data.length - offset - 4) return prepend(new byte[]{0, 0, 0, 1}, data);
            offset += size + 4;
        }
        if (offset != data.length) return prepend(new byte[]{0, 0, 0, 1}, data);
        for (offset = 0; offset < data.length;) {
            int size = buffer.getInt(offset);
            buffer.putInt(offset, 1);
            offset += size + 4;
        }
        return data;
    }

    static byte[] prepend(byte[] prefix, byte[] frame) {
        if (prefix.length == 0) return frame;
        byte[] result = Arrays.copyOf(prefix, prefix.length + frame.length);
        System.arraycopy(frame, 0, result, prefix.length, frame.length);
        return result;
    }
}
