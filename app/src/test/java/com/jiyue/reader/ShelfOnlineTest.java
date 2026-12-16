package com.jiyue.reader;

import android.app.Activity;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.os.Looper;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.RadioGroup;
import android.widget.Switch;
import android.widget.TextView;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowDialog;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.Predicate;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class ShelfOnlineTest {
    private ActivityController<Activity> controller;
    private Activity activity;
    private ShelfView shelf;
    private String requested;
    private int cancelled;
    private NovelSearch.Hit selected;

    @Before public void setUp() {
        controller = Robolectric.buildActivity(Activity.class).setup();
        activity = controller.get();
        shelf = new ShelfView(activity, new Library(activity), new ReadingSettings(activity), () -> {}, id -> {},
                new ShelfView.OnlineActions() {
                    @Override public void search(String query) { requested = query; }
                    @Override public void cancelSearch() { cancelled++; }
                    @Override public void read(NovelSearch.Hit hit, List<NovelSearch.Hit> editions) {
                        selected = hit;
                    }
                });
        activity.setContentView(shelf);
        click(shelf, "搜索书名或作者");
    }

    @After public void tearDown() { controller.pause().stop().destroy(); }

    @Test public void submitGroupsEditionsAndReadsChosenSource() {
        List<NovelSearch.Source> sources = NovelSearch.loadSources(activity);
        NovelSearch.Hit a = new NovelSearch.Hit(sources.get(0), "三国演义", "罗贯中",
                sources.get(0).baseUrl + "1/", "第一回", "第一版简介");
        NovelSearch.Hit b = new NovelSearch.Hit(sources.get(1), "三国演义", "罗贯中",
                sources.get(1).baseUrl + "2/", "第二回", "第二版简介");
        EditText input = (EditText) find(shelf, EditText.class::isInstance);
        input.setText(" 罗贯中 ");
        assertNull(requested);
        click(shelf, "搜索");
        assertEquals("罗贯中", requested);
        NovelSearch.Report report = new NovelSearch.Report();
        report.hits.addAll(Arrays.asList(a, b));
        report.sourceStates.add(new NovelSearch.SourceState(a.source, NovelSearch.SourceStatus.SUCCEEDED, 1, ""));
        report.sourceStates.add(new NovelSearch.SourceState(b.source, NovelSearch.SourceStatus.SUCCEEDED, 1, ""));
        shelf.showOnlineResults("罗贯中", report, "2 个来源");
        ListView results = (ListView) find(shelf, ListView.class::isInstance);
        assertEquals(2, results.getCount());
        results.performItemClick(results.getAdapter().getView(0, null, results), 0, 0);
        ActionSheet details = latestSheet();
        View panel = details.getWindow().getDecorView();
        assertNotNull(find(panel, v -> v instanceof TextView && "第一版简介".contentEquals(((TextView) v).getText())));
        RadioGroup editions = (RadioGroup) find(panel, RadioGroup.class::isInstance);
        editions.check(editions.getChildAt(1).getId());
        assertNotNull(find(panel, v -> v instanceof TextView && "第二版简介".contentEquals(((TextView) v).getText())));
        assertNull(details.getButton(DialogInterface.BUTTON_NEUTRAL));
        assertEquals("直接阅读", details.getButton(DialogInterface.BUTTON_POSITIVE).getText().toString());
        details.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
        shadowOf(Looper.getMainLooper()).idle();
        assertSame(b, selected);
        input.setText("山");
        assertEquals(1, cancelled);
        shelf.showOnlineResults("罗贯中", report, "旧结果");
        assertNull(find(shelf, ListView.class::isInstance));
    }

    @Test public void mirroredSourceAddressAndSwitchPersistFromBookShelf() {
        NovelSearch.Source original = NovelSearch.loadSources(activity).get(0);
        click(shelf, "书源管理");
        ActionSheet manage = latestSheet();
        ActionSheet edit = selectFirstSource(manage);
        View form = edit.getWindow().getDecorView();
        EditText address = (EditText) find(form, v -> "站点地址".contentEquals(String.valueOf(v.getContentDescription())));
        assertEquals(original.baseUrl, address.getText().toString());
        address.setText("bad-address");
        edit.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
        assertTrue(edit.isShowing());
        assertNotNull(find(form, v -> v instanceof TextView
                && ((TextView) v).getText().toString().contains("请输入有效的 HTTPS")));
        assertEquals(original.baseUrl, NovelSearch.loadSources(activity).get(0).baseUrl);
        address.setText("https://mirror.example/books");
        Switch enabled = (Switch) find(form, Switch.class::isInstance);
        enabled.setChecked(!original.enabled);
        edit.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
        shadowOf(Looper.getMainLooper()).idle();
        NovelSearch.Source saved = NovelSearch.loadSources(activity).get(0);
        assertEquals("https://mirror.example/books/", saved.baseUrl);
        assertEquals(!original.enabled, saved.enabled);
        edit = selectFirstSource(latestSheet());
        click(edit.getWindow().getDecorView(), "恢复默认地址");
        edit.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals(original.defaultUrl, NovelSearch.loadSources(activity).get(0).baseUrl);
    }

    @Test @Config(qualifiers = "w320dp") public void resultRowShowsAvailableMetadataAndClearsRecycledFields() {
        List<NovelSearch.Source> sources = NovelSearch.loadSources(activity);
        NovelSearch.Source a = sources.get(0).withBaseUrl("https://127.0.0.1:1/", true), b = sources.get(1);
        NovelSearch.Report report = new NovelSearch.Report();
        report.hits.add(new NovelSearch.Hit(a, "星桥", "林舟", a.baseUrl + "1/", ""));
        report.hits.add(new NovelSearch.Hit(b, "星桥", "林舟", b.baseUrl + "2/", "",
                "群星之间的旅程。", "奇幻", "连载中", "", "32万字"));
        report.hits.add(new NovelSearch.Hit(a, "星图", "甲", a.baseUrl + "3/", "", "", "", "完结", ""));
        report.hits.add(new NovelSearch.Hit(a, "星河", "", a.baseUrl + "4/", "", "", "仙侠", "", ""));
        report.hits.add(new NovelSearch.Hit(a, "星海", "", a.baseUrl + "5/", ""));
        ((EditText) find(shelf, EditText.class::isInstance)).setText("星");
        click(shelf, "搜索");
        shelf.showOnlineResults("星", report, "找到 5 条结果");
        ListView list = (ListView) find(shelf, ListView.class::isInstance);
        View row = list.getAdapter().getView(0, null, list);
        View cover = find(row, ShelfCover.class::isInstance);
        assertEquals(Ui.dp(activity, 66), cover.getLayoutParams().width);
        assertEquals(Ui.dp(activity, 88), cover.getLayoutParams().height);
        TextView byline = (TextView) find(row, v -> v instanceof TextView
                && ((TextView) v).getText().toString().contains("林舟"));
        TextView intro = (TextView) find(row, v -> v instanceof TextView
                && "群星之间的旅程。".contentEquals(((TextView) v).getText()));
        assertEquals("林舟 · 奇幻 · 连载中 · 32万字", byline.getText().toString());
        assertEquals(2, intro.getMaxLines());
        Spanned highlighted = (Spanned) intro.getText();
        ForegroundColorSpan[] spans = highlighted.getSpans(0, highlighted.length(), ForegroundColorSpan.class);
        assertEquals(1, spans.length);
        assertEquals(1, highlighted.getSpanStart(spans[0]));
        assertEquals(2, highlighted.getSpanEnd(spans[0]));
        list.getAdapter().getView(1, row, list);
        assertEquals("甲 · 完结", byline.getText().toString());
        assertEquals(View.GONE, intro.getVisibility());
        list.getAdapter().getView(2, row, list);
        assertEquals("仙侠", byline.getText().toString());
        list.getAdapter().getView(3, row, list);
        assertEquals(View.GONE, byline.getVisibility());
    }

    @Test @Config(qualifiers = "w320dp") public void sourceProgressFollowsBooksAndStaysExpandedDuringUpdates() {
        List<NovelSearch.Source> sources = NovelSearch.loadSources(activity);
        NovelSearch.Source first = sources.get(0), second = sources.get(1), third = sources.get(2);
        NovelSearch.Hit hit = new NovelSearch.Hit(first, "三国演义", "罗贯中", first.baseUrl + "1/", "", "群雄逐鹿。");
        EditText input = (EditText) find(shelf, EditText.class::isInstance);
        input.setText("三国");
        click(shelf, "搜索");
        assertNull(find(shelf, ListView.class::isInstance));
        assertNotNull(find(shelf, view -> view instanceof TextView
                && "正在查询书源…".contentEquals(((TextView) view).getText())));
        NovelSearch.Report partial = new NovelSearch.Report();
        partial.hits.add(hit);
        partial.sourceStates.add(new NovelSearch.SourceState(first, NovelSearch.SourceStatus.SUCCEEDED, 1, ""));
        partial.sourceStates.add(new NovelSearch.SourceState(second, NovelSearch.SourceStatus.QUEUED, -1, ""));
        partial.sourceStates.add(new NovelSearch.SourceState(third, NovelSearch.SourceStatus.RUNNING, -1, ""));
        shelf.showOnlineResults("三国", partial, "找到 1 条结果 · 搜索中");
        ListView list = (ListView) find(shelf, ListView.class::isInstance);
        assertEquals(2, list.getCount());
        assertEquals(Collections.singletonList(hit), list.getItemAtPosition(0));
        assertEquals("1 / 3 个书源成功  ▾", list.getItemAtPosition(1));
        View toggle = list.getAdapter().getView(1, null, list);
        assertTrue(toggle.getContentDescription().toString().contains("展开书源状态"));
        assertTrue(list.performItemClick(toggle, 1, 1));
        assertEquals(5, list.getCount());
        assertEquals(first.name + " · 成功（1 条结果）", list.getItemAtPosition(2));
        assertEquals(second.name + " · 等待中", list.getItemAtPosition(3));
        assertEquals(third.name + " · 查询中", list.getItemAtPosition(4));

        NovelSearch.Report finished = new NovelSearch.Report();
        finished.hits.add(hit);
        finished.sourceStates.add(partial.sourceStates.get(0));
        finished.sourceStates.add(new NovelSearch.SourceState(second, NovelSearch.SourceStatus.SUCCEEDED, 0, ""));
        finished.sourceStates.add(new NovelSearch.SourceState(third, NovelSearch.SourceStatus.FAILED, -1, "请求超时\n请检查网络"));
        shelf.showOnlineResults("三国", finished, "找到 1 条结果");
        assertEquals("2 / 3 个书源成功  ▴", list.getItemAtPosition(1));
        assertEquals(second.name + " · 成功（0 条结果）", list.getItemAtPosition(3));
        assertEquals(third.name + " · 失败\n请求超时\n请检查网络", ((TextView) list.getAdapter().getView(4, null, list)).getText());
        list.performItemClick(list.getAdapter().getView(1, null, list), 1, 1);
        assertEquals(2, list.getCount());

        input.setText("山");
        click(shelf, "搜索");
        NovelSearch.Report noHits = new NovelSearch.Report();
        noHits.sourceStates.add(new NovelSearch.SourceState(first, NovelSearch.SourceStatus.SUCCEEDED, 0, ""));
        shelf.showOnlineResults("山", noHits, "没有找到相关书籍");
        assertEquals(1, list.getCount());
        assertEquals("1 / 1 个书源成功  ▾", list.getItemAtPosition(0));
        shelf.showOnlineResults("山", new NovelSearch.Report(), "请在书源管理中启用书源。");
        assertNull(find(shelf, ListView.class::isInstance));
    }

    @Test public void quickDeleteTargetsItsOwnRowAndClearsSearchOnlyOnConfirmation() {
        List<NovelSearch.Source> bundled = NovelSearch.loadSources(activity);
        List<NovelSearch.Source> original = bundled.subList(0, 2);
        SharedPreferences.Editor fixture = activity.getSharedPreferences("novel-sources", Activity.MODE_PRIVATE).edit();
        for (NovelSearch.Source source : bundled.subList(2, bundled.size())) {
            fixture.putBoolean(source.id + ".deleted", true);
        }
        fixture.apply();
        NovelSearch.Source target = original.get(1);
        ((EditText) find(shelf, EditText.class::isInstance)).setText("三国");
        click(shelf, "搜索");
        click(shelf, "书源管理");
        ActionSheet manage = latestSheet();

        clickRowDelete(manage, 1, target);
        press(latestSheet(), DialogInterface.BUTTON_NEGATIVE);
        assertTrue(manage.isShowing());
        assertEquals(original.size(), sourceList(manage).getCount());
        assertEquals(original.size(), NovelSearch.loadSources(activity).size());
        assertEquals(0, cancelled);

        clickRowDelete(manage, 1, target);
        press(latestSheet(), DialogInterface.BUTTON_POSITIVE);
        List<NovelSearch.Source> remaining = NovelSearch.loadSources(activity);
        assertEquals(original.size() - 1, remaining.size());
        assertEquals(original.get(0).id, remaining.get(0).id);
        for (NovelSearch.Source source : remaining) assertNotEquals(target.id, source.id);
        assertEquals(remaining.size(), sourceList(latestSheet()).getCount());
        assertEquals(1, cancelled);

        clickRowDelete(latestSheet(), 0, remaining.get(0));
        press(latestSheet(), DialogInterface.BUTTON_POSITIVE);
        assertTrue(NovelSearch.loadSources(activity).isEmpty());
        assertNotNull(find(latestSheet().getWindow().getDecorView(), v -> v instanceof TextView
                && "暂无书源".contentEquals(((TextView) v).getText())));
    }

    @Test public void detailDeletePreservesUnsavedDraftOnBackAndReturnsToListOnConfirm() {
        List<NovelSearch.Source> sources = NovelSearch.loadSources(activity);
        NovelSearch.Source target = sources.get(0);
        click(shelf, "书源管理");
        ActionSheet edit = selectFirstSource(latestSheet());
        View form = edit.getWindow().getDecorView();
        EditText address = (EditText) find(form, v -> "站点地址".contentEquals(String.valueOf(v.getContentDescription())));
        EditText keyword = (EditText) find(form, v -> "测试关键词".contentEquals(String.valueOf(v.getContentDescription())));
        address.setText("https://draft.example/books");
        keyword.setText("草稿");
        Switch enabled = (Switch) find(form, Switch.class::isInstance);
        enabled.setChecked(!target.enabled);

        click(form, "删除书源：" + target.name);
        latestSheet().onBackPressed();
        shadowOf(Looper.getMainLooper()).idle();
        assertTrue(edit.isShowing());
        assertEquals("https://draft.example/books", address.getText().toString());
        assertEquals("草稿", keyword.getText().toString());
        assertEquals(!target.enabled, enabled.isChecked());
        assertEquals(target.baseUrl, NovelSearch.loadSources(activity).get(0).baseUrl);

        click(form, "删除书源：" + target.name);
        press(latestSheet(), DialogInterface.BUTTON_POSITIVE);
        assertFalse(edit.isShowing());
        assertEquals(sources.size() - 1, sourceList(latestSheet()).getCount());
        assertEquals(sources.get(1).id, NovelSearch.loadSources(activity).get(0).id);
    }

    private static ActionSheet latestSheet() { return (ActionSheet) ShadowDialog.getLatestDialog(); }

    private void clickRowDelete(ActionSheet manage, int index, NovelSearch.Source source) {
        ListView list = sourceList(manage);
        View recycled = index == 0 ? null : list.getAdapter().getView(0, null, list);
        View row = list.getAdapter().getView(index, recycled, list);
        click(row, "删除书源：" + source.name);
        assertNotNull(find(latestSheet().getWindow().getDecorView(), v -> v instanceof TextView
                && ((TextView) v).getText().toString().contains(source.name)));
    }

    private static void press(ActionSheet sheet, int button) {
        assertTrue(sheet.getButton(button).performClick());
        shadowOf(Looper.getMainLooper()).idle();
    }

    private ListView sourceList(ActionSheet sheet) {
        ListView list = (ListView) find(sheet.getWindow().getDecorView(), ListView.class::isInstance);
        assertNotNull(list);
        return list;
    }

    private ActionSheet selectFirstSource(ActionSheet dialog) {
        ListView list = sourceList(dialog);
        list.performItemClick(list.getAdapter().getView(0, null, list), 0, list.getItemIdAtPosition(0));
        shadowOf(Looper.getMainLooper()).idle();
        return latestSheet();
    }

    private void click(View root, String label) {
        View found = find(root, view -> label.contentEquals(String.valueOf(view.getContentDescription()))
                || (view instanceof TextView && label.contentEquals(((TextView) view).getText())));
        assertNotNull(label, found);
        assertTrue(label, found.performClick());
        shadowOf(Looper.getMainLooper()).idle();
    }

    private View find(View view, Predicate<View> match) {
        if (view.getVisibility() != View.VISIBLE) return null;
        if (match.test(view)) return view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View child = find(group.getChildAt(i), match);
                if (child != null) return child;
            }
        }
        return null;
    }
}
