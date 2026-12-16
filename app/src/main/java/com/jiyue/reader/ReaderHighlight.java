package com.jiyue.reader;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.Build;
import android.text.Layout;

/** Draws over the existing text layout, in its local coordinates. Never changes line breaks. */
final class ReaderHighlight {
    private final Paint paint = new Paint();
    private final Path selection = new Path();
    private ReadAloudState state;

    ReaderHighlight() {
        setColor(ReadingSettings.Paper.WHITE.highlight);
    }

    void setColor(int color) {
        paint.setColor(color);
        paint.setAlpha((int) (255 * .15f));
    }

    boolean set(ReadAloudState next) {
        if (next == state) return false;
        state = next;
        return true;
    }

    int chapter() { return state == null ? -1 : state.chapter; }

    void draw(Canvas canvas, int chapter, Layout layout) {
        if (state == null || state.chapter != chapter || !state.matchesSentence(layout.getText())) return;
        int start = state.sentenceStart();
        int end = start + state.sentence.length();
        // Selection follows shaping, bidi runs and spans. Exclude the line spacing and the
        // extra rectangles Android adds from a soft line break to the edge of the column.
        layout.getSelectionPath(start, end, selection);
        canvas.save();
        if (canvas.clipPath(selection)) {
            int last = layout.getLineForOffset(end - 1);
            for (int line = layout.getLineForOffset(start); line <= last; line++) {
                int bottom = Build.VERSION.SDK_INT >= 34 ? layout.getLineBottom(line, false)
                        : Math.min(layout.getLineBottom(line), layout.getLineBaseline(line)
                                + (int) Math.ceil(layout.getPaint().descent()));
                canvas.drawRect(layout.getLineLeft(line), layout.getLineTop(line),
                        layout.getLineRight(line), bottom, paint);
            }
        }
        canvas.restore();
    }
}
