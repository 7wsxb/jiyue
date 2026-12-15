package com.jiyue.reader;

import android.app.Activity;
import android.os.Looper;
import android.widget.ListView;
import android.widget.TextView;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;

import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class ChapterDirectoryTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    @Test public void onlyCompletedLocalChaptersUseNormalInkAndPublicationUpdatesOpenDirectory() throws Exception {
        ActivityController<Activity> controller = Robolectric.buildActivity(Activity.class).setup();
        try {
            Activity activity = controller.get();
            ReadingSettings appearance = new ReadingSettings(activity);
            File directory = temporary.newFolder();
            List<String> titles = Arrays.asList("甲", "乙", "丙", "丁", "戊");
            Book.writeOnlineIndex(new File(directory, "index"), "测试书", titles,
                    Arrays.asList("1", "2", "3", "4", "5"));
            Book book = Book.load(directory);
            File cache = new File(new File(activity.getCacheDir(), "online-chapters"), book.id);
            Files.createDirectories(cache.toPath());
            Files.write(Book.chapterFile(cache, 1).toPath(), new byte[] {65});
            Files.write(Book.chapterFile(directory, 2).toPath(), new byte[] {66});
            Files.createFile(Book.chapterFile(directory, 3).toPath());
            Files.write(new File(cache, "04.txt").toPath(), new byte[] {67});

            ChapterDirectory view = new ChapterDirectory(activity, book, 0, appearance, () -> {}, target -> {});
            activity.setContentView(view);
            ListView list = (ListView) view.getChildAt(view.getChildCount() - 1);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (row(list, 1, null).getCurrentTextColor() != appearance.panelText()
                    && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle();
                Thread.sleep(10);
            }
            TextView recycled = row(list, 0, null);
            assertTrue(recycled.isSelected());
            assertNotEquals(appearance.panelText(), recycled.getCurrentTextColor());
            assertEquals(appearance.panelText(), row(list, 1, recycled).getCurrentTextColor());
            assertEquals(appearance.panelText(), row(list, 2, recycled).getCurrentTextColor());
            assertEquals(appearance.panelInk(166), row(list, 3, recycled).getCurrentTextColor());
            assertEquals(appearance.panelInk(166), row(list, 4, recycled).getCurrentTextColor());
            assertFalse(OnlineBookStore.isChapterAvailable(activity, book, 3));

            Files.write(Book.chapterFile(cache, 4).toPath(), new byte[] {68});
            OnlineBookStore.downloadPersistent(activity, book, 4);
            shadowOf(Looper.getMainLooper()).idle();
            assertTrue(OnlineBookStore.isChapterAvailable(activity, book, 4));
            assertEquals(appearance.panelText(), row(list, 4, recycled).getCurrentTextColor());
            assertFalse(recycled.isSelected());
        } finally {
            controller.pause().stop().destroy();
        }
    }

    @Test public void localBookKeepsItsExistingNightColors() throws Exception {
        ActivityController<Activity> controller = Robolectric.buildActivity(Activity.class).setup();
        try {
            Activity activity = controller.get();
            ReadingSettings appearance = new ReadingSettings(activity);
            appearance.paper = ReadingSettings.Paper.NIGHT;
            File directory = temporary.newFolder();
            Book.writeIndex(new File(directory, "index"), "本地书", Arrays.asList("甲", "乙"),
                    new int[] {0, 1, 2});
            ChapterDirectory view = new ChapterDirectory(activity, Book.load(directory), 0,
                    appearance, () -> {}, target -> {});
            activity.setContentView(view);
            ListView list = (ListView) view.getChildAt(view.getChildCount() - 1);
            assertEquals(0xFFFF8990, row(list, 0, null).getCurrentTextColor());
            assertEquals(appearance.panelText(), row(list, 1, null).getCurrentTextColor());
        } finally {
            controller.pause().stop().destroy();
        }
    }

    private static TextView row(ListView list, int position, TextView recycled) {
        return (TextView) list.getAdapter().getView(position, recycled, list);
    }
}
