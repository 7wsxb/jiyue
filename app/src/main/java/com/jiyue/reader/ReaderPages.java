package com.jiyue.reader;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.text.LineBreaker;
import android.os.Bundle;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.util.TypedValue;
import android.view.View;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.animation.DecelerateInterpolator;

import java.util.Arrays;

/** Uses one line layout per section and draws complete lines in one or two columns. */
final class ReaderPages extends View {
    interface Actions {
        void menu();
        boolean turn(int direction);
        void pagesChanged();
    }

    private final Actions actions;
    private final ReaderHighlight highlight;
    private final Paint decoration = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path fold = new Path();
    private CharSequence content = "";
    private Typeface font = Typeface.DEFAULT;
    private float size = 20;
    private float spacing = 1.35f;
    private int margin;
    private int paper = Color.WHITE;
    private PaperTexture texture;
    private int ink = Color.BLACK;
    private boolean doubleColumn;
    private int anchor;
    private int chapter = -1;
    private int current;
    private Sheet layout;
    private int oldPage;
    private Sheet oldLayout;
    private ValueAnimator animator;
    private float transition = 1f;
    private int direction;
    private ReadingSettings.Flip mode = ReadingSettings.Flip.COVER;

    ReaderPages(Context context, ReaderHighlight highlight, Actions actions) {
        super(context);
        this.actions = actions;
        this.highlight = highlight;
        setClickable(true);
        setFocusable(true);
        setOnClickListener(v -> actions.menu());
    }

    void style(int background, int foreground, Typeface typeface, float sizeSp, int marginPx,
               float lineSpacing, ReadingSettings.Flip flip, boolean twoColumns) {
        boolean changed = typeface != font || size != sizeSp || margin != marginPx
                || spacing != lineSpacing || doubleColumn != twoColumns;
        if (mode != flip || changed) stopAnimation();
        paper = background;
        ink = foreground;
        font = typeface;
        size = sizeSp;
        margin = marginPx;
        spacing = lineSpacing;
        mode = flip;
        doubleColumn = twoColumns;
        if (changed) rebuild();
        if (layout != null) layout.text.getPaint().setColor(ink);
        invalidate();
    }

    void show(int chapter, CharSequence text, int offset, int step) {
        Sheet previous = layout;
        int previousPage = current;
        this.chapter = chapter;
        content = text;
        anchor = Math.max(0, Math.min(offset, text.length()));
        rebuild();
        animate(previous, previousPage, step);
        sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED);
    }

    boolean turn(int step) {
        if (layout == null) return false;
        int next = current + step;
        if (next < 0 || next >= pageCount()) return false;
        int prev = current;
        current = next;
        anchor = layout.offset(current);
        animate(layout, prev, step);
        actions.pagesChanged();
        sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED);
        return true;
    }

    void seek(int offset) {
        stopAnimation();
        anchor = Math.max(0, Math.min(offset, content.length()));
        if (layout != null) current = layout.pageFor(anchor);
        invalidate();
        actions.pagesChanged();
        sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED);
    }

    int position() { return anchor; }
    int pageStart() { return layout.offset(current); }
    boolean hasLayout() { return layout != null; }
    boolean shows(int offset) { return layout != null && layout.pageFor(offset) == current; }
    int pageIndex() { return current; }
    int pageCount() { return layout == null ? 1 : layout.count(); }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        rebuild();
    }

    private void rebuild() {
        stopAnimation();
        int width = getWidth();
        int height = getHeight() - 2 * verticalInset();
        if (width <= 0 || height <= 0) {
            layout = null;
            return;
        }
        int inset = Math.min(margin, width / 4);
        int gap = Math.min(Ui.dp(getContext(), 24), width / 8);
        int columns = doubleColumn ? 2 : 1;
        int columnWidth = Math.max(1, (width - 2 * inset - (columns - 1) * gap) / columns);
        TextPaint paint = new TextPaint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        paint.density = getResources().getDisplayMetrics().density;
        paint.setTypeface(font);
        paint.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, size,
                getResources().getDisplayMetrics()));
        paint.setColor(ink);
        StaticLayout lines = StaticLayout.Builder.obtain(content, 0, content.length(), paint, columnWidth)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL).setIncludePad(false)
                .setBreakStrategy(LineBreaker.BREAK_STRATEGY_SIMPLE).setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
                .setLineSpacing(0, spacing).build();
        layout = new Sheet(chapter, lines, height, inset, gap, columns);
        current = layout.pageFor(anchor);
        invalidate();
        actions.pagesChanged();
    }

    private int verticalInset() { return Ui.dp(getContext(), 6); }

    private static final class Sheet {
        final StaticLayout text;
        final int[] firstLine;
        final int chapter, left, gap, columns;

        Sheet(int chapter, StaticLayout text, int height, int left, int gap, int columns) {
            this.chapter = chapter;
            this.text = text;
            this.left = left;
            this.gap = gap;
            this.columns = columns;
            int limit = text.getLineCount();
            if (limit > 1 && text.getLineStart(limit - 1) == text.getText().length()) limit--;
            int[] starts = new int[limit + 1];
            int pages = 0, line = 0;
            while (line < limit) {
                starts[pages++] = line;
                int bottom = text.getLineTop(line) + height;
                line++;
                while (line < limit && text.getLineBottom(line) <= bottom) line++;
            }
            starts[pages] = limit;
            firstLine = Arrays.copyOf(starts, pages + 1);
        }

        int count() { return (firstLine.length - 1 + columns - 1) / columns; }
        int offset(int page) { return text.getLineStart(firstLine[page * columns]); }
        int pageFor(int offset) {
            int line = text.getLineForOffset(offset);
            int index = Arrays.binarySearch(firstLine, line);
            if (index < 0) index = -index - 2;
            return Math.max(0, Math.min(count() - 1, index / columns));
        }
    }

    private void animate(Sheet previous, int previousPage, int step) {
        stopAnimation();
        if (step == 0 || previous == null || layout == null || mode == ReadingSettings.Flip.NONE
                || mode == ReadingSettings.Flip.SCROLL || !isShown() || !ValueAnimator.areAnimatorsEnabled()) {
            invalidate();
            return;
        }
        oldLayout = previous;
        oldPage = previousPage;
        direction = step;
        transition = 0f;
        animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(mode == ReadingSettings.Flip.CURL ? 300 : 220);
        animator.setInterpolator(new DecelerateInterpolator());
        animator.addUpdateListener(a -> {
            transition = (float) a.getAnimatedValue();
            if (transition >= 1f) oldLayout = null;
            invalidate();
        });
        animator.start();
    }

    void stopAnimation() {
        if (animator != null) animator.cancel();
        animator = null;
        oldLayout = null;
        transition = 1f;
    }

    void setPaperTexture(PaperTexture texture) {
        this.texture = texture;
        invalidate();
    }

    private void drawPaper(Canvas canvas) {
        if (texture == null) canvas.drawColor(paper);
        else texture.draw(canvas, getWidth(), getHeight());
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (layout == null) { drawPaper(canvas); return; }
        if (oldLayout == null) {
            drawSheet(canvas, layout, current, 0);
            return;
        }
        int w = getWidth(), h = getHeight();
        float x = w * transition;
        if (mode == ReadingSettings.Flip.SLIDE) {
            drawSheet(canvas, oldLayout, oldPage, -direction * x);
            drawSheet(canvas, layout, current, direction * (w - x));
        } else if (mode == ReadingSettings.Flip.CURL) {
            // The departing corner folds diagonally, revealing the stationary sheet underneath.
            Sheet under = direction > 0 ? layout : oldLayout;
            Sheet over = direction > 0 ? oldLayout : layout;
            drawSheet(canvas, under, direction > 0 ? current : oldPage, 0);
            float progress = direction > 0 ? transition : (1f - transition);
            float tip = (w + h * .2f) * (1f - progress) - h * .2f;
            float top = Math.min(w, tip + h * .2f);
            float edge = Math.min(w * .13f, (float) Math.sin(progress * Math.PI) * w * .13f);
            fold.reset(); fold.moveTo(0, 0); fold.lineTo(top, 0);
            fold.lineTo(tip, h); fold.lineTo(0, h); fold.close();
            canvas.save(); canvas.clipPath(fold);
            drawSheet(canvas, over, direction > 0 ? oldPage : current, 0);
            canvas.restore();
            fold.reset(); fold.moveTo(top, 0); fold.lineTo(top + edge, 0);
            fold.lineTo(tip + edge * .3f, h); fold.lineTo(tip, h); fold.close();
            decoration.setColor(darken(paper));
            canvas.drawPath(fold, decoration);
        } else {
            float edge;
            if (direction > 0) {
                drawSheet(canvas, layout, current, 0);
                drawSheet(canvas, oldLayout, oldPage, -x);
                edge = w - x;
            } else {
                drawSheet(canvas, oldLayout, oldPage, 0);
                drawSheet(canvas, layout, current, x - w);
                edge = x;
            }
            decoration.setColor(0x22000000);
            canvas.drawRect(edge, 0, edge + Ui.dp(getContext(), 3), h, decoration);
        }
    }

    private static int darken(int color) {
        return Color.rgb(Color.red(color) * 82 / 100, Color.green(color) * 82 / 100,
                Color.blue(color) * 82 / 100);
    }

    private void drawSheet(Canvas canvas, Sheet sheet, int page, float dx) {
        canvas.save();
        canvas.translate(dx, 0);
        canvas.clipRect(0, 0, getWidth(), getHeight());
        drawPaper(canvas);
        for (int i = 0; i < sheet.columns; i++) {
            int col = page * sheet.columns + i;
            if (col + 1 >= sheet.firstLine.length) break;
            int x = sheet.left + i * (sheet.text.getWidth() + sheet.gap);
            int startY = sheet.text.getLineTop(sheet.firstLine[col]);
            int endY = sheet.text.getLineTop(sheet.firstLine[col + 1]);
            canvas.save();
            canvas.translate(x, verticalInset());
            canvas.clipRect(0, 0, sheet.text.getWidth(), endY - startY);
            canvas.translate(0, -startY);
            sheet.text.draw(canvas);
            highlight.draw(canvas, sheet.chapter, sheet.text);
            canvas.restore();
        }
        canvas.restore();
    }

    @Override public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        if (layout != null) {
            int end = current + 1 < pageCount() ? layout.offset(current + 1) : content.length();
            info.setText(content.subSequence(layout.offset(current), end));
        }
        info.addAction(new AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, "开关阅读菜单"));
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD);
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
        info.setScrollable(true);
    }

    @Override public boolean performAccessibilityAction(int action, Bundle args) {
        if (action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD || action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) {
            return actions.turn(action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD ? 1 : -1);
        }
        return super.performAccessibilityAction(action, args);
    }
}
