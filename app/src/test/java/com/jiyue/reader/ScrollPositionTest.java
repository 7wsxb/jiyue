package com.jiyue.reader;

import android.app.Activity;
import android.graphics.Typeface;
import android.os.Looper;
import android.text.Layout;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.io.File;
import java.io.IOException;
import java.util.function.BooleanSupplier;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, qualifiers = "w412dp-h850dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class ScrollPositionTest {
    @Rule public final TemporaryFolder temp = new TemporaryFolder();
    private static final int WIDTH = 360, HEIGHT = 420;
    private ActivityController<Activity> host;
    private ReadingView reader;
    private float progress;
    private int current = -1;

    private void open(String... chapters) throws IOException {
        File dir = temp.newFolder();
        ChapterWriter writer = new ChapterWriter(dir);
        for (int i = 0; i < chapters.length; i++) {
            writer.start("第" + (i + 1) + "章");
            writer.append(chapters[i]);
        }
        writer.finish("滚屏样本");
        host = Robolectric.buildActivity(Activity.class).setup();
        reader = new ReadingView(host.get(), Book.load(dir), 0, 0, new ReadingView.Listener() {
            public void onPosition(int chapter, int offset) {}
            public void onChapterChanged(int chapter) { current = chapter; }
            public void onBookProgress(float fraction) { progress = fraction; }
            public void onReadError(String error) { fail(error); }
            public void onPageTapped() {}
        });
        reader.applyStyle(0xffffffff, 0xff262626, Typeface.DEFAULT, 20, 16, 1.35f,
                ReadingSettings.Flip.SCROLL, false);
        host.get().setContentView(reader, new ViewGroup.LayoutParams(WIDTH, HEIGHT));
        layoutReader();
    }

    @After public void close() {
        if (reader != null) reader.close();
        if (host != null) host.pause().stop().destroy();
    }

    @Test public void seekNearChapterEndKeepsRequestedLineAtTopAfterNeighborLoads() throws Exception {
        StringBuilder lines = new StringBuilder();
        for (int i = 0; i < 60; i++) lines.append("第").append(i).append("行\n");
        String chapter = lines + "倒数第二行\n最后一行";
        int target = chapter.indexOf("倒数第二行");
        open(chapter, lines.toString());
        await(() -> laidOutChapter(0));

        reader.goToPosition(0, target / (float) chapter.length());
        // Force the realistic case where the first layout happens before the worker supplies chapter 2.
        layoutReader();
        assertNull(reader.findViewWithTag(1));
        await(() -> laidOutChapter(1));

        TextView first = reader.findViewWithTag(0);
        ScrollView scroll = (ScrollView) first.getParent().getParent();
        Layout linesOnScreen = first.getLayout();
        int top = scroll.getScrollY() - first.getTop() - first.getPaddingTop();
        assertEquals(target, linesOnScreen.getLineStart(linesOnScreen.getLineForVertical(top)));
        assertEquals(0, current);
    }

    @Test public void shortBookShowsFullProgressAndKeepsFirstVisibleChapterCurrent() throws Exception {
        open("甲", "乙", "丙");
        await(() -> laidOutChapter(2));
        TextView last = reader.findViewWithTag(2);
        ScrollView scroll = (ScrollView) last.getParent().getParent();
        assertFalse(scroll.canScrollVertically(1));
        assertEquals(1f, progress, 0f);
        assertEquals(0, current);
        assertEquals(current, reader.navigationChapter());
    }

    private boolean laidOutChapter(int index) {
        TextView chapter = reader.findViewWithTag(index);
        return chapter != null && chapter.getHeight() > 0;
    }

    private void layoutReader() {
        reader.measure(View.MeasureSpec.makeMeasureSpec(WIDTH, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(HEIGHT, View.MeasureSpec.EXACTLY));
        reader.layout(0, 0, WIDTH, HEIGHT);
    }

    private void await(BooleanSupplier ready) throws InterruptedException {
        long deadline = System.nanoTime() + 5_000_000_000L;
        do {
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            layoutReader();
            if (ready.getAsBoolean()) return;
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        fail("章节没有在超时时间内完成加载与布局");
    }
}
