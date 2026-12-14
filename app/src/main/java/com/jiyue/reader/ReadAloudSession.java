package com.jiyue.reader;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Read-aloud state machine independent of Android TTS and storage. All methods and callbacks
 * are expected on one control thread.
 */
final class ReadAloudSession {
    private static final AtomicInteger INSTANCES = new AtomicInteger();
    interface Speech {
        void setSpeed(float speed);
        boolean speak(String text, String utteranceId);
        void stop();
    }

    interface ChapterSource {
        void load(int chapter, LoadCallback callback);
        void cancel();

        interface LoadCallback {
            void loaded(String text);
            void failed(String reason);
        }
    }

    interface Listener {
        void onState(ReadAloudState state);
        void onBookmark(String bookId, int chapter, int offset, boolean finished);
    }

    private final Speech speech;
    private final ChapterSource source;
    private final Listener listener;
    private final int maxLength;
    private String bookId = "", bookTitle = "";
    private List<String> titles = Collections.emptyList();
    private ReadAloudState.Phase phase = ReadAloudState.Phase.IDLE;
    private int chapter, chapterCount, offset;
    private float speed;
    private String chapterTitle = "", sentence = "", message = "";
    private boolean voiceMissing;
    private String text = "";
    private List<SpeechSegmenter.Segment> segments = Collections.emptyList();
    private int segmentIndex = -1;
    private int generation;
    private String utteranceId;
    private int speechCounter;
    private final int instanceId = INSTANCES.incrementAndGet();

    ReadAloudSession(Speech speech, ChapterSource source, Listener listener, int maxLength,
                     float speed) {
        this.speech = speech;
        this.source = source;
        this.listener = listener;
        this.maxLength = Math.max(4, maxLength);
        this.speed = speed;
    }

    void start(String bookId, String bookTitle, List<String> titles, int chapter, int offset) {
        this.bookId = bookId == null ? "" : bookId;
        this.bookTitle = bookTitle == null ? "" : bookTitle;
        this.titles = titles == null ? Collections.emptyList() : new ArrayList<>(titles);
        this.chapterCount = this.titles.size();
        if (this.bookId.isEmpty() || chapterCount == 0) {
            failInternal("这本书没有可朗读的正文。", false);
            return;
        }
        this.chapter = Math.max(0, Math.min(chapter, chapterCount - 1));
        this.offset = Math.max(0, offset);
        this.chapterTitle = this.titles.get(this.chapter);
        this.sentence = "";
        this.message = "";
        this.voiceMissing = false;
        loadChapter(this.chapter, this.offset);
    }

    void setSpeed(float value) {
        speed = value;
        publish();
    }

    void pause() {
        if (phase != ReadAloudState.Phase.PLAYING && phase != ReadAloudState.Phase.PREPARING) return;
        ++generation;
        source.cancel();
        utteranceId = null;
        speech.stop();
        phase = ReadAloudState.Phase.PAUSED;
        message = "";
        if (segmentIndex >= 0 && segmentIndex < segments.size()) {
            offset = segments.get(segmentIndex).start;
            sentence = segments.get(segmentIndex).text;
        }
        publish();
    }

    void resume() {
        if (phase != ReadAloudState.Phase.PAUSED || bookId.isEmpty()) return;
        message = "";
        loadChapter(chapter, currentOffset());
    }

    void retry() {
        if (phase != ReadAloudState.Phase.ERROR || bookId.isEmpty()) return;
        message = "";
        voiceMissing = false;
        loadChapter(chapter, currentOffset());
    }

    void stop() {
        if (bookId.isEmpty()) {
            phase = ReadAloudState.Phase.IDLE;
            publish();
            return;
        }
        if (phase != ReadAloudState.Phase.FINISHED && phase != ReadAloudState.Phase.IDLE
                && segmentIndex >= 0 && segmentIndex < segments.size()) {
            commitBookmark(chapter, segments.get(segmentIndex).start, false);
        }
        ++generation;
        source.cancel();
        utteranceId = null;
        speech.stop();
        bookId = "";
        bookTitle = "";
        titles = Collections.emptyList();
        chapter = 0;
        chapterCount = 0;
        offset = 0;
        chapterTitle = "";
        sentence = "";
        message = "";
        voiceMissing = false;
        text = "";
        segments = Collections.emptyList();
        segmentIndex = -1;
        phase = ReadAloudState.Phase.IDLE;
        publish();
    }

    void nextChapter() {
        skipChapter(1);
    }

    void previousChapter() {
        skipChapter(-1);
    }

    void fail(String reason, boolean missingVoice) {
        if (bookId.isEmpty()) return;
        ++generation;
        source.cancel();
        utteranceId = null;
        speech.stop();
        phase = ReadAloudState.Phase.ERROR;
        message = reason == null ? "听书已暂停。" : reason;
        voiceMissing = missingVoice;
        publish();
    }

    void onSentenceStart(String id) {
        if (id == null || !id.equals(utteranceId)) return;
        if (phase == ReadAloudState.Phase.PREPARING) {
            phase = ReadAloudState.Phase.PLAYING;
            publish();
        }
    }

    void onSentenceDone(String id) {
        if (id == null || !id.equals(utteranceId)) return;
        if (phase != ReadAloudState.Phase.PLAYING && phase != ReadAloudState.Phase.PREPARING) return;
        utteranceId = null;
        if (segmentIndex + 1 < segments.size()) {
            segmentIndex++;
            SpeechSegmenter.Segment next = segments.get(segmentIndex);
            offset = next.start;
            sentence = next.text;
            commitBookmark(chapter, offset, false);
            speakCurrent();
        } else {
            nextAfterChapter(chapter, text.length());
        }
    }

    void onSentenceError(String id, int code) {
        if (id == null || !id.equals(utteranceId)) return;
        utteranceId = null;
        failInternal("语音引擎朗读失败，请重试。", false);
    }

    void onSentenceTimeout(String id) {
        if (id == null || !id.equals(utteranceId)) return;
        utteranceId = null;
        failInternal("语音引擎长时间没有响应，请重试。", false);
    }

    private void skipChapter(int delta) {
        if (bookId.isEmpty() || chapterCount == 0) return;
        int target = chapter + delta;
        if (target < 0 || target >= chapterCount) return;
        if (phase == ReadAloudState.Phase.PAUSED) {
            ++generation;
            source.cancel();
            utteranceId = null;
            speech.stop();
            chapter = target;
            chapterTitle = titles.get(target);
            offset = 0;
            sentence = "";
            message = "";
            text = "";
            segments = Collections.emptyList();
            segmentIndex = -1;
            commitBookmark(chapter, 0, false);
            publish();
        } else if (phase == ReadAloudState.Phase.PLAYING || phase == ReadAloudState.Phase.PREPARING
                || phase == ReadAloudState.Phase.ERROR) {
            commitBookmark(target, 0, false);
            loadChapter(target, 0);
        }
    }

    private void loadChapter(int target, int targetOffset) {
        ++generation;
        final int token = generation;
        source.cancel();
        utteranceId = null;
        speech.stop();
        chapter = target;
        chapterTitle = titles.get(target);
        offset = Math.max(0, targetOffset);
        sentence = "";
        message = "";
        voiceMissing = false;
        text = "";
        segments = Collections.emptyList();
        segmentIndex = -1;
        phase = ReadAloudState.Phase.PREPARING;
        publish();
        source.load(target, new ChapterSource.LoadCallback() {
            @Override public void loaded(String content) {
                if (token != generation) return;
                onChapterLoaded(target, targetOffset, content, token);
            }

            @Override public void failed(String reason) {
                if (token != generation) return;
                onChapterFailed(target, reason);
            }
        });
    }

    private void onChapterLoaded(int loadedChapter, int targetOffset, String content, int token) {
        if (token != generation) return;
        List<SpeechSegmenter.Segment> found = new ArrayList<>();
        SpeechSegmenter.scan(content, maxLength, found::add);
        if (found.isEmpty()) {
            nextAfterChapter(loadedChapter, content.length());
            return;
        }
        int index = -1;
        for (int i = 0; i < found.size(); i++) {
            if (found.get(i).end > targetOffset) {
                index = i;
                break;
            }
        }
        if (index < 0) {
            nextAfterChapter(loadedChapter, content.length());
            return;
        }
        text = content;
        segments = found;
        segmentIndex = index;
        chapter = loadedChapter;
        chapterTitle = titles.get(loadedChapter);
        offset = found.get(index).start;
        sentence = found.get(index).text;
        commitBookmark(chapter, offset, false);
        speakCurrent();
    }

    private void onChapterFailed(int failedChapter, String reason) {
        ++generation;
        source.cancel();
        utteranceId = null;
        speech.stop();
        phase = ReadAloudState.Phase.ERROR;
        sentence = "";
        voiceMissing = false;
        String name = failedChapter >= 0 && failedChapter < titles.size()
                ? "「" + titles.get(failedChapter) + "」" : "";
        message = "无法读取" + name + "：" + (reason == null ? "正文读取失败。" : reason);
        publish();
    }

    private void nextAfterChapter(int loadedChapter, int contentLength) {
        if (loadedChapter + 1 < chapterCount) {
            int next = loadedChapter + 1;
            commitBookmark(next, 0, false);
            loadChapter(next, 0);
        } else {
            finishBook(loadedChapter, contentLength);
        }
    }

    private void finishBook(int lastChapter, int contentLength) {
        ++generation;
        source.cancel();
        utteranceId = null;
        speech.stop();
        chapter = lastChapter;
        chapterTitle = titles.get(lastChapter);
        offset = Math.max(0, contentLength);
        sentence = "";
        text = "";
        segments = Collections.emptyList();
        segmentIndex = -1;
        message = "";
        voiceMissing = false;
        phase = ReadAloudState.Phase.FINISHED;
        commitBookmark(chapter, offset, true);
        publish();
    }

    private void speakCurrent() {
        if (segmentIndex < 0 || segmentIndex >= segments.size()) return;
        SpeechSegmenter.Segment segment = segments.get(segmentIndex);
        offset = segment.start;
        sentence = segment.text;
        chapterTitle = titles.get(chapter);
        ++generation;
        String id = "ra:" + instanceId + ":" + (++speechCounter) + ":" + generation;
        utteranceId = id;
        phase = ReadAloudState.Phase.PREPARING;
        publish();
        speech.setSpeed(speed);
        if (!speech.speak(segment.text, id) && id.equals(utteranceId)) {
            utteranceId = null;
            failInternal("语音引擎未能开始朗读，请重试。", false);
        }
    }

    private void failInternal(String reason, boolean missingVoice) {
        ++generation;
        source.cancel();
        utteranceId = null;
        speech.stop();
        phase = ReadAloudState.Phase.ERROR;
        message = reason;
        voiceMissing = missingVoice;
        publish();
    }

    private int currentOffset() {
        if (segmentIndex >= 0 && segmentIndex < segments.size()) {
            return segments.get(segmentIndex).start;
        }
        return offset;
    }

    private void commitBookmark(int targetChapter, int targetOffset, boolean finished) {
        if (!bookId.isEmpty()) listener.onBookmark(bookId, targetChapter, targetOffset, finished);
    }

    private void publish() {
        listener.onState(new ReadAloudState(phase, bookId, bookTitle, chapterTitle, sentence, message,
                chapter, chapterCount, offset, speed, voiceMissing));
    }
}
