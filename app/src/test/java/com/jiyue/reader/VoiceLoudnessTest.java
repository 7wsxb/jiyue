package com.jiyue.reader;

import android.media.audiofx.AudioEffect;
import android.media.audiofx.LoudnessEnhancer;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, shadows = {VoiceLoudnessTest.FakeEffect.class, VoiceLoudnessTest.FakeLoudness.class})
public class VoiceLoudnessTest {
    private static final List<String> events = new ArrayList<>();
    private static int enableResult;
    private static boolean failRelease;

    // The enable and release methods are declared on the Android base class.
    @Implements(AudioEffect.class)
    public static class FakeEffect {
        @Implementation protected int setEnabled(boolean enabled) {
            events.add("enable " + enabled);
            return enableResult;
        }

        @Implementation protected void release() {
            events.add("release");
            if (failRelease) throw new IllegalStateException("effect disconnected");
        }
    }

    @Implements(LoudnessEnhancer.class)
    public static class FakeLoudness extends FakeEffect {
        @Implementation protected void __constructor__(int audioSession) {
            events.add("session " + audioSession);
        }

        @Implementation protected void setTargetGain(int gainMb) {
            events.add("gain " + gainMb);
        }
    }

    @Before public void reset() {
        events.clear();
        enableResult = AudioEffect.SUCCESS;
        failRelease = false;
    }

    @Test public void gainUsesMinusFourteenTargetAndClampsBeforeConvertingToMillibels() {
        assertEquals(0, VoiceLoudness.gainMb(0f));
        assertEquals(0, VoiceLoudness.gainMb(Float.NaN));
        assertEquals(0, VoiceLoudness.gainMb(Float.NEGATIVE_INFINITY));
        assertEquals(0, VoiceLoudness.gainMb(-14f));
        assertEquals(1150, VoiceLoudness.gainMb(-25.5f));
        assertEquals(-125, VoiceLoudness.gainMb(-12.75f));
        assertEquals(1900, VoiceLoudness.gainMb(-50f));
        assertEquals(-1000, VoiceLoudness.gainMb(-2f));
    }

    @Test public void validSessionUsesStableVoiceSlotAndStaysEnabledUntilReleased() {
        LoudnessEnhancer effect = VoiceLoudness.attach(() -> 27, 1);
        assertNotNull(effect);
        assertEquals(Arrays.asList("session 27", "gain 1150", "enable true"), events);
        VoiceLoudness.release(effect);
        assertEquals(Arrays.asList("session 27", "gain 1150", "enable true", "release"), events);
    }

    @Test public void missingVoiceOrSessionLeavesAudioUntouched() {
        assertNull(VoiceLoudness.attach(() -> 42, -1));
        assertNull(VoiceLoudness.attach(() -> 42, JiyueVoiceData.COUNT));
        assertNull(VoiceLoudness.attach(() -> 0, 0));
        assertNull(VoiceLoudness.attach(() -> { throw new UnsatisfiedLinkError(); }, 0));
        assertTrue(events.isEmpty());
    }

    @Test public void failedEnableReleasesThePartialEffect() {
        enableResult = AudioEffect.ERROR_INVALID_OPERATION;
        assertNull(VoiceLoudness.attach(() -> 9, 3));
        assertEquals(Arrays.asList("session 9", "gain 1300", "enable true", "release"), events);
    }

    @Test public void writeFailureReleasesEffectAndClosesOutputEvenIfReleaseThrows() {
        failRelease = true;
        SpeechPcmPlayer player = new SpeechPcmPlayer(rate -> new SpeechPcmPlayer.Output() {
            @Override public int audioSessionId() { return 11; }
            @Override public int bufferFrames() { return 2; }
            @Override public int write(short[] data, int offset, int count) { return -6; }
            @Override public void start() { fail(); }
            @Override public void setSpeed(float factor) { fail(); }
            @Override public long played() { return 0; }
            @Override public void close(boolean discard) { events.add("discard " + discard); }
        });
        ArrayBlockingQueue<short[]> blocks = new ArrayBlockingQueue<>(2);
        blocks.add(new short[]{1, 2});
        blocks.add(SpeechPcmPlayer.END);
        IOException failure = assertThrows(IOException.class, () -> player.play(blocks, 16000,
                () -> fail(), () -> false, () -> 1, ignored -> fail(), 0));
        assertTrue(failure.getMessage().contains("-6"));
        assertEquals(Arrays.asList("session 11", "gain 500", "enable true", "release", "discard true"),
                events);
    }
}
