package com.jiyue.reader;

import android.content.Context;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** An immutable, fully imported book. Chapter text is loaded on demand. */
public final class Book {
    private static final int TITLES_ONLY = 0x4a593031; // JY01
    private static final int WITH_LENGTHS = 0x4a593032; // JY02
    static final int CHUNK_SIZE = 16000;
    static final int MAX_SECTIONS = 16000;
    public final String id;
    public final String title;
    private final File directory;
    private final List<String> chapters;
    private final int[] starts;

    private Book(File directory, String title, List<String> chapters, int[] starts) {
        this.id = directory.getName();
        this.directory = directory;
        this.title = title;
        this.chapters = chapters;
        this.starts = starts;
    }

    static File library(Context context) {
        return new File(context.getFilesDir(), "books");
    }

    public static Book load(Context context, String id) throws IOException {
        if (id == null || !id.matches("[0-9a-f]{64}")) {
            throw new IOException("无法识别这本书。");
        }
        return load(new File(library(context), id));
    }

    static Book load(File directory) throws IOException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(
                new FileInputStream(new File(directory, "index"))))) {
            int format = in.readInt();
            if (format != TITLES_ONLY && format != WITH_LENGTHS) throw new IOException("书籍索引格式有误。");
            String title = in.readUTF();
            int count = in.readInt();
            if (count < 1 || count > MAX_SECTIONS) throw new IOException("书籍目录有误。");
            List<String> chapters = new ArrayList<>(count);
            int[] starts = new int[count + 1];
            for (int i = 0; i < count; i++) {
                chapters.add(in.readUTF());
                int length = format == WITH_LENGTHS ? in.readInt() : readText(directory, i).length();
                if (length < 1 || length > CHUNK_SIZE) throw new IOException("章节长度有误。");
                starts[i + 1] = starts[i] + length;
            }
            if (format == TITLES_ONLY) upgradeIndex(directory, title, chapters, starts);
            return new Book(directory, title, chapters, starts);
        }
    }

    private static void upgradeIndex(File directory, String title, List<String> chapters, int[] starts) {
        File temp = null;
        try {
            temp = File.createTempFile("index-", ".tmp", directory);
            writeIndex(temp, title, chapters, starts);
            Files.move(temp.toPath(), new File(directory, "index").toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ignored) {
            // The original index remains usable, including when the device is out of storage.
        } finally {
            if (temp != null && temp.exists()) temp.delete();
        }
    }

    static void writeIndex(File file, String title, List<String> chapters, int[] starts) throws IOException {
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(
                new FileOutputStream(file)))) {
            out.writeInt(WITH_LENGTHS);
            out.writeUTF(title);
            out.writeInt(chapters.size());
            for (int i = 0; i < chapters.size(); i++) {
                out.writeUTF(chapters.get(i));
                out.writeInt(starts[i + 1] - starts[i]);
            }
        }
    }

    public int chapterCount() {
        return chapters.size();
    }

    public String chapterTitle(int index) {
        return chapters.get(index);
    }

    int chapterLength(int chapter) { return starts[chapter + 1] - starts[chapter]; }

    float bookProgress(int chapter, float chapterFraction) {
        double offset = starts[chapter] + chapterLength(chapter) * (double) clampFraction(chapterFraction);
        return (float) (offset / starts[chapters.size()]);
    }

    int chapterAtProgress(float bookFraction) {
        int index = Arrays.binarySearch(starts, bookOffset(bookFraction));
        return index < 0 ? -index - 2 : Math.min(index, chapterCount() - 1);
    }

    float fractionInChapter(int chapter, float bookFraction) {
        return clampFraction((bookOffset(bookFraction) - starts[chapter]) / (float) chapterLength(chapter));
    }

    private int bookOffset(float fraction) {
        return (int) Math.round(starts[chapters.size()] * (double) clampFraction(fraction));
    }

    private static float clampFraction(float value) { return Math.max(0f, Math.min(1f, value)); }

    static File chapterFile(File directory, int index) {
        return new File(directory, index + ".txt");
    }

    public String readChapter(int index) throws IOException {
        if (index < 0 || index >= chapters.size()) throw new IOException("找不到这一节。");
        return readText(directory, index);
    }

    /** Opens one published local section for read-aloud without triggering any network path. */
    public Reader openLocalChapter(int index) throws IOException {
        if (index < 0 || index >= chapters.size()) throw new IOException("找不到这一节。");
        File chapter = chapterFile(directory, index);
        if (!chapter.isFile()) throw new IOException("本机没有这一节。");
        long length = chapter.length();
        if (length <= 0 || length > CHUNK_SIZE * 4L) throw new IOException("正文不完整，请重新导入。");
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        return new BufferedReader(new InputStreamReader(new FileInputStream(chapter), decoder));
    }

    private static String readText(File directory, int index) throws IOException {
        File chapter = chapterFile(directory, index);
        long length = chapter.length();
        if (length <= 0 || length > CHUNK_SIZE * 4L) throw new IOException("正文不完整，请重新导入。");
        byte[] bytes = new byte[(int) length];
        try (DataInputStream in = new DataInputStream(new FileInputStream(chapter))) {
            in.readFully(bytes);
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
