package com.jiyue.reader;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.Assert.*;

/** Host tests use a deliberately slow PCM device and an explicitly pumped main queue. */
public final class JiyueSpeechTest {
    private static final String MULTI = "🌙风。山。水。";
    private final Queue<Runnable> main = new ConcurrentLinkedQueue<>();
    private final List<String> generated = new CopyOnWriteArrayList<>();
    private final List<String> events = new ArrayList<>();
    private final List<Output> outputs = new CopyOnWriteArrayList<>();
    private final CountDownLatch gate = new CountDownLatch(1);
    private final CountDownLatch released = new CountDownLatch(1);
    private final CountDownLatch full = new CountDownLatch(1);
    private volatile boolean manualHead, failWrite;
    private volatile float rejectFactor;
    private final List<Integer> outputRates = new CopyOnWriteArrayList<>();
    private JiyueSpeech speech;

    private final class Output implements SpeechPcmPlayer.Output {
        final List<Short> samples = new CopyOnWriteArrayList<>();
        final List<Float> factors = new CopyOnWriteArrayList<>();
        volatile boolean started, closed, discarded;
        volatile int head, polls;
        int calls;

        @Override public int bufferFrames() { return 4; }
        @Override public int write(short[] data, int offset, int count) {
            if (failWrite) return -6;
            if (++calls % 3 == 1) return 0;
            samples.add(data[offset]);
            return 1;
        }
        @Override public void start() { started = true; }
        @Override public void setSpeed(float factor) throws SpeechPcmPlayer.SpeedRejected {
            factors.add(factor);
            if (factor == rejectFactor) throw new SpeechPcmPlayer.SpeedRejected(new IllegalArgumentException());
        }
        @Override public long played() {
            polls++;
            if (manualHead) return head;
            return started && samples.size() >= bufferFrames() ? samples.size() : 0;
        }
        @Override public void close(boolean discard) {
            discarded = discard;
            closed = true;
        }
    }

    @Before public void setUp() {
        JiyueSpeech.Model model = new JiyueSpeech.Model() {
            @Override public int sampleRate(int sid) { return sid == 9 ? 22050 : 16000; }
            @Override public boolean generate(String text, int sid, float speed, JiyueTts.Sink sink)
                    throws IOException {
                generated.add(text + "/" + sid + "/" + speed);
                if (text.equals("失败")) throw new IOException("unavailable");
                if (text.equals(MULTI)) {
                    return sink.onPcm(new short[] {1, 2}, 0, 4)
                            && sink.onPcm(new short[] {3}, 0, 4)
                            && sink.onPcm(new short[] {4, 5}, 4, 6)
                            && sink.onPcm(new short[] {6}, 6, 8);
                }
                if (text.equals("满队列")) {
                    for (int i = 0; i < 100; ++i) {
                        if (i == 12) full.countDown();
                        if (!sink.onPcm(new short[] {7}, 0, 1)) return false;
                    }
                    return true;
                }
                if (text.equals("流式") && !sink.onPcm(new short[] {11, 12}, 0, 1)) return false;
                if (text.equals("春暖花开") && !sink.onPcm(new short[] {1, 2}, 0, 4)) return false;
                if (text.equals("流式") || text.equals("等待") || text.equals("春暖花开")) {
                    try {
                        if (!gate.await(5, TimeUnit.SECONDS)) throw new IOException("timeout");
                    } catch (InterruptedException e) {
                        throw new IOException(e);
                    }
                }
                return sink.onPcm(new short[] {13, 14}, 0, text.length());
            }
            @Override public void release() { released.countDown(); }
        };
        speech = new JiyueSpeech(main::add, model, new SpeechPcmPlayer(sampleRate -> {
            outputRates.add(sampleRate);
            Output output = new Output();
            outputs.add(output);
            return output;
        }));
    }

    @After public void tearDown() throws Exception {
        gate.countDown();
        speech.close();
        assertTrue(released.await(5, TimeUnit.SECONDS));
    }

    private void speak(String text, int sid, float speed) {
        speech.speak(text, sid, speed, () -> events.add(text + "开始"),
                () -> events.add(text + "完成"), () -> events.add(text + "变速失败"),
                () -> events.add(text + "错误"));
    }

    private void pump() {
        Runnable callback;
        while ((callback = main.poll()) != null) callback.run();
    }

    private void await(BooleanSupplier ready) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        do {
            pump();
            if (ready.getAsBoolean()) return;
            Thread.sleep(3);
        } while (System.nanoTime() < deadline);
        fail("Timeout. Generated " + generated + ", callbacks " + events);
    }

    @Test public void streamsBeforeSynthesisEndsAndWaitsForRealPlayback() throws Exception {
        manualHead = true;
        speak("流式", 0, 1);
        speech.prepareNext("后续", 0, 1);
        await(() -> !outputs.isEmpty() && outputs.get(0).samples.size() == 2);
        Output device = outputs.get(0);
        assertTrue(device.started);
        assertTrue(events.isEmpty());
        device.head = 1;
        await(() -> events.contains("流式开始"));
        assertEquals(1, gate.getCount());
        gate.countDown();
        await(() -> generated.size() == 2 && device.samples.size() >= 4);
        assertEquals(Arrays.asList((short)11, (short)12, (short)13, (short)14),
                device.samples.subList(0, 4));
        assertEquals(Collections.singletonList("流式开始"), events);
        assertFalse(device.closed);
        device.head = 4;
        await(() -> events.contains("流式完成"));
        assertTrue(device.closed);
        assertFalse(device.discarded);
        manualHead = false;
        speak("后续", 0, 1);
        await(() -> events.contains("后续完成"));
        assertEquals(Arrays.asList("流式/0/1.0", "后续/0/1.0"), generated);
        assertEquals(Arrays.asList("流式开始", "流式完成", "后续开始", "后续完成"), events);
    }

    @Test public void liveSpeedIsRelativeToSynthesisAndDoesNotCarryOverToTheNextJob() throws Exception {
        manualHead = true;
        speak("当前", 0, .75f);
        speech.prepareNext("后续", 0, .75f);
        await(() -> generated.size() == 2 && !outputs.isEmpty() && outputs.get(0).started);
        Output current = outputs.get(0);
        current.head = 1;
        await(() -> events.contains("当前开始"));
        assertEquals(Collections.singletonList(.75f), current.factors);
        assertTrue(speech.changeSpeed(2f));
        await(() -> current.factors.size() == 2 && generated.contains("后续/0/2.0"));
        assertTrue(speech.changeSpeed(1.5f));
        await(() -> current.factors.size() == 3 && generated.contains("后续/0/1.5"));
        assertEquals(Arrays.asList(.75f, 2f, 1.5f), current.factors);
        assertEquals(1, outputs.size());
        assertFalse(current.closed);
        assertEquals(Collections.singletonList("当前开始"), events);
        current.head = 2;
        await(() -> events.contains("当前完成"));
        manualHead = false;
        speak("后续", 0, 1.5f);
        await(() -> events.contains("后续完成"));
        assertEquals(Arrays.asList("当前/0/1.0", "后续/0/1.0", "后续/0/2.0", "后续/0/1.5"), generated);
        assertTrue(outputs.get(1).factors.isEmpty());
    }

    @Test public void slowdownUsesTheBatchSynthesisRateAndCanReuseNormalAudio() throws Exception {
        manualHead = true;
        speak("当前", 3, 1.5f);
        speech.prepareNext("后续", 3, 1.5f);
        await(() -> generated.size() == 2 && !outputs.isEmpty() && outputs.get(0).started);
        assertTrue(speech.changeSpeed(1f));
        await(() -> generated.contains("后续/3/1.0"));
        assertTrue(speech.changeSpeed(.75f));
        Output current = outputs.get(0);
        await(() -> current.factors.contains(.5f));
        current.head = 2;
        await(() -> events.contains("当前完成"));
        manualHead = false;
        speak("后续", 3, .75f);
        await(() -> events.contains("后续完成"));
        assertEquals(Arrays.asList("当前/3/1.5", "后续/3/1.5", "后续/3/1.0"), generated);
        assertEquals(Collections.singletonList(.75f), outputs.get(1).factors);
    }

    @Test public void rejectedSlowdownRetriesNativelyWithoutRejectingOtherFactors() throws Exception {
        rejectFactor = .75f;
        speak("当前", 0, .75f);
        await(() -> events.contains("当前变速失败"));
        assertTrue(outputs.get(0).discarded);
        speech.stop();
        speak("当前", 0, .75f);
        speech.prepareNext("后续", 0, .75f);
        await(() -> events.contains("当前完成"));
        speak("后续", 0, .75f);
        await(() -> events.contains("后续完成"));
        assertEquals(Arrays.asList("当前/0/1.0", "当前/0/0.75", "后续/0/0.75"), generated);
        assertTrue(outputs.get(1).factors.isEmpty());
        assertTrue(outputs.get(2).factors.isEmpty());
        manualHead = true;
        speak("新", 0, 1f);
        await(() -> outputs.size() == 4 && outputs.get(3).started);
        assertFalse(speech.changeSpeed(.75f));
        assertTrue(speech.changeSpeed(1.5f));
        await(() -> outputs.get(3).factors.contains(1.5f));
    }

    @Test public void rejectedFastPlaybackStopsAtModelCeilingWithoutRetryingTheSameRatio() throws Exception {
        rejectFactor = 1.5f;
        speak("快", 8, 3f);
        await(() -> events.contains("快错误"));
        assertEquals(Collections.singletonList("快/8/2.0"), generated);
        assertEquals(Collections.singletonList(1.5f), outputs.get(0).factors);
        speech.prepareNext("再试", 8, 3f);
        await(() -> generated.size() == 2);
        speak("再试", 8, 3f);
        await(() -> events.contains("再试错误"));
        assertEquals(Arrays.asList("快错误", "再试错误"), events);
        assertEquals(1, outputs.size());
        assertEquals("再试/8/2.0", generated.get(1));
        speak("较慢", 8, 2f);
        await(() -> events.contains("较慢完成"));
    }

    @Test public void prefetchedRangesWaitForTheirFirstPlayedFrameAndSurviveHeadJumps() throws Exception {
        manualHead = true;
        speech.prepareNext(MULTI, 0, 1);
        await(() -> generated.size() == 1);
        assertTrue(outputs.isEmpty());
        speech.speak(MULTI, 0, 1, () -> events.add("start"), () -> events.add("done"),
                () -> fail("speed"), () -> fail("synthesis"), at -> events.add("at " + at));
        speech.prepareNext("后续", 0, 1);
        await(() -> generated.size() == 2 && !outputs.isEmpty() && outputs.get(0).samples.size() >= 6);
        Output device = outputs.get(0);
        assertTrue(events.isEmpty());

        device.head = 1;
        await(() -> events.size() >= 2);
        assertEquals(Arrays.asList("start", "at 0"), events);
        device.head = 3;
        int polls = device.polls;
        await(() -> device.polls >= polls + 2);
        // Both blocks of the first range have played. No frame of the second has played.
        assertEquals(Arrays.asList("start", "at 0"), events);
        device.head = 6;
        await(() -> events.contains("done"));
        assertEquals(Arrays.asList("start", "at 0", "at 4", "at 6", "done"), events);
        assertEquals(Arrays.asList(MULTI + "/0/1.0", "后续/0/1.0"), generated);
    }

    @Test public void tencentEstimatesOnlySealedSpansFromPlayedFrames() throws Exception {
        manualHead = true;
        speak("春暖花开", 8, .75f);
        speech.prepareNext("后续", 8, .75f);
        await(() -> !outputs.isEmpty() && outputs.get(0).samples.size() == 2);
        Output device = outputs.get(0);
        assertEquals(0, speech.restartOffset());
        device.head = 2;
        await(() -> events.contains("春暖花开开始"));
        assertEquals(0, speech.restartOffset()); // Two more frames are still being generated.
        gate.countDown();
        await(() -> generated.size() == 2 && device.samples.size() >= 4);
        assertEquals(2, speech.restartOffset()); // Head is unchanged, last span is now complete.
        device.head = 3;
        await(() -> speech.restartOffset() == 3);
        assertEquals(Collections.singletonList("春暖花开开始"), events);
        speech.stop();
        assertEquals(0, speech.restartOffset());
    }

    @Test public void tencentRestartsMixedTextAtTheAudibleSpanBoundary() throws Exception {
        manualHead = true;
        for (String value : Arrays.asList("票价￥123.45元。", "播放Android系统。", "今天🌙真美。")) {
            int index = outputs.size();
            speak(value, 9, 1);
            await(() -> outputs.size() > index && outputs.get(index).samples.size() >= 4);
            outputs.get(index).head = 1;
            await(() -> events.contains(value + "开始"));
            assertEquals(0, speech.restartOffset());
            speech.stop();
        }
    }

    @Test public void tencentWaitsUntilTheNextSpanIsActuallyAudible() throws Exception {
        manualHead = true;
        speech.prepareNext(MULTI, 8, 1);
        speak(MULTI, 8, 1);
        await(() -> !outputs.isEmpty() && outputs.get(0).samples.size() >= 6);
        Output device = outputs.get(0);
        device.head = 3;
        await(() -> events.contains(MULTI + "开始"));
        assertEquals(0, speech.restartOffset()); // First span contains a surrogate pair.
        device.head = 4;
        await(() -> speech.restartOffset() == 4);
        device.head = 5;
        int polls = device.polls;
        await(() -> device.polls >= polls + 2);
        assertEquals(4, speech.restartOffset()); // Never restart on the closing punctuation.
    }

    @Test public void playbackRateFollowsTheSelectedModelAcrossPrefetches() throws Exception {
        speak("当前", 0, 1);
        speech.prepareNext("后续", 9, 1);
        await(() -> events.contains("当前完成"));
        speak("后续", 9, 1);
        await(() -> events.contains("后续完成"));
        speak("切换", 8, 1);
        await(() -> events.contains("切换完成"));
        assertEquals(Arrays.asList(16000, 22050, 16000), outputRates);
    }

    @Test public void lookaheadRequiresSameTextVoiceAndSpeed() throws Exception {
        speech.prepareNext("甲", 0, 1);
        await(() -> generated.size() == 1);
        speech.prepareNext("甲", 0, 1);
        speak("甲", 1, 1);
        await(() -> events.contains("甲完成"));
        speech.prepareNext("乙", 1, 1);
        await(() -> generated.size() == 3);
        speak("乙", 1, 1.5f);
        await(() -> events.contains("乙完成"));
        speech.prepareNext("丙", 1, 1.5f);
        await(() -> generated.size() == 5);
        speak("丁", 1, 1.5f);
        await(() -> events.contains("丁完成"));
        assertEquals(Arrays.asList("甲/0/1.0", "甲/1/1.0", "乙/1/1.0", "乙/1/1.5",
                "丙/1/1.5", "丁/1/1.5"), generated);
    }

    @Test public void replacingFullLookaheadUnblocksProducer() throws Exception {
        speech.prepareNext("满队列", 0, 1);
        assertTrue(full.await(5, TimeUnit.SECONDS));
        speech.prepareNext("新", 7, 1);
        speak("新", 7, 1);
        await(() -> events.contains("新完成"));
        assertEquals(Arrays.asList("满队列/0/1.0", "新/7/1.0"), generated);
        assertEquals(Arrays.asList("新开始", "新完成"), events);
    }

    @Test public void stopDiscardsInFlightAudioAndAlreadyPostedCallbacks() throws Exception {
        manualHead = true;
        speech.speak("旧", 3, 1, () -> events.add("旧开始"), () -> events.add("旧完成"),
                () -> fail("speed"), () -> fail("synthesis"), at -> events.add("旧位置" + at));
        await(() -> !outputs.isEmpty() && outputs.get(0).started);
        Output old = outputs.get(0);
        old.head = 1;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (main.size() < 2 && System.nanoTime() < deadline) Thread.sleep(2);
        assertEquals(2, main.size());
        speech.stop();
        manualHead = false;
        speak("新", 7, 1);
        await(() -> events.contains("新完成"));
        assertTrue(old.closed && old.discarded);
        assertEquals(Arrays.asList("新开始", "新完成"), events);
    }

    @Test public void closeWaitsForRunningProducerAndSkipsQueuedLookahead() throws Exception {
        speak("等待", 4, 1);
        await(() -> !generated.isEmpty());
        speech.prepareNext("后续", 4, 1);
        speech.close();
        assertEquals(1, released.getCount());
        gate.countDown();
        assertTrue(released.await(5, TimeUnit.SECONDS));
        pump();
        assertTrue(events.isEmpty());
        assertEquals(Collections.singletonList("等待/4/1.0"), generated);
        assertTrue(outputs.isEmpty());
    }

    @Test public void errorsDoNotAdvanceOrBlockLaterPlayback() throws Exception {
        speak("失败", 0, 1);
        await(() -> events.contains("失败错误"));
        failWrite = true;
        speak("设备", 0, 1);
        await(() -> events.contains("设备错误"));
        assertTrue(outputs.get(0).discarded);
        failWrite = false;
        speak("重试", 0, 1);
        await(() -> events.contains("重试完成"));
        assertEquals(Arrays.asList("失败错误", "设备错误", "重试开始", "重试完成"), events);
    }

    @Test public void rejectsHeapAndTruncatedBuffersBeforeJni() {
        assertThrows(IOException.class, () -> new JiyueTts(50001, ByteBuffer.allocate(16)));
        ByteBuffer shortView = ByteBuffer.allocateDirect(32);
        shortView.position(20);
        assertThrows(IOException.class, () -> new JiyueTts(50001, shortView));
    }
}
