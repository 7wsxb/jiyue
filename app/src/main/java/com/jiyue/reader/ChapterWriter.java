package com.jiyue.reader;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Splits large chapters near paragraph or sentence boundaries for native TextView layout. */
final class ChapterWriter {
    private final File directory;
    private final List<String> titles = new ArrayList<>();
    private final List<Integer> lengths = new ArrayList<>();
    private final StringBuilder text = new StringBuilder();
    private String heading = "正文";
    private int part;

    ChapterWriter(File directory) {
        this.directory = directory;
    }

    static String label(String value, String fallback) {
        String clean = value == null ? "" : value.trim();
        if (clean.isEmpty()) return fallback;
        return clean.substring(0, Math.min(200, clean.length()));
    }

    void start(String title) throws IOException {
        flush(text.length());
        heading = label(title, "正文");
        part = 0;
    }

    void append(CharSequence value) throws IOException {
        int pos = 0;
        while (pos < value.length()) {
            int amount = Math.min(value.length() - pos, Book.CHUNK_SIZE + 1 - text.length());
            text.append(value, pos, pos + amount);
            pos += amount;
            if (text.length() > Book.CHUNK_SIZE) flush(breakPosition());
        }
    }

    private int breakPosition() {
        int half = Book.CHUNK_SIZE / 2;
        int newline = text.lastIndexOf("\n", Book.CHUNK_SIZE - 1);
        if (newline >= half) return newline + 1;
        for (int i = Book.CHUNK_SIZE - 1; i >= half; i--) {
            if ("。！？.!? ".indexOf(text.charAt(i)) >= 0) return i + 1;
        }
        return Character.isHighSurrogate(text.charAt(Book.CHUNK_SIZE - 1))
                ? Book.CHUNK_SIZE - 1 : Book.CHUNK_SIZE;
    }

    private void flush(int end) throws IOException {
        String chunk = text.substring(0, end);
        text.delete(0, end);
        if (chunk.trim().isEmpty()) return;
        if (titles.size() >= Book.MAX_SECTIONS) throw new IOException("这本书的章节过多。");
        try (FileOutputStream out = new FileOutputStream(Book.chapterFile(directory, titles.size()))) {
            out.write(chunk.getBytes(StandardCharsets.UTF_8));
        }
        part++;
        lengths.add(chunk.length());
        titles.add(part == 1 ? heading : heading + "（" + part + "）");
    }

    void finish(String bookTitle) throws IOException {
        flush(text.length());
        if (titles.isEmpty()) throw new IOException("文件中没有可阅读的正文。");
        int[] starts = new int[lengths.size() + 1];
        for (int i = 0; i < lengths.size(); i++) starts[i + 1] = starts[i] + lengths.get(i);
        Book.writeIndex(new File(directory, "index"), label(bookTitle, "未命名书籍"), titles, starts);
    }
}
