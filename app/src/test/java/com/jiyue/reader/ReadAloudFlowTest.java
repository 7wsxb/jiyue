package com.jiyue.reader;

import android.app.Activity;
import android.content.Context;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, qualifiers = "w412dp-h850dp-mdpi")
public class ReadAloudFlowTest {
    private ActivityController<MainActivity> controller;
    private MainActivity activity;
    private Library library;
    private Book book;

    @Before public void openBook() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        library = new Library(app);
        StringBuilder idBuilder = new StringBuilder();
        for (int i = 0; i < 64; i++) idBuilder.append('c');
        String id = idBuilder.toString();
        File dir = new File(new File(app.getFilesDir(), "books"), id);
        assertTrue(dir.isDirectory() || dir.mkdirs());
        String first = "第一句很长的话。第二句也很长。第三句。第四句。第五句。第六句。";
        String second = "另一章的第一句。另一章的第二句。";
        Files.write(new File(dir, "0.txt").toPath(), first.getBytes(StandardCharsets.UTF_8));
        Files.write(new File(dir, "1.txt").toPath(), second.getBytes(StandardCharsets.UTF_8));
        Book.writeIndex(new File(dir, "index"), "听书测试",
                Arrays.asList("第1章 开始", "第2章 继续"),
                new int[]{0, first.length(), first.length() + second.length()});
        book = Book.load(dir);
        library.opened(book);
        library.saveListenBookmark(book.id, 1, 0, false);
        controller = Robolectric.buildActivity(MainActivity.class).setup();
        activity = controller.get();
        await(() -> {
            ReadingView view = reader();
            return view != null && view.visiblePosition() != null;
        });
    }

    @After public void close() {
        if (controller != null) controller.pause().stop().destroy();
    }

    @Test public void menuOpensListenPanelWithBookmarkAndClosesBackToText() {
        tapPage();
        assertNotNull(label("听书"));
        assertNotNull(label("目录"));
        assertNotNull(label("夜间模式"));
        assertNotNull(label("设置"));
        click("听书");
        assertNotNull(label("从当前页听"));
        assertNotNull(label("继续听"));
        assertNotNull(findView(v -> v instanceof TextView
                && ((TextView) v).getText().toString().startsWith("继续听")));
        assertNotNull(findView(v -> v instanceof TextView
                && ((TextView) v).getText().toString().startsWith("起听句")));
        assertNull(label("全书阅读进度"));
        activity.onBackPressed();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertNull(label("从当前页听"));
        assertNotNull(reader());
    }

    @Test public void listenPanelCanAlsoBeOpenedFromNotificationIntent() throws Exception {
        activity.onNewIntent(new android.content.Intent(activity, MainActivity.class)
                .putExtra(ReadAloudService.EXTRA_OPEN_LISTEN_BOOK, book.id));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertNotNull(label("从当前页听"));
        assertNotNull(label("继续听"));
    }

    @Test public void listenPanelSurvivesConfigurationChange() throws Exception {
        tapPage();
        click("听书");
        assertNotNull(label("继续听"));
        controller.recreate();
        activity = controller.get();
        await(() -> label("从当前页听") != null && label("继续听") != null);
        assertNotNull(label("阅读位置 · 第1章 开始"));
    }

    private ReadingView reader() {
        View found = findView(v -> v instanceof ReadingView);
        return (ReadingView) found;
    }

    private void tapPage() {
        ReadingView view = reader();
        long now = SystemClock.uptimeMillis();
        for (int action : new int[]{MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP}) {
            MotionEvent event = MotionEvent.obtain(now, now + (action == MotionEvent.ACTION_UP ? 12 : 0),
                    action, view.getWidth() * .5f, view.getHeight() * .5f, 0);
            view.dispatchTouchEvent(event);
            event.recycle();
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    private void click(String name) {
        View view = label(name);
        assertNotNull(name, view);
        assertTrue(name, view.performClick());
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    private void await(BooleanSupplier arrived) throws Exception {
        long deadline = System.nanoTime() + 5_000_000_000L;
        do {
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            if (arrived.getAsBoolean()) return;
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        fail("等待听书界面更新超时");
    }

    private View label(String text) {
        return findView(v -> text.contentEquals(v.getContentDescription() == null ? "" : v.getContentDescription())
                || (v instanceof TextView && text.contentEquals(((TextView) v).getText())));
    }

    private View findView(Predicate<View> match) {
        return findView(activity.findViewById(android.R.id.content), match);
    }

    private View findView(View view, Predicate<View> match) {
        if (view == null || view.getVisibility() != View.VISIBLE) return null;
        if (match.test(view)) return view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = findView(group.getChildAt(i), match);
                if (found != null) return found;
            }
        }
        return null;
    }
}
