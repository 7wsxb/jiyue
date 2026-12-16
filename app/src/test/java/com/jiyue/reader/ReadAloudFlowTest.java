package com.jiyue.reader;

import android.content.Context;
import android.content.Intent;
import android.graphics.Rect;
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
import org.robolectric.util.ReflectionHelpers;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.Arrays;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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
        Rect entry = bounds(label("听书"));
        assertEquals(48, entry.width());
        assertEquals(48, entry.height());
        assertEquals(412 - 16, entry.right);
        assertTrue(entry.bottom < bounds(label("全书阅读进度")).top);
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

    @Test public void continuingSendsTheSavedSentenceBoundary() {
        library.saveListenBookmark(book.id, 1, 5, false);
        tapPage();
        click("听书");
        Shadows.shadowOf(activity).clearStartedServices();
        click("继续听");
        Intent request = Shadows.shadowOf(activity).getNextStartedService();
        assertNotNull(request);
        assertTrue(request.getBooleanExtra(ReadAloudService.EXTRA_FROM_BOOKMARK, false));
        assertEquals(5, request.getIntExtra(ReadAloudService.EXTRA_OFFSET, -1));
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

    @Test public void startStaysFullScreenUntilCollapsedAndPausedCoverReopensBookFromShelf() throws Exception {
        tapPage();
        click("听书");
        click("从当前页听");
        assertNotNull(label("收起听书面板"));
        state(ReadAloudState.Phase.PLAYING, book.id, 0);
        assertNotNull(label("收起听书面板"));
        assertNotNull(label("暂停"));
        assertNull(player());
        click("收起听书面板");
        assertNull(label("收起听书面板"));
        assertNotNull(label("暂停听书"));
        state(ReadAloudState.Phase.PAUSED, book.id, 0);
        assertNotNull(label("继续听书"));
        activity.onBackPressed();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertNull(reader());
        assertNotNull(label("继续听书"));
        click("打开听书面板，" + book.title + "，" + book.chapterTitle(0));
        await(() -> label("收起听书面板") != null);
        assertNull(player());
        click("收起听书面板");
        assertNotNull(label("继续听书"));
        state(ReadAloudState.Phase.IDLE, "", 0);
        assertNull(player());
        tapPage();
        assertNotNull(label("听书"));
    }

    @Test public void shortcutsFollowTheListeningBookAndChooseTheCorrectPosition() throws Exception {
        tapPage();
        state(ReadAloudState.Phase.PLAYING, "another-book", 0);
        assertNotNull(label("听书"));
        assertNull(label("从本页读"));
        assertNotNull(player());
        state(ReadAloudState.Phase.PAUSED, book.id, 1);
        assertNull(label("听书"));
        click("去朗读页");
        await(() -> reader().visiblePosition() != null && reader().visiblePosition().chapter == 1);
        tapPage();
        state(ReadAloudState.Phase.PLAYING, book.id, 0);
        Shadows.shadowOf(activity).clearStartedServices();
        click("从本页读");
        Intent request = Shadows.shadowOf(activity).getNextStartedService();
        assertNotNull(request);
        assertEquals(ReadAloudService.ACTION_START, request.getAction());
        assertEquals(1, request.getIntExtra(ReadAloudService.EXTRA_CHAPTER, -1));
        assertEquals(reader().visiblePosition().offset, request.getIntExtra(ReadAloudService.EXTRA_OFFSET, -1));
        assertFalse(request.getBooleanExtra(ReadAloudService.EXTRA_FROM_BOOKMARK, true));
        state(ReadAloudState.Phase.ERROR, book.id, 1);
        assertNotNull(label("重试"));
        assertNull(player());
    }

    @Config(sdk = 34, qualifiers = "w320dp-h568dp-mdpi")
    @Test public void shortcutsAndPlayerDoNotOverlapOnNarrowScreens() {
        state(ReadAloudState.Phase.PLAYING, book.id, 0);
        tapPage();
        Rect capsule = bounds(player());
        assertEquals(124, capsule.width());
        assertEquals(48, capsule.height());
        assertFalse(Rect.intersects(capsule, bounds(label("去朗读页"))));
        assertFalse(Rect.intersects(capsule, bounds(label("从本页读"))));
        assertTrue(capsule.bottom < bounds(label("全书阅读进度")).top);
        click("设置");
        assertNull(player());
        assertNull(label("从本页读"));
    }

    @Test public void draggingCoverDoesNotOpenPanelAndMenuTemporarilyDocksPlayer() {
        state(ReadAloudState.Phase.PAUSED, book.id, 0);
        View bar = player();
        long now = SystemClock.uptimeMillis();
        int[] actions = {MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP};
        for (int i = 0; i < actions.length; i++) {
            MotionEvent event = MotionEvent.obtain(now, now + i * 16, actions[i],
                    i == 0 ? 24 : 104, i == 0 ? 24 : -96, 0);
            bar.dispatchTouchEvent(event);
            event.recycle();
        }
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300));
        assertNull(label("收起听书面板"));
        assertEquals(0, bar.getTranslationX(), .1f);
        assertEquals(-120, bar.getTranslationY(), .1f);
        tapPage();
        assertEquals(0, bar.getTranslationY(), .1f);
        click("收起阅读菜单");
        assertEquals(-120, bar.getTranslationY(), .1f);
    }

    @Test public void playerRoutesCoverToggleAndCloseToSeparateActions() {
        StringBuilder actions = new StringBuilder();
        ReadAloudFloat bar = new ReadAloudFloat(activity, () -> actions.append("open "),
                () -> actions.append("toggle "), () -> actions.append("stop"));
        ReadingSettings settings = new ReadingSettings(activity);
        for (ReadAloudState.Phase phase : new ReadAloudState.Phase[]{
                ReadAloudState.Phase.PLAYING, ReadAloudState.Phase.PAUSED}) {
            bar.bind(new ReadAloudState(phase, book.id, book.title, book.chapterTitle(0),
                    "", "", 0, 2, 4, 1f, false, 20), settings);
            if (phase == ReadAloudState.Phase.PLAYING) {
                assertTrue(findView(bar, v -> String.valueOf(v.getContentDescription())
                        .startsWith("打开听书面板")).performClick());
            }
            String label = phase == ReadAloudState.Phase.PLAYING ? "暂停听书" : "继续听书";
            assertTrue(findView(bar, v -> label.equals(v.getContentDescription())).performClick());
        }
        assertTrue(findView(bar, v -> "结束听书".equals(v.getContentDescription())).performClick());
        assertEquals("open toggle toggle stop", actions.toString());
    }

    private void state(ReadAloudState.Phase phase, String id, int chapter) {
        ReadAloudService.Client client = ReflectionHelpers.getField(activity, "readAloudClient");
        client.onReadAloudState(new ReadAloudState(phase, id, book.title, book.chapterTitle(chapter),
                "第一句", "", chapter, 2, 4, 1f, false, 20));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    private View player() { return findView(v -> v instanceof ReadAloudFloat); }

    private Rect bounds(View view) {
        Rect rect = new Rect();
        assertNotNull(view);
        assertTrue(view.getGlobalVisibleRect(rect));
        return rect;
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
