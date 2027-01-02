package dev.carlive;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;

/** 每个编码输出格式持有一份。仅操作已从 MediaCodec 复制出的字节。 */
final class Avc {
    private static final byte[] START = {0, 0, 0, 1};
    private int lengthBytes;
    private byte[] sps = Wire.EMPTY;
    private byte[] pps = Wire.EMPTY;
    private byte[] headers = Wire.EMPTY;

    byte[] sps() { return sps; }
    byte[] pps() { return pps; }
    byte[] headers() { return headers; }

    /** 支持分开或合并的 SPS/PPS，以及 AVCDecoderConfigurationRecord。 */
    boolean configure(byte[] data) {
        if (data.length == 0) return false;
        ByteArrayOutputStream sequences = new ByteArrayOutputStream();
        ByteArrayOutputStream pictures = new ByteArrayOutputStream();
        if (data.length >= 7 && data[0] == 1 && (data[4] & 0xfc) == 0xfc
                && (data[5] & 0xe0) == 0xe0) {
            int width = (data[4] & 3) + 1;
            if (width == 3) return false;
            int offset = parameterSets(data, 6, data[5] & 31, 7, sequences);
            if (offset < 0 || offset >= data.length) return false;
            if (parameterSets(data, offset + 1, data[offset] & 255, 8, pictures) < 0) return false;
            // 配置记录完整后才切换长度宽度，避免截断记录污染后续帧。
            lengthBytes = width;
        } else {
            byte[] stream = frame(data);
            for (int start = nextUnit(stream, 0); start >= 0;) {
                int next = nextUnit(stream, start + 1);
                int end = next < 0 ? stream.length : next - 3;
                while (end > start && stream[end - 1] == 0) end--;
                int type = stream[start] & 31;
                if (type == 7 || type == 8) {
                    writeUnit(type == 7 ? sequences : pictures, stream, start, end - start);
                }
                start = next;
            }
        }
        byte[] nextSps = sequences.size() == 0 ? sps : sequences.toByteArray();
        byte[] nextPps = pictures.size() == 0 ? pps : pictures.toByteArray();
        if (Arrays.equals(nextSps, sps) && Arrays.equals(nextPps, pps)) return false;
        sps = nextSps;
        pps = nextPps;
        headers = prepend(sps, pps);
        return true;
    }

    private static int parameterSets(byte[] data, int offset, int count, int type,
                                     ByteArrayOutputStream output) {
        for (int i = 0; i < count; i++) {
            if (data.length - offset < 2) return -1;
            int size = length(data, offset, 2);
            offset += 2;
            if (size == 0 || size > data.length - offset || (data[offset] & 0x9f) != type) return -1;
            writeUnit(output, data, offset, size);
            offset += size;
        }
        return offset;
    }

    private static void writeUnit(ByteArrayOutputStream output, byte[] data, int offset, int size) {
        output.write(START, 0, START.length);
        output.write(data, offset, size);
    }

    static byte[] annexB(byte[] data) { return new Avc().frame(data); }

    byte[] frame(byte[] data) {
        if (data.length == 0) return data;
        // 00 00 01 xx 既可能是三字节起始码，也可能是长度 256～511。
        // 优先使用 avcC 的宽度，未声明时优先保留已有的合法起始码。
        if (lengthBytes != 0) {
            byte[] result = convert(data, lengthBytes);
            if (result != null) return result;
        }
        int first = 0;
        while (first < data.length && data[first] == 0) first++;
        if (first >= 2 && first < data.length - 1 && data[first] == 1 && validNal(data[first + 1])) {
            return data;
        }
        if (validNal(data[0])) return prepend(START, data);
        for (int width = 4; width >= 1; width /= 2) {
            if (width == lengthBytes) continue;
            byte[] result = convert(data, width);
            if (result != null) {
                // 只有长度前缀而没有 avcC 的编码器，后续帧也可能发生起始码歧义。
                if (lengthBytes == 0) lengthBytes = width;
                return result;
            }
        }
        return Wire.EMPTY;
    }

    private static boolean validNal(byte header) {
        int type = header & 31;
        return header >= 0 && type > 0 && type <= 23;
    }

    private static int length(byte[] data, int offset, int width) {
        int size = 0;
        for (int i = 0; i < width; i++) size = (size << 8) | (data[offset + i] & 255);
        return size;
    }

    private static byte[] convert(byte[] data, int width) {
        // 先验证完整的 NAL 边界，再改写。四字节长度可原地转换。
        int count = 0;
        for (int offset = 0; offset < data.length; count++) {
            if (data.length - offset <= width) return null;
            int size = length(data, offset, width);
            offset += width;
            if (size <= 0 || size > data.length - offset || !validNal(data[offset])) return null;
            offset += size;
        }
        long total = data.length + (long) count * (4 - width);
        if (total > Integer.MAX_VALUE) return null;
        byte[] result = width == 4 ? data : new byte[(int) total];
        for (int offset = 0, out = 0; offset < data.length;) {
            int size = length(data, offset, width);
            System.arraycopy(START, 0, result, out, 4);
            if (result != data) System.arraycopy(data, offset + width, result, out + 4, size);
            offset += width + size;
            out += 4 + size;
        }
        return result;
    }

    private static int nextUnit(byte[] stream, int start) {
        for (int i = start; i < stream.length - 3; i++) {
            if (stream[i] == 0 && stream[i + 1] == 0 && stream[i + 2] == 1) return i + 3;
        }
        return -1;
    }

    static boolean isIdr(byte[] stream) {
        // 个别编码器未标记关键帧。跳过 AUD、SPS、PPS 和 SEI，检查首个视频分片。
        for (int start = nextUnit(stream, 0); start >= 0; start = nextUnit(stream, start + 1)) {
            int type = stream[start] & 31;
            if (type >= 1 && type <= 5) return type == 5;
        }
        return false;
    }

    static byte[] prepend(byte[] prefix, byte[] frame) {
        if (prefix.length == 0) return frame;
        byte[] result = Arrays.copyOf(prefix, prefix.length + frame.length);
        System.arraycopy(frame, 0, result, prefix.length, frame.length);
        return result;
    }
}
