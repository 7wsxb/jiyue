package com.jiyue.reader;

import android.content.res.AssetFileDescriptor;
import android.content.res.AssetManager;
import android.os.Handler;

import java.io.FileInputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/** Service-thread controls. One native producer and one AudioTrack consumer. */
final class JiyueSpeech implements AutoCloseable {
    private static final int RATE = 16000;
    // Serialize native model ownership even across rapid service restarts.
    private static final ThreadPoolExecutor SYNTHESIS = new ThreadPoolExecutor(
            1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
            r -> new Thread(r, "JiyueSynthesis"));
    private final ExecutorService playback = Executors.newSingleThreadExecutor(
            r -> new Thread(r, "JiyuePlayback"));
    private final Consumer<Runnable> main;
    private final Model model;
    private final SpeechPcmPlayer player;
    private Job active, pending;
    private boolean closed;

    interface Model {
        boolean generate(String text, int sid, float speed, JiyueTts.Sink sink) throws IOException;
        void release();
    }

    JiyueSpeech(Handler main, AssetManager assets) {
        this(main::post, new NativeModel(assets), new SpeechPcmPlayer());
    }

    JiyueSpeech(Consumer<Runnable> main, Model model, SpeechPcmPlayer player) {
        this.main = main;
        this.model = model;
        this.player = player;
    }

    private static final class Range {
        final long firstFrame;
        final int startUtf16;

        Range(long firstFrame, int startUtf16) {
            this.firstFrame = firstFrame;
            this.startUtf16 = startUtf16;
        }
    }

    private final class Job implements Runnable {
        final String text;
        final int sid;
        final float speed;
        volatile float playbackFactor = 1f;
        // Backpressure bounds both the current audio and the lookahead. Each
        // native block holds at most 48 * 320 mono samples.
        final ArrayBlockingQueue<short[]> blocks = new ArrayBlockingQueue<>(12);
        final ConcurrentLinkedQueue<Range> ranges = new ConcurrentLinkedQueue<>();
        private long generatedFrames;
        private int lastStart = -1;
        volatile boolean cancelled;

        Job(String text, int sid, float speed) {
            this.text = text;
            this.sid = sid;
            this.speed = speed;
        }

        boolean matches(String value, int voice, float rate) {
            return sid == voice && speed == rate && text.equals(value);
        }

        @Override public void run() {
            if (cancelled) return;
            boolean success = false;
            try {
                // Standalone punctuation has no phones. Retain a short pause.
                if (text.codePoints().noneMatch(Character::isLetterOrDigit)) {
                    success = enqueue(new short[RATE / 8]);
                } else {
                    success = model.generate(text, sid, speed, this::onPcm);
                }
            } catch (IOException | RuntimeException | LinkageError ignored) {
                // A failed lookahead surfaces only when selected for playback.
            } finally {
                enqueue(success ? SpeechPcmPlayer.END : SpeechPcmPlayer.ERROR);
            }
        }

        private boolean onPcm(short[] pcm, int begin, int end) {
            if (cancelled || pcm.length == 0) return false;
            // Publish the marker before the audio. Native synthesis may emit many blocks
            // for one span, and a lookahead may have run before this job was selected.
            if (begin != lastStart) {
                ranges.add(new Range(generatedFrames, begin));
                lastStart = begin;
            }
            generatedFrames += pcm.length;
            return enqueue(pcm);
        }

        private void reportRanges(long played, IntConsumer listener) {
            Range range;
            // The head counts completed frames. At equality the new span is still queued.
            while ((range = ranges.peek()) != null && range.firstFrame < played) {
                ranges.remove();
                int start = range.startUtf16;
                post(() -> listener.accept(start));
            }
        }

        private boolean enqueue(short[] block) {
            if (cancelled) return false;
            try {
                blocks.put(block);
                return !cancelled;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                blocks.clear();
                blocks.offer(SpeechPcmPlayer.ERROR);
                return false;
            }
        }

        void cancel() {
            cancelled = true;
            SYNTHESIS.remove(this);
            // Wake either a full producer queue or a consumer waiting for PCM.
            blocks.clear();
            blocks.offer(SpeechPcmPlayer.END);
        }

        void post(Runnable callback) {
            main.accept(() -> {
                if (active == this) callback.run();
            });
        }
    }

    void prepareNext(String text, int sid, float speed) {
        if (closed || (pending != null && pending.matches(text, sid, speed))) return;
        if (pending != null) pending.cancel();
        pending = new Job(text, sid, speed);
        SYNTHESIS.execute(pending);
    }

    boolean changeSpeed(float speed) {
        if (active == null || active.cancelled) return false;
        // Only the current PCM was synthesized at the old rate. Future jobs use the new
        // synthesis speed directly, so their playback factor starts at one.
        active.playbackFactor = speed / active.speed;
        if (pending != null) prepareNext(pending.text, pending.sid, speed);
        return true;
    }

    void speak(String text, int sid, float speed, Runnable onStart, Runnable onDone,
               Runnable onSpeedRejected, Runnable onError) {
        speak(text, sid, speed, onStart, onDone, onSpeedRejected, onError, ignored -> {});
    }

    void speak(String text, int sid, float speed, Runnable onStart, Runnable onDone,
               Runnable onSpeedRejected, Runnable onError, IntConsumer onRangeStart) {
        if (closed) throw new IllegalStateException("Speech is closed");
        if (active != null) active.cancel();
        prepareNext(text, sid, speed);
        Job job = pending;
        pending = null;
        active = job;
        playback.execute(() -> {
            try {
                player.play(job.blocks, RATE, () -> job.post(onStart), () -> job.cancelled,
                        () -> job.playbackFactor, played -> job.reportRanges(played, onRangeStart));
                if (!job.cancelled) job.post(onDone);
            } catch (SpeechPcmPlayer.SpeedRejected unsupported) {
                job.cancel();
                job.post(onSpeedRejected);
            } catch (IOException | RuntimeException | InterruptedException failure) {
                if (!job.cancelled) {
                    job.cancel();
                    job.post(onError);
                }
            }
        });
    }

    void stop() {
        if (active != null) active.cancel();
        if (pending != null) pending.cancel();
        active = pending = null;
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        stop();
        playback.shutdownNow();
        SYNTHESIS.execute(model::release);
    }

    static final class NativeModel implements Model {
        private final AssetManager assets;
        private JiyueTts voice;
        private int loadedSid = -1;

        NativeModel(AssetManager assets) { this.assets = assets; }

        @Override public boolean generate(String text, int sid, float speed, JiyueTts.Sink sink)
                throws IOException {
            if (voice == null || sid != loadedSid) {
                release();
                System.loadLibrary("jiyue_tts");
                try (AssetFileDescriptor fd = assets.openFd(JiyueVoiceData.asset(sid));
                     FileInputStream input = fd.createInputStream()) {
                    voice = new JiyueTts(JiyueVoiceData.id(sid), input.getChannel().map(
                            FileChannel.MapMode.READ_ONLY, fd.getStartOffset(), fd.getLength()));
                    loadedSid = sid;
                }
            }
            return voice.speak(text, speed, 1f, sink);
        }

        @Override public void release() {
            if (voice != null) voice.close();
            voice = null;
            loadedSid = -1;
        }
    }
}
