package com.jiyue.reader;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class ReadAloudSessionTest {
    private static final class FakeSpeech implements ReadAloudSession.Speech {
        final List<String> texts = new ArrayList<>();
        final List<String> ids = new ArrayList<>();
        final List<Float> speeds = new ArrayList<>();
        int stops;
        boolean accept = true;

        @Override public void setSpeed(float speed) { speeds.add(speed); }
        @Override public boolean speak(String text, String utteranceId) {
            texts.add(text);
            ids.add(utteranceId);
            return accept;
        }
        @Override public void stop() { stops++; }
        String lastId() { return ids.isEmpty() ? null : ids.get(ids.size() - 1); }
    }

    private static final class FakeSource implements ReadAloudSession.ChapterSource {
        final Map<Integer, String> chapters = new HashMap<>();
        final Set<Integer> failing = new HashSet<>();
        final List<Integer> requested = new ArrayList<>();
        boolean deferred;
        LoadCallback callback;
        int deferredChapter;

        @Override public void load(int chapter, LoadCallback callback) {
            requested.add(chapter);
            if (deferred) {
                this.callback = callback;
                deferredChapter = chapter;
                return;
            }
            if (failing.contains(chapter)) callback.failed("本机没有这一节。");
            else callback.loaded(chapters.get(chapter));
        }
        @Override public void cancel() { callback = null; }
        void complete() {
            LoadCallback pending = callback;
            callback = null;
            if (pending != null) {
                if (failing.contains(deferredChapter)) pending.failed("本机没有这一节。");
                else pending.loaded(chapters.get(deferredChapter));
            }
        }
    }

    private static final class Bookmark {
        final int chapter, offset;
        final boolean finished;
        Bookmark(int chapter, int offset, boolean finished) {
            this.chapter = chapter;
            this.offset = offset;
            this.finished = finished;
        }
    }

    private static final class Recorder implements ReadAloudSession.Listener {
        final List<ReadAloudState> states = new ArrayList<>();
        final List<Bookmark> bookmarks = new ArrayList<>();
        @Override public void onState(ReadAloudState state) { states.add(state); }
        @Override public void onBookmark(String bookId, int chapter, int offset, boolean finished) {
            bookmarks.add(new Bookmark(chapter, offset, finished));
        }
        ReadAloudState last() { return states.get(states.size() - 1); }
        Bookmark lastBookmark() { return bookmarks.get(bookmarks.size() - 1); }
    }

    private static ReadAloudSession session(FakeSpeech speech, FakeSource source, Recorder recorder,
                                            float speed) {
        return new ReadAloudSession(speech, source, recorder, 160, speed);
    }

    @Test public void startsInsideSentenceContinuesAcrossChaptersAndFinishes() {
        FakeSpeech speech = new FakeSpeech();
        FakeSource source = new FakeSource();
        source.chapters.put(0, "第一句。第二句！\n第三句。");
        source.chapters.put(1, "下一章。");
        Recorder recorder = new Recorder();
        ReadAloudSession session = session(speech, source, recorder, 1f);
        session.start("book", "书", Arrays.asList("第一节", "第二节"), 0, 5);
        assertEquals("第二句！", speech.texts.get(0));
        assertEquals(4, recorder.lastBookmark().chapter == 0
                ? recorder.lastBookmark().offset : -1);
        assertEquals(ReadAloudState.Phase.PREPARING, recorder.last().phase);

        session.onSentenceStart(speech.lastId());
        assertEquals(ReadAloudState.Phase.PLAYING, recorder.last().phase);
        assertEquals(source.chapters.get(0).length(), recorder.last().textLength);
        assertEquals(recorder.last().textLength, recorder.last().withSpeed(1.5f).textLength);
        session.onSentenceDone(speech.lastId());
        assertEquals("第三句。", speech.texts.get(1));
        assertEquals(9, recorder.lastBookmark().offset);
        session.onSentenceStart(speech.lastId());
        session.onSentenceDone(speech.lastId());
        assertEquals("下一章。", speech.texts.get(2));
        assertEquals(1, recorder.lastBookmark().chapter);
        assertEquals(0, recorder.lastBookmark().offset);
        session.onSentenceStart(speech.lastId());
        assertEquals(source.chapters.get(1).length(), recorder.last().textLength);
        session.onSentenceDone(speech.lastId());
        assertEquals(ReadAloudState.Phase.FINISHED, recorder.last().phase);
        assertTrue(recorder.lastBookmark().finished);
        assertEquals(1, recorder.lastBookmark().chapter);
        assertEquals("下一章。".length(), recorder.lastBookmark().offset);
    }

    @Test public void pauseReplaysUnfinishedSentenceAndRejectsStaleCallbacks() {
        FakeSpeech speech = new FakeSpeech();
        FakeSource source = new FakeSource();
        source.chapters.put(0, "第一句。第二句。");
        Recorder recorder = new Recorder();
        ReadAloudSession session = session(speech, source, recorder, 1f);
        session.start("book", "书", Arrays.asList("第一节"), 0, 0);
        String first = speech.lastId();
        session.onSentenceStart(first);
        session.pause();
        assertEquals(ReadAloudState.Phase.PAUSED, recorder.last().phase);
        assertEquals(1, speech.texts.size());
        session.resume();
        assertEquals(2, speech.texts.size());
        String second = speech.lastId();
        assertNotEquals(first, second);
        assertEquals(ReadAloudState.Phase.PREPARING, recorder.last().phase);
        session.onSentenceStart(first);
        session.onSentenceDone(first);
        assertEquals(ReadAloudState.Phase.PREPARING, recorder.last().phase);
        assertEquals(2, speech.texts.size());
        session.onSentenceStart(second);
        assertEquals(ReadAloudState.Phase.PLAYING, recorder.last().phase);
        session.onSentenceDone(second);
        assertEquals("第二句。", speech.texts.get(2));
        session.onSentenceDone(second);
        assertEquals(3, speech.texts.size());
    }

    @Test public void speakFailureRetriesAtSameSentenceStart() {
        FakeSpeech speech = new FakeSpeech();
        speech.accept = false;
        FakeSource source = new FakeSource();
        source.chapters.put(0, "第一句。");
        Recorder recorder = new Recorder();
        ReadAloudSession session = session(speech, source, recorder, 1f);
        session.start("book", "书", Arrays.asList("第一节"), 0, 0);
        assertEquals(ReadAloudState.Phase.ERROR, recorder.last().phase);
        assertTrue(recorder.last().message.contains("语音引擎"));
        assertEquals(0, recorder.lastBookmark().offset);
        speech.accept = true;
        session.retry();
        assertEquals(ReadAloudState.Phase.PREPARING, recorder.last().phase);
        session.onSentenceStart(speech.lastId());
        session.onSentenceDone(speech.lastId());
        assertEquals(ReadAloudState.Phase.FINISHED, recorder.last().phase);
        assertTrue(recorder.lastBookmark().finished);
    }

    @Test public void chapterFailureKeepsBookmarkAndCanRetry() {
        FakeSpeech speech = new FakeSpeech();
        FakeSource source = new FakeSource();
        source.chapters.put(0, "第一句。");
        source.failing.add(0);
        Recorder recorder = new Recorder();
        ReadAloudSession session = session(speech, source, recorder, 1f);
        session.start("book", "书", Arrays.asList("第一节"), 0, 0);
        assertEquals(ReadAloudState.Phase.ERROR, recorder.last().phase);
        assertTrue(recorder.last().message.contains("第一节"));
        assertTrue(recorder.bookmarks.isEmpty());
        source.failing.clear();
        session.retry();
        assertEquals(ReadAloudState.Phase.PREPARING, recorder.last().phase);
        assertEquals("第一句。", speech.texts.get(0));
    }

    @Test public void skippingWhilePausedChangesBookmarkWithoutSpeaking() {
        FakeSpeech speech = new FakeSpeech();
        FakeSource source = new FakeSource();
        source.chapters.put(0, "甲。");
        source.chapters.put(1, "乙。");
        Recorder recorder = new Recorder();
        ReadAloudSession session = session(speech, source, recorder, 1f);
        session.start("book", "书", Arrays.asList("第一节", "第二节"), 0, 0);
        session.onSentenceStart(speech.lastId());
        session.pause();
        int spoken = speech.texts.size();
        session.nextChapter();
        assertEquals(ReadAloudState.Phase.PAUSED, recorder.last().phase);
        assertEquals(1, recorder.last().chapter);
        assertEquals(1, recorder.lastBookmark().chapter);
        assertEquals(0, recorder.lastBookmark().offset);
        assertEquals(spoken, speech.texts.size());
        session.nextChapter();
        assertEquals(1, recorder.last().chapter);
        session.resume();
        assertEquals("乙。", speech.texts.get(speech.texts.size() - 1));
        session.onSentenceStart(speech.lastId());
        session.onSentenceDone(speech.lastId());
        assertEquals(ReadAloudState.Phase.FINISHED, recorder.last().phase);
    }

    @Test public void seekingUsesLoadedTextRejectsStaleAudioAndKeepsPause() {
        FakeSpeech speech = new FakeSpeech();
        FakeSource source = new FakeSource();
        String text = "第一句。\n  第二句！\n第三句。\n\n";
        source.chapters.put(0, text);
        Recorder recorder = new Recorder();
        ReadAloudSession session = session(speech, source, recorder, 1f);
        session.start("book", "书", Arrays.asList("第一节"), 0, 0);
        String stale = speech.lastId();
        session.onSentenceStart(stale);
        assertEquals(-1, recorder.last().neighborOffset(-1));
        session.seekTo(0, recorder.last().neighborOffset(1));
        assertEquals("第二句！", recorder.last().sentence);
        assertEquals(text, recorder.last().chapterText);
        session.onSentenceDone(stale);
        assertEquals("第二句！", recorder.last().sentence);
        session.seekTo(0, recorder.last().neighborOffset(-1));
        assertEquals("第一句。", recorder.last().sentence);
        session.pause();
        int spoken = speech.texts.size();
        session.seekTo(0, text.length());
        assertEquals(ReadAloudState.Phase.PAUSED, recorder.last().phase);
        assertEquals("第三句。", recorder.last().sentence);
        assertEquals(-1, recorder.last().neighborOffset(1));
        assertEquals(recorder.last().offset, recorder.lastBookmark().offset);
        assertEquals(spoken, speech.texts.size());
        assertEquals(1, source.requested.size());
        session.resume();
        assertEquals("第三句。", speech.texts.get(spoken));
    }

    @Test public void speedChangeWithoutLivePlaybackRestartsOnlyTheOutstandingUtterance() {
        FakeSpeech speech = new FakeSpeech();
        FakeSource source = new FakeSource();
        source.chapters.put(0, "第一句。第二句。");
        Recorder recorder = new Recorder();
        ReadAloudSession session = session(speech, source, recorder, 1f);
        session.start("book", "书", Arrays.asList("第一节"), 0, 0);
        assertEquals(Float.valueOf(1f), speech.speeds.get(0));
        String first = speech.lastId();
        session.onSentenceStart(first);
        session.setSpeed(1f);
        assertEquals(1, speech.texts.size());
        session.setSpeed(1.5f);
        assertEquals(1.5f, recorder.last().speed, 0.001f);
        assertEquals(Arrays.asList(1f, 1.5f), speech.speeds);
        assertEquals(Arrays.asList("第一句。", "第一句。"), speech.texts);
        String replacement = speech.lastId();
        assertNotEquals(first, replacement);
        session.onSentenceError(first, -1);
        session.onSentenceDone(first);
        assertEquals(2, speech.texts.size());
        assertEquals(1, recorder.bookmarks.size());
        assertEquals(1, source.requested.size());
        session.onSentenceDone(replacement);
        assertEquals(Float.valueOf(1.5f), speech.speeds.get(2));
        assertEquals("第二句。", speech.texts.get(2));
    }

    @Test public void speedChangesFollowReportedRangesAndKeepTheOriginalBookmark() {
        FakeSpeech speech = new FakeSpeech();
        FakeSource source = new FakeSource();
        source.chapters.put(0, "风。清晨山间的雾散了。下一句。");
        Recorder recorder = new Recorder();
        ReadAloudSession session = session(speech, source, recorder, 1f);
        session.start("book", "书", Arrays.asList("第一节"), 0, 2);
        String id = speech.lastId();
        session.onSentenceStart(id);
        session.onSentenceRange(id, 2);
        session.setSpeed(.75f);
        assertEquals("山间的雾散了。", speech.texts.get(1));
        session.onSentenceRange(id, 7);
        session.onSentenceRange(speech.lastId(), 3);
        session.setSpeed(2f);
        assertEquals("雾散了。", speech.texts.get(2));
        assertEquals(2, recorder.lastBookmark().offset);
        assertEquals("清晨山间的雾散了。", recorder.last().sentence);
        session.onSentenceDone(speech.lastId());
        assertEquals("下一句。", speech.texts.get(3));
        session.pause();
        session.setSpeed(1.25f);
        assertEquals(4, speech.texts.size());
        assertEquals(ReadAloudState.Phase.PAUSED, recorder.last().phase);
        session.resume();
        assertEquals(Float.valueOf(1.25f), speech.speeds.get(4));
    }

    @Test public void speedChangeDuringLoadingDoesNotReloadTheChapter() {
        FakeSpeech speech = new FakeSpeech();
        FakeSource source = new FakeSource();
        source.deferred = true;
        source.chapters.put(0, "第一句。");
        Recorder recorder = new Recorder();
        ReadAloudSession session = session(speech, source, recorder, 1f);
        session.start("book", "书", Arrays.asList("第一节"), 0, 0);
        session.setSpeed(2f);
        assertTrue(speech.texts.isEmpty());
        assertEquals(1, source.requested.size());
        source.complete();
        assertEquals(Arrays.asList(2f), speech.speeds);
    }

    @Test public void blankChapterSkipsAndEndOfBookFinishes() {
        FakeSpeech speech = new FakeSpeech();
        FakeSource source = new FakeSource();
        source.chapters.put(0, " \n \n");
        source.chapters.put(1, "乙。");
        Recorder recorder = new Recorder();
        ReadAloudSession session = session(speech, source, recorder, 1f);
        session.start("book", "书", Arrays.asList("第一节", "第二节"), 0, 0);
        assertEquals(1, recorder.last().chapter);
        assertEquals("乙。", speech.texts.get(0));
        assertEquals(1, recorder.lastBookmark().chapter);
        session.onSentenceStart(speech.lastId());
        session.onSentenceDone(speech.lastId());
        assertEquals(ReadAloudState.Phase.FINISHED, recorder.last().phase);
        assertTrue(recorder.lastBookmark().finished);
    }

    @Test public void offsetAtEndOfChapterAdvancesOrFinishes() {
        FakeSpeech speech = new FakeSpeech();
        FakeSource source = new FakeSource();
        source.chapters.put(0, "甲。");
        source.chapters.put(1, "乙。");
        Recorder recorder = new Recorder();
        ReadAloudSession session = session(speech, source, recorder, 1f);
        session.start("book", "书", Arrays.asList("第一节", "第二节"), 0, 2);
        assertEquals(1, recorder.last().chapter);
        assertEquals("乙。", speech.texts.get(0));
        session.onSentenceStart(speech.lastId());
        session.onSentenceDone(speech.lastId());
        assertEquals(ReadAloudState.Phase.FINISHED, recorder.last().phase);
        FakeSource last = new FakeSource();
        last.chapters.put(0, "甲。");
        FakeSpeech second = new FakeSpeech();
        Recorder secondRecorder = new Recorder();
        ReadAloudSession one = session(second, last, secondRecorder, 1f);
        one.start("book", "书", Arrays.asList("第一节"), 0, 2);
        assertEquals(ReadAloudState.Phase.FINISHED, secondRecorder.last().phase);
        assertTrue(secondRecorder.lastBookmark().finished);
        assertEquals(2, secondRecorder.lastBookmark().offset);
    }

    @Test public void deferredChapterLoadIsInvalidatedByStop() {
        FakeSpeech speech = new FakeSpeech();
        FakeSource source = new FakeSource();
        source.deferred = true;
        source.chapters.put(0, "第一句。");
        Recorder recorder = new Recorder();
        ReadAloudSession session = session(speech, source, recorder, 1f);
        session.start("book", "书", Arrays.asList("第一节"), 0, 0);
        assertEquals(ReadAloudState.Phase.PREPARING, recorder.last().phase);
        session.stop();
        assertEquals(ReadAloudState.Phase.IDLE, recorder.last().phase);
        source.callback = null;
        assertTrue(speech.texts.isEmpty());
        assertEquals(1, source.requested.size());
    }

    @Test public void serviceFailureMarksMissingVoiceAndKeepsPosition() {
        FakeSpeech speech = new FakeSpeech();
        FakeSource source = new FakeSource();
        source.chapters.put(0, "第一句。");
        Recorder recorder = new Recorder();
        ReadAloudSession session = session(speech, source, recorder, 1f);
        session.start("book", "书", Arrays.asList("第一节"), 0, 0);
        session.onSentenceStart(speech.lastId());
        session.fail("此设备尚无可用的中文离线语音", true);
        ReadAloudState state = recorder.last();
        assertEquals(ReadAloudState.Phase.ERROR, state.phase);
        assertTrue(state.voiceMissing);
        assertEquals("此设备尚无可用的中文离线语音", state.message);
        assertEquals(0, recorder.lastBookmark().offset);
        assertFalse(recorder.lastBookmark().finished);
        assertNotNull(recorder.lastBookmark());
    }

    @Test public void timeoutAndErrorCallbacksOnlyAffectCurrentUtterance() {
        FakeSpeech speech = new FakeSpeech();
        FakeSource source = new FakeSource();
        source.chapters.put(0, "第一句。第二句。");
        Recorder recorder = new Recorder();
        ReadAloudSession session = session(speech, source, recorder, 1f);
        session.start("book", "书", Arrays.asList("第一节"), 0, 0);
        String id = speech.lastId();
        session.onSentenceStart(id);
        session.onSentenceTimeout("other");
        session.onSentenceError("other", 1);
        assertEquals(ReadAloudState.Phase.PLAYING, recorder.last().phase);
        session.onSentenceTimeout(id);
        assertEquals(ReadAloudState.Phase.ERROR, recorder.last().phase);
        assertTrue(recorder.last().message.contains("长时间没有响应"));
        assertEquals(0, recorder.lastBookmark().offset);
        session.retry();
        assertEquals(ReadAloudState.Phase.PREPARING, recorder.last().phase);
    }
}
