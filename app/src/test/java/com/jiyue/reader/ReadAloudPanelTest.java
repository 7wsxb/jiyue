package com.jiyue.reader;

import android.app.Activity;
import android.content.DialogInterface;
import android.view.View;
import android.view.ViewGroup;
import android.widget.SeekBar;
import android.view.MotionEvent;
import android.os.SystemClock;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.graphics.Rect;
import android.widget.ListView;
import android.widget.RadioButton;
import android.widget.TextView;
import android.widget.ScrollView;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowDialog;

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
        int dismiss, start, continueBookmark, toggle, chapter = -1, offset, jump, stop, shelf;
        int installVoice, retryVoice, retry;
        ReadingVoice selected, preview;
        Runnable finished;
        int stopPreviews;
        float speed;

        @Override public void dismiss() { dismiss++; }
        @Override public void startFromPage() { start++; }
        @Override public void continueBookmark() { continueBookmark++; }
        @Override public void toggle() { toggle++; }
        @Override public void position(int target, int index) { chapter = target; offset = index; }
        @Override public void shelf() { shelf++; }
        @Override public void jump() { jump++; }
        @Override public void stop() { stop++; }
        @Override public void speed(float value) { speed = value; }
        @Override public void installVoice() { installVoice++; }
        @Override public void retryVoice() { retryVoice++; }
        @Override public void retry() { retry++; }
        @Override public void selectVoice(ReadingVoice voice) { selected = voice; }
        @Override public void previewVoice(ReadingVoice voice, Runnable finished) {
            preview = voice;
            this.finished = finished;
        }
        @Override public void stopPreview() { stopPreviews++; }
    }

    private Activity activity;
    private Book book;
    private ReadAloudPanel panel;
    private RecordingActions actions;

    @Before public void setUp() throws Exception {
        activity = Robolectric.buildActivity(Activity.class).setup().get();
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
        if (root.getVisibility() != View.VISIBLE) return null;
        if (value.equals(root.getContentDescription())) return root;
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

    private static ScrollView scroll(View root) {
        if (root instanceof ScrollView) return (ScrollView) root;
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) {
                ScrollView found = scroll(group.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void click(View view) {
        assertNotNull(view);
        assertTrue(view.performClick());
    }

    private ActionSheet openVoices() {
        click(text("朗读音色 · " + ReadAloudPreferences.selectedVoice(activity).label()));
        ActionSheet sheet = (ActionSheet) ShadowDialog.getLatestDialog();
        assertTrue(sheet.isShowing());
        return sheet;
    }

    private static View row(ListView list, int position, View recycled) {
        return list.getAdapter().getView(position, recycled, list);
    }

    private static void assertSlots(ListView list, int... slots) {
        assertEquals(slots.length, list.getCount());
        for (int i = 0; i < slots.length; i++) {
            assertEquals(ReadingVoice.local(slots[i]), list.getItemAtPosition(i));
            assertEquals(slots[i], list.getItemIdAtPosition(i));
        }
    }

    @Test public void voiceGroupsPreserveModelSlotsWhenSelectingAndReopening() {
        ReadAloudPreferences.saveSelectedVoice(activity, ReadingVoice.local(1));
        panel.render(ReadAloudState.idle(1f), null, 0, "预览句。", true, true);
        ActionSheet sheet = openVoices();
        View dialog = sheet.getWindow().getDecorView();
        ListView list = sheet.getListView();
        assertTrue(find(dialog, "男声").isSelected());
        assertSlots(list, 1, 3, 4, 5, 8);
        View recycled = row(list, 0, null);
        assertTrue(((RadioButton) find(recycled, "小张 · 讯飞")).isChecked());
        click(find(dialog, "女声"));
        assertTrue(find(dialog, "女声").isSelected());
        assertSlots(list, 0, 2, 6, 7, 9);
        recycled = row(list, 4, recycled);
        View name = find(recycled, "师妹 · 腾讯");
        assertFalse(((RadioButton) name).isChecked());
        click(find(recycled, "试听"));
        assertEquals(ReadingVoice.local(9), actions.preview);
        assertEquals(null, actions.selected);
        click(name);
        assertEquals(ReadingVoice.local(9), actions.selected);
        assertFalse(sheet.isShowing());

        ReadAloudPreferences.saveSelectedVoice(activity, actions.selected);
        panel.render(ReadAloudState.idle(1f), null, 0, "预览句。", true, true);
        sheet = openVoices();
        assertTrue(find(sheet.getWindow().getDecorView(), "女声").isSelected());
        View selected = row(sheet.getListView(), 4, null);
        assertTrue(((RadioButton) find(selected, "师妹 · 腾讯")).isChecked());
        click(sheet.getButton(DialogInterface.BUTTON_NEUTRAL));
        assertEquals(ReadingVoice.SYSTEM, actions.selected);
    }

    @Test public void previewSurvivesPanelUpdatesButStopsOnChangeAndDetach() {
        ReadAloudPreferences.saveSelectedVoice(activity, ReadingVoice.local(0));
        panel.render(new ReadAloudState(ReadAloudState.Phase.PLAYING, book.id, book.title,
                "第1章", "句子。", "", 0, 2, 3, 1f, false), null, 0, "", true, true);
        ActionSheet sheet = openVoices();
        ListView list = sheet.getListView();
        View recycled = row(list, 0, null);
        click(find(recycled, "试听"));
        assertEquals(ReadingVoice.local(0), actions.preview);
        Runnable oldCompletion = actions.finished;
        panel.render(new ReadAloudState(ReadAloudState.Phase.PAUSED, book.id, book.title,
                "第1章", "句子。", "", 0, 2, 3, 1f, false), null, 0, "", true, true);
        assertTrue(sheet.isShowing());
        recycled = row(list, 1, recycled);
        click(find(recycled, "试听"));
        assertEquals(ReadingVoice.local(2), actions.preview);
        assertEquals(1, actions.stopPreviews);
        oldCompletion.run();
        recycled = row(list, 1, recycled);
        assertNotNull(find(recycled, "停止"));
        assertEquals(null, actions.selected);
        assertEquals(ReadingVoice.local(0), ReadAloudPreferences.selectedVoice(activity));
        activity.setContentView(new View(activity));
        assertEquals(2, actions.stopPreviews);
        assertFalse(sheet.isShowing());
        actions.finished.run();
        assertEquals(0, actions.start);
    }

    @Test public void changeGroupCancelAndApplyStopOnlyTheCurrentPreview() {
        ReadAloudPreferences.saveSelectedVoice(activity, ReadingVoice.local(0));
        panel.render(new ReadAloudState(ReadAloudState.Phase.PAUSED, book.id, book.title,
                "第1章", "句子。", "", 0, 2, 3, 1f, false), null, 0, "", true, true);
        ActionSheet sheet = openVoices();
        ListView list = sheet.getListView();
        click(find(row(list, 0, null), "试听"));
        click(find(sheet.getWindow().getDecorView(), "男声"));
        assertEquals(1, actions.stopPreviews);
        click(find(row(list, 4, null), "试听"));
        assertEquals(ReadingVoice.local(8), actions.preview);
        click(find(row(list, 4, null), "停止"));
        assertEquals(2, actions.stopPreviews);
        click(find(row(list, 2, null), "试听"));
        actions.finished.run();
        click(find(row(list, 2, null), "试听"));
        click(sheet.getButton(DialogInterface.BUTTON_NEGATIVE));
        Robolectric.flushForegroundThreadScheduler();
        assertEquals(3, actions.stopPreviews);
        assertEquals(null, actions.selected);
        list = openVoices().getListView();
        click(find(row(list, 1, null), "试听"));
        click(find(row(list, 1, null), ReadingVoice.local(2).label()));
        assertEquals(4, actions.stopPreviews);
        assertEquals(ReadingVoice.local(2), actions.selected);
    }

    @Test public void fullPlayerRespectsSafeInsetsAndCollapsesOnlyOnRequest() {
        panel.setSafeInsets(0, 24, 0, 48);
        panel.render(ReadAloudState.idle(1f), null, 0, "预览句。", true, false);
        panel.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(568, View.MeasureSpec.EXACTLY));
        panel.layout(0, 0, 320, 568);
        ScrollView viewport = scroll(panel);
        assertEquals(0, viewport.getLeft());
        assertEquals(24, viewport.getTop());
        assertEquals(320, viewport.getRight());
        assertEquals(520, viewport.getBottom());
        click(text("加书架"));
        assertEquals(1, actions.shelf);
        assertEquals(0, actions.dismiss);
        click(text("收起听书面板"));
        assertEquals(1, actions.dismiss);
    }

    @Test public void landscapePanelFitsRightNavigationAndScrollsToLastRow() {
        ReadAloudState playing = new ReadAloudState(ReadAloudState.Phase.PLAYING, book.id,
                book.title, "第1章", "正在读的句子。", "", 0, 2, 3, 1f, false);
        panel.setSafeInsets(0, 24, 48, 0);
        panel.render(playing, null, 0, "", true, true);
        panel.measure(View.MeasureSpec.makeMeasureSpec(480, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(240, View.MeasureSpec.EXACTLY));
        panel.layout(0, 0, 480, 240);
        ScrollView scroller = scroll(panel);
        assertNotNull(scroller);
        assertEquals(216, (scroller.getLeft() + scroller.getRight()) / 2, 1);
        assertEquals(132, (scroller.getTop() + scroller.getBottom()) / 2, 1);
        assertTrue(scroller.getLeft() >= 0);
        assertTrue(scroller.getRight() <= 480 - 48);
        assertTrue(scroller.getTop() >= 24);
        assertTrue(scroller.getBottom() <= 240);
        assertTrue(scroller.canScrollVertically(1));
        scroller.scrollTo(0, scroller.getChildAt(0).getHeight());
        View next = text("下一章");
        assertNotNull(next);
        Rect bounds = new Rect(0, 0, next.getWidth(), next.getHeight());
        ((ViewGroup) scroller.getChildAt(0)).offsetDescendantRectToMyCoords(next, bounds);
        assertTrue(bounds.top >= scroller.getScrollY());
        assertTrue(bounds.bottom <= scroller.getScrollY() + scroller.getHeight());
    }

    @Test public void idlePanelStartsFromPageAndContinuesBookmark() {
        panel.render(ReadAloudState.idle(1f), null, 0, "这是起听句。", true, true);
        assertNotNull(text("第1章"));
        assertNotNull(text("起听句：这是起听句。"));
        click(text("从当前页听"));
        assertEquals(1, actions.start);
        assertNotNull(text("去书架"));
    }

    @Test public void bookmarkPrioritizesContinueAndFinishedShowsCompletion() {
        panel.render(ReadAloudState.idle(1f), new Library.ListenBookmark(1, 5, false),
                0, "预览句。", true, true);
        assertNotNull(text("第2章"));
        assertNotNull(text("阅读位置 · 第1章"));
        click(text("继续听"));
        assertEquals(1, actions.continueBookmark);
        click(text("从当前页听"));
        assertEquals(1, actions.start);
        panel.render(ReadAloudState.idle(1f), new Library.ListenBookmark(1, 2, true),
                1, "", true, true);
        assertNotNull(text("已听完"));
        assertEquals(null, text("继续听"));
    }

    @Test public void speedSliderPreservesTenthsAndLegacyShortcuts() {
        for (int i = 0; i <= 25; i++) {
            float speed = (5 + i) / 10f;
            ReadAloudPreferences.saveSpeed(activity, speed);
            assertEquals(speed, ReadAloudPreferences.speed(activity), 0f);
            assertEquals(i, ReadAloudPreferences.speedStep(speed));
        }
        assertEquals(.75f, ReadAloudPreferences.normalize(.75f), 0f);
        assertEquals(1.25f, ReadAloudPreferences.normalize(1.25f), 0f);
        assertEquals(1f, ReadAloudPreferences.normalize(Float.NaN), 0f);
        ReadAloudPreferences.saveSpeed(activity, 1.7f);
        panel.render(ReadAloudState.idle(1.7f), null, 0, "正文。", true, true);
        click(text("语速 1.7×"));
        ActionSheet sheet = (ActionSheet) ShadowDialog.getLatestDialog();
        View root = sheet.getWindow().getDecorView();
        SeekBar scale = (SeekBar)find(root, "调节朗读速度");
        assertEquals(25, scale.getMax());
        assertEquals(12, scale.getProgress());
        scale.setProgress(25);
        assertNotNull(find(root, "语速 3.0×"));
        assertEquals(0f, actions.speed, 0f);
        click(find(root, "1.25×"));
        assertEquals(1.25f, actions.speed, 0f);
    }

    @Test public void activePanelControlsPlaybackAndSpeed() {
        ReadAloudState playing = new ReadAloudState(ReadAloudState.Phase.PLAYING, book.id,
                book.title, "第1章", "正在读的句子。", "", 0, 2, 3, 1f, false);
        panel.render(playing, null, 0, "", true, true);
        assertNotNull(text("正在朗读"));
        assertNotNull(text("正在读的句子。"));
        assertFalse(text("上一章").isEnabled());
        assertTrue(text("下一章").isEnabled());
        click(text("暂停"));
        assertEquals(1, actions.toggle);
        click(text("下一章"));
        assertEquals(1, actions.chapter);
        click(text("跳到朗读处"));
        assertEquals(1, actions.jump);
        click(text("语速 1.0×"));
        ActionSheet speeds = (ActionSheet) ShadowDialog.getLatestDialog();
        click(find(speeds.getWindow().getDecorView(), "1.5×"));
        assertEquals(1.5f, actions.speed, 0.001f);
        click(text("结束听书"));
        assertEquals(1, actions.stop);
        panel.render(new ReadAloudState(ReadAloudState.Phase.PAUSED, book.id, book.title,
                "第1章", "正在读的句子。", "", 0, 2, 3, 1.5f, false), null, 0, "", true, true);
        assertNotNull(text("已暂停"));
        click(text("继续"));
        assertEquals(2, actions.toggle);
    }

    private ReadAloudState chapterState(int index, int offset) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 400; i++) text.append("山间晨雾。");
        return new ReadAloudState(ReadAloudState.Phase.PLAYING, book.id, book.title,
                book.chapterTitle(index), "山间晨雾。", "", index, 2, offset, 1f, false,
                text.length(), text.toString());
    }

    private void narrowLayout() {
        panel.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(568, View.MeasureSpec.EXACTLY));
        panel.layout(0, 0, 320, 568);
    }

    private Rect bounds(View view) {
        Rect result = new Rect(0, 0, view.getWidth(), view.getHeight());
        panel.offsetDescendantRectToMyCoords(view, result);
        return result;
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test public void transcriptFollowsTheSentenceWithoutMovingControlsOnSmallScreens() {
        panel.setSafeInsets(0, 24, 0, 48);
        panel.render(chapterState(0, 700), null, 0, "", true, true);
        narrowLayout();
        Rect play = bounds(text("暂停"));
        assertEquals(64, play.width());
        assertEquals(160, play.centerX());
        assertTrue(bounds(text("朗读音色 · 小燕 · 讯飞")).bottom <= 520);
        assertEquals(null, text("评论"));
        assertEquals(null, text("投月票"));
        click(text("上一句"));
        assertEquals(699, actions.offset);
        click(text("下一句"));
        assertEquals(705, actions.offset);
        click(text("看原文"));
        narrowLayout();
        assertEquals(play, bounds(text("暂停")));
        assertTrue(panel.getKeepScreenOn());
        assertFalse(scroll(panel).canScrollVertically(1));
        ScrollView transcript = scroll(scroll(panel).getChildAt(0));
        assertTrue(transcript.getScrollY() > 0);
        Spanned words = (Spanned) ((TextView) transcript.getChildAt(0)).getText();
        ForegroundColorSpan[] spans = words.getSpans(0, words.length(), ForegroundColorSpan.class);
        assertEquals(1, spans.length);
        assertEquals("山间晨雾。", words.subSequence(words.getSpanStart(spans[0]),
                words.getSpanEnd(spans[0])).toString());
        panel.render(chapterState(0, 705), null, 0, "", true, true);
        narrowLayout();
        assertEquals(play, bounds(text("暂停")));
        click(text("看封面"));
        assertFalse(panel.getKeepScreenOn());
    }

    private void touch(SeekBar bar, int event, float fraction) {
        long time = SystemClock.uptimeMillis();
        MotionEvent motion = MotionEvent.obtain(time, time, event,
                bar.getWidth() * fraction, bar.getHeight() / 2f, 0);
        bar.onTouchEvent(motion);
        motion.recycle();
    }

    @Test public void scrubbingWaitsUntilReleaseAndDoesNotSeekIntoANewChapter() {
        panel.render(chapterState(0, 300), null, 0, "", true, true);
        narrowLayout();
        SeekBar bar = (SeekBar) text("章内听书进度");
        touch(bar, MotionEvent.ACTION_DOWN, .15f);
        touch(bar, MotionEvent.ACTION_MOVE, .5f);
        assertEquals(null, text("看原文"));
        assertNotNull(text("本章 50.0%"));
        panel.render(chapterState(0, 305), null, 0, "", true, true);
        assertEquals(500, bar.getProgress());
        assertEquals(-1, actions.chapter);
        touch(bar, MotionEvent.ACTION_UP, .5f);
        assertEquals(0, actions.chapter);
        assertEquals(1000, actions.offset);
        assertNotNull(text("看原文"));
        touch(bar, MotionEvent.ACTION_DOWN, .5f);
        touch(bar, MotionEvent.ACTION_MOVE, .75f);
        panel.render(chapterState(1, 0), null, 0, "", true, true);
        touch(bar, MotionEvent.ACTION_UP, .8f);
        assertEquals(0, actions.chapter);
        assertEquals(0, bar.getProgress());
    }

    @Test public void directorySelectsAPlaybackChapterAndReturnsToPlayer() {
        panel.render(chapterState(0, 300), null, 0, "", true, true);
        narrowLayout();
        click(text("目录"));
        android.app.Dialog dialog = ShadowDialog.getLatestDialog();
        assertTrue(dialog.isShowing());
        assertEquals(android.view.Gravity.BOTTOM, dialog.getWindow().getAttributes().gravity);
        android.view.ViewGroup root = (ViewGroup) dialog.findViewById(android.R.id.content);
        ChapterDirectory directory = (ChapterDirectory) root.getChildAt(0);
        ListView list = (ListView) directory.getChildAt(directory.getChildCount() - 1);
        assertEquals(2, list.getCount());
        list.performItemClick(row(list, 1, null), 1, 1);
        assertFalse(dialog.isShowing());
        assertEquals(1, actions.chapter);
        assertEquals(0, actions.offset);
        assertEquals(0, actions.dismiss);
        assertNotNull(text("暂停"));
    }

    @Test public void voiceMissingOffersInstallAndRecheck() {
        ReadAloudState state = new ReadAloudState(ReadAloudState.Phase.ERROR, book.id, book.title,
                "第1章", "", "此设备尚无可用的中文离线语音", 0, 2, 0, 1f, true);
        panel.render(state, null, 0, "", true, true);
        assertNotNull(text("缺少离线音色"));
        assertNotNull(text("此设备尚无可用的中文离线语音"));
        openVoices();
        panel.closeVoicePicker();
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
        panel.render(state, null, 0, "", true, true);
        assertNotNull(text("听书中断"));
        click(text("重试"));
        assertEquals(1, actions.retry);
        ReadAloudState other = new ReadAloudState(ReadAloudState.Phase.PLAYING, "other-book",
                "另一本书", "第1章", "句子。", "", 0, 1, 0, 1f, false);
        panel.render(other, null, 0, "预览", true, true);
        assertNotNull(text("正在听《另一本书》\n开始本书会结束当前听书，并保存原书进度。"));
    }
}
