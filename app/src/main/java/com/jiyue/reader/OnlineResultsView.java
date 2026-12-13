package com.jiyue.reader;

import android.content.Context;
import android.content.DialogInterface;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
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
    private List<NovelSearch.SourceState> sourceStates = Collections.emptyList();
    private boolean statesExpanded;
    private int succeeded;
    private ActionSheet details;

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
        results.setOnItemClickListener((parent, view, position, id) -> {
            if (position < books.size()) {
                showDetails(books.get(position));
            } else if (position == books.size() && !sourceStates.isEmpty()) {
                statesExpanded = !statesExpanded;
                adapter.notifyDataSetChanged();
            }
        });
        addView(results, new LayoutParams(Ui.MATCH, 0, 1));
        empty = Ui.text(c, "", 15, appearance.panelInk(178));
        empty.setGravity(Gravity.CENTER);
        empty.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
        Ui.pad(empty, 24, 12);
        addView(empty, new LayoutParams(Ui.MATCH, 0, 1));
        clear();
    }

    void clear() {
        statesExpanded = false;
        display(null, "输入书名或作者后，点「搜索」");
    }

    void beginSearch() {
        statesExpanded = false;
        display(null, "正在查询书源…");
        results.setSelection(0);
    }

    void display(NovelSearch.Report report, String status) {
        sourceStates = report == null ? Collections.emptyList() : report.sourceStates;
        succeeded = 0;
        for (NovelSearch.SourceState source : sourceStates) {
            if (source.status == NovelSearch.SourceStatus.SUCCEEDED) succeeded++;
        }
        Map<String, List<NovelSearch.Hit>> grouped = new LinkedHashMap<>();
        List<NovelSearch.Hit> hits = report == null ? Collections.emptyList() : report.hits;
        for (NovelSearch.Hit hit : hits) {
            String author = hit.author.isEmpty() ? hit.url : hit.author;
            String key = hit.title.trim().toLowerCase(Locale.ROOT) + "\n" + author.trim().toLowerCase(Locale.ROOT);
            grouped.computeIfAbsent(key, ignored -> new ArrayList<>()).add(hit);
        }
        books.clear();
        books.addAll(grouped.values());
        boolean showList = !sourceStates.isEmpty() || !books.isEmpty();
        TextView statusView = showList ? summary : empty;
        if (!TextUtils.equals(statusView.getText(), status)) statusView.setText(status);
        summary.setVisibility(showList ? VISIBLE : GONE);
        empty.setVisibility(showList ? GONE : VISIBLE);
        results.setVisibility(showList ? VISIBLE : GONE);
        adapter.notifyDataSetChanged();
    }

    private final class ResultAdapter extends BaseAdapter {
        private static final int BOOK = 0, SOURCE_TOGGLE = 1, SOURCE = 2;
        @Override public int getCount() {
            if (sourceStates.isEmpty()) return books.size();
            return books.size() + 1 + (statesExpanded ? sourceStates.size() : 0);
        }
        @Override public int getViewTypeCount() { return 3; }
        @Override public int getItemViewType(int pos) {
            if (pos < books.size()) return BOOK;
            return pos == books.size() ? SOURCE_TOGGLE : SOURCE;
        }
        @Override public Object getItem(int pos) {
            switch (getItemViewType(pos)) {
                case BOOK: return books.get(pos);
                case SOURCE_TOGGLE: return succeeded + " / " + sourceStates.size() + " 个书源成功  " + (statesExpanded ? "▴" : "▾");
                default: return sourceDescription(sourceStates.get(pos - books.size() - 1));
            }
        }
        @Override public boolean areAllItemsEnabled() { return false; }
        @Override public boolean isEnabled(int position) { return getItemViewType(position) != SOURCE; }
        @Override public long getItemId(int pos) { return pos; }
        @Override public View getView(int position, View recycled, ViewGroup parent) {
            int type = getItemViewType(position);
            if (type == BOOK) {
                ResultRow row = recycled == null ? new ResultRow() : (ResultRow) recycled;
                row.bind(books.get(position));
                return row;
            }
            boolean toggle = type == SOURCE_TOGGLE;
            TextView row = (TextView) recycled;
            if (row == null) {
                row = Ui.text(getContext(), "", toggle ? 15 : 14, toggle ? Ui.accent(appearance) : appearance.panelInk(180));
                row.setLayoutParams(new AbsListView.LayoutParams(Ui.MATCH, Ui.WRAP));
                row.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                row.setMinHeight(Ui.dp(getContext(), 48));
                Ui.pad(row, 18, 10);
            }
            row.setText((String) getItem(position));
            if (toggle) row.setContentDescription(sourceStates.size() + " 个书源中 " + succeeded
                    + " 个成功，" + (statesExpanded ? "收起书源状态" : "展开书源状态"));
            return row;
        }
    }

    private static String sourceDescription(NovelSearch.SourceState state) {
        String label = state.source.name + " · ";
        switch (state.status) {
            case QUEUED: return label + "等待中";
            case RUNNING: return label + "查询中";
            case SUCCEEDED: return label + "成功（" + state.hitCount + " 条结果）";
            case FAILED: return label + "失败\n" + state.failure;
            default: throw new AssertionError(state.status);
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
        if (details != null) details.dismiss();
        NovelSearch.Hit first = editions.get(0);
        ActionSheet sheet = new ActionSheet(getContext(), appearance, first.title);
        Context c = sheet.getContext();
        LinearLayout panel = Ui.column(c);
        if (!first.author.isEmpty()) {
            panel.addView(Ui.text(c, "作者 · " + first.author, 14, appearance.panelInk(186)));
            Ui.gap(panel, 16);
        }
        TextView heading = Ui.text(c, "下载来源", 15, appearance.panelText());
        Ui.bold(heading);
        panel.addView(heading);
        Ui.gap(panel, 8);
        RadioGroup sources = new RadioGroup(c);
        sources.setOrientation(VERTICAL);
        panel.addView(sources);
        for (int i = 0; i < editions.size(); i++) {
            NovelSearch.Hit hit = editions.get(i);
            RadioButton choice = new RadioButton(c);
            choice.setId(View.generateViewId());
            choice.setTag(i);
            choice.setText(sheet.labelWithDetail(hit.source.name + (hit.latest.isEmpty() ? "" : "\n最新：" + hit.latest)));
            choice.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            choice.setTextColor(appearance.panelText());
            choice.setTextSize(16);
            choice.setMinHeight(Ui.dp(c, 52));
            choice.setButtonTintList(new ColorStateList(new int[][]{{android.R.attr.state_checked}, {}},
                    new int[]{sheet.accent(), appearance.panelInk(155)}));
            GradientDrawable selected = Ui.surface(c, (sheet.accent() & 0x00ffffff) | 0x11000000, 12);
            selected.setStroke(Ui.dp(c, 1), sheet.accent());
            StateListDrawable cards = new StateListDrawable();
            cards.addState(new int[]{android.R.attr.state_checked}, selected);
            cards.addState(new int[]{}, Ui.surface(c, appearance.panelInk(12), 12));
            choice.setBackground(new RippleDrawable(ColorStateList.valueOf(appearance.panelInk(25)), cards, null));
            choice.setPaddingRelative(Ui.dp(c, 8), Ui.dp(c, 9), Ui.dp(c, 12), Ui.dp(c, 9));
            RadioGroup.LayoutParams row = new RadioGroup.LayoutParams(Ui.MATCH, Ui.WRAP);
            if (i > 0) row.topMargin = Ui.dp(c, 6);
            sources.addView(choice, row);
            if (i == 0) sources.check(choice.getId());
        }
        sheet.content(panel);
        sheet.action(DialogInterface.BUTTON_NEGATIVE, "返回", null);
        sheet.action(DialogInterface.BUTTON_POSITIVE, "下载全本", () -> {
            View selected = sources.findViewById(sources.getCheckedRadioButtonId());
            download.accept(editions.get((Integer) selected.getTag()));
        });
        details = sheet;
        sheet.setOnDismissListener(dialog -> { if (details == sheet) details = null; });
        sheet.show();
    }

    @Override protected void onDetachedFromWindow() {
        if (details != null) details.dismiss();
        super.onDetachedFromWindow();
    }
}
