package com.jiyue.reader;

/** Initial reader input. Text is optional, but when present belongs to this exact chapter. */
final class ReadingStart {
    final Book book;
    final int chapter, offset;
    final String text;

    ReadingStart(Book book, int chapter, int offset, String text) {
        this.book = book;
        this.chapter = chapter;
        this.offset = offset;
        this.text = text;
    }

    float progress() {
        // Online indices use weights in place of actual chapter lengths.
        int length = text == null ? book.chapterLength(chapter) : text.length();
        return book.bookProgress(chapter, length == 0 ? 0f : offset / (float) length);
    }
}
