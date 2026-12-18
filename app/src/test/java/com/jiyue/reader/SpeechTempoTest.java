package com.jiyue.reader;

import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.*;

public class SpeechTempoTest {
    private static final class Track implements SpeechPcmPlayer.Device {
        short[] samples = new short[256];
        int size, head, writes;

        @Override public int bufferFrames() { return 960; }
        @Override public void start() {}
        @Override public void close(boolean discard) {}
        @Override public int write(short[] data, int offset, int count) {
            if (++writes % 7 == 0) return 0;
            count = Math.min(count, 137);
            if (size + count > samples.length) samples = Arrays.copyOf(samples, samples.length * 2);
            System.arraycopy(data, offset, samples, size, count);
            size += count;
            return count;
        }
        @Override public long played() { return head; }
    }

    private static short[] tone(int rate) {
        short[] data = new short[rate];
        for (int i = 0; i < rate; ++i)
            data[i] = (short)(14000 * Math.sin(2 * Math.PI * 173 * i / rate));
        return data;
    }

    private static void send(SpeechTempo tempo, short[] pcm, int block) {
        int calls = 0;
        for (int i = 0; i < pcm.length;) {
            int n = tempo.write(pcm, i, Math.min(block, pcm.length - i));
            assertTrue(n >= 0 && ++calls < 100000);
            i += n;
        }
    }

    private static void finish(SpeechTempo tempo) {
        tempo.finishInput();
        send(tempo, new short[1], 1);
    }

    @Test public void speedChangesDurationWithoutShiftingPitchOrLosingTheTail() throws Exception {
        for (int rate : new int[]{16000, 22050}) {
            short[] pcm = tone(rate);
            for (float factor : new float[]{.25f, .5f, .75f, 1f, 1.2f, 1.5f, 2f, 3f}) {
                Track track = new Track();
                SpeechTempo tempo = new SpeechTempo(track, rate);
                tempo.setSpeed(factor);
                send(tempo, pcm, 383);
                finish(tempo);
                int frames = track.size - 1;
                assertEquals(rate / factor, frames, 1.0);
                if (factor == 1f) assertArrayEquals(pcm, Arrays.copyOf(track.samples, frames));
                int crossings = 0;
                for (int i = 1; i < frames; i++)
                    if (track.samples[i-1] <= 0 && track.samples[i] > 0) crossings++;
                assertEquals("pitch at " + factor, 173, crossings * (double)rate / frames, 5);
                track.head = frames / 2;
                assertEquals(rate / 2, tempo.played(), 3);
                track.head = frames - 1;
                assertTrue(tempo.played() < rate);
                track.head = frames;
                assertEquals(rate, tempo.played());
            }
        }
    }

    @Test public void sourceProgressFollowsAlreadyQueuedSamplesAcrossLiveChanges() throws Exception {
        Track track = new Track();
        SpeechTempo tempo = new SpeechTempo(track, 16000);
        short[] pcm = tone(16000);
        send(tempo, pcm, 16000);
        tempo.setSpeed(.5f);
        send(tempo, pcm, 73);
        tempo.setSpeed(1.5f);
        send(tempo, pcm, 125);
        finish(tempo);
        track.head = 12000;
        assertEquals(12000, tempo.played());
        track.head = 24000;
        assertEquals(20000, tempo.played());
        long previous = 20000;
        for (; track.head < track.size; track.head += 113) {
            long now = tempo.played();
            assertTrue(now >= previous && now <= 48000);
            previous = now;
        }
        assertEquals(48000, tempo.played());
    }
}
