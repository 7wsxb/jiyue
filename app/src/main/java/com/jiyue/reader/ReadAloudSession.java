package com.jiyue.reader;

import java.nio.CharBuffer;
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
        /** Position within the last submission, solely for restarting audio after a speed change. */
        default int restartOffset(String utteranceId) { return 0; }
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
    private ReadingVoice voice;
    private String bookId = "", bookTitle = "";
    private List<String> titles = Collections.emptyList();
    private ReadAloudState.Phase phase = ReadAloudState.Phase.IDLE;
    private int chapter, chapterCount, offset;
    private float speed;
    private String chapterTitle = "", sentence = "", message = "";
    private boolean voiceMissing;
    private String text = "";
    // A bookmark can fall inside a longer voice's window. Keep it as a boundary
    // in both directions so stepping back and forward returns to the same place.
    private int anchor;
    private SpeechSegmenter.Batch batch, nextBatch;
    private int sentenceIndex;
    private int generation;
    private String utteranceId;
    private int submittedFrom, rangeStart;
    private int speechCounter;
    private final int instanceId = INSTANCES.incrementAndGet();

    ReadAloudSession(Speech speech, ChapterSource source, Listener listener, ReadingVoice voice,
                     float speed) {
        this.speech = speech;
        this.source = source;
        this.listener = listener;
        this.voice = voice;
        this.speed = speed;
    }

    void start(String bookId, String bookTitle, List<String> titles, int chapter, int offset) {
        start(bookId, bookTitle, titles, chapter, offset, false);
    }

    void start(String bookId, String bookTitle, List<String> titles, int chapter, int offset,
               boolean fromBookmark) {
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
        anchor = fromBookmark ? this.offset : 0;
        this.chapterTitle = this.titles.get(this.chapter);
        this.sentence = "";
        this.message = "";
        this.voiceMissing = false;
        loadChapter(this.chapter, this.offset);
    }

    void setPausedVoice(ReadingVoice voice) {
        if (phase != ReadAloudState.Phase.PAUSED) return;
        int oldLength = this.voice.segmentLength();
        this.voice = voice;
        if (oldLength != voice.segmentLength() && !sentence.isEmpty()) {
            anchor = offset;
            SpeechSegmenter.Segment selected = segmentAt(offset);
            if (selected != null) {
                offset = selected.start;
                sentence = selected.text;
                publish();
            }
        }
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
                || start >= batch.text.length() - submittedFrom) return;
        int position = submittedFrom + start;
        if (!voice.builtIn()) {
            // System ranges are relative to the last submitted suffix.
            if (!Character.isLowSurrogate(sentence.charAt(position))) rangeStart = Math.max(rangeStart, position);
            return;
        }

        // Native marks are delivered by the playback head. More than one native
        // span may belong to one sentence after number/phoneme expansion.
        int previous = sentenceIndex;
        while (sentenceIndex + 1 < batch.sentences.size()
                && position >= rangeStart + sentence.length() + 1) {
            rangeStart += sentence.length() + 1; // JOIN and newline each occupy one UTF-16 unit
            SpeechSegmenter.Segment current = batch.sentences.get(++sentenceIndex);
            offset = current.start;
            sentence = current.text;
        }
        if (previous != sentenceIndex) {
            commitBookmark(chapter, offset, false);
            publish();
        }
    }

    void restartUtterance(String id) {
        if (id == null || !id.equals(utteranceId)) return;
        int from = rangeStart;
        if (voice.builtIn() && JiyueVoiceData.tencent(voice.sid)) {
            // Keep rangeStart at the logical sentence boundary for highlights,
            // bookmarks and JOIN offsets. Only the resubmitted suffix moves.
            from = Math.max(rangeStart, submittedFrom);
            int relative = speech.restartOffset(id);
            if (relative > 0 && relative < rangeStart + sentence.length() - submittedFrom) {
                int candidate = submittedFrom + relative;
                if (candidate > from && !Character.isLowSurrogate(batch.text.charAt(candidate)))
                    from = candidate;
            }
        }
        utteranceId = null;
        speech.stop();
        submitUtterance(from);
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
        batch = nextBatch = null;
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
        if (nextBatch != null) {
            speakCurrent(nextBatch);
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
            SpeechSegmenter.Segment selected = segmentAt(at);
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
                speakCurrent(batchAt(selected));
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
            anchor = 0;
            batch = nextBatch = null;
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
        if (chapter != target) anchor = 0;
        chapter = target;
        chapterTitle = titles.get(target);
        offset = Math.max(0, targetOffset);
        sentence = "";
        message = "";
        voiceMissing = false;
        text = "";
        batch = nextBatch = null;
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
        text = content;
        if (anchor >= text.length()) anchor = 0;
        if (anchor > 0 && Character.isLowSurrogate(text.charAt(anchor))
                && Character.isHighSurrogate(text.charAt(anchor - 1))) anchor--;
        SpeechSegmenter.Segment first = segmentAt(targetOffset);
        if (first == null) {
            nextAfterChapter(loadedChapter, content.length());
            return;
        }
        speakCurrent(batchAt(first));
    }

    // Limit scans before a restored bookmark without copying the chapter prefix.
    private CharSequence chapterPart(int at) {
        return at < anchor ? CharBuffer.wrap(text, 0, anchor) : text;
    }

    private SpeechSegmenter.Segment segmentAt(int at) {
        int start = at < anchor ? 0 : anchor;
        return SpeechSegmenter.firstAtOrAfter(chapterPart(at), start, at, voice);
    }

    private SpeechSegmenter.Batch batchAt(SpeechSegmenter.Segment first) {
        return new SpeechSegmenter.Batch(chapterPart(first.start), first, voice);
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
        batch = nextBatch = null;
        message = "";
        voiceMissing = false;
        phase = ReadAloudState.Phase.FINISHED;
        commitBookmark(chapter, offset, true);
        publish();
    }

    private void speakCurrent(SpeechSegmenter.Batch current) {
        batch = current;
        SpeechSegmenter.Segment next = current.next;
        if (next == null && current.sentences.get(0).start < anchor) next = segmentAt(anchor);
        nextBatch = next == null ? null : batchAt(next);
        sentenceIndex = 0;
        SpeechSegmenter.Segment segment = current.sentences.get(0);
        commitBookmark(chapter, segment.start, false);
        offset = segment.start;
        sentence = segment.text;
        chapterTitle = titles.get(chapter);
        rangeStart = 0;
        submitUtterance(0);
    }

    private void submitUtterance(int from) {
        submittedFrom = from;
        ++generation;
        String id = "ra:" + instanceId + ":" + (++speechCounter) + ":" + generation;
        utteranceId = id;
        phase = ReadAloudState.Phase.PREPARING;
        publish();
        if (!id.equals(utteranceId)) return;
        speech.setSpeed(speed);
        if (!speech.speak(batch.text.substring(submittedFrom), id) && id.equals(utteranceId)) {
            utteranceId = null;
            failInternal("语音引擎未能开始朗读，请重试。", false);
        } else if (id.equals(utteranceId) && nextBatch != null) {
            speech.prepareNext(nextBatch.text);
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
