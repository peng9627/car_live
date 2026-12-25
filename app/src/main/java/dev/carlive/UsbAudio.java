package dev.carlive;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.projection.MediaProjection;
import android.os.SystemClock;

import java.util.Arrays;
import java.util.function.BiConsumer;

final class UsbAudio implements AutoCloseable {
    private volatile boolean closed;
    private final AudioRecord recorder;
    private static final int BLOCK = 3840;

    UsbAudio(Context context, MediaProjection projection, BiConsumer<byte[], Integer> sink, Runnable failure) {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw new SecurityException("未授予播放音频采集权限");
        }
        AudioPlaybackCaptureConfiguration capture = new AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                .addMatchingUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                .addMatchingUsage(AudioAttributes.USAGE_ASSISTANT).build();
        AudioFormat format = new AudioFormat.Builder().setSampleRate(48000)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build();
        recorder = new AudioRecord.Builder().setAudioFormat(format).setAudioPlaybackCaptureConfig(capture)
                .setBufferSizeInBytes(Math.max(BLOCK * 6, AudioRecord.getMinBufferSize(48000,
                        AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT))).build();
        try {
            recorder.startRecording();
            if (recorder.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                throw new IllegalStateException("系统无法启动音频采集");
            }
        }
        catch (RuntimeException denied) { recorder.release(); throw denied; }
        new Thread(() -> {
            byte[] buffer = new byte[BLOCK];
            try {
                while (!closed) {
                    int count = recorder.read(buffer, 0, buffer.length);
                    if (closed || count <= 0) break;
                    sink.accept(Arrays.copyOf(buffer, count), (int) SystemClock.elapsedRealtime());
                }
            } catch (IllegalStateException ignored) {
                // 撤销系统采集授权时，部分设备会在 read 中抛出异常。
            } finally {
                recorder.release();
                if (!closed) failure.run();
            }
        }, "CarLive-audio").start();
    }

    @Override public void close() {
        closed = true;
        try { recorder.stop(); } catch (IllegalStateException ignored) { }
    }
}
