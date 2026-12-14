package com.jiyue.reader;

import android.app.Activity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, qualifiers = "w412dp-h850dp-mdpi")
public class ReadAloudPanelTest {
    private static final class RecordingActions implements ReadAloudPanel.Actions {
        int dismiss, start, continueBookmark, toggle, previous, next, jump, stop;
        int installVoice, retryVoice, retry;
        float speed;

        @Override public void dismiss() { dismiss++; }
        @Override public void startFromPage() { start++; }
        @Override public void continueBookmark() { continueBookmark++; }
        @Override public void toggle() { toggle++; }
        @Override public void previous() { previous++; }
        @Override public void next() { next++; }
        @Override public void jump() { jump++; }
        @Override public void stop() { stop++; }
        @Override public void speed(float value) { speed = value; }
        @Override public void installVoice() { installVoice++; }
        @Override public void retryVoice() { retryVoice++; }
        @Override public void retry() { retry++; }
    }

    private Activity activity;
    private Book book;
    private ReadAloudPanel panel;
    private RecordingActions actions;

    @Before public void setUp() throws Exception {
        activity = Robolectric.buildActivity(Activity.class).create().get();
        StringBuilder idBuilder = new StringBuilder();
        for (int i = 0; i < 64; i++) idBuilder.append('b');
        String id = idBuilder.toString();
        File dir = new File(new File(activity.getFilesDir(), "books"), id);
        assertTrue(dir.isDirectory() || dir.mkdirs());
        Files.write(new File(dir, "0.txt").toPath(), "正文".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(dir, "1.txt").toPath(), "正文".getBytes(StandardCharsets.UTF_8));
        Book.writeIndex(new File(dir, "index"), "测试书",
                Arrays.asList("第1章", "第2章"), new int[]{0, 2, 4});
        book = Book.load(dir);
        actions = new RecordingActions();
        panel = new ReadAloudPanel(activity, new ReadingSettings(activity), book, actions);
        activity.setContentView(panel);
    }

    private View text(String value) {
        return find(panel, value);
    }

    private static View find(View root, String value) {
        if (root instanceof TextView && value.equals(((TextView) root).getText().toString())) return root;
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = find(group.getChildAt(i), value);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void click(View view) {
        assertNotNull(view);
        assertTrue(view.performClick());
    }

    @Test public void idlePanelStartsFromPageAndContinuesBookmark() {
        panel.render(ReadAloudState.idle(1f), null, "", "这是起听句。", "第1章", true);
        assertNotNull(text("阅读位置 · 第1章"));
        assertNotNull(text("起听句：这是起听句。"));
        click(text("从当前页听"));
        assertEquals(1, actions.start);
        assertNotNull(text("合上面板或锁屏后会继续播放。"));
    }

    @Test public void bookmarkPrioritizesContinueAndFinishedShowsCompletion() {
        panel.render(ReadAloudState.idle(1f), new Library.ListenBookmark(1, 5, false),
                "第2章", "预览句。", "第1章", true);
        assertNotNull(text("继续听 · 第2章"));
        click(text("继续听"));
        assertEquals(1, actions.continueBookmark);
        click(text("从当前页听"));
        assertEquals(1, actions.start);
        panel.render(ReadAloudState.idle(1f), new Library.ListenBookmark(1, 2, true),
                "第2章", "", "第2章", true);
        assertNotNull(text("已听完"));
        assertEquals(null, text("继续听"));
    }

    @Test public void activePanelControlsPlaybackAndSpeed() {
        ReadAloudState playing = new ReadAloudState(ReadAloudState.Phase.PLAYING, book.id,
                book.title, "第1章", "正在读的句子。", "", 0, 2, 3, 1f, false);
        panel.render(playing, null, "", "", "第1章", true);
        assertNotNull(text("正在朗读"));
        assertNotNull(text("「正在读的句子。」"));
        assertFalse(text("上一章").isEnabled());
        assertTrue(text("下一章").isEnabled());
        click(text("暂停"));
        assertEquals(1, actions.toggle);
        click(text("下一章"));
        assertEquals(1, actions.next);
        click(text("跳到朗读处"));
        assertEquals(1, actions.jump);
        click(text("1.5×"));
        assertEquals(1.5f, actions.speed, 0.001f);
        click(text("结束听书"));
        assertEquals(1, actions.stop);
        panel.render(new ReadAloudState(ReadAloudState.Phase.PAUSED, book.id, book.title,
                "第1章", "正在读的句子。", "", 0, 2, 3, 1.5f, false), null, "", "", "第1章", true);
        assertNotNull(text("已暂停"));
        click(text("继续"));
        assertEquals(2, actions.toggle);
    }

    @Test public void voiceMissingOffersInstallAndRecheck() {
        ReadAloudState state = new ReadAloudState(ReadAloudState.Phase.ERROR, book.id, book.title,
                "第1章", "", "此设备尚无可用的中文离线语音", 0, 2, 0, 1f, true);
        panel.render(state, null, "", "", "第1章", true);
        assertNotNull(text("缺少离线音色"));
        assertNotNull(text("此设备尚无可用的中文离线语音"));
        click(text("安装语音数据"));
        assertEquals(1, actions.installVoice);
        click(text("重新检测"));
        assertEquals(1, actions.retryVoice);
        click(text("结束听书"));
        assertEquals(1, actions.stop);
    }

    @Test public void genericErrorOffersRetryAndOtherBookNote() {
        ReadAloudState state = new ReadAloudState(ReadAloudState.Phase.ERROR, book.id, book.title,
                "第1章", "", "无法读取「第1章」：本机没有这一节。", 0, 2, 0, 1f, false);
        panel.render(state, null, "", "", "第1章", true);
        assertNotNull(text("听书中断"));
        click(text("重试"));
        assertEquals(1, actions.retry);
        ReadAloudState other = new ReadAloudState(ReadAloudState.Phase.PLAYING, "other-book",
                "另一本书", "第1章", "句子。", "", 0, 1, 0, 1f, false);
        panel.render(other, null, "", "预览", "第1章", true);
        assertNotNull(text("正在听《另一本书》"));
        assertNotNull(text("开始本书会结束当前听书，并保存原书进度。"));
    }
}
