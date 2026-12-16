package com.jiyue.reader;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.PlaybackParams;

import java.io.IOException;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.DoubleSupplier;
import java.util.function.LongConsumer;

/** One worker owns the AudioTrack. The control thread can cancel without waiting on audio I/O. */
final class SpeechPcmPlayer {
    static final class SpeedRejected extends IOException {
        SpeedRejected(Throwable cause) { super("播放设备不支持当前变速比例", cause); }
    }

    interface Output {
        int bufferFrames();
        int write(short[] data, int offset, int count);
        void start();
        void setSpeed(float factor) throws SpeedRejected;
        long played();
        void close(boolean discard);
    }

    interface Factory {
        Output open(int sampleRate) throws IOException;
    }

    // Only these two objects may terminate a queue. A synth callback always carries samples.
    static final short[] END = new short[0], ERROR = new short[0];
    private final Factory factory;

    SpeechPcmPlayer() { this(AndroidOutput::new); }

    SpeechPcmPlayer(Factory factory) { this.factory = factory; }

    void play(BlockingQueue<short[]> blocks, int sampleRate, Runnable onStart,
              BooleanSupplier cancelled) throws IOException, InterruptedException {
        play(blocks, sampleRate, onStart, cancelled, () -> 1);
    }

    void play(BlockingQueue<short[]> blocks, int sampleRate, Runnable onStart,
              BooleanSupplier cancelled, DoubleSupplier playbackFactor) throws IOException, InterruptedException {
        play(blocks, sampleRate, onStart, cancelled, playbackFactor, ignored -> {});
    }

    void play(BlockingQueue<short[]> blocks, int sampleRate, Runnable onStart,
              BooleanSupplier cancelled, DoubleSupplier playbackFactor, LongConsumer onPlayed)
            throws IOException, InterruptedException {
        check(cancelled);
        short[] first = blocks.take();
        check(cancelled);
        if (first.length == 0 || sampleRate <= 0) throw new IOException("没有可播放的语音");
        Output output = factory.open(sampleRate);
        boolean complete = false;
        try {
            stream(output, blocks, first, onStart, cancelled, playbackFactor, onPlayed);
            complete = !cancelled.getAsBoolean();
        } finally {
            output.close(!complete);
        }
    }

    private void stream(Output output, BlockingQueue<short[]> blocks, short[] block,
                        Runnable onStart, BooleanSupplier cancelled, DoubleSupplier playbackFactor,
                        LongConsumer onPlayed)
            throws IOException, InterruptedException {
        int capacity = output.bufferFrames();
        if (capacity <= 0) throw new IOException("音频缓冲区不可用");
        int offset = 0;
        long sent = 0, played = 0, lastProgress = System.nanoTime();
        boolean ending = false;
        float applied = 1f;
        while (true) {
            check(cancelled);
            long head = output.played();
            if (head > played) {
                if (played == 0) {
                    onStart.run();
                    check(cancelled);
                }
                played = head;
                onPlayed.accept(Math.min(played, sent));
                lastProgress = System.nanoTime();
            }
            // Only the playback head confirms the final frame has actually been heard.
            if (ending && played >= sent) return;
            float requested = (float) playbackFactor.getAsDouble();
            if (requested != applied) {
                output.setSpeed(requested);
                applied = requested;
            }
            if (System.nanoTime() - lastProgress > TimeUnit.SECONDS.toNanos(8))
                throw new IOException("音频播放超时");
            if (offset == block.length) {
                if (ending) {
                    Thread.sleep(5);
                    continue;
                }
                short[] next = blocks.poll(5, TimeUnit.MILLISECONDS);
                if (next == null) continue;
                ending = next == END;
                if (!ending && next.length == 0) throw new IOException("语音合成失败");
                if (ending && played >= sent) return;
                // Prime a short final block without counting silence as part of the sentence.
                block = ending ? new short[capacity] : next;
                offset = 0;
            }
            check(cancelled);
            int count = output.write(block, offset, block.length - offset);
            if (count < 0 || count > block.length - offset)
                throw new IOException("音频写入失败 " + count);
            if (count == 0) {
                Thread.sleep(5);
                continue;
            }
            offset += count;
            if (sent == 0) {
                check(cancelled);
                output.start();
            }
            if (!ending) sent += count;
        }
    }

    private static void check(BooleanSupplier cancelled) throws InterruptedException {
        if (Thread.interrupted() || cancelled.getAsBoolean()) throw new InterruptedException();
    }

    private static final class AndroidOutput implements Output {
        private final AudioTrack track;

        AndroidOutput(int sampleRate) throws IOException {
            int mono = AudioFormat.CHANNEL_OUT_MONO;
            int format = AudioFormat.ENCODING_PCM_16BIT;
            int minimum = AudioTrack.getMinBufferSize(sampleRate, mono, format);
            if (minimum <= 0) throw new IOException("设备不支持此语音格式");
            track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setAudioFormat(new AudioFormat.Builder().setSampleRate(sampleRate)
                            .setChannelMask(mono).setEncoding(format).build())
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    // A live switch from 0.75x to 2x needs more than 2.67 minimum buffers.
                    .setBufferSizeInBytes(Math.max(minimum * 3, sampleRate / 8 * Short.BYTES))
                    .build();
        }

        @Override public int bufferFrames() { return track.getBufferSizeInFrames(); }

        @Override public int write(short[] data, int offset, int count) {
            return track.write(data, offset, count, AudioTrack.WRITE_NON_BLOCKING);
        }

        @Override public void start() { track.play(); }

        @Override public void setSpeed(float factor) throws SpeedRejected {
            try {
                track.setPlaybackParams(new PlaybackParams().allowDefaults()
                        .setAudioFallbackMode(PlaybackParams.AUDIO_FALLBACK_MODE_FAIL)
                        .setPitch(1f).setSpeed(factor));
            } catch (IllegalArgumentException | IllegalStateException | UnsupportedOperationException rejected) {
                throw new SpeedRejected(rejected);
            }
        }

        @Override public long played() { return Integer.toUnsignedLong(track.getPlaybackHeadPosition()); }

        @Override public void close(boolean discard) {
            try {
                if (discard) {
                    track.pause();
                    track.flush();
                }
            } finally {
                track.release();
            }
        }
    }
}
