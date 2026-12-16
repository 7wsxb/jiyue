package com.jiyue.reader;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Typeface;
import android.graphics.text.LineBreaker;
import android.text.Layout;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** A native scroller with a bounded chapter window. Positions use the original section text. */
final class ScrollChapters extends ScrollView {
    interface Observer {
        void at(int chapter, CharSequence text, int offset, boolean atEnd);
    }

    private final Book book;
    private final Observer observer;
    private final ReaderHighlight highlight;
    private final LinearLayout stack;
    private final ExecutorService loader = Executors.newSingleThreadExecutor();
    private final Map<Integer, Future<?>> pending = new HashMap<>();
    private final Set<Integer> unavailable = new HashSet<>();
    private int generation, current = -1, anchor, restore = -1, bias;
    private int reportedChapter = -1, reportedOffset;
    private boolean reportedEnd;
    private int ink;
    private float size = 20, spacing = 1.35f;
    private int margin;
    private Typeface font = Typeface.DEFAULT;
    private boolean closed, stoppedMotion;
    private boolean userScroll;
    private boolean onlineWindowEnabled, localOnly;
    private final Runnable fill = this::fillNeighbors;

    ScrollChapters(Context context, Book book, ReaderHighlight highlight, Observer observer) {
        super(context);
        this.book = book;
        this.highlight = highlight;
        this.observer = observer;
        setFillViewport(true);
        setVerticalScrollBarEnabled(false);
        setDescendantFocusability(FOCUS_BEFORE_DESCENDANTS);
        stack = Ui.column(context);
        addView(stack);
    }

    void style(int foreground, Typeface face, float sp, int marginPx, float lineSpacing) {
        boolean reflow = face != font || size != sp || margin != marginPx || spacing != lineSpacing;
        if (reflow) remember();
        ink = foreground;
        font = face;
        size = sp;
        margin = marginPx;
        spacing = lineSpacing;
        for (int i = 0; i < stack.getChildCount(); i++) {
            TextView v = (TextView) stack.getChildAt(i);
            if (reflow) apply(v);
            else v.setTextColor(ink);
        }
    }

    void show(int chapter, CharSequence text, int offset) {
        clear();
        current = chapter;
        anchor = Math.max(0, Math.min(offset, text.length()));
        restore = chapter;
        bias = 0;
        add(chapter, text);
        requestLayout();
        if (!book.isOnline()) post(fill);
    }

    void clear() {
        generation++;
        removeCallbacks(fill);
        for (Future<?> task : pending.values()) task.cancel(true);
        pending.clear();
        unavailable.clear();
        current = restore = -1;
        onlineWindowEnabled = false;
        reportedChapter = -1;
        // Consume the zero-velocity fling now. Otherwise its first draw can restore the old
        // scroll Y after onLayout has already positioned the new chapter at the spoken line.
        fling(0);
        computeScroll();
        stack.removeAllViews();
        scrollTo(0, 0);
    }

    void close() {
        closed = true;
        clear();
        loader.shutdownNow();
    }

    void startOnlineWindow(boolean localOnly) {
        if (this.localOnly != localOnly) unavailable.clear();
        this.localOnly = localOnly;
        onlineWindowEnabled = true;
        fillNeighbors();
    }

    void pauseOnlineRequests(int target) {
        if (!book.isOnline()) return;
        onlineWindowEnabled = false;
        removeCallbacks(fill);
        generation++;
        for (Map.Entry<Integer, Future<?>> entry : pending.entrySet()) {
            if (target < 0 || entry.getKey() < target || entry.getKey() > target + 2)
                entry.getValue().cancel(true);
        }
        pending.clear();
    }

    private void fillNeighbors() {
        if (current < 0 || closed || (book.isOnline() && !onlineWindowEnabled)) return;
        int top = getScrollY(), height = getHeight();
        for (int i = stack.getChildCount() - 1; i >= 0; i--) {
            View v = stack.getChildAt(i);
            if (Math.abs((Integer) v.getTag() - current) > 1 && v.getHeight() > 0
                    && (v.getBottom() < top - height || v.getTop() > top + 2 * height)) {
                if ((Integer) v.getTag() < current) remember();
                stack.removeViewAt(i);
            }
        }
        if (!book.isOnline()) {
            request(current + 1);
            request(current - 1);
            View first = stack.getChildAt(0);
            View last = stack.getChildAt(stack.getChildCount() - 1);
            if (last != null && last.getHeight() > 0 && last.getBottom() < top + 2 * height)
                request((Integer) last.getTag() + 1);
            if (first != null && first.getHeight() > 0 && top - first.getTop() < height)
                request((Integer) first.getTag() - 1);
            return;
        }
        // Keep the automatic window forward-only and bounded. A newly inserted chapter must
        // never trigger another fill pass; otherwise short chapters can walk the whole book.
        request(current + 1);
        request(current + 2);
        userScroll = false;
    }

    private void request(int chapter) {
        if (chapter < 0 || chapter >= book.chapterCount() || node(chapter) != null
                || unavailable.contains(chapter) || pending.containsKey(chapter)) return;
        int token = generation;
        boolean offline = localOnly;
        pending.put(chapter, loader.submit(() -> {
            try {
                String text = offline ? book.readLocalText(chapter) : book.readChapter(chapter);
                post(() -> {
                    if (closed || token != generation) return;
                    pending.remove(chapter);
                    if (node(chapter) != null || (node(chapter - 1) == null && node(chapter + 1) == null)) return;
                    if (chapter < current) remember();
                    add(chapter, ReadingView.styledText(book, chapter, text));
                });
            } catch (IOException e) {
                post(() -> {
                    if (token != generation || closed) return;
                    pending.remove(chapter);
                    unavailable.add(chapter);
                    if (restore >= 0) requestLayout();
                });
            }
        }));
    }

    private void add(int chapter, CharSequence text) {
        TextView body = new TextView(getContext());
        body.setIncludeFontPadding(false);
        body.setBreakStrategy(LineBreaker.BREAK_STRATEGY_SIMPLE);
        body.setTag(chapter);
        body.setText(text);
        apply(body);
        int index = 0;
        while (index < stack.getChildCount() && (Integer) stack.getChildAt(index).getTag() < chapter) index++;
        stack.addView(body, index, new LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP));
    }

    private void apply(TextView body) {
        body.setTypeface(font);
        body.setTextSize(TypedValue.COMPLEX_UNIT_SP, size);
        body.setTextColor(ink);
        body.setLineSpacing(0, spacing);
        int v = Ui.dp(getContext(), 7);
        body.setPadding(margin, v, margin, v);
    }

    private TextView node(int chapter) { return stack.findViewWithTag(chapter); }

    int firstVisibleOffset() {
        TextView body = node(current);
        if (restore >= 0 || body == null || body.getLayout() == null) return -1;
        Layout lines = body.getLayout();
        int y = getScrollY() - body.getTop() - body.getPaddingTop();
        return lines.getLineStart(lines.getLineForVertical(Math.max(0, y)));
    }

    boolean shows(ReadAloudState state) {
        TextView body = node(state.chapter);
        if (restore >= 0 || body == null || body.getLayout() == null
                || !state.matchesSentence(body.getText())) return false;
        Layout layout = body.getLayout();
        int line = layout.getLineForOffset(state.sentenceStart());
        int top = body.getTop() + body.getPaddingTop() - getScrollY();
        return top + layout.getLineTop(line) < getHeight() && top + layout.getLineBottom(line) > 0;
    }

    boolean follow(ReadAloudState state) {
        TextView body = node(state.chapter);
        if (body == null || body.getLayout() == null) return false;
        if (state.matchesSentence(body.getText())) {
            int y = vertical(body, state.sentenceStart()) - Math.round(getHeight() * .14f);
            if (y > getScrollY()) smoothScrollTo(0, y);
        }
        return true;
    }

    @Override protected void dispatchDraw(Canvas canvas) {
        super.dispatchDraw(canvas);
        int chapter = highlight.chapter();
        if (chapter < 0) return;
        TextView body = node(chapter);
        if (body == null || body.getLayout() == null) return;
        canvas.save();
        canvas.translate(body.getLeft() + body.getTotalPaddingLeft(), body.getTop() + body.getTotalPaddingTop());
        highlight.draw(canvas, chapter, body.getLayout());
        canvas.restore();
    }

    private void remember() {
        if (restore >= 0 || current < 0) return;
        TextView body = node(current);
        if (body == null || body.getLayout() == null) return;
        restore = current;
        bias = getScrollY() - vertical(body, anchor);
    }

    private int vertical(TextView body, int offset) {
        Layout lines = body.getLayout();
        int line = lines.getLineForOffset(Math.min(offset, Math.max(0, body.length() - 1)));
        if (offset == 0) return body.getTop();
        return body.getTop() + body.getPaddingTop() + lines.getLineTop(line);
    }

    @Override protected void onSizeChanged(int w, int h, int oldW, int oldH) {
        if (current >= 0 && restore < 0) {
            restore = current;
            bias = 0;
        }
        super.onSizeChanged(w, h, oldW, oldH);
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        if (!book.isOnline() && current >= 0) {
            removeCallbacks(fill);
            post(fill);
        }
        if (restore < 0) {
            TextView currentView = node(current);
            if (current >= 0 && currentView != null) notifyPosition(currentView);
            return;
        }
        TextView body = node(restore);
        if (body == null || body.getLayout() == null) return;
        int wanted = Math.max(0, vertical(body, anchor) + bias);
        scrollTo(0, wanted);
        if (book.isOnline()) {
            boolean needsFollowingContent = getScrollY() < wanted && current + 1 < book.chapterCount();
            if (needsFollowingContent) {
                int limit = Math.min(book.chapterCount() - 1, current + 2);
                for (int chapter = current + 1; chapter <= limit; chapter++) {
                    if (unavailable.contains(chapter)) break;
                    if (node(chapter) == null) return;
                }
            }
        }
        if (!book.isOnline()) {
            View first = stack.getChildAt(0), last = stack.getChildAt(stack.getChildCount() - 1);
            int firstChapter = (Integer) first.getTag(), lastChapter = (Integer) last.getTag();
            if (getScrollY() < wanted && lastChapter < book.chapterCount() - 1
                    && !unavailable.contains(lastChapter + 1)) {
                request(lastChapter + 1);
                return;
            }
            if (lastChapter == book.chapterCount() - 1 && last.getBottom() - first.getTop() < getHeight()
                    && firstChapter > 0 && !unavailable.contains(firstChapter - 1)) {
                request(firstChapter - 1);
                return;
            }
        }
        // Layout restoration must not fetch chapters. The visible chapter was explicitly
        // requested by the reader; adjacent content is fetched by the bounded fill pass.
        restore = -1;
        if (getScrollY() == wanted) notifyPosition(body);
        else recordViewport();
    }

    @Override protected void onScrollChanged(int x, int y, int oldX, int oldY) {
        super.onScrollChanged(x, y, oldX, oldY);
        if (current < 0 || restore >= 0 || closed || getVisibility() != VISIBLE) return;
        recordViewport();
        if (onlineWindowEnabled && userScroll && y < oldY && current > 0) {
            unavailable.remove(current - 1);
            request(current - 1);
        }
    }

    private void recordViewport() {
        int y = getScrollY();
        for (int i = 0; i < stack.getChildCount(); i++) {
            TextView v = (TextView) stack.getChildAt(i);
            if (y >= v.getBottom() || v.getLayout() == null) continue;
            int chapter = (Integer) v.getTag();
            Layout lines = v.getLayout();
            int line = lines.getLineForVertical(Math.max(0, y - v.getTop() - v.getPaddingTop()));
            anchor = lines.getLineStart(line);
            current = chapter;
            if (!book.isOnline()) {
                unavailable.remove(current + 1);
                unavailable.remove(current + 2);
                removeCallbacks(fill);
                post(fill);
            }
            notifyPosition(v);
            break;
        }
    }

    private void notifyPosition(TextView view) {
        boolean atEnd = atBookEdge(1);
        if (current == reportedChapter && anchor == reportedOffset && atEnd == reportedEnd) return;
        reportedChapter = current;
        reportedOffset = anchor;
        reportedEnd = atEnd;
        observer.at(current, view.getText(), anchor, atEnd);
    }

    boolean caughtFling() { return stoppedMotion; }

    boolean atBookEdge(int step) {
        if (stack.getChildCount() == 0 || canScrollVertically(step)) return false;
        View end = stack.getChildAt(step < 0 ? 0 : stack.getChildCount() - 1);
        return ((Integer) end.getTag()) == (step < 0 ? 0 : book.chapterCount() - 1);
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) stoppedMotion = false;
        if (event.getActionMasked() == MotionEvent.ACTION_MOVE) userScroll = true;
        return super.dispatchTouchEvent(event);
    }

    @Override public boolean onInterceptTouchEvent(MotionEvent event) {
        boolean intercepted = super.onInterceptTouchEvent(event);
        if (intercepted && event.getActionMasked() == MotionEvent.ACTION_DOWN) stoppedMotion = true;
        return intercepted;
    }
}
