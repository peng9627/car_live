package dev.carlive;

import org.junit.Test;

import static org.junit.Assert.*;

public class PlaybackVolumeTest {
    private static final class Speaker implements PlaybackVolume.Output {
        int volume = 7;
        int changes;
        boolean muted;
        boolean supportsMute = true;

        @Override public int volume() { return muted ? 0 : volume; }
        @Override public boolean muted() { return muted; }
        @Override public void mute(boolean value) {
            if (supportsMute) muted = value;
            changes++;
        }
        @Override public void volume(int value) { volume = value; changes++; }
    }

    private final Speaker speaker = new Speaker();
    private final PlaybackVolume playback = new PlaybackVolume(speaker);

    @Test public void waitPauseAndResumeOnlyMuteOncePerStream() {
        assertFalse(playback.active());
        playback.restore();
        assertEquals(0, speaker.changes);
        assertTrue(playback.onPcm(100));
        assertTrue(playback.onPcm(120));
        assertEquals(1, speaker.changes);
        assertTrue(speaker.muted);
        assertFalse(playback.stalled(1119));
        assertTrue(playback.stalled(1120));
        playback.restore();
        playback.restore();
        assertEquals(2, speaker.changes);
        assertEquals(7, speaker.volume());
        assertFalse(playback.active());
        assertTrue(playback.onPcm(1300));
        assertTrue(speaker.muted);
    }

    @Test public void respectsExistingMuteOrZeroVolume() {
        speaker.muted = true;
        assertFalse(playback.onPcm(1));
        playback.restore();
        assertTrue(speaker.muted);
        speaker.muted = false;
        speaker.volume = 0;
        assertFalse(playback.onPcm(2));
        playback.restore();
        assertEquals(0, speaker.changes);
    }

    @Test public void fallbackRestoresOnlyWhileVolumeIsStillZero() {
        speaker.supportsMute = false;
        assertTrue(playback.onPcm(1));
        assertEquals(0, speaker.volume());
        playback.restore();
        assertEquals(7, speaker.volume());
        playback.onPcm(2);
        speaker.volume = 4;
        playback.onPcm(3);
        playback.restore();
        assertEquals(4, speaker.volume());
    }
}
