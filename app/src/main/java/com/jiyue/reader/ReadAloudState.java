package com.jiyue.reader;

/** Immutable snapshot of the single app-wide read-aloud session. */
final class ReadAloudState {
    enum Phase { IDLE, PREPARING, PLAYING, PAUSED, FINISHED, ERROR }

    final Phase phase;
    final String bookId, bookTitle, chapterTitle, sentence, message;
    final int chapter, chapterCount, offset;
    // The actual loaded text length. An online book's index only has chapter weights.
    final int textLength;
    final float speed;
    final boolean voiceMissing;

    ReadAloudState(Phase phase, String bookId, String bookTitle, String chapterTitle,
                   String sentence, String message, int chapter, int chapterCount, int offset,
                   float speed, boolean voiceMissing) {
        this(phase, bookId, bookTitle, chapterTitle, sentence, message, chapter, chapterCount,
                offset, speed, voiceMissing, 0);
    }

    ReadAloudState(Phase phase, String bookId, String bookTitle, String chapterTitle,
                   String sentence, String message, int chapter, int chapterCount, int offset,
                   float speed, boolean voiceMissing, int textLength) {
        this.phase = phase;
        this.bookId = bookId == null ? "" : bookId;
        this.bookTitle = bookTitle == null ? "" : bookTitle;
        this.chapterTitle = chapterTitle == null ? "" : chapterTitle;
        this.sentence = sentence == null ? "" : sentence;
        this.message = message == null ? "" : message;
        this.chapter = chapter;
        this.chapterCount = chapterCount;
        this.offset = offset;
        this.textLength = textLength;
        this.speed = speed;
        this.voiceMissing = voiceMissing;
    }

    static ReadAloudState idle(float speed) {
        return new ReadAloudState(Phase.IDLE, "", "", "", "", "", 0, 0, 0, speed, false);
    }

    static ReadAloudState preparing(String bookId, String bookTitle, String chapterTitle,
                                    int chapter, int chapterCount, int offset, float speed) {
        return new ReadAloudState(Phase.PREPARING, bookId, bookTitle, chapterTitle,
                "", "", chapter, chapterCount, offset, speed, false);
    }

    static ReadAloudState error(String bookId, String bookTitle, String chapterTitle,
                                int chapter, int chapterCount, int offset, float speed,
                                String message, boolean voiceMissing) {
        return new ReadAloudState(Phase.ERROR, bookId, bookTitle, chapterTitle,
                "", message, chapter, chapterCount, offset, speed, voiceMissing);
    }

    ReadAloudState withSpeed(float value) {
        return new ReadAloudState(phase, bookId, bookTitle, chapterTitle, sentence, message,
                chapter, chapterCount, offset, value, voiceMissing, textLength);
    }

    boolean isFor(String book) {
        return !bookId.isEmpty() && bookId.equals(book);
    }

    boolean isActive() {
        return !bookId.isEmpty() && (phase == Phase.PREPARING || phase == Phase.PLAYING
                || phase == Phase.PAUSED);
    }
}
