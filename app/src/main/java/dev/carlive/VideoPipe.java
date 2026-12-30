package dev.carlive;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;

final class VideoPipe implements AutoCloseable {
    interface Sink {
        void frame(VideoPipe source, byte[] data, long timeUs);
        void error(VideoPipe source, String reason);
    }

    final int width, height, fps;
    final Surface surface;
    private final Surface encoderInputSurface;
    private final MirrorScaler mirrorScaler;
    private final Sink sink;
    private final HandlerThread worker = new HandlerThread("CarLive-video");
    private final Handler handler;
    private final MediaCodec encoder;
    private volatile boolean closed;
    private byte[] headers = Wire.EMPTY;
    private MediaFormat format;
    private MediaCodec decoder;
    private Surface preview;
    private boolean waitForSync = true;
    private long lastSyncRequest;
    private volatile boolean released;

    VideoPipe(int width, int height, int fps, Sink sink) throws IOException {
        this(width, height, fps, 0, 0, sink);
    }

    VideoPipe(int width, int height, int fps, int captureWidth, int captureHeight, Sink sink)
            throws IOException {
        this.width = width;
        this.height = height;
        this.fps = fps;
        this.sink = sink;
        worker.start();
        handler = new Handler(worker.getLooper());
        MediaCodec codec = null;
        Surface input = null;
        MirrorScaler scaler = null;
        try {
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            encoder = codec;
            MediaFormat config = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
            config.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            config.setInteger(MediaFormat.KEY_BIT_RATE, Math.max(1_500_000, Math.min(12_000_000, width * height * 5)));
            config.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
            config.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            config.setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps);
            config.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 300_000L);
            config.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
            encoder.setCallback(callback, handler);
            encoder.configure(config, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            input = encoder.createInputSurface();
            if (captureWidth > 0 && captureHeight > 0) {
                scaler = new MirrorScaler(input, width, height, captureWidth, captureHeight,
                        reason -> {
                            if (!closed) sink.error(this, reason);
                        });
                surface = scaler.surface();
            } else {
                surface = input;
            }
            mirrorScaler = scaler;
            encoderInputSurface = input;
            encoder.start();
        } catch (IOException | RuntimeException problem) {
            if (scaler != null) {
                try { scaler.close(); } catch (RuntimeException ignored) { }
            }
            if (input != null) input.release();
            if (codec != null) codec.release();
            worker.quitSafely();
            throw problem;
        }
    }

    private static byte[] copy(ByteBuffer source) {
        byte[] data = new byte[source.remaining()];
        source.duplicate().get(data);
        return Avc.annexB(data);
    }

    private final MediaCodec.Callback callback = new MediaCodec.Callback() {
        @Override public void onInputBufferAvailable(MediaCodec codec, int index) { }

        @Override public void onError(MediaCodec codec, MediaCodec.CodecException error) {
            if (!closed) sink.error(VideoPipe.this, "视频编码中断");
        }

        @Override public void onOutputFormatChanged(MediaCodec codec, MediaFormat next) {
            if (closed) return;
            format = next;
            headers = Wire.EMPTY;
            for (String key : new String[]{"csd-0", "csd-1"}) {
                ByteBuffer buffer = next.getByteBuffer(key);
                if (buffer != null) headers = Avc.prepend(headers, copy(buffer));
            }
            restartPreview();
        }

        @Override public void onOutputBufferAvailable(MediaCodec codec, int index, MediaCodec.BufferInfo info) {
            if (closed) {
                codec.releaseOutputBuffer(index, false);
                return;
            }
            try {
                ByteBuffer buffer = codec.getOutputBuffer(index);
                if (buffer == null || info.size == 0) return;
                buffer.position(info.offset).limit(info.offset + info.size);
                byte[] frame = copy(buffer);
                if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    if (headers.length == 0) headers = frame;
                    return;
                }
                boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                sink.frame(VideoPipe.this, key ? Avc.prepend(headers, frame) : frame, info.presentationTimeUs);
                if (decoder != null && (key || !waitForSync)) decode(frame, info.presentationTimeUs);
            } finally {
                codec.releaseOutputBuffer(index, false);
            }
        }
    };

    void sync() {
        post(() -> {
            if (closed) return;
            long now = android.os.SystemClock.elapsedRealtime();
            if (now - lastSyncRequest < 250) return;
            lastSyncRequest = now;
            Bundle request = new Bundle();
            request.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            try { encoder.setParameters(request); } catch (IllegalStateException ignored) { }
        });
    }

    void preview(Surface target) {
        post(() -> {
            if (closed || preview == target) return;
            preview = target;
            restartPreview();
        });
    }

    void updateCaptureSize(int width, int height) {
        MirrorScaler scaler = mirrorScaler;
        if (scaler != null && !released && !closed) scaler.setCaptureSize(width, height);
    }

    private void restartPreview() {
        stopDecoder();
        if (preview == null || !preview.isValid() || format == null) return;
        try {
            decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            MediaFormat config = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
            for (String key : new String[]{"csd-0", "csd-1"}) {
                ByteBuffer value = format.getByteBuffer(key);
                if (value != null) config.setByteBuffer(key, value.duplicate());
            }
            decoder.configure(config, preview, null, 0);
            decoder.start();
            waitForSync = true;
            sync();
        } catch (IOException | RuntimeException unavailable) {
            stopDecoder();
        }
    }

    private void decode(byte[] frame, long timeUs) {
        try {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int index;
            while ((index = decoder.dequeueOutputBuffer(info, 0)) >= 0) decoder.releaseOutputBuffer(index, true);
            int input = decoder.dequeueInputBuffer(0);
            if (input < 0) {
                waitForSync = true;
                return;
            }
            ByteBuffer buffer = decoder.getInputBuffer(input);
            if (buffer == null || buffer.capacity() < frame.length) {
                restartPreview();
                return;
            }
            buffer.clear();
            buffer.put(frame);
            decoder.queueInputBuffer(input, 0, frame.length, timeUs, 0);
            waitForSync = false;
        } catch (RuntimeException gone) {
            stopDecoder();
        }
    }

    private void stopDecoder() {
        if (decoder != null) {
            try { decoder.release(); } catch (RuntimeException ignored) { }
        }
        decoder = null;
    }

    private void post(Runnable work) {
        if (released || closed) return;
        try {
            handler.post(work);
        } catch (RuntimeException stopped) {
            releaseOnce();
        }
    }

    private synchronized void releaseOnce() {
        if (released) return;
        released = true;
        closed = true;
        if (mirrorScaler != null) {
            try { mirrorScaler.close(); } catch (RuntimeException ignored) { }
        }
        stopDecoder();
        try { encoder.release(); } catch (RuntimeException ignored) { }
        try { encoderInputSurface.release(); } catch (RuntimeException ignored) { }
        worker.quitSafely();
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        boolean posted = false;
        try { posted = handler.post(this::releaseOnce); } catch (RuntimeException stopped) { }
        if (!posted) releaseOnce();
    }
}
