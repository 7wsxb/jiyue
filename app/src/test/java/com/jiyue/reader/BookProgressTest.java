package com.jiyue.reader;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.Assert.assertEquals;

public class BookProgressTest {
    @Rule public final TemporaryFolder temp = new TemporaryFolder();
    private static final float EPSILON = 0.00001f;

    private Book importText(String text) throws IOException {
        File source = temp.newFile("夜读.txt");
        Files.write(source.toPath(), text.getBytes(StandardCharsets.UTF_8));
        return BookImporter.index(source, temp.newFolder("library"), source.getName(), "text/plain", "novel");
    }

    @Test public void importedTxtWeightsProgressByTextLengthAndSeeksAcrossChapters() throws IOException {
        Book book = importText("第一章\n甲\n第二章\n乙乙乙乙乙乙乙乙乙乙");
        assertEquals(2, book.chapterCount());
        assertEquals(6, book.chapterLength(0));
        assertEquals(14, book.chapterLength(1));
        assertEquals(.30f, book.bookProgress(0, 1f), EPSILON);
        assertEquals(.30f, book.bookProgress(1, 0f), EPSILON);
        assertEquals(.65f, book.bookProgress(1, .5f), EPSILON);
        assertEquals(0, book.chapterAtProgress(.25f));
        assertEquals(1, book.chapterAtProgress(.30f));
        assertEquals(0f, book.fractionInChapter(1, .30f), EPSILON);
        assertEquals(1, book.chapterAtProgress(.65f));
        assertEquals(.5f, book.fractionInChapter(1, .65f), EPSILON);
    }

    @Test public void singleChapterSeeksIncludeBookEndsAndClampOutOfRangeValues() throws IOException {
        Book book = importText("日月星辰");
        assertEquals(1, book.chapterCount());
        assertEquals(0f, book.bookProgress(0, -1f), EPSILON);
        assertEquals(.75f, book.bookProgress(0, .75f), EPSILON);
        assertEquals(1f, book.bookProgress(0, 2f), EPSILON);
        for (float position : new float[]{-1f, 0f, .5f, 1f, 2f}) {
            assertEquals(0, book.chapterAtProgress(position));
            assertEquals(Math.max(0f, Math.min(1f, position)), book.fractionInChapter(0, position), EPSILON);
        }
    }

    @Test public void legacyTitlesOnlyIndexUpgradesUsingUtf16OffsetsAndReopens() throws IOException {
        File directory = temp.newFolder("old-book");
        File index = new File(directory, "index");
        try (DataOutputStream out = new DataOutputStream(new FileOutputStream(index))) {
            out.writeInt(0x4a593031); // JY01 stored only chapter titles.
            out.writeUTF("旧藏");
            out.writeInt(2);
            out.writeUTF("上篇");
            out.writeUTF("下篇");
        }
        Files.write(new File(directory, "0.txt").toPath(), "甲🌙乙".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(directory, "1.txt").toPath(), "甲乙丙丁戊己".getBytes(StandardCharsets.UTF_8));
        Book migrated = Book.load(directory);
        assertEquals(4, migrated.chapterLength(0));
        assertEquals(.4f, migrated.bookProgress(1, 0f), EPSILON);
        try (DataInputStream in = new DataInputStream(new FileInputStream(index))) {
            assertEquals(0x4a593032, in.readInt()); // A subsequent open uses the length-bearing JY02 index.
        }
        Book reopened = Book.load(directory);
        assertEquals("旧藏", reopened.title);
        assertEquals("下篇", reopened.chapterTitle(1));
        assertEquals("甲🌙乙", reopened.readChapter(0));
        assertEquals(1, reopened.chapterAtProgress(.4f));
        assertEquals(.5f, reopened.fractionInChapter(1, .7f), EPSILON);
    }
}
