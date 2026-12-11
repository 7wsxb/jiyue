package com.jiyue.reader;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

final class OnlineResultsView extends LinearLayout {
    private final ReadingSettings appearance;
    private final Consumer<NovelSearch.Hit> download;
    private final TextView summary;
    private final TextView empty;
    private final ListView results;
    private final List<List<NovelSearch.Hit>> books = new ArrayList<>();
    private final ResultAdapter adapter = new ResultAdapter();
    private AlertDialog details;

    OnlineResultsView(Context c, ReadingSettings appearance, Consumer<NovelSearch.Hit> download) {
        super(c);
        this.appearance = appearance;
        this.download = download;
        setOrientation(VERTICAL);
        summary = Ui.text(c, "", 13, appearance.panelInk(166));
        Ui.pad(summary, 18, 8);
        summary.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
        addView(summary, Ui.MATCH, Ui.WRAP);
        results = new ListView(c);
        results.setDivider(null);
        results.setAdapter(adapter);
        results.setOnItemClickListener((parent, view, position, id) -> showDetails(books.get(position)));
        addView(results, new LayoutParams(Ui.MATCH, 0, 1));
        empty = Ui.text(c, "", 15, appearance.panelInk(178));
        empty.setGravity(Gravity.CENTER);
        empty.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
        Ui.pad(empty, 24, 12);
        addView(empty, new LayoutParams(Ui.MATCH, 0, 1));
        clear();
    }

    void clear() {
        display(Collections.emptyList(), "输入书名或作者后，点「搜索」");
    }

    void display(List<NovelSearch.Hit> hits, String status) {
        Map<String, List<NovelSearch.Hit>> grouped = new LinkedHashMap<>();
        for (NovelSearch.Hit hit : hits) {
            String author = hit.author.isEmpty() ? hit.url : hit.author;
            String key = hit.title.trim().toLowerCase(Locale.ROOT) + "\n" + author.trim().toLowerCase(Locale.ROOT);
            grouped.computeIfAbsent(key, ignored -> new ArrayList<>()).add(hit);
        }
        books.clear();
        books.addAll(grouped.values());
        summary.setText(status);
        summary.setVisibility(books.isEmpty() ? GONE : VISIBLE);
        empty.setText(status);
        empty.setVisibility(books.isEmpty() ? VISIBLE : GONE);
        results.setVisibility(books.isEmpty() ? GONE : VISIBLE);
        adapter.notifyDataSetChanged();
        results.setSelection(0);
    }

    private final class ResultAdapter extends BaseAdapter {
        @Override public int getCount() { return books.size(); }
        @Override public List<NovelSearch.Hit> getItem(int pos) { return books.get(pos); }
        @Override public long getItemId(int pos) { return pos; }
        @Override public View getView(int position, View recycled, ViewGroup parent) {
            ResultRow row = recycled == null ? new ResultRow() : (ResultRow) recycled;
            row.bind(getItem(position));
            return row;
        }
    }

    private final class ResultRow extends LinearLayout {
        final TextView title, author, chapter;
        ResultRow() {
            super(OnlineResultsView.this.getContext());
            setOrientation(VERTICAL);
            setLayoutParams(new AbsListView.LayoutParams(Ui.MATCH, Ui.WRAP));
            Ui.pad(this, 18, 12);
            title = line(17, appearance.panelText());
            title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            Ui.gap(this, 5);
            author = line(13, appearance.panelInk(182));
            chapter = line(12, appearance.panelInk(153));
        }

        TextView line(int sp, int color) {
            TextView line = Ui.text(getContext(), "", sp, color);
            line.setSingleLine();
            line.setEllipsize(TextUtils.TruncateAt.END);
            addView(line, Ui.MATCH, Ui.WRAP);
            return line;
        }

        void bind(List<NovelSearch.Hit> editions) {
            NovelSearch.Hit hit = editions.get(0);
            title.setText(hit.title);
            String count = editions.size() > 1 ? " 等 " + editions.size() + " 个结果" : "";
            author.setText((hit.author.isEmpty() ? "" : hit.author + "  ·  ") + hit.source.name + count);
            chapter.setText(hit.latest.isEmpty() ? "" : "最新：" + hit.latest);
            chapter.setVisibility(hit.latest.isEmpty() ? GONE : VISIBLE);
        }
    }

    private void showDetails(List<NovelSearch.Hit> editions) {
        Context c = getContext();
        NovelSearch.Hit first = editions.get(0);
        AlertDialog.Builder builder = new AlertDialog.Builder(c, appearance.dark()
                ? android.R.style.Theme_Material_Dialog_Alert : android.R.style.Theme_Material_Light_Dialog_Alert);
        LinearLayout panel = Ui.column(builder.getContext());
        Ui.pad(panel, 20, 10);
        if (!first.author.isEmpty()) {
            panel.addView(Ui.text(c, first.author, 15, appearance.panelText()));
            Ui.gap(panel, 12);
        }
        panel.addView(Ui.text(c, "下载来源", 13, appearance.panelInk(170)));
        RadioGroup sources = new RadioGroup(builder.getContext());
        panel.addView(sources);
        for (int i = 0; i < editions.size(); i++) {
            NovelSearch.Hit hit = editions.get(i);
            RadioButton choice = new RadioButton(builder.getContext());
            choice.setId(View.generateViewId());
            choice.setTag(i);
            choice.setText(hit.source.name + (hit.latest.isEmpty() ? "" : "\n最新：" + hit.latest));
            choice.setTextColor(appearance.panelText());
            choice.setMinHeight(Ui.dp(c, 48));
            sources.addView(choice);
            if (i == 0) sources.check(choice.getId());
        }
        ScrollView scroll = new ScrollView(c);
        scroll.addView(panel);
        details = builder.setTitle(first.title).setView(scroll)
                .setNegativeButton("返回", null)
                .setPositiveButton("下载全本", (dialog, which) -> {
                    View selected = sources.findViewById(sources.getCheckedRadioButtonId());
                    download.accept(editions.get((Integer) selected.getTag()));
                }).create();
        details.setOnDismissListener(dialog -> details = null);
        details.show();
    }

    @Override protected void onDetachedFromWindow() {
        if (details != null) details.dismiss();
        super.onDetachedFromWindow();
    }
}
