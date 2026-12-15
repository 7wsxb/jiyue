package com.jiyue.reader;

import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

public class BookLocalReadTest {
    private static Book makeBook(File dir) throws Exception {
        Files.write(new File(dir, "0.txt").toPath(), "正文".getBytes(StandardCharsets.UTF_8));
        Book.writeIndex(new File(dir, "index"), "测试书",
                Collections.singletonList("第一节"), new int[]{0, 2});
        return Book.load(dir);
    }

    private static String read(Book book, int chapter) throws Exception {
        StringBuilder builder = new StringBuilder();
        try (Reader reader = book.openLocalChapter(chapter)) {
            char[] buffer = new char[32];
            int count;
            while ((count = reader.read(buffer)) >= 0) builder.append(buffer, 0, count);
        }
        return builder.toString();
    }

    @Test public void localReadIsStrictAndReportsMissingContent() throws Exception {
        File dir = Files.createTempDirectory("jiyue-book").toFile();
        Book book = makeBook(dir);
        assertEquals("正文", read(book, 0));
        try {
            book.openLocalChapter(1);
            fail("越界章节应失败");
        } catch (IOException e) {
            assertEquals("找不到这一节。", e.getMessage());
        }
        File chapter = new File(dir, "0.txt");
        if (!chapter.delete()) throw new IOException("无法删除临时正文");
        try {
            book.openLocalChapter(0);
            fail("缺失正文应失败");
        } catch (IOException e) {
            assertEquals("本机没有这一节。", e.getMessage());
        }
        Files.write(chapter.toPath(), new byte[0]);
        try {
            book.openLocalChapter(0);
            fail("空白文件应失败");
        } catch (IOException e) {
            assertEquals("正文不完整，请重新导入。", e.getMessage());
        }
        Files.write(chapter.toPath(), new byte[]{(byte) 0xff, (byte) 0xff});
        try (Reader reader = book.openLocalChapter(0)) {
            char[] buffer = new char[8];
            while (reader.read(buffer) >= 0) { /* consume */ }
            fail("非法 UTF-8 应失败");
        } catch (CharacterCodingException expected) {
            // Strict decoding reports malformed input instead of silently replacing it.
        }
    }
}
