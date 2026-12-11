package com.jiyue.reader;

import android.content.Context;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;

import static org.junit.Assert.assertEquals;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, qualifiers = "zh-rCN")
public class LibraryShelfTest {
    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    @Test public void unpinningRestoresReadingOrderAcrossReopens() throws IOException {
        Context context = RuntimeEnvironment.getApplication();
        Library library = new Library(context);
        Book a = book("a"), b = book("b"), c = book("c");
        library.opened(a);
        library.opened(b);
        library.setPinned(a.id, true);
        library.opened(c);
        assertEquals(Arrays.asList(a.id, c.id, b.id), library.books());
        library.opened(b);
        assertEquals(Arrays.asList(a.id, b.id, c.id), library.books());
        library.setPinned(a.id, false);
        assertEquals(Arrays.asList(b.id, c.id, a.id), new Library(context).books());
    }

    @Test public void legacyPositionsRemainReadableUntilAnActualPercentageIsSaved() throws IOException {
        Context context = RuntimeEnvironment.getApplication();
        Book book = book("old");
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit()
                .putString("books", "[\"old\"]").putInt("sections.old", 2)
                .putInt("chapter.old", 1).putInt("offset.old", 4).apply();
        Library library = new Library(context);
        assertEquals("第 2 / 2 节", library.progressLabel(book.id));
        assertEquals(4, library.offset(book.id));
        library.savePosition(book, 1, 4, 1f);
        Library reopened = new Library(context);
        assertEquals("第二章 归来", reopened.chapterLabel(book.id));
        assertEquals("已读 100.0%", reopened.progressLabel(book.id));
        assertEquals(4, reopened.offset(book.id));
    }

    private Book book(String id) throws IOException {
        File dir = temp.newFolder(id);
        ChapterWriter writer = new ChapterWriter(dir);
        writer.start("第一章 出发");
        writer.append("天刚刚亮。");
        writer.start("第二章 归来");
        writer.append("城门已经打开。");
        writer.finish("归途");
        return Book.load(dir);
    }
}
