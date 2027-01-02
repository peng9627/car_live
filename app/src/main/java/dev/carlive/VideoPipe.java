package dev.carlive;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;

final class VideoPipe implements AutoCloseable {
    interface Sink {
        void frame(VideoPipe source, byte[] data, long timeUs);
        void refreshPreview(VideoPipe source);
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
    private Avc avc;
    private MediaCodec decoder;
    private Surface preview;
    private final PreviewSync sync = new PreviewSync();
    private final Runnable retrySync = this::requestSync;
    private final Runnable drainPreview = this::drain;
    private final MediaCodec.BufferInfo decoded = new MediaCodec.BufferInfo();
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
            closed = true;
            if (scaler != null) {
                try { scaler.close(); } catch (RuntimeException ignored) { }
            }
            if (input != null) {
                try { input.release(); } catch (RuntimeException ignored) { }
            }
            if (codec != null) {
                try { codec.release(); } catch (RuntimeException ignored) { }
            }
            worker.quitSafely();
            throw problem;
        }
    }

    private static byte[] copy(ByteBuffer source) {
        byte[] data = new byte[source.remaining()];
        source.duplicate().get(data);
        return data;
    }

    private static byte[] takeOutput(MediaCodec codec, int index, MediaCodec.BufferInfo info) {
        try {
            ByteBuffer buffer = codec.getOutputBuffer(index);
            if (buffer == null || info.size == 0) return null;
            buffer.position(info.offset).limit(info.offset + info.size);
            return copy(buffer);
        } finally {
            codec.releaseOutputBuffer(index, false);
        }
    }

    private final MediaCodec.Callback callback = new MediaCodec.Callback() {
        @Override public void onInputBufferAvailable(MediaCodec codec, int index) { }

        @Override public void onError(MediaCodec codec, MediaCodec.CodecException error) {
            if (!closed) sink.error(VideoPipe.this, "视频编码中断");
        }

        @Override public void onOutputFormatChanged(MediaCodec codec, MediaFormat next) {
            if (closed) return;
            avc = new Avc();
            for (String key : new String[]{"csd-0", "csd-1"}) {
                ByteBuffer buffer = next.getByteBuffer(key);
                if (buffer != null) avc.configure(copy(buffer));
            }
            restartPreview();
        }

        @Override public void onOutputBufferAvailable(MediaCodec codec, int index, MediaCodec.BufferInfo info) {
            // quitSafely 可能在编码器释放后继续派发已入队的回调。
            if (closed) return;
            byte[] frame;
            try {
                frame = takeOutput(codec, index, info);
            } catch (IllegalStateException | IllegalArgumentException unavailable) {
                if (!closed) sink.error(VideoPipe.this, "视频编码输出中断");
                return;
            }
            if (frame == null || closed) return;
            if (avc == null) avc = new Avc();
            if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                if (avc.configure(frame)) restartPreview();
                return;
            }
            frame = avc.frame(frame);
            if (frame.length == 0) {
                sync.requestForCar();
                if (decoder != null) sync.dropped();
                requestSync();
                return;
            }
            boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0 || Avc.isIdr(frame);
            sink.frame(VideoPipe.this, key ? Avc.prepend(avc.headers(), frame) : frame, info.presentationTimeUs);
            if (!closed && decoder != null) decode(frame, info.presentationTimeUs, key);
        }
    };

    static final class PreviewSync {
        private static final long INTERVAL = 250;
        private long nextRequest;
        private boolean waiting;
        private boolean carPending;

        boolean waiting() { return waiting; }
        boolean accepts(boolean key) { return key || !waiting; }
        void dropped() { waiting = true; }
        void clearPreview() { waiting = false; }
        void requestForCar() { carPending = true; }
        boolean pending() { return waiting || carPending; }
        long delay(long now) { return Math.max(0L, nextRequest - now); }
        boolean request(long now) {
            if (!pending() || delay(now) > 0) return false;
            carPending = false;
            nextRequest = now + INTERVAL;
            return true;
        }
    }

    void sync() {
        post(() -> {
            sync.requestForCar();
            requestSync();
        });
    }

    private void requestSync() {
        if (closed) return;
        handler.removeCallbacks(retrySync);
        if (decoder == null || !preview.isValid()) sync.clearPreview();
        if (!sync.pending()) return;
        long now = SystemClock.elapsedRealtime();
        // 同一限频窗口的请求合并到窗口末尾。预览恢复或关闭不撤销车机请求。
        if (!sync.request(now)) {
            handler.postDelayed(retrySync, sync.delay(now));
            return;
        }
        Bundle request = new Bundle();
        request.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
        try { encoder.setParameters(request); } catch (IllegalStateException | IllegalArgumentException ignored) { }
        sink.refreshPreview(this);
        // 静止画面可能没有更多编码回调，重试不能依赖下一帧到达。
        if (sync.waiting()) handler.postDelayed(retrySync, 750);
    }

    private void waitForKeyFrame() {
        sync.dropped();
        requestSync();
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
        if (closed || preview == null || !preview.isValid() || avc == null) return;
        try {
            decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            MediaFormat config = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
            if (avc.sps().length > 0) config.setByteBuffer("csd-0", ByteBuffer.wrap(avc.sps()));
            if (avc.pps().length > 0) config.setByteBuffer("csd-1", ByteBuffer.wrap(avc.pps()));
            decoder.configure(config, preview, null, 0);
            decoder.start();
            waitForKeyFrame();
        } catch (IOException | RuntimeException unavailable) {
            stopDecoder();
        }
    }

    private void drain() {
        if (closed || decoder == null) return;
        try {
            while (true) {
                int index = decoder.dequeueOutputBuffer(decoded, 0);
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue;
                if (index < 0) return;
                decoder.releaseOutputBuffer(index, true);
            }
        } catch (RuntimeException gone) {
            stopDecoder();
        }
    }

    private void decode(byte[] frame, long timeUs, boolean key) {
        drain();
        if (closed || decoder == null || !sync.accepts(key)) return;
        try {
            int input = decoder.dequeueInputBuffer(0);
            if (input < 0) {
                waitForKeyFrame();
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
            if (sync.waiting()) {
                sync.clearPreview();
                if (!sync.pending()) handler.removeCallbacks(retrySync);
                // 静止桌面可能只返回一帧，单独取出刚提交的图像。
                handler.removeCallbacks(drainPreview);
                handler.postDelayed(drainPreview, 100);
            }
        } catch (RuntimeException gone) {
            stopDecoder();
        }
    }

    private void stopDecoder() {
        sync.clearPreview();
        if (closed || !sync.pending()) handler.removeCallbacks(retrySync);
        handler.removeCallbacks(drainPreview);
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
