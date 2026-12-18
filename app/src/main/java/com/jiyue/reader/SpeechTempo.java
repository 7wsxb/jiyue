package com.jiyue.reader;

import java.util.ArrayDeque;

/**
 * Streaming mono WSOLA. The device always runs at its native rate. Source
 * positions advance at the requested tempo, while the waveform match can
 * move within a small neighbourhood without accumulating timing drift.
 */
final class SpeechTempo implements SpeechPcmPlayer.Output {
    private final SpeechPcmPlayer.Device device;
    private final int hop, overlap, search;
    private final short[] input, output, tail;
    private final float[] fade;
    private final ArrayDeque<Span> timeline = new ArrayDeque<>();
    private int buffered, pending, written;
    private long base, rendered, heard, sourceHead;
    private double cursor;
    private float speed = 1f;
    private boolean ending, blend;

    private static final class Span {
        final long outputEnd, sourceEnd;

        Span(long outputEnd, long sourceEnd) {
            this.outputEnd = outputEnd;
            this.sourceEnd = sourceEnd;
        }
    }

    SpeechTempo(SpeechPcmPlayer.Device device, int rate) {
        this.device = device;
        hop = rate / 50;       // 20 ms
        overlap = rate / 100;  // 10 ms
        search = rate / 125;   // ±8 ms
        input = new short[4 * hop];
        output = new short[hop];
        tail = new short[overlap];
        fade = new float[overlap];
        for (int i = 0; i < overlap; i++)
            fade[i] = (float)(.5 - .5 * Math.cos(Math.PI * (i + 1) / overlap));
    }

    @Override public int audioSessionId() { return device.audioSessionId(); }
    @Override public int bufferFrames() { return device.bufferFrames(); }
    @Override public void start() { device.start(); }
    @Override public void close(boolean discard) { device.close(discard); }
    @Override public void finishInput() { ending = true; }

    @Override public void setSpeed(float factor) throws SpeechPcmPlayer.SpeedRejected {
        // Live switches can retime an already synthesized 2x batch to 0.5x.
        if (!(factor >= .25f && factor <= 3f))
            throw new SpeechPcmPlayer.SpeedRejected(new IllegalArgumentException("Invalid tempo"));
        speed = factor;
    }

    @Override public int write(short[] data, int offset, int count) {
        int result = drain();
        if (result <= 0) return result;
        // The player may prime a short track with silence after finishInput.
        // This padding is neither stretched nor counted as source progress.
        if (ending) return device.write(data, offset, count);
        if (speed == 1f && !blend && cursor == base + buffered) {
            int accepted = device.write(data, offset, count);
            if (accepted > 0) {
                cursor += accepted;
                base = (long)cursor;
                buffered = 0;
                record(accepted);
            }
            return accepted;
        }
        int take = Math.min(count, input.length - buffered);
        System.arraycopy(data, offset, input, buffered, take);
        buffered += take;
        result = drain();
        return result < 0 ? result : take;
    }

    // Consume only complete hops until the producer signals end of input.
    // Keep an unfinished device write intact across short writes and stalls.
    private int drain() {
        while (true) {
            if (written == pending) {
                int at = (int)Math.round(cursor - base);
                double left = base + buffered - cursor;
                if (left <= 0) return 1;
                if (!ending && (left < (double)speed * hop || buffered - at < hop + overlap + search))
                    return 1;
                int length = Math.max(1, Math.min(hop, (int)Math.round(left / speed)));
                boolean last = ending && left <= (length + .5) * speed;
                int start = last ? Math.max(0, buffered - length) : at;
                if (blend && speed != 1f && !last) start = match(start);
                for (int i = 0; i < length; i++) {
                    int sample = start + i < buffered ? input[start + i] : 0;
                    if (blend && i < overlap) sample = Math.round(tail[i] + fade[i] * (sample - tail[i]));
                    output[i] = (short)sample;
                }
                blend = !last && speed != 1f;
                if (blend) {
                    for (int i = 0; i < overlap; i++) {
                        int index = start + length + i;
                        tail[i] = index < buffered ? input[index] : 0;
                    }
                }
                cursor = last ? base + buffered : cursor + (double)speed * length;
                int drop = Math.max(0, (int)(cursor - base) - search);
                buffered -= drop;
                System.arraycopy(input, drop, input, 0, buffered);
                base += drop;
                written = 0;
                pending = length;
                record(length);
            }
            int n = device.write(output, written, pending - written);
            if (n <= 0) return n;
            if (n > pending - written) return -1;
            written += n;
        }
    }

    // Normalized correlation. Prefer the nominal position in quiet passages.
    private int match(int at) {
        int lo = Math.max(0, at - search);
        int hi = Math.min(at + search, buffered - hop - overlap);
        if (hi < lo) return Math.max(0, Math.min(at, buffered - hop));
        long energy = 0;
        for (int i = 0; i < overlap; i += 2) energy += tail[i] * tail[i];
        if (energy < overlap * 32L) return Math.min(at, hi);
        int best = lo;
        double score = Double.NEGATIVE_INFINITY;
        for (int pos = lo; pos <= hi; pos++) {
            long cross = 0, norm = 0;
            for (int i = 0; i < overlap; i += 2) {
                int sample = input[pos + i];
                norm += sample * sample;
                cross += sample * tail[i];
            }
            double value = cross / Math.sqrt((double)energy * (norm + 1))
                    - .05 * Math.abs(pos - at) / search;
            if (value > score) {
                best = pos;
                score = value;
            }
        }
        return best;
    }

    private void record(int length) {
        rendered += length;
        timeline.addLast(new Span(rendered, Math.round(cursor)));
    }

    @Override public long played() {
        // The producer may be preparing the next sentence. Keep feeding an
        // already accepted block even if no new input reaches write() yet.
        if (written < pending && drain() < 0) throw new IllegalStateException("音频写入失败");
        long head = device.played();
        while (!timeline.isEmpty()) {
            Span span = timeline.peekFirst();
            if (head < span.outputEnd) {
                long elapsed = Math.max(0, head - heard);
                return sourceHead + (span.sourceEnd - sourceHead) * elapsed / (span.outputEnd - heard);
            }
            heard = span.outputEnd;
            sourceHead = span.sourceEnd;
            timeline.removeFirst();
        }
        return sourceHead;
    }
}
