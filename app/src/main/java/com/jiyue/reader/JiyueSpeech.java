package com.jiyue.reader;

import android.content.res.AssetFileDescriptor;
import android.content.res.AssetManager;
import android.os.Handler;

import java.io.FileInputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;

/** Service-thread controls. One native producer and one AudioTrack consumer. */
final class JiyueSpeech implements AutoCloseable {
    // Serialize native model ownership even across rapid service restarts.
    private static final ThreadPoolExecutor SYNTHESIS = new ThreadPoolExecutor(
            1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
            r -> new Thread(r, "JiyueSynthesis"));
    private final ExecutorService playback = Executors.newSingleThreadExecutor(
            r -> new Thread(r, "JiyuePlayback"));
    private final Consumer<Runnable> main;
    private final Model model;
    private final SpeechPcmPlayer player;
    // Only the service thread reads or records device rejections. A rejected live
    // ratio (e.g. 0.375) need not rule out slowing a fresh 1x batch to 0.75.
    private final Set<Float> rejectedFactors = new HashSet<>();
    private Job active, pending;
    private boolean closed;

    interface Model {
        default int sampleRate(int sid) { return 16000; }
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
        final int startUtf16, endUtf16;
        volatile long endFrame; // Published by synthesis once all blocks of this span are known.
        volatile long played;   // Completed source frames reported by the playback head.

        Range(long firstFrame, int startUtf16, int endUtf16) {
            this.firstFrame = firstFrame;
            this.startUtf16 = startUtf16;
            this.endUtf16 = endUtf16;
        }

        int restartOffset(String text) {
            if (startUtf16 < 0 || endUtf16 <= startUtf16 || endUtf16 > text.length()) return 0;
            long total = endFrame - firstFrame;
            if (total <= 0) return startUtf16;
            // Number expansion, English and supplementary characters have no
            // reliable correspondence to UTF-16 length. Replay this span intact.
            for (int i = startUtf16; i < endUtf16; i++) {
                char c = text.charAt(i);
                if (Character.isSurrogate(c) || (Character.isLetterOrDigit(c)
                        && !Character.isIdeographic(c))) return startUtf16;
            }
            long elapsed = Math.min(played - firstFrame, total);
            int consumed = (int) (elapsed * (endUtf16 - startUtf16) / total);
            int at = Math.min(startUtf16 + consumed, endUtf16 - 1);
            while (at > startUtf16 && !Character.isIdeographic(text.charAt(at))) at--;
            return at;
        }
    }

    private final class Job implements Runnable {
        final String text;
        final int sid;
        final float synthesisSpeed;
        volatile float playbackFactor = 1f;
        private float attemptedFactor;
        // Backpressure bounds both the current audio and the lookahead. Each
        // native block holds at most 48 * 320 mono samples.
        final ArrayBlockingQueue<short[]> blocks = new ArrayBlockingQueue<>(12);
        final ConcurrentLinkedQueue<Range> ranges = new ConcurrentLinkedQueue<>();
        private long generatedFrames;
        private Range producing;
        private volatile Range audible;
        volatile boolean cancelled;

        Job(String text, int sid, float synthesisSpeed) {
            this.text = text;
            this.sid = sid;
            this.synthesisSpeed = synthesisSpeed;
        }

        boolean matches(String value, int voice, float rate) {
            return sid == voice && synthesisSpeed == rate && text.equals(value);
        }

        private float factorForDevice() {
            // Snapshot on the playback thread. The UI can change playbackFactor
            // while the device is still applying the previous request.
            attemptedFactor = playbackFactor;
            return attemptedFactor;
        }

        @Override public void run() {
            if (cancelled) return;
            boolean success = false;
            try {
                // Standalone punctuation has no phones. Retain a short pause.
                if (text.codePoints().noneMatch(Character::isLetterOrDigit)) {
                    success = enqueue(new short[model.sampleRate(sid) / 8]);
                } else {
                    success = model.generate(text, sid, synthesisSpeed, this::onPcm);
                }
            } catch (IOException | RuntimeException | LinkageError ignored) {
                // A failed lookahead surfaces only when selected for playback.
            } finally {
                if (success && producing != null) producing.endFrame = generatedFrames;
                enqueue(success ? SpeechPcmPlayer.END : SpeechPcmPlayer.ERROR);
            }
        }

        private boolean onPcm(short[] pcm, int begin, int end) {
            if (cancelled || pcm.length == 0) return false;
            // Publish the marker before the audio. Native synthesis may emit many blocks
            // for one span, and a lookahead may have run before this job was selected.
            if (producing == null || begin != producing.startUtf16) {
                if (producing != null) producing.endFrame = generatedFrames;
                producing = new Range(generatedFrames, begin, end);
                ranges.add(producing);
            }
            generatedFrames += pcm.length;
            return enqueue(pcm);
        }

        private void reportRanges(long played, IntConsumer listener) {
            Range range;
            // The head counts completed frames. At equality the new span is still queued.
            while ((range = ranges.peek()) != null && range.firstFrame < played) {
                ranges.remove();
                range.played = played;
                audible = range;
                int start = range.startUtf16;
                post(() -> listener.accept(start));
            }
            if (audible != null) audible.played = played;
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
        // All bundled voices have a 1x baseline. Prefer a pitch-preserving slowdown
        // on the player, falling back to native duration scaling if it was rejected.
        float synthesisSpeed = Math.max(1f, Math.min(2f, speed));
        if (speed < 1f && rejectedFactors.contains(speed)) synthesisSpeed = speed;
        if (closed || (pending != null && pending.matches(text, sid, synthesisSpeed))) return;
        if (pending != null) pending.cancel();
        pending = new Job(text, sid, synthesisSpeed);
        SYNTHESIS.execute(pending);
    }

    boolean changeSpeed(float speed) {
        if (active == null || active.cancelled || JiyueVoiceData.resynthesizeOnSpeedChange(active.sid))
            return false;
        float factor = speed / active.synthesisSpeed;
        if (rejectedFactors.contains(factor)) return false;
        active.playbackFactor = factor;
        if (pending != null) prepareNext(pending.text, pending.sid, speed);
        return true;
    }

    /** Relative to the current submission. Prefetched audio has no playback position. */
    int restartOffset() {
        if (active == null || active.cancelled || !JiyueVoiceData.tencent(active.sid)) return 0;
        Range range = active.audible;
        return range == null ? 0 : range.restartOffset(active.text);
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
        // A prefetched 1x job can serve both 1x and 0.75x requests.
        job.playbackFactor = speed / job.synthesisSpeed;
        if (rejectedFactors.contains(job.playbackFactor)) {
            job.cancel();
            job.post(onError);
            return;
        }
        playback.execute(() -> {
            try {
                player.play(job.blocks, model.sampleRate(job.sid), () -> job.post(onStart), () -> job.cancelled,
                        job::factorForDevice, played -> job.reportRanges(played, onRangeStart), job.sid);
                if (!job.cancelled) job.post(onDone);
            } catch (SpeechPcmPlayer.SpeedRejected unsupported) {
                job.cancel();
                job.post(() -> {
                    rejectedFactors.add(job.attemptedFactor);
                    // At the model ceiling, retrying the same faster playback
                    // would request the rejected ratio forever.
                    if (job.synthesisSpeed == 2f && job.attemptedFactor > 1f
                            && job.playbackFactor == job.attemptedFactor) onError.run();
                    else onSpeedRejected.run();
                });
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
        private final IntSupplier tencentRate;
        private JiyueTts voice;
        private int loadedSid = -1;

        NativeModel(AssetManager assets) { this(assets, TencentVoiceQuality::sampleRate); }

        NativeModel(AssetManager assets, IntSupplier tencentRate) {
            this.assets = assets;
            this.tencentRate = tencentRate;
        }

        @Override public int sampleRate(int sid) {
            return JiyueVoiceData.tencent(sid) ? tencentRate.getAsInt() : 16000;
        }

        @Override public boolean generate(String text, int sid, float speed, JiyueTts.Sink sink)
                throws IOException {
            if (voice == null || sid != loadedSid) {
                release();
                System.loadLibrary("jiyue_tts");
                int rate = sampleRate(sid);
                try (AssetFileDescriptor fd = assets.openFd(JiyueVoiceData.asset(sid, rate));
                     FileInputStream input = fd.createInputStream()) {
                    voice = new JiyueTts(JiyueVoiceData.id(sid), input.getChannel().map(
                            FileChannel.MapMode.READ_ONLY, fd.getStartOffset(), fd.getLength()));
                    if (voice.sampleRate() != rate) {
                        release();
                        throw new IOException("Unexpected voice sample rate");
                    }
                    loadedSid = sid;
                }
            }
            // DurIAN derives its own lexical boundaries from the unmarked text.
            byte[] groups = JiyueVoiceData.sogou(sid) ? null :
                    SpeechPhrasing.breaks(text, JiyueVoiceData.tencent(sid));
            return voice.speak(text, groups, JiyueVoiceData.modelSpeed(sid, speed), 1f, sink);
        }

        @Override public void release() {
            if (voice != null) voice.close();
            voice = null;
            loadedSid = -1;
        }
    }
}
