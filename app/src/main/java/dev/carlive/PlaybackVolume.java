package dev.carlive;

import android.media.AudioManager;

import static android.media.AudioManager.STREAM_MUSIC;

/** 主线程管理一次连续的 PCM 输出。只撤销本次实际做过的音量调整。 */
final class PlaybackVolume {
    interface Output {
        int volume();
        boolean muted();
        void mute(boolean value);
        void volume(int value);
    }

    private final Output output;
    private long lastPcm = -1;
    private boolean mutedByUs;
    private int previousVolume = -1;

    PlaybackVolume(AudioManager manager) {
        this(new Output() {
            public int volume() { return manager.getStreamVolume(STREAM_MUSIC); }
            public boolean muted() { return manager.isStreamMute(STREAM_MUSIC); }
            public void mute(boolean value) {
                manager.adjustStreamVolume(STREAM_MUSIC,
                        value ? AudioManager.ADJUST_MUTE : AudioManager.ADJUST_UNMUTE, 0);
            }
            public void volume(int value) { manager.setStreamVolume(STREAM_MUSIC, value, 0); }
        });
    }

    PlaybackVolume(Output output) { this.output = output; }

    boolean active() { return lastPcm >= 0; }
    boolean stalled(long now) { return active() && now - lastPcm >= 1_000; }

    boolean onPcm(long now) {
        boolean first = !active();
        lastPcm = now;
        if (first) {
            try {
                int current = output.volume();
                if (current == 0 || output.muted()) return false;
                output.mute(true);
                mutedByUs = true;
                if (!output.muted() && output.volume() > 0) {
                    // 部分机型忽略 ADJUST_MUTE，只有这种情况才需要写回原音量。
                    mutedByUs = false;
                    output.volume(0);
                    previousVolume = current;
                    if (output.volume() > 0) previousVolume = -1;
                }
            } catch (RuntimeException rejected) {
                android.util.Log.w("CarLive", "手机媒体静音失败", rejected);
            }
        }
        return mutedByUs || previousVolume >= 0;
    }

    void restore() {
        lastPcm = -1;
        try {
            if (mutedByUs) output.mute(false);
            else if (previousVolume >= 0 && output.volume() == 0) output.volume(previousVolume);
        } catch (RuntimeException rejected) {
            android.util.Log.w("CarLive", "恢复手机媒体音量失败", rejected);
        } finally {
            mutedByUs = false;
            previousVolume = -1;
        }
    }
}
