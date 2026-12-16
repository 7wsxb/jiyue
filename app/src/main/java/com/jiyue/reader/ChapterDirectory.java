package com.jiyue.reader;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import java.util.BitSet;
import java.util.function.IntConsumer;

/** A full-page chapter directory with recycled rows. */
final class ChapterDirectory extends LinearLayout {
    private final Book book;
    private final ListView list;
    private final BitSet available = new BitSet();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final OnlineBookStore.Listener chapterPublished = this::onChapterAvailable;
    private Thread scan;

    ChapterDirectory(Context context, Book book, int current, ReadingSettings appearance,
                     Runnable close, IntConsumer open) {
        this(context, book, current, appearance, close, open, false);
    }

    ChapterDirectory(Context context, Book book, int current, ReadingSettings appearance,
                     Runnable close, IntConsumer open, boolean listening) {
        super(context);
        this.book = book;
        setOrientation(VERTICAL);
        setClickable(true);
        appearance.applyPaper(this);
        int ink = appearance.panelText();
        int uncachedInk = appearance.panelInk(166);
        int accent = appearance.dark() ? 0xFFFF8990 : 0xFFC73841;

        FrameLayout header = new FrameLayout(context);
        ImageButton back = ReadingMenu.backButton(context, listening ? "返回听书" : "返回阅读", close);
        back.setColorFilter(ink);
        header.addView(back, new FrameLayout.LayoutParams(dp(44), dp(44), Gravity.START | Gravity.CENTER_VERTICAL));
        TextView title = Ui.text(context, "目录", 17, ink);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        title.setGravity(Gravity.CENTER);
        header.addView(title, new FrameLayout.LayoutParams(Ui.WRAP, Ui.MATCH, Gravity.CENTER));
        TextView jump = Ui.text(context, "去底部", 13, ink);
        jump.setGravity(Gravity.CENTER);
        jump.setFocusable(true);
        jump.setBackground(new RippleDrawable(ColorStateList.valueOf(0x387F7F7F), null, new ColorDrawable(-1)));
        header.addView(jump, new FrameLayout.LayoutParams(dp(72), Ui.MATCH, Gravity.END));
        addView(header, Ui.MATCH, dp(44));
        Ui.rule(this, ((ink & 0xFFFFFF) | 0x19000000));

        int count = book.chapterCount();
        TextView countLabel = Ui.text(context, "共 " + count + " 章", 13, ink);
        countLabel.setAlpha(0.68f);
        countLabel.setGravity(Gravity.CENTER_VERTICAL);
        Ui.pad(countLabel, 16, 0);
        addView(countLabel, Ui.MATCH, dp(36));
        list = new ListView(context);
        list.setDivider(null);
        list.setVerticalScrollbarPosition(View.SCROLLBAR_POSITION_RIGHT);
        list.setFastScrollEnabled(true);
        list.setAdapter(new BaseAdapter() {
            @Override public int getCount() { return count; }
            @Override public String getItem(int position) { return book.chapterTitle(position); }
            @Override public long getItemId(int position) { return position; }
            @Override public View getView(int position, View recycled, ViewGroup parent) {
                TextView row = (TextView) recycled;
                if (row == null) {
                    row = Ui.text(context, "", 15, ink);
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    row.setSingleLine();
                    row.setEllipsize(TextUtils.TruncateAt.END);
                    row.setMinHeight(dp(48));
                    row.setPadding(dp(16), dp(8), dp(28), dp(8));
                }
                boolean active = position == current;
                row.setText(getItem(position));
                row.setSelected(active);
                row.setTypeface(Typeface.DEFAULT, active ? Typeface.BOLD : Typeface.NORMAL);
                int color = !book.isOnline() || available.get(position) ? ink : uncachedInk;
                row.setTextColor(active ? accent : color);
                row.setContentDescription(active ? (listening ? "当前听书，" : "当前阅读，") + getItem(position) : null);
                return row;
            }
        });
        list.setOnItemClickListener((p, row, index, id) -> open.accept(index));
        list.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override public void onScrollStateChanged(AbsListView view, int state) {}
            @Override public void onScroll(AbsListView view, int first, int visible, int total) {
                boolean scrollable = visible > 0 && visible < total;
                jump.setVisibility(scrollable ? VISIBLE : GONE);
                boolean atBottom = first + visible >= total;
                jump.setText(atBottom ? "去顶部" : "去底部");
            }
        });
        jump.setOnClickListener(v -> {
            if (list.getLastVisiblePosition() == count - 1) list.setSelection(0);
            else list.setSelection(count - 1);
        });
        addView(list, new LinearLayout.LayoutParams(Ui.MATCH, 0, 1));
        // Keep the current chapter on-screen from the first rendered list, without animated scrolling.
        list.setSelectionFromTop(Math.max(0, Math.min(count - 1, current)), 0);
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (!book.isOnline()) return;
        available.clear();
        OnlineBookStore.addListener(chapterPublished);
        scan = new Thread(() -> {
            Thread worker = Thread.currentThread();
            BitSet saved = OnlineBookStore.availableChapters(getContext(), book);
            main.post(() -> {
                if (scan != worker) return;
                // Include chapters published while the directory scan was in flight.
                available.or(saved);
                list.invalidateViews();
            });
        }, "chapter-availability");
        scan.start();
    }

    private void onChapterAvailable(String bookId, int chapter) {
        if (!book.id.equals(bookId)) return;
        main.post(() -> {
            if (scan == null || available.get(chapter)) return;
            available.set(chapter);
            if (chapter >= list.getFirstVisiblePosition() && chapter <= list.getLastVisiblePosition()) {
                list.invalidateViews();
            }
        });
    }

    @Override protected void onDetachedFromWindow() {
        if (scan != null) {
            OnlineBookStore.removeListener(chapterPublished);
            scan.interrupt();
            scan = null;
        }
        super.onDetachedFromWindow();
    }

    private int dp(int value) { return Ui.dp(getContext(), value); }
}
