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
        final List<String> prepared = new ArrayList<>();
        final List<String> ids = new ArrayList<>();
        final List<Float> speeds = new ArrayList<>();
        int stops;
        int played;
        boolean accept = true;

        @Override public void setSpeed(float speed) { speeds.add(speed); }
        @Override public int restartOffset(String id) {
            assertEquals(lastId(), id);
            return played;
        }
        @Override public boolean speak(String text, String utteranceId) {
            texts.add(text);
            ids.add(utteranceId);
            return accept;
        }
        @Override public void stop() { stops++; }
        @Override public void prepareNext(String text) { prepared.add(text); }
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
        return new ReadAloudSession(speech, source, recorder, ReadingVoice.SYSTEM, speed);
    }

    @Test public void batchProgressUsesOriginalOffsetsForHighlightsBookmarksAndRetry() {
        FakeSpeech speech = new FakeSpeech();
        FakeSource source = new FakeSource();
        Recorder recorder = new Recorder();
        String chapter = "　同一句。  同一句。\r\n　🌙晚安！\n\n下一段。";
        source.chapters.put(0, chapter);
        ReadAloudSession session = new ReadAloudSession(speech, source, recorder, ReadingVoice.local(0), 1f);
        session.start("book", "书", Arrays.asList("第一节"), 0, 0);
        String id = speech.lastId();
        assertEquals("同一句。\n同一句。\n🌙晚安！", speech.texts.get(0));
        assertEquals(Arrays.asList("下一段。"), speech.prepared);
        assertEquals(0, recorder.lastBookmark().offset);
        session.onSentenceStart(id);
        ReadAloudState first = recorder.last();
        session.onSentenceRange(id, 0);
        session.onSentenceRange(id, 2); // Native split inside one logical sentence.
        assertEquals(1, recorder.bookmarks.size());
        session.onSentenceRange(id, 5);
        assertEquals(chapter.indexOf("  "), recorder.lastBookmark().offset);
        assertEquals(chapter.lastIndexOf("同一句"), recorder.last().sentenceStart());
        assertTrue(recorder.last().continuesAfter(first));
        assertTrue(recorder.last().matchesSentence(chapter));
        session.onSentenceRange(id, 0);
        session.onSentenceRange(id, 999);
        assertEquals(2, recorder.bookmarks.size());
        session.restartUtterance(id);
        assertEquals("同一句。\n🌙晚安！", speech.texts.get(1));
        session.onSentenceRange(id, 10); // old job
        assertEquals(2, recorder.bookmarks.size());
        session.onSentenceStart(speech.lastId());
        session.onSentenceRange(speech.lastId(), 5);
        assertEquals(chapter.indexOf("　🌙"), recorder.lastBookmark().offset);
        assertEquals("🌙晚安！", recorder.last().sentence);
        session.onSentenceDone(speech.lastId());
        assertEquals("下一段。", speech.texts.get(2));
        assertEquals(chapter.indexOf("下一段"), recorder.last().offset);
    }

    @Test public void pauseSeekAndResumeStayOnTheAudibleSentenceInsideABatch() {
        FakeSpeech speech = new FakeSpeech();
        FakeSource source = new FakeSource();
        Recorder recorder = new Recorder();
        source.chapters.put(0, "甲。乙。丙。");
        source.chapters.put(1, "丁。");
        ReadAloudSession session = new ReadAloudSession(speech, source, recorder, ReadingVoice.local(8), 1f);
        session.start("book", "书", Arrays.asList("上", "下"), 0, 0);
        String id = speech.lastId();
        session.onSentenceStart(id);
        session.onSentenceRange(id, 3);
        session.pause();
        session.onSentenceRange(id, 6);
        assertEquals(2, recorder.lastBookmark().offset);
        assertEquals("乙。", recorder.last().sentence);
        session.resume();
        assertEquals("乙。" + SpeechSegmenter.JOIN + "丙。", speech.texts.get(1));
        String resumed = speech.lastId();
        session.seekTo(0, recorder.last().neighborOffset(1));
        session.onSentenceDone(resumed);
        assertEquals("丙。", speech.texts.get(2));
        session.onSentenceDone(speech.lastId());
        assertEquals("丁。", speech.texts.get(3));
        assertEquals(1, recorder.last().chapter);
        assertEquals(0, recorder.lastBookmark().offset);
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

    @Test public void changingVoiceKeepsTheAudibleBoundaryInBothDirections() {
        FakeSpeech speech = new FakeSpeech();
        FakeSource source = new FakeSource();
        Recorder recorder = new Recorder();
        ReadingVoice local = ReadingVoice.local(8);
        int boundary = local.segmentLength();
        int next = boundary + ReadingVoice.SYSTEM.segmentLength();
        String text = new String(new char[next + 40]).replace('\0', '山');
        source.chapters.put(0, text);
        ReadAloudSession session = new ReadAloudSession(speech, source, recorder, local, 1f);
        session.start("book", "书", Arrays.asList("一"), 0, 0);
        session.onSentenceStart(speech.lastId());
        session.onSentenceRange(speech.lastId(), boundary + 1);
        assertEquals(boundary, recorder.last().offset);
        session.pause();
        session.setPausedVoice(ReadingVoice.SYSTEM);
        assertEquals(boundary, recorder.last().offset);
        assertEquals(next, recorder.last().neighborOffset(1));
        session.seekTo(0, recorder.last().neighborOffset(-1));
        assertEquals(0, recorder.last().offset);
        assertEquals(boundary, recorder.last().neighborOffset(1));
        session.resume();
        assertEquals(text.substring(0, boundary), speech.texts.get(1));
        session.onSentenceDone(speech.lastId());
        assertEquals(boundary, recorder.lastBookmark().offset);
        session.seekTo(0, recorder.last().neighborOffset(1));
        assertEquals(next, recorder.last().offset);
        session.seekTo(0, recorder.last().neighborOffset(-1));
        assertEquals(boundary, recorder.last().offset);
        session.pause();
        session.setPausedVoice(local);
        session.resume();
        assertEquals(boundary, recorder.lastBookmark().offset);
        assertEquals(text.substring(boundary, 2 * boundary), recorder.last().sentence);
    }

    @Test public void oldBookmarksAreExactAndPageOffsetsStillSelectTheContainingSentence() {
        FakeSpeech speech = new FakeSpeech();
        FakeSource source = new FakeSource();
        Recorder recorder = new Recorder();
        source.chapters.put(0, new String(new char[90]).replace('\0', '风'));
        source.chapters.put(1, "下一章。");
        ReadAloudSession session = session(speech, source, recorder, 1f);
        session.start("book", "书", Arrays.asList("一", "二"), 0, 36, true);
        assertEquals(36, recorder.lastBookmark().offset);
        assertEquals(54, recorder.last().sentence.length());
        session.seekTo(0, 50);
        assertEquals(36, recorder.last().offset);
        session.onSentenceDone(speech.lastId());
        assertEquals("下一章。", recorder.last().sentence);
        session.start("book", "书", Arrays.asList("一", "二"), 0, 36);
        assertEquals(0, recorder.lastBookmark().offset);
        assertEquals(90, recorder.last().sentence.length());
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

    @Test public void tencentSpeedChangesOnlyTrimPlaybackAndKeepSentenceCoordinates() {
        FakeSpeech speech = new FakeSpeech();
        FakeSource source = new FakeSource();
        Recorder recorder = new Recorder();
        String chapter = "风。清晨山间的雾散了。下一句。";
        source.chapters.put(0, chapter);
        ReadAloudSession session = new ReadAloudSession(speech, source, recorder, ReadingVoice.local(8), 1);
        session.start("book", "书", Arrays.asList("第一节"), 0, 0);
        session.onSentenceStart(speech.lastId());
        session.onSentenceRange(speech.lastId(), 3);
        int bookmarks = recorder.bookmarks.size();
        String old = speech.lastId();
        speech.played = 5;
        session.setSpeed(1.5f);
        String tail = SpeechSegmenter.JOIN + "下一句。";
        assertEquals("山间的雾散了。" + tail, speech.texts.get(1));
        session.onSentenceDone(old);
        session.onSentenceRange(old, 13);
        speech.played = 0;
        session.setSpeed(2f); // A second change before the first frame must not rewind.
        assertEquals(speech.texts.get(1), speech.texts.get(2));
        session.onSentenceStart(speech.lastId());
        speech.played = 3;
        session.setSpeed(1f);
        assertEquals("雾散了。" + tail, speech.texts.get(3));
        assertEquals("清晨山间的雾散了。", recorder.last().sentence);
        assertEquals(2, recorder.last().offset);
        assertEquals(bookmarks, recorder.bookmarks.size());
        session.onSentenceRange(speech.lastId(), 5);
        assertEquals("下一句。", recorder.last().sentence);
        assertEquals(chapter.indexOf("下一句"), recorder.lastBookmark().offset);
        session.pause();
        session.setSpeed(.75f);
        assertEquals(4, speech.texts.size());
        session.resume();
        assertEquals("下一句。", speech.texts.get(4));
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
