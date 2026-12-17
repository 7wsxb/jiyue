package com.jiyue.reader;

/** Immutable snapshot of the single app-wide read-aloud session. */
final class ReadAloudState {
    enum Phase { IDLE, PREPARING, PLAYING, PAUSED, FINISHED, ERROR }

    final Phase phase;
    final String bookId, bookTitle, chapterTitle, sentence, message;
    final int chapter, chapterCount, offset;
    // The actual loaded text length. An online book's index only has chapter weights.
    final int textLength;
    // Shared immutable chapter, never reread from disk or network for the player.
    final String chapterText;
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
        this(phase, bookId, bookTitle, chapterTitle, sentence, message, chapter, chapterCount,
                offset, speed, voiceMissing, textLength, "");
    }

    ReadAloudState(Phase phase, String bookId, String bookTitle, String chapterTitle,
                   String sentence, String message, int chapter, int chapterCount, int offset,
                   float speed, boolean voiceMissing, int textLength, String chapterText) {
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
        this.chapterText = chapterText;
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
                chapter, chapterCount, offset, value, voiceMissing, textLength, chapterText);
    }

    // The bookmark includes the segment's leading whitespace. The spoken text does not.
    int sentenceStart() {
        int at = Math.max(0, offset);
        while (at < chapterText.length() && SpeechSegmenter.isWhitespace(chapterText.charAt(at))) at++;
        return at;
    }

    boolean matchesSentence(CharSequence text) {
        int start = sentenceStart();
        if (sentence.isEmpty() || start > text.length() - sentence.length()) return false;
        for (int i = 0; i < sentence.length(); i++) {
            if (sentence.charAt(i) != text.charAt(start + i)) return false;
        }
        return true;
    }

    boolean continuesAfter(ReadAloudState previous) {
        if (previous.chapterText.isEmpty() || !matchesSentence(chapterText)) return false;
        int next = previous.neighborOffset(1);
        if (chapter == previous.chapter) return next == sentenceStart();
        if (chapter != previous.chapter + 1 || next >= 0) return false;
        for (int i = 0; i < offset; i++) {
            if (!SpeechSegmenter.isWhitespace(chapterText.charAt(i))) return false;
        }
        return true;
    }

    // Anchor within an adjacent utterance. The session resolves the exact segment start
    // using its own voice's length limit, including after a voice change while paused.
    int neighborOffset(int direction) {
        if (chapterText.isEmpty() || sentence.isEmpty()) return -1;
        int at = direction < 0 ? offset - 1 : sentenceStart() + sentence.length();
        while (at >= 0 && at < chapterText.length() && SpeechSegmenter.isWhitespace(chapterText.charAt(at))) {
            at += direction < 0 ? -1 : 1;
        }
        return at >= 0 && at < chapterText.length() ? at : -1;
    }

    boolean isFor(String book) {
        return !bookId.isEmpty() && bookId.equals(book);
    }

    boolean isPlayingOrPreparing() { return phase == Phase.PREPARING || phase == Phase.PLAYING; }

    boolean isTerminal() { return phase == Phase.IDLE || phase == Phase.FINISHED || phase == Phase.ERROR; }

    boolean isActive() { return !bookId.isEmpty() && !isTerminal(); }
}
