package com.jiyue.reader;

import android.app.Activity;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Bundle;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.AbsListView;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.GridView;
import android.widget.ListView;
import android.widget.PopupWindow;
import android.widget.SeekBar;
import android.widget.TextView;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowActivity;
import org.robolectric.shadows.ShadowDialog;
import org.robolectric.util.ReflectionHelpers;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, qualifiers = "w412dp-h850dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class ReaderFlowTest {
    private ActivityController<MainActivity> controller;
    private MainActivity activity;
    private Library library;
    private String id;

    @Before public void importBookFromPicker() throws Exception {
        controller = Robolectric.buildActivity(MainActivity.class).setup();
        activity = controller.get();
        library = new Library(activity);
        click("选择文件");
        StringBuilder text = new StringBuilder();
        for (int chapter = 1; chapter <= 3; chapter++) {
            text.append("第").append(chapter).append("章 山间\n");
            for (int i = 1; i <= 60 * chapter; i++) {
                text.append("沿着山间的小路慢慢走，第").append(i).append("棵树上停着一只鸟。\n");
            }
        }
        finishPick("山间.txt", text.toString(), "第1章 山间");
        id = library.active();
        assertEquals(64, id.length());
    }

    @After public void closeActivity() {
        if (controller != null) controller.pause().stop().destroy();
    }

    @Test public void serviceHighlightsTheVisibleBookOnlyAfterPlaybackStarts() throws Exception {
        ReaderPages pages = (ReaderPages) find(ReaderPages.class::isInstance);
        ReadAloudService.Client client = ReflectionHelpers.getField(activity, "readAloudClient");
        String text = Book.load(activity, id).readLocalText(0);
        int at = text.indexOf("沿着");
        assertTrue(at > 0);
        Bitmap normal = render(pages);
        for (ReadAloudState.Phase phase : new ReadAloudState.Phase[]{
                ReadAloudState.Phase.PREPARING, ReadAloudState.Phase.PLAYING,
                ReadAloudState.Phase.PAUSED, ReadAloudState.Phase.ERROR,
                ReadAloudState.Phase.FINISHED, ReadAloudState.Phase.IDLE}) {
            client.onReadAloudState(new ReadAloudState(phase, id, "山间", "第1章 山间",
                    "沿着山间的小路慢慢走，", "", 0, 3, at, 1, false, text.length(), text));
            boolean marked = phase == ReadAloudState.Phase.PLAYING || phase == ReadAloudState.Phase.PAUSED;
            assertEquals(phase.name(), marked, !normal.sameAs(render(pages)));
        }
        client.onReadAloudState(new ReadAloudState(ReadAloudState.Phase.PLAYING, "other",
                "山间", "第1章 山间", "沿着山间", "", 0, 3, at, 1, false, text.length(), text));
        assertTrue(normal.sameAs(render(pages)));
        assertEquals(0, pages.position());
        assertNull(library.listenBookmark(id));
    }

    @Test public void doubleColumnUsesTheVisiblePageStartAndDoesNotFollowManualNavigation() throws Exception {
        ReadingView reader = (ReadingView) find(ReadingView.class::isInstance);
        ReaderPages pages = (ReaderPages) find(ReaderPages.class::isInstance);
        reader.setDoubleColumn(true);
        String text = Book.load(activity, id).readLocalText(0);
        reader.goToOffset(0, 30);
        assertEquals(30, pages.position());
        assertEquals(0, reader.visiblePosition().offset);
        int pageCount = pages.pageCount();
        assertTrue(pageCount > 1);
        pages.turn(1);
        int nextPage = pages.pageStart();
        reader.goToOffset(0, 0);
        Bitmap plain = render(pages);
        int start = text.lastIndexOf("沿着", nextPage - 1);
        int next = text.indexOf("沿着", nextPage);
        ReadAloudState first = playing(text, start);
        ReadAloudState second = playing(text, next);
        reader.setReadAloudState(first, true);
        Bitmap marked = render(pages);
        int half = plain.getWidth() / 2;
        assertTrue(Bitmap.createBitmap(plain, 0, 0, half, plain.getHeight()).sameAs(
                Bitmap.createBitmap(marked, 0, 0, half, marked.getHeight())));
        assertFalse(plain.sameAs(marked));
        assertEquals(pageCount, pages.pageCount());
        reader.setReadAloudState(ReadAloudState.preparing(id, "", "", 0, 3, next, 1), true);
        assertEquals(0, pages.pageIndex());
        reader.setReadAloudState(second, true);
        assertEquals(1, pages.pageIndex());
        assertEquals(next, pages.position());
        reader.turnPage(-1);
        reader.setReadAloudState(playing(text, second.neighborOffset(1)), true);
        assertEquals(0, pages.pageIndex());
    }

    private ReadAloudState playing(String text, int at) {
        SpeechSegmenter.Segment segment = SpeechSegmenter.firstAtOrAfter(text, at,
                ReadAloudPreferences.selectedVoice(activity).segmentLength());
        return new ReadAloudState(ReadAloudState.Phase.PLAYING, id, "山间", "第1章 山间",
                segment.text, "", 0, 3, segment.start, 1, false, text.length(), text);
    }

    private static Bitmap render(View view) {
        Bitmap image = Bitmap.createBitmap(view.getWidth(), view.getHeight(), Bitmap.Config.ARGB_8888);
        view.draw(new Canvas(image));
        return image;
    }

    @Test public void edgeTurnsAndCenterMenuPreservePositionAcrossStyleAndRelaunch() throws Exception {
        tapPage(.85f);
        await(() -> library.offset(id) > 0);
        int anchor = library.offset(id);
        tapPage(.50f);
        click("设置");
        click("增大字号");
        click("字体与间距  ›");
        click("粗体");
        activity.onBackPressed();
        click("夜间模式");
        assertEquals(21, new ReadingSettings(activity).size);
        assertTrue(new ReadingSettings(activity).dark());
        assertEquals(2, new ReadingSettings(activity).font);
        click("收起阅读菜单");
        assertNull(label("全书阅读进度"));
        assertEquals(anchor, library.offset(id));
        controller.pause().stop().destroy();
        controller = Robolectric.buildActivity(MainActivity.class).setup();
        activity = controller.get();
        await(() -> label("第1章 山间") != null);
        assertEquals(anchor, new Library(activity).offset(id));
        assertNull(label("夜间模式"));
        tapPage(.12f);
        await(() -> library.offset(id) < anchor);
    }

    @Test public void bookSliderAndDirectoryReachRequestedChapter() throws Exception {
        tapPage(.5f);
        assertNull(label("加书架"));
        assertNull(label("去书架"));
        assertNull(label("下载"));
        assertNull(label("已下载"));
        SeekBar slider = (SeekBar) label("全书阅读进度");
        assertNotNull(slider);
        Bundle args = new Bundle();
        args.putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, slider.getMax() * .8f);
        assertTrue(slider.performAccessibilityAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.getId(), args));
        await(() -> library.chapter(id) == 2 && library.offset(id) > 0);
        click("目录");
        ListView list = (ListView) find(v -> v instanceof ListView);
        assertNotNull(list);
        assertEquals(3, list.getCount());
        list.performItemClick(list.getAdapter().getView(1, null, list), 1, 1);
        await(() -> library.chapter(id) == 1 && library.offset(id) == 0);
        assertNull(label("全书阅读进度"));
        tapPage(.5f);
        click("上一章");
        await(() -> library.chapter(id) == 0);
        assertFalse(label("上一章").isEnabled());
    }

    @Test public void menuAndSettingsFollowPaperChangesWhileOpen() {
        tapPage(.5f);
        click("设置");
        click("纸色：青玉");
        int jade = assertMenuMatchesPage();
        assertEquals(ReadingSettings.Paper.JADE.paper, jade);
        click("护眼");
        int warmJade = assertMenuMatchesPage();
        assertNotEquals(jade, warmJade);
        click("夜间模式");
        int night = assertMenuMatchesPage();
        assertNotEquals(warmJade, night);
        click("字体与间距  ›");
        assertEquals(night, assertMenuMatchesPage());
        activity.onBackPressed();
        click("日间模式");
        assertEquals(warmJade, assertMenuMatchesPage());
        click("返回书架");
        assertShelfColors(0xFFF6ECCF);
    }

    @Test public void shelfUsesSameDayOrNightPaletteAcrossReadingPapers() throws Exception {
        for (ReadingSettings.Paper paper : new ReadingSettings.Paper[]{
                ReadingSettings.Paper.WHITE, ReadingSettings.Paper.WOOD, ReadingSettings.Paper.NIGHT,
                ReadingSettings.Paper.BLACK}) {
            tapPage(.5f);
            click("设置");
            click("纸色：" + paper.label);
            click("返回书架");
            assertShelfColors(paper.dark() ? 0xFF1A1A1A : 0xFFF6F6F6);

            ListView list = (ListView) find(v -> v instanceof ListView);
            assertTrue(list.performItemClick(list.getChildAt(0), 0, list.getItemIdAtPosition(0)));
            await(() -> label("第1章 山间") != null);
        }
        tapPage(.5f);
        click("设置");
        click("护眼");
        click("返回书架");
        assertShelfColors(0xFF1A1916);
    }

    private void assertShelfColors(int expected) {
        View shelf = find(v -> v instanceof ShelfView);
        assertNotNull(shelf);
        assertEquals(expected, pixel(shelf, 2, shelf.getHeight() - 2));
        assertEquals(expected, activity.getWindow().getStatusBarColor());
        assertEquals(expected, activity.getWindow().getNavigationBarColor());
        click("书架更多");
        PopupWindow popup = Shadows.shadowOf(activity.getApplication()).getLatestPopupWindow();
        assertTrue(popup.isShowing());
        View window = popup.getContentView().getRootView();
        assertEquals(expected, pixel(window, window.getWidth() / 2, Ui.dp(activity, 3)));
        popup.dismiss();
    }

    private int assertMenuMatchesPage() {
        View reader = find(v -> v instanceof ReadingView);
        ReadingMenu menu = (ReadingMenu) find(v -> v instanceof ReadingMenu);
        View panel = find(v -> v instanceof SettingsPanel);
        assertNotNull(reader);
        assertNotNull(menu);
        assertNotNull(panel);
        int paper = pixel(reader, 2, reader.getHeight() / 2);
        int right = menu.getWidth() - menu.getPaddingRight() - 3;
        assertEquals("顶部工具栏", paper, pixel(menu, right, menu.getPaddingTop() + 3));
        assertEquals("底部工具栏", paper, pixel(menu, right, menu.getHeight() - menu.getPaddingBottom() - 3));
        Rect settings = new Rect();
        panel.getDrawingRect(settings);
        assertFalse("设置面板应已完成布局", settings.isEmpty());
        menu.offsetDescendantRectToMyCoords(panel, settings);
        assertEquals("设置面板", paper, pixel(menu, settings.left + 2, settings.top + 2));
        return paper;
    }

    private static int pixel(View view, int x, int y) {
        Bitmap sample = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(sample);
        canvas.translate(-x, -y);
        view.draw(canvas);
        return sample.getPixel(0, 0);
    }

    @Test public void shelfLayoutAndPinSurviveRelaunch() throws Exception {
        activity.onBackPressed();
        click("书架更多");
        chooseMenuItem("导入本地书");
        finishPick("江南.txt", "第一章 春雨\n春雨落在青石上。", "第一章 春雨");
        activity.onBackPressed();
        assertShelfOrder(ListView.class, "江南", "山间");

        click("《山间》的更多操作");
        chooseMenuItem("置顶");
        assertShelfOrder(ListView.class, "山间", "江南");
        click("书架更多");
        chooseMenuItem("切换至图墙模式");
        assertShelfOrder(GridView.class, "山间", "江南");
        controller.pause().stop().destroy();
        controller = Robolectric.buildActivity(MainActivity.class).setup();
        activity = controller.get();
        assertShelfOrder(GridView.class, "山间", "江南");
        click("《山间》的更多操作");
        chooseMenuItem("取消置顶");
        click("书架更多");
        chooseMenuItem("切换至列表模式");
        assertShelfOrder(ListView.class, "江南", "山间");
    }

    @Test public void filteredBatchMovesOnlyVisibleBooksAndGroupDeletionRequiresConfirmation() throws Exception {
        activity.onBackPressed();
        click("导入本地书");
        finishPick("江南.txt", "第一章 春雨\n春雨落在青石上。", "第一章 春雨");
        String second = library.active();
        activity.onBackPressed();
        click("搜索书名或作者");
        click("本地书架");
        ((EditText) find(EditText.class::isInstance)).setText("江南");
        click("批量管理");
        ActionSheet selection = sheet();
        assertEquals(Gravity.CENTER, selection.getWindow().getAttributes().gravity);
        assertEquals(0, selection.getWindow().getAttributes().y);
        assertEquals(1, selection.getListView().getCount());
        assertFalse(selection.getButton(DialogInterface.BUTTON_POSITIVE).isEnabled());
        find(selection.getWindow().getDecorView(), CheckBox.class::isInstance).performClick();
        pressDialogButton(DialogInterface.BUTTON_POSITIVE);
        pressDialogButton(DialogInterface.BUTTON_POSITIVE);
        ActionSheet name = sheet();
        pressDialogButton(DialogInterface.BUTTON_POSITIVE);
        assertTrue(name.isShowing());
        assertNotNull(find(name.getWindow().getDecorView(), v -> v instanceof TextView
                && "请输入分组名称。".contentEquals(((TextView) v).getText()) && v.isShown()));
        ((EditText) find(name.getWindow().getDecorView(), EditText.class::isInstance)).setText("小说");
        pressDialogButton(DialogInterface.BUTTON_POSITIVE);
        assertEquals("小说", library.groups().get(0).name);
        assertEquals(Library.UNGROUPED, library.groupOf(id));
        assertEquals(library.groups().get(0).id, library.groupOf(second));

        click("退出搜索");
        click("小说");
        assertShelfOrder(ListView.class, "江南");
        click("书架更多");
        chooseMenuItem("分组管理");
        pickDialogItem("小说");
        pickDialogItem("删除分组及组内书籍");
        pressDialogButton(DialogInterface.BUTTON_NEGATIVE);
        assertShelfOrder(ListView.class, "江南");
        click("书架更多");
        chooseMenuItem("分组管理");
        pickDialogItem("小说");
        pickDialogItem("删除分组及组内书籍");
        pressDialogButton(DialogInterface.BUTTON_POSITIVE);
        assertShelfOrder(ListView.class, "山间");
        assertTrue(new File(activity.getCacheDir(), "江南.txt").isFile());
        assertEquals(Library.ALL, library.selectedGroup());
    }

    @Test public void importingTheSameSourceDocumentTwiceNamesTheExistingSource() throws Exception {
        activity.onBackPressed();
        click("书架更多");
        chooseMenuItem("书源管理");
        int originalCount = sheet().getListView().getCount();
        Uri document = Uri.parse("content://com.android.externalstorage.documents/document/primary%3Asource.json");
        byte[] json = ("{\"name\":\"山岚书库\",\"url\":\"https://shanlan.example/\","
                + "\"search\":{\"url\":\"/search?q=%s\",\"result\":\".item\",\"bookName\":\"a\"},"
                + "\"toc\":{\"item\":\"a\"},\"chapter\":{\"content\":\"article\"}}").getBytes(StandardCharsets.UTF_8);
        Shadows.shadowOf(activity.getContentResolver()).registerInputStreamSupplier(document,
                () -> new ByteArrayInputStream(json));

        importSourceDocument(document, "导入完成");
        assertTrue(sheetHasText("已导入 1 个书源。"));
        pressDialogButton(DialogInterface.BUTTON_POSITIVE);
        assertEquals(originalCount + 1, sheet().getListView().getCount());
        NovelSearch.Source first = (NovelSearch.Source) sheet().getListView().getItemAtPosition(originalCount);
        assertEquals("山岚书库", first.name);

        importSourceDocument(document, "书源重复");
        assertTrue(sheetHasText("已跳过 1 个重复书源。已有书源：「山岚书库」。"));
        pressDialogButton(DialogInterface.BUTTON_POSITIVE);
        assertEquals(originalCount + 1, sheet().getListView().getCount());
        NovelSearch.Source retained = (NovelSearch.Source) sheet().getListView().getItemAtPosition(originalCount);
        assertEquals(first.id, retained.id);
        assertEquals(first.name, retained.name);
    }

    private void importSourceDocument(Uri document, String expectedTitle) throws Exception {
        assertTrue(sheetHasText("导入书源"));
        pressDialogButton(DialogInterface.BUTTON_POSITIVE);
        pickDialogItem("选择本地文件");
        ShadowActivity.IntentForResult pick = Shadows.shadowOf(activity).getNextStartedActivityForResult();
        assertNotNull(pick);
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, pick.intent.getAction());
        assertTrue(pick.intent.hasCategory(Intent.CATEGORY_OPENABLE));
        assertEquals("*/*", pick.intent.getType());
        activity.onActivityResult(pick.requestCode, Activity.RESULT_OK, new Intent().setData(document));
        await(() -> sheetHasText(expectedTitle));
    }

    private boolean sheetHasText(String text) {
        ActionSheet current = sheet();
        return current != null && current.isShowing() && find(current.getWindow().getDecorView(),
                v -> v instanceof TextView && text.contentEquals(((TextView) v).getText())) != null;
    }

    private ActionSheet sheet() {
        return (ActionSheet) ShadowDialog.getLatestDialog();
    }

    private void pressDialogButton(int button) {
        ActionSheet dialog = sheet();
        assertTrue(dialog.getButton(button).isEnabled());
        assertTrue(dialog.getButton(button).performClick());
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    private void pickDialogItem(String name) {
        ListView list = sheet().getListView();
        for (int i = 0; i < list.getCount(); i++) {
            if (name.equals(list.getItemAtPosition(i))) {
                assertTrue(list.performItemClick(list.getAdapter().getView(i, null, list), i, i));
                Shadows.shadowOf(Looper.getMainLooper()).idle();
                return;
            }
        }
        fail(name);
    }

    @Test public void shelfSearchClearsAndReopensBookAtSavedPosition() throws Exception {
        tapPage(.85f);
        await(() -> library.offset(id) > 0);
        int offset = library.offset(id);
        activity.onBackPressed();
        click("搜索书名或作者");
        assertTrue(label("在线搜书").isSelected());
        click("本地书架");
        EditText input = (EditText) find(v -> v instanceof EditText);
        assertNotNull(input);
        input.setText("海底");
        await(() -> label("没有找到相关书籍") != null);
        assertNull(label("山间"));
        click("清空搜索");
        assertShelfOrder(ListView.class, "山间");
        input.setText("山");
        assertShelfOrder(ListView.class, "山间");
        activity.onBackPressed();
        assertNull(find(v -> v instanceof EditText));
        assertNotNull(label("搜索书名或作者"));
        click("导入本地书");
        ShadowActivity.IntentForResult pick = Shadows.shadowOf(activity).getNextStartedActivityForResult();
        assertNotNull(pick);
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, pick.intent.getAction());
        activity.onActivityResult(pick.requestCode, Activity.RESULT_CANCELED, null);
        assertShelfOrder(ListView.class, "山间");
        ListView list = (ListView) find(v -> v instanceof ListView);
        assertNotNull(list);
        assertTrue(list.performItemClick(list.getAdapter().getView(0, null, list), 0, list.getItemIdAtPosition(0)));
        await(() -> label("第1章 山间") != null);
        assertEquals(id, library.active());
        assertEquals(offset, library.offset(id));
    }

    private void assertShelfOrder(Class<? extends AbsListView> type, String... expected) {
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        AbsListView list = (AbsListView) find(type::isInstance);
        assertNotNull(type.getSimpleName(), list);
        assertEquals(expected.length, list.getCount());
        for (int i = 0; i < expected.length; i++) {
            String title = expected[i];
            View item = list.getAdapter().getView(i, null, list);
            assertNotNull(title, find(item, v -> v instanceof TextView && title.contentEquals(((TextView) v).getText())));
        }
    }

    private void chooseMenuItem(String title) {
        PopupWindow popup = Shadows.shadowOf(activity.getApplication()).getLatestPopupWindow();
        assertNotNull(title, popup);
        assertTrue(popup.isShowing());
        View item = find(popup.getContentView(),
                v -> v instanceof TextView && title.contentEquals(((TextView) v).getText()));
        assertNotNull(title, item);
        while (!item.isClickable() && item.getParent() instanceof View) {
            item = (View) item.getParent();
        }
        assertTrue(title, item.performClick());
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    private void finishPick(String filename, String text, String heading) throws Exception {
        ShadowActivity.IntentForResult picked = Shadows.shadowOf(activity).getNextStartedActivityForResult();
        assertNotNull(picked);
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, picked.intent.getAction());
        assertTrue(picked.intent.hasCategory(Intent.CATEGORY_OPENABLE));
        assertTrue(picked.intent.getBooleanExtra(Intent.EXTRA_LOCAL_ONLY, false));
        File file = new File(activity.getCacheDir(), filename);
        Files.write(file.toPath(), text.getBytes(StandardCharsets.UTF_8));
        activity.onActivityResult(picked.requestCode, Activity.RESULT_OK, new Intent().setData(Uri.fromFile(file)));
        await(() -> label(heading) != null);
    }

    private void tapPage(float fraction) {
        View reader = find(v -> v instanceof ReadingView);
        assertNotNull(reader);
        long now = SystemClock.uptimeMillis();
        for (int action : new int[]{MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP}) {
            MotionEvent event = MotionEvent.obtain(now, now + (action == MotionEvent.ACTION_UP ? 12 : 0),
                    action, reader.getWidth() * fraction, reader.getHeight() * .5f, 0);
            reader.dispatchTouchEvent(event);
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
        fail("等待阅读界面更新超时");
    }

    private View label(String text) {
        return find(v -> text.contentEquals(v.getContentDescription() == null ? "" : v.getContentDescription())
                || (v instanceof TextView && text.contentEquals(((TextView) v).getText())));
    }

    private View find(Predicate<View> match) {
        return find(activity.findViewById(android.R.id.content), match);
    }

    private View find(View view, Predicate<View> match) {
        if (view == null || view.getVisibility() != View.VISIBLE) return null;
        if (match.test(view)) return view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = find(group.getChildAt(i), match);
                if (found != null) return found;
            }
        }
        return null;
    }
}
