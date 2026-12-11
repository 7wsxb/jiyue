package com.jiyue.reader;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Looper;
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
import org.robolectric.shadows.ShadowAlertDialog;

import java.util.Arrays;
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
    private NovelSearch.Hit download;

    @Before public void setUp() {
        controller = Robolectric.buildActivity(Activity.class).setup();
        activity = controller.get();
        shelf = new ShelfView(activity, new Library(activity), new ReadingSettings(activity), () -> {}, id -> {},
                new ShelfView.OnlineActions() {
                    @Override public void search(String query) { requested = query; }
                    @Override public void cancelSearch() { cancelled++; }
                    @Override public void download(NovelSearch.Hit hit) { download = hit; }
                });
        activity.setContentView(shelf);
        click(shelf, "搜索书名或作者");
    }

    @After public void tearDown() { controller.pause().stop().destroy(); }

    @Test public void submitGroupsEditionsAndDownloadsChosenSource() {
        List<NovelSearch.Source> sources = NovelSearch.loadSources(activity);
        NovelSearch.Hit a = new NovelSearch.Hit(sources.get(0), "三国演义", "罗贯中", sources.get(0).baseUrl + "1/", "第一回");
        NovelSearch.Hit b = new NovelSearch.Hit(sources.get(1), "三国演义", "罗贯中", sources.get(1).baseUrl + "2/", "第二回");
        EditText input = (EditText) find(shelf, EditText.class::isInstance);
        input.setText(" 罗贯中 ");
        assertNull(requested);
        click(shelf, "搜索");
        assertEquals("罗贯中", requested);
        shelf.showOnlineResults("罗贯中", Arrays.asList(a, b), "2 个来源");
        ListView results = (ListView) find(shelf, ListView.class::isInstance);
        assertEquals(1, results.getCount());
        results.performItemClick(results.getAdapter().getView(0, null, results), 0, 0);
        AlertDialog details = ShadowAlertDialog.getLatestAlertDialog();
        RadioGroup editions = (RadioGroup) find(details.getWindow().getDecorView(), RadioGroup.class::isInstance);
        editions.check(editions.getChildAt(1).getId());
        details.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
        shadowOf(Looper.getMainLooper()).idle();
        assertSame(b, download);
        input.setText("山");
        assertEquals(1, cancelled);
        shelf.showOnlineResults("罗贯中", Arrays.asList(a, b), "旧结果");
        assertNull(find(shelf, ListView.class::isInstance));
    }

    @Test public void mirroredSourceAddressAndSwitchPersistFromBookShelf() {
        NovelSearch.Source original = NovelSearch.loadSources(activity).get(0);
        click(shelf, "书源管理");
        AlertDialog manage = ShadowAlertDialog.getLatestAlertDialog();
        AlertDialog edit = selectFirstSource(manage);
        View form = edit.getWindow().getDecorView();
        EditText address = (EditText) find(form, v -> "站点地址".contentEquals(String.valueOf(v.getContentDescription())));
        assertEquals(original.baseUrl, address.getText().toString());
        address.setText("https://mirror.example/books");
        Switch enabled = (Switch) find(form, Switch.class::isInstance);
        enabled.setChecked(!original.enabled);
        edit.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
        shadowOf(Looper.getMainLooper()).idle();
        NovelSearch.Source saved = NovelSearch.loadSources(activity).get(0);
        assertEquals("https://mirror.example/books/", saved.baseUrl);
        assertEquals(!original.enabled, saved.enabled);
        edit = selectFirstSource(ShadowAlertDialog.getLatestAlertDialog());
        click(edit.getWindow().getDecorView(), "恢复默认地址");
        edit.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals(original.defaultUrl, NovelSearch.loadSources(activity).get(0).baseUrl);
    }

    private AlertDialog selectFirstSource(AlertDialog dialog) {
        ListView list = dialog.getListView();
        list.performItemClick(list.getAdapter().getView(0, null, list), 0, list.getItemIdAtPosition(0));
        shadowOf(Looper.getMainLooper()).idle();
        return ShadowAlertDialog.getLatestAlertDialog();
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
