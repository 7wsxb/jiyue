package com.jiyue.reader;

import android.content.Context;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class LibraryListenBookmarkTest {
    private Context app;
    private Library library;
    private String id;

    @Before public void setUp() throws Exception {
        app = RuntimeEnvironment.getApplication();
        library = new Library(app);
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < 64; i++) builder.append('a');
        id = builder.toString();
        File dir = new File(new File(app.getFilesDir(), "books"), id);
        assertTrue(dir.isDirectory() || dir.mkdirs());
        Files.write(new File(dir, "0.txt").toPath(), "正文".getBytes(StandardCharsets.UTF_8));
        Book.writeIndex(new File(dir, "index"), "测试书",
                java.util.Collections.singletonList("第一节"), new int[]{0, 2});
        Book book = Book.load(dir);
        library.opened(book);
    }

    @Test public void bookmarkPersistsAndIsClearedWithShelfRemoval() {
        assertNull(library.listenBookmark(id));
        assertTrue(library.saveListenBookmark(id, 2, 17, false));
        Library.ListenBookmark bookmark = library.listenBookmark(id);
        assertNotNull(bookmark);
        assertEquals(2, bookmark.chapter);
        assertEquals(17, bookmark.offset);
        assertFalse(bookmark.finished);
        assertTrue(library.saveListenBookmark(id, 3, 9, true));
        assertTrue(library.listenBookmark(id).finished);
        library.moveBooks(java.util.Collections.singletonList(id), "");
        assertNotNull(library.listenBookmark(id));
        library.removeBooks(java.util.Collections.singletonList(id));
        assertNull(library.listenBookmark(id));
        assertFalse(app.getSharedPreferences("library", Context.MODE_PRIVATE)
                .contains("listen." + id));
        assertFalse(library.saveListenBookmark(id, 0, 0, false));
        assertNull(library.listenBookmark(id));
        assertFalse(library.saveListenBookmark("bad", 0, 0, false));
    }

    @Test public void malformedBookmarkIsIgnored() {
        app.getSharedPreferences("library", Context.MODE_PRIVATE).edit()
                .putString("listen." + id, "{broken").apply();
        assertNull(library.listenBookmark(id));
    }

    @Test public void readingAndListeningPositionsAreIndependent() throws Exception {
        Book book = Book.load(app, id);
        library.savePosition(book, 0, 1, 0.5f);
        assertTrue(library.saveListenBookmark(id, 0, 2, false));
        assertEquals(1, library.offset(id));
        assertEquals(2, library.listenBookmark(id).offset);
        library.savePosition(book, 0, 0, 0f);
        assertEquals(0, library.offset(id));
        assertEquals(2, library.listenBookmark(id).offset);
        assertFalse(library.listenBookmark(id).finished);
    }
}
