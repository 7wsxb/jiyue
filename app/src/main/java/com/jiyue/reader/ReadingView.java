package com.jiyue.reader;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.os.BatteryManager;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.TouchDelegate;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextClock;
import android.widget.TextView;

import java.io.IOException;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

public final class ReadingView extends FrameLayout {
    public static final class VisiblePosition {
        public final int chapter, offset;
        public final String sentence;

        VisiblePosition(int chapter, int offset, String sentence) {
            this.chapter = chapter;
            this.offset = offset;
            this.sentence = sentence == null ? "" : sentence;
        }
    }

    public interface Listener {
        void onPosition(int chapter, int offset);
        void onChapterChanged(int chapter);
        void onReadError(String message);
        void onPageTapped();
        default void onReaderBack() { onPageTapped(); }
        default void onBookProgress(float fraction) {}
    }

    private final Book book;
    private final Listener listener;
    private final ExecutorService loader = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final LinearLayout header, footer;
    private final TextView heading, pageCount, percentage;
    private final TextView back;
    private final TextClock clock;
    private final BatteryIcon battery;
    private final FrameLayout body;
    private final ReaderPages pages;
    private final ScrollChapters scroll;
    private final ProgressBar loading;
    private final Button retry;
    private final Runnable save = this::flushPosition;
    private final int touchSlop;
    private final BroadcastReceiver batteryChanges = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) { updateBattery(intent); }
    };

    private CharSequence sectionText = "";
    private ReadingSettings.Flip mode = ReadingSettings.Flip.COVER;
    private Future<?> task;
    private int requestNumber, targetChapter, displayed = -1, anchor, side;
    private int paper, ink;
    private PaperTexture texture;
    private float sizeSp, lineSpacing;
    private Typeface font = Typeface.DEFAULT;
    private boolean singleHand, doubleColumn, closed, receiverRegistered, saveScheduled;
    private boolean applying, pendingRead, atBookEnd;
    private boolean touchCandidate, multiplePointers, dragMoved, stoppedFling;
    private boolean onBackButton;
    private float startX, startY;

    public ReadingView(Context context, Book book, int initialChapter, int initialOffset, Listener listener) {
        super(context);
        this.book = book;
        this.listener = listener;
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        LinearLayout column = Ui.column(context);
        addView(column, new LayoutParams(Ui.MATCH, Ui.MATCH));
        header = Ui.row(context);
        footer = Ui.row(context);
        column.addView(header, Ui.MATCH, dp(28));
        header.setGravity(Gravity.CENTER_VERTICAL);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        body = new FrameLayout(context);
        column.addView(body, new LinearLayout.LayoutParams(Ui.MATCH, 0, 1f));
        column.addView(footer, Ui.MATCH, dp(44));

        heading = info();
        heading.setSingleLine();
        heading.setEllipsize(TextUtils.TruncateAt.END);
        pageCount = info();
        percentage = info();
        clock = new TextClock(context);
        clock.setFormat12Hour("HH:mm");
        clock.setFormat24Hour("HH:mm");
        clock.setTextSize(11);
        battery = new BatteryIcon(context);
        back = Ui.text(context, "‹", 23, Ui.MUTED);
        back.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        back.setIncludeFontPadding(false);
        back.setContentDescription("返回书架");
        back.setOnClickListener(v -> listener.onReaderBack());
        back.setFocusable(true);
        header.addView(back, dp(23), Ui.MATCH);
        header.addView(heading, Ui.weight());
        composeBars();
        pages = new ReaderPages(context, new ReaderPages.Actions() {
            @Override public void menu() { ReadingView.this.listener.onPageTapped(); }
            @Override public boolean turn(int direction) { return turnPage(direction); }
            @Override public void pagesChanged() {
                if (!applying && !isScrolling() && displayed >= 0) {
                    anchor = pages.position();
                    report();
                }
            }
        });
        scroll = new ScrollChapters(context, book, this::onScrollPosition);
        scroll.setOnClickListener(v -> this.listener.onPageTapped());
        scroll.setVisibility(GONE);
        body.addView(scroll);
        body.addView(pages);
        loading = new ProgressBar(context);
        loading.setContentDescription("正在读取章节");
        body.addView(loading, new LayoutParams(dp(30), dp(30), Gravity.CENTER));
        retry = Ui.button(context, "重新读取本节", Ui.PALE, Ui.INK);
        retry.setVisibility(GONE);
        body.addView(retry, new LayoutParams(Ui.WRAP, Ui.WRAP, Gravity.CENTER));

        applyStyle(0xfff4f0e6, 0xff332f2b, Typeface.DEFAULT, 20, 24, 1.35f, mode, false);
        load(initialChapter, initialOffset, -1, 0);
    }

    private TextView info() {
        return Ui.text(getContext(), "", 11, Ui.MUTED);
    }

    private void composeBars() {
        footer.removeAllViews();
        while (header.getChildCount() > 2) header.removeViewAt(2);
        LinearLayout bar;
        if (isScrolling()) {
            footer.setVisibility(GONE);
            bar = header;
        } else {
            footer.setVisibility(VISIBLE);
            bar = footer;
            bar.addView(pageCount);
            Ui.gap(bar, 12);
        }
        bar.addView(percentage);
        if (!isScrolling()) bar.addView(new View(getContext()), Ui.weight());
        Ui.gap(bar, 12);
        bar.addView(clock);
        Ui.gap(bar, 6);
        bar.addView(battery, dp(19), dp(10));
    }

    private boolean isScrolling() { return mode == ReadingSettings.Flip.SCROLL; }

    public void applyStyle(int background, int foreground, Typeface typeface, float size,
                           int marginDp, float spacing, ReadingSettings.Flip flip, boolean leftNext) {
        boolean wasScroll = isScrolling();
        boolean newPaper = background != paper || getBackground() == null;
        paper = background;
        ink = foreground;
        font = typeface;
        sizeSp = size;
        side = dp(marginDp);
        lineSpacing = spacing;
        mode = flip;
        singleHand = leftNext;
        applying = true;
        if (wasScroll != isScrolling()) {
            composeBars();
            pages.setVisibility(isScrolling() ? GONE : VISIBLE);
            scroll.setVisibility(isScrolling() ? VISIBLE : GONE);
        }
        if (newPaper && texture == null) setBackgroundColor(paper);
        int muted = Color.argb(155, Color.red(ink), Color.green(ink), Color.blue(ink));
        heading.setTextColor(muted);
        back.setTextColor(muted);
        pageCount.setTextColor(muted);
        percentage.setTextColor(muted);
        clock.setTextColor(muted);
        battery.tint(muted);
        header.setPadding(side, 0, side, 0);
        header.setTouchDelegate(new TouchDelegate(new Rect(side, 0, side + dp(48), dp(28)), back));
        footer.setPadding(side, 0, side, 0);
        retry.setTextColor(foreground);
        loading.setIndeterminateTintList(ColorStateList.valueOf(foreground));
        pages.style(paper, ink, font, sizeSp, side, lineSpacing, mode, doubleColumn);
        scroll.style(ink, font, sizeSp, side, lineSpacing);
        if (wasScroll != isScrolling() && displayed >= 0) {
            if (isScrolling()) {
                scroll.show(displayed, sectionText, anchor);
            } else {
                scroll.clear();
                pages.show(sectionText, anchor, 0);
            }
        }
        applying = false;
        if (displayed >= 0) report();
    }

    public void setPaperTexture(PaperTexture texture) {
        if (this.texture == texture) return;
        this.texture = texture;
        updatePaper();
        pages.setPaperTexture(texture);
    }

    private void updatePaper() {
        if (texture == null) setBackgroundColor(paper);
        else setBackground(texture.drawable());
    }

    public void setDoubleColumn(boolean enabled) {
        if (doubleColumn == enabled) return;
        doubleColumn = enabled;
        pages.style(paper, ink, font, sizeSp, side, lineSpacing, mode, enabled);
    }

    public int navigationChapter() { return targetChapter; }

    public void goToChapter(int chapter) { goToPosition(chapter, 0f); }

    /** Moves the reading view to one exact original-text offset without touching read-aloud state. */
    public void goToOffset(int chapter, int offset) {
        if (closed || chapter < 0 || chapter >= book.chapterCount()) return;
        int target = Math.max(0, offset);
        if (chapter == displayed && !pendingRead) {
            anchor = Math.min(target, sectionText.length());
            atBookEnd = displayed == book.chapterCount() - 1 && anchor == sectionText.length();
            if (isScrolling()) scroll.show(chapter, sectionText, anchor);
            else pages.seek(anchor);
            report();
        } else {
            load(chapter, target, -1, 0);
        }
    }

    /** Returns the currently visible chapter and first-line offset on the main thread. */
    public VisiblePosition visiblePosition() {
        if (closed || displayed < 0 || pendingRead || applying) return null;
        int offset;
        if (isScrolling()) {
            offset = Math.max(0, Math.min(anchor, sectionText.length()));
        } else {
            if (!pages.hasLayout()) return null;
            offset = Math.max(0, Math.min(pages.position(), sectionText.length()));
        }
        SpeechSegmenter.Segment segment = SpeechSegmenter.firstAtOrAfter(
                sectionText, offset, SpeechSegmenter.DEFAULT_MAX_LENGTH);
        return new VisiblePosition(displayed, offset, segment == null ? "" : segment.text);
    }

    public void goToPosition(int chapter, float fraction) {
        if (closed || chapter < 0 || chapter >= book.chapterCount()) return;
        float target = Math.max(0f, Math.min(1f, fraction));
        if (chapter == displayed && !pendingRead) {
            anchor = Math.round(target * sectionText.length());
            atBookEnd = target == 1f && displayed == book.chapterCount() - 1;
            if (isScrolling()) scroll.show(chapter, sectionText, anchor);
            else pages.seek(anchor);
            report();
        } else {
            load(chapter, 0, target, 0);
        }
    }

    public boolean turnPage(int direction) {
        if (closed || direction == 0) return false;
        if (pendingRead) return true;
        if (displayed < 0) return false;
        int step = direction < 0 ? -1 : 1;
        if (isScrolling()) {
            if (scroll.canScrollVertically(step)) {
                int dy = Math.max(1, scroll.getHeight() - dp(20));
                scroll.smoothScrollBy(0, step * dy);
                return true;
            }
            if (scroll.atBookEdge(step)) return false;
        } else if (pages.turn(step)) {
            anchor = pages.position();
            flushPosition();
            return true;
        }
        int next = displayed + step;
        if (next < 0 || next >= book.chapterCount()) return false;
        load(next, step > 0 ? 0 : Integer.MAX_VALUE, -1, step);
        return true;
    }

    private void load(int chapter, int offset, float fraction, int step) {
        if (closed || book.chapterCount() == 0) return;
        final int target = Math.max(0, Math.min(chapter, book.chapterCount() - 1));
        final int request = ++requestNumber;
        targetChapter = target;
        pendingRead = true;
        if (task != null) task.cancel(true);
        flushPosition();
        loading.setVisibility(displayed < 0 ? VISIBLE : GONE);
        retry.setVisibility(GONE);
        task = loader.submit(() -> {
            try {
                String text = book.readChapter(target);
                main.post(() -> {
                    if (closed || request != requestNumber) return;
                    pendingRead = false;
                    flushPosition();
                    displayed = targetChapter = target;
                    sectionText = styledText(book, target, text);
                    anchor = fraction >= 0f ? Math.round(fraction * text.length())
                            : Math.max(0, Math.min(offset, text.length()));
                    atBookEnd = target == book.chapterCount() - 1 && anchor == text.length();
                    heading.setText(book.chapterTitle(target));
                    applying = true;
                    if (isScrolling()) scroll.show(target, sectionText, anchor);
                    else pages.show(sectionText, anchor, step);
                    applying = false;
                    loading.setVisibility(GONE);
                    listener.onChapterChanged(target);
                    report();
                    flushPosition();
                });
            } catch (IOException ex) {
                main.post(() -> {
                    if (closed || request != requestNumber) return;
                    pendingRead = false;
                    loading.setVisibility(GONE);
                    if (displayed < 0) {
                        retry.setVisibility(VISIBLE);
                        retry.setOnClickListener(v -> load(target, offset, fraction, step));
                    } else targetChapter = displayed;
                    listener.onReadError("无法读取本节，请重试。");
                });
            }
        });
    }

    static CharSequence styledText(Book book, int chapter, String text) {
        int end = text.indexOf('\n');
        if (end < 0) end = text.length();
        String title = book.chapterTitle(chapter).replace('　', ' ').trim();
        if (title.isEmpty() || !title.equals(text.substring(0, end).replace('　', ' ').trim())) return text;
        SpannableString styled = new SpannableString(text);
        styled.setSpan(new StyleSpan(Typeface.BOLD), 0, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        styled.setSpan(new RelativeSizeSpan(1.16f), 0, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return styled;
    }

    private void onScrollPosition(int chapter, CharSequence text, int offset, boolean atEnd) {
        if (closed || applying || pendingRead || !isScrolling()) return;
        if (displayed != chapter) {
            flushPosition();
            displayed = targetChapter = chapter;
            sectionText = text;
            heading.setText(book.chapterTitle(chapter));
            listener.onChapterChanged(chapter);
        }
        anchor = offset;
        atBookEnd = atEnd;
        report();
    }

    private void report() {
        if (closed || displayed < 0) return;
        float fraction = sectionText.length() == 0 ? 0 : anchor / (float) sectionText.length();
        boolean finished = isScrolling() ? atBookEnd : pages.hasLayout()
                && displayed == book.chapterCount() - 1 && pages.pageIndex() == pages.pageCount() - 1;
        int progressChapter = displayed;
        if (finished) {
            progressChapter = book.chapterCount() - 1;
            fraction = 1f;
        }
        if (!isScrolling()) pageCount.setText((pages.pageIndex() + 1) + "/" + pages.pageCount());
        float progress = book.bookProgress(progressChapter, fraction);
        percentage.setText(String.format(Locale.getDefault(), "%.1f%%", progress * 100f));
        listener.onBookProgress(progress);
        if (!saveScheduled) {
            saveScheduled = true;
            main.postDelayed(save, 350);
        }
    }

    public void flushPosition() {
        main.removeCallbacks(save);
        saveScheduled = false;
        if (!closed && displayed >= 0) listener.onPosition(displayed, anchor);
    }

    public void close() {
        if (closed) return;
        flushPosition();
        closed = true;
        if (task != null) task.cancel(true);
        loader.shutdownNow();
        pages.stopAnimation();
        scroll.close();
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        if (retry.getVisibility() == VISIBLE) return super.dispatchTouchEvent(event);
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            float x = event.getX() - getPaddingLeft();
            float y = event.getY() - getPaddingTop();
            onBackButton = x >= side && x < side + dp(48) && y >= 0 && y < header.getHeight();
            touchCandidate = true;
            dragMoved = multiplePointers = stoppedFling = false;
            startX = event.getX();
            startY = event.getY();
        }
        if (onBackButton) return super.dispatchTouchEvent(event);
        if (action == MotionEvent.ACTION_POINTER_DOWN) multiplePointers = true;
        float dx = event.getX() - startX, dy = event.getY() - startY;
        if (dx * dx + dy * dy > touchSlop * touchSlop) dragMoved = true;
        if (isScrolling()) {
            super.dispatchTouchEvent(event);
            if (action == MotionEvent.ACTION_DOWN) stoppedFling = scroll.caughtFling();
        }
        if (action == MotionEvent.ACTION_CANCEL) touchCandidate = false;
        if (action == MotionEvent.ACTION_UP && touchCandidate && !multiplePointers && !stoppedFling) {
            boolean quick = event.getEventTime() - event.getDownTime() < ViewConfiguration.getLongPressTimeout();
            if (!dragMoved && quick) {
                float x = event.getX() / Math.max(1, getWidth());
                if (x < 0.3f) turnPage(singleHand ? 1 : -1);
                else if (x > 0.7f) turnPage(1);
                else performClick();
            } else if (!isScrolling() && Math.abs(dx) > Math.max(dp(26), touchSlop * 2)
                    && Math.abs(dx) > Math.abs(dy) * 1.25f) {
                turnPage(dx < 0 ? 1 : -1);
            }
        }
        return true;
    }

    @Override public boolean performClick() {
        super.performClick();
        if (!closed) listener.onPageTapped();
        return true;
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        Intent status = getContext().registerReceiver(batteryChanges, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        receiverRegistered = true;
        if (status != null) updateBattery(status);
    }

    @Override protected void onDetachedFromWindow() {
        if (receiverRegistered) {
            getContext().unregisterReceiver(batteryChanges);
            receiverRegistered = false;
        }
        super.onDetachedFromWindow();
    }

    private void updateBattery(Intent status) {
        int scale = status.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
        int level = status.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        battery.setLevel(scale > 0 && level >= 0 ? Math.round(100f * level / scale) : -1);
    }

    private int dp(int v) { return Ui.dp(getContext(), v); }
    private static final class BatteryIcon extends View {
        private final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int level = -1;
        BatteryIcon(Context context) { super(context); }
        void tint(int color) { pen.setColor(color); invalidate(); }
        void setLevel(int value) {
            level = value;
            setContentDescription(value < 0 ? null : "电量 " + value + "%");
            invalidate();
        }
        @Override protected void onDraw(Canvas canvas) {
            int w = getWidth(), h = getHeight();
            float stroke = Math.max(1f, h / 10f);
            pen.setStyle(Paint.Style.STROKE); pen.setStrokeWidth(stroke);
            canvas.drawRoundRect(stroke, stroke, w - 3 * stroke, h - stroke, 2 * stroke, 2 * stroke, pen);
            pen.setStyle(Paint.Style.FILL);
            canvas.drawRect(w - 2 * stroke, h * .32f, w, h * .68f, pen);
            if (level > 0) {
                float x = (w - 7 * stroke) * Math.min(level, 100) / 100f;
                canvas.drawRect(3 * stroke, 3 * stroke, 3 * stroke + x, h - 3 * stroke, pen);
            }
        }
    }
}
