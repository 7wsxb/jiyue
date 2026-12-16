package com.jiyue.reader;

import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class SpeechPcmPlayerTest {
    /** Simulates partial writes and a device that needs a full buffer to start. */
    private static final class FakeOutput implements SpeechPcmPlayer.Output {
        final List<Short> queue = new ArrayList<>();
        int head, starts, closes;
        boolean discarded, fail, full, burst;

        @Override public int bufferFrames() { return 4; }

        @Override public int write(short[] data, int offset, int count) {
            if (fail) return -6;
            if (full) {
                full = false;
                return 0;
            }
            int accepted = Math.min(2, count);
            for (int i = 0; i < accepted; i++) queue.add(data[offset + i]);
            return accepted;
        }

        @Override public void start() { starts++; }
        @Override public void setSpeed(float factor) { fail("unexpected playback speed change"); }

        @Override public long played() {
            if (starts > 0 && queue.size() >= bufferFrames() && head < queue.size()) {
                head = burst ? queue.size() : head + 1;
            }
            return head;
        }

        @Override public void close(boolean discard) {
            closes++;
            discarded = discard;
        }
    }

    private static BlockingQueue<short[]> blocks(short[]... samples) {
        BlockingQueue<short[]> queue = new LinkedBlockingQueue<>(Arrays.asList(samples));
        queue.add(SpeechPcmPlayer.END);
        return queue;
    }

    @Test public void retriesAndDrainsPartialWritesBeforeReturning() throws Exception {
        FakeOutput output = new FakeOutput();
        output.full = true;
        SpeechPcmPlayer player = new SpeechPcmPlayer(rate -> output);
        AtomicInteger starts = new AtomicInteger();
        BlockingQueue<short[]> samples = blocks(
                new short[] {-32768, -32767, 0}, new short[] {32767, 32767, 16384, -8192});
        player.play(samples, 16000, () -> {
            assertEquals(1, output.head);
            starts.incrementAndGet();
        }, () -> false);
        assertEquals(1, starts.get());
        assertEquals(1, output.starts);
        assertEquals(7, output.head);
        assertEquals(Arrays.asList((short) -32768, (short) -32767, (short) 0,
                        (short) 32767, (short) 32767, (short) 16384, (short) -8192),
                output.queue.subList(0, 7));
        assertEquals(1, output.closes);
        assertFalse(output.discarded);
    }

    @Test public void shortPreviewIsPrimedAndWaitsOnlyForItsRealSamples() throws Exception {
        FakeOutput output = new FakeOutput();
        new SpeechPcmPlayer(rate -> output).play(blocks(new short[] { 1 }), 16000, () -> {}, () -> false);
        assertTrue(output.queue.size() >= output.bufferFrames());
        assertEquals(1, output.head);
        for (int i = 1; i < output.queue.size(); i++) assertEquals(0, (int) output.queue.get(i));
        assertFalse(output.discarded);
    }

    @Test public void progressFollowsStartAndExcludesPaddingEvenIfTheHeadDrainsIt() throws Exception {
        FakeOutput output = new FakeOutput();
        output.burst = true;
        List<String> events = new ArrayList<>();
        new SpeechPcmPlayer(rate -> output).play(blocks(new short[] {1, 2, 3}), 16000,
                () -> events.add("start"), () -> false, () -> 1,
                played -> events.add("played " + played));
        assertTrue(output.head > 3);
        assertEquals(Arrays.asList("start", "played 3"), events);
        assertFalse(output.discarded);
    }

    @Test public void stopDiscardsCurrentAudioAndAllowsNextPlay() throws Exception {
        FakeOutput first = new FakeOutput(), second = new FakeOutput();
        SpeechPcmPlayer player = new SpeechPcmPlayer(rate -> first.closes == 0 ? first : second);
        AtomicBoolean cancelled = new AtomicBoolean();
        assertThrows(InterruptedException.class, () -> player.play(blocks(new short[12]), 16000,
                () -> cancelled.set(true), cancelled::get));
        assertTrue(first.discarded);
        assertEquals(1, first.closes);
        assertTrue(first.head < 12);
        player.play(blocks(new short[4]), 16000, () -> {}, () -> false);
        assertEquals(4, second.head);
        assertFalse(second.discarded);
    }

    @Test public void cancellationDuringOpenPreventsStalePlayback() {
        FakeOutput output = new FakeOutput();
        AtomicBoolean cancelled = new AtomicBoolean();
        SpeechPcmPlayer player = new SpeechPcmPlayer(rate -> {
            cancelled.set(true);
            return output;
        });
        assertThrows(InterruptedException.class,
                () -> player.play(blocks(new short[5]), 16000, () -> fail("stale start"), cancelled::get));
        assertEquals(0, output.starts);
        assertTrue(output.discarded);
        assertEquals(1, output.closes);
    }

    @Test public void errorAfterFirstBlockDoesNotCountAsSentenceCompletion() {
        FakeOutput output = new FakeOutput();
        SpeechPcmPlayer player = new SpeechPcmPlayer(rate -> output);
        assertThrows(IOException.class, () -> player.play(
                blocks(new short[4], SpeechPcmPlayer.ERROR), 16000, () -> {}, () -> false));
        assertEquals(1, output.starts);
        assertEquals(1, output.closes);
        assertTrue(output.discarded);
    }

    @Test public void writeFailureDiscardsAndReleasesTrack() {
        FakeOutput output = new FakeOutput();
        output.fail = true;
        SpeechPcmPlayer player = new SpeechPcmPlayer(rate -> output);
        assertThrows(IOException.class,
                () -> player.play(blocks(new short[5]), 16000, () -> fail("unexpected start"), () -> false));
        assertEquals(1, output.closes);
        assertTrue(output.discarded);
    }
}
