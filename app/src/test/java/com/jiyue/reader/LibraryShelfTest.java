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
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, qualifiers = "zh-rCN")
public class LibraryShelfTest {
    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    @Test public void directReadingKeepsProgressSeparateFromShelfMembership() throws IOException {
        Context context = RuntimeEnvironment.getApplication();
        Library library = new Library(context);
        Book a = book("a"), b = book("b");
        library.opened(a);
        library.opened(b, false);
        library.savePosition(b, 1, 3, .8f);
        assertEquals(b.id, library.active());
        assertEquals(Collections.singletonList(a.id), library.books());
        library.backToShelf();
        Library reopened = new Library(context);
        reopened.opened(b, false);
        assertFalse(reopened.onShelf(b.id));
        assertEquals(3, reopened.offset(b.id));
        reopened.opened(b);
        assertEquals(Arrays.asList(b.id, a.id), reopened.books());
        assertEquals(3, reopened.offset(b.id));
        reopened.opened(a, false);
        assertEquals(Arrays.asList(a.id, b.id), reopened.books());
    }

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

    @Test public void movingRenamingAndDissolvingPreserveBooksAndProgress() throws IOException {
        Context context = RuntimeEnvironment.getApplication();
        Library shelf = new Library(context);
        Book a = book("a"), b = book("b");
        shelf.opened(a);
        shelf.opened(b);
        assertEquals(shelf.books(), shelf.books(Library.UNGROUPED));
        String first = shelf.createGroup("  待读  ", shelf.books());
        String second = shelf.createGroup("已读");
        shelf.moveBooks(Collections.singletonList(b.id), second);
        shelf.savePosition(a, 1, 3, .8f);
        shelf.setPinned(a.id, true);
        shelf.selectGroup(first);
        shelf.renameGroup(first, "在读");

        Library reopened = new Library(context);
        assertEquals(first, reopened.selectedGroup());
        assertEquals("在读", reopened.groups().get(0).name);
        assertEquals(Collections.singletonList(a.id), reopened.books(first));
        assertEquals(Collections.singletonList(b.id), reopened.books(second));
        reopened.dissolveGroup(first);
        assertEquals(Library.ALL, reopened.selectedGroup());
        assertEquals(Collections.singletonList(a.id), reopened.books(Library.UNGROUPED));
        assertEquals(Arrays.asList(a.id, b.id), reopened.books());
        assertEquals(3, reopened.offset(a.id));
        assertEquals(second, reopened.groupOf(b.id));
        assertTrue(reopened.isPinned(a.id));
    }

    @Test public void deletingGroupRemovesOnlyConfirmedMembersAndClearsTheirReadingState() throws IOException {
        Context context = RuntimeEnvironment.getApplication();
        Library shelf = new Library(context);
        Book a = book("a"), b = book("b"), c = book("c");
        shelf.opened(c);
        shelf.opened(b);
        shelf.opened(a);
        shelf.setFormat(a.id, "EPUB");
        shelf.savePosition(a, 1, 3, .8f);
        shelf.savePosition(c, 1, 2, .6f);
        shelf.setPinned(a.id, true);
        String group = shelf.createGroup("测试", Collections.singletonList(a.id));
        List<String> before = shelf.books(group);
        new Library(context).moveBooks(Collections.singletonList(b.id), group);
        assertThrows(IllegalArgumentException.class, () -> shelf.deleteGroup(group, before));
        assertEquals(Arrays.asList(a.id, b.id, c.id), shelf.books());
        shelf.selectGroup(group);
        shelf.deleteGroup(group, shelf.books(group));
        assertEquals(Collections.singletonList(c.id), shelf.books());
        assertEquals(2, shelf.offset(c.id));
        assertEquals("", shelf.active());
        assertEquals(Library.ALL, shelf.selectedGroup());
        assertTrue(shelf.groups().isEmpty());

        // A stale callback from an old reader cannot put the removed book's progress back.
        shelf.savePosition(a, 1, 3, .8f);
        shelf.setPinned(a.id, true);
        shelf.opened(a);
        assertFalse(shelf.isPinned(a.id));
        assertEquals(Library.UNGROUPED, shelf.groupOf(a.id));
        assertEquals("第 1 / 2 节", shelf.progressLabel(a.id));
        assertEquals(0, shelf.offset(a.id));
        assertEquals("EPUB", shelf.format(a.id));
    }

    @Test public void validatesGroupNamesAndLimitsWithoutChangingMembership() {
        Library shelf = new Library(RuntimeEnvironment.getApplication());
        String group = shelf.createGroup("Books");
        for (String invalid : Arrays.asList("　", "未分组", "全部", " books ", "123456789012345678901")) {
            assertThrows(IllegalArgumentException.class, () -> shelf.createGroup(invalid));
        }
        shelf.renameGroup(group, "BOOKS");
        for (int i = 1; i < 50; i++) shelf.createGroup("组" + i);
        assertEquals(50, shelf.groups().size());
        assertThrows(IllegalArgumentException.class, () -> shelf.createGroup("另一个分组"));
        assertThrows(IllegalArgumentException.class, () -> shelf.renameGroup(group, "组1"));
        assertEquals("BOOKS", shelf.groups().get(0).name);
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
