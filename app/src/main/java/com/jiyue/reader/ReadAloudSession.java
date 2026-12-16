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
        /** True when the active audio can be retimed in place. */
        default boolean changeSpeed(float speed) { return false; }
        boolean speak(String text, String utteranceId);
        default void prepareNext(String text) {}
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
    private SpeechSegmenter.Segment nextSegment;
    private int generation;
    private String utteranceId;
    private int submittedFrom, rangeStart;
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
        if (speed == value) return;
        speed = value;
        if (utteranceId != null && !speech.changeSpeed(value)) {
            restartUtterance(utteranceId);
            return;
        }
        publish();
    }

    void onSentenceRange(String id, int start) {
        if (id == null || !id.equals(utteranceId) || start < 0
                || start >= sentence.length() - submittedFrom) return;
        // A system TTS range is relative to the last submitted suffix.
        int position = submittedFrom + start;
        if (!Character.isLowSurrogate(sentence.charAt(position))) rangeStart = Math.max(rangeStart, position);
    }

    void restartUtterance(String id) {
        if (id == null || !id.equals(utteranceId)) return;
        utteranceId = null;
        speech.stop();
        submitUtterance();
    }

    void pause() {
        if (phase != ReadAloudState.Phase.PLAYING && phase != ReadAloudState.Phase.PREPARING) return;
        ++generation;
        source.cancel();
        utteranceId = null;
        speech.stop();
        phase = ReadAloudState.Phase.PAUSED;
        message = "";
        publish();
    }

    void resume() {
        if (phase != ReadAloudState.Phase.PAUSED || bookId.isEmpty()) return;
        message = "";
        loadChapter(chapter, offset);
    }

    void retry() {
        if (phase != ReadAloudState.Phase.ERROR || bookId.isEmpty()) return;
        message = "";
        voiceMissing = false;
        loadChapter(chapter, offset);
    }

    void stop() {
        if (bookId.isEmpty()) {
            phase = ReadAloudState.Phase.IDLE;
            publish();
            return;
        }
        if (phase != ReadAloudState.Phase.FINISHED && phase != ReadAloudState.Phase.IDLE
                && !sentence.isEmpty()) {
            commitBookmark(chapter, offset, false);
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
        nextSegment = null;
        phase = ReadAloudState.Phase.IDLE;
        publish();
    }

    void nextChapter() {
        seekTo(chapter + 1, 0);
    }

    void previousChapter() {
        seekTo(chapter - 1, 0);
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
        if (nextSegment != null) {
            speakCurrent(nextSegment);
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

    void seekTo(int target, int targetOffset) {
        if (bookId.isEmpty() || chapterCount == 0) return;
        if (target < 0 || target >= chapterCount) return;
        if (target == chapter && !text.isEmpty() && phase != ReadAloudState.Phase.ERROR) {
            // Reuse the already loaded chapter. A drag to 100% selects its last sentence.
            int at = Math.min(targetOffset, text.length() - 1);
            while (at > 0 && SpeechSegmenter.isWhitespace(text.charAt(at))) at--;
            SpeechSegmenter.Segment selected = SpeechSegmenter.firstAtOrAfter(text, at, maxLength);
            if (selected == null) return;
            ++generation;
            utteranceId = null;
            speech.stop();
            if (phase == ReadAloudState.Phase.PAUSED) {
                offset = selected.start;
                sentence = selected.text;
                commitBookmark(chapter, offset, false);
                publish();
            } else {
                speakCurrent(selected);
            }
            return;
        }
        if (phase == ReadAloudState.Phase.PAUSED) {
            ++generation;
            source.cancel();
            utteranceId = null;
            speech.stop();
            chapter = target;
            chapterTitle = titles.get(target);
            offset = Math.max(0, targetOffset);
            sentence = "";
            message = "";
            text = "";
            nextSegment = null;
            commitBookmark(chapter, offset, false);
            publish();
        } else if (phase == ReadAloudState.Phase.PLAYING || phase == ReadAloudState.Phase.PREPARING
                || phase == ReadAloudState.Phase.ERROR) {
            commitBookmark(target, targetOffset, false);
            loadChapter(target, targetOffset);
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
        nextSegment = null;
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
        SpeechSegmenter.Segment first = SpeechSegmenter.firstAtOrAfter(content, targetOffset, maxLength);
        if (first == null) {
            nextAfterChapter(loadedChapter, content.length());
            return;
        }
        text = content;
        speakCurrent(first);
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
        nextSegment = null;
        message = "";
        voiceMissing = false;
        phase = ReadAloudState.Phase.FINISHED;
        commitBookmark(chapter, offset, true);
        publish();
    }

    private void speakCurrent(SpeechSegmenter.Segment segment) {
        nextSegment = SpeechSegmenter.next(text, segment.end, maxLength);
        commitBookmark(chapter, segment.start, false);
        offset = segment.start;
        sentence = segment.text;
        chapterTitle = titles.get(chapter);
        rangeStart = 0;
        submitUtterance();
    }

    private void submitUtterance() {
        submittedFrom = rangeStart;
        ++generation;
        String id = "ra:" + instanceId + ":" + (++speechCounter) + ":" + generation;
        utteranceId = id;
        phase = ReadAloudState.Phase.PREPARING;
        publish();
        if (!id.equals(utteranceId)) return;
        speech.setSpeed(speed);
        if (!speech.speak(sentence.substring(submittedFrom), id) && id.equals(utteranceId)) {
            utteranceId = null;
            failInternal("语音引擎未能开始朗读，请重试。", false);
        } else if (id.equals(utteranceId) && nextSegment != null) {
            speech.prepareNext(nextSegment.text);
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

    private void commitBookmark(int targetChapter, int targetOffset, boolean finished) {
        if (!bookId.isEmpty()) listener.onBookmark(bookId, targetChapter, targetOffset, finished);
    }

    private void publish() {
        listener.onState(new ReadAloudState(phase, bookId, bookTitle, chapterTitle, sentence, message,
                chapter, chapterCount, offset, speed, voiceMissing, text.length(), text));
    }
}
