package com.jiyue.reader;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.text.Layout;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.view.Gravity;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.function.Consumer;

/** Cover and transcript occupy the same flexible area, independent of playback controls. */
final class ReadAloudContent extends FrameLayout {
    private final LinearLayout jacket;
    private final ShelfCover cover;
    private final TextView excerpt, note, words;
    private final ScrollView transcript;
    private String displayedText;
    private boolean needsScroll;
    private int displayedOffset = -1, displayedLength, highlightStart;

    ReadAloudContent(Context context) {
        super(context);
        jacket = Ui.column(context);
        jacket.setGravity(Gravity.CENTER);
        addView(jacket, Ui.MATCH, Ui.MATCH);

        FrameLayout frame = new FrameLayout(context) {
            @Override protected void onMeasure(int width, int height) {
                int h = Math.min(dp(200), Math.min(MeasureSpec.getSize(width),
                        Math.max(0, MeasureSpec.getSize(height) - dp(26))));
                LayoutParams size = (LayoutParams) getChildAt(0).getLayoutParams();
                size.height = h;
                size.width = Math.round(h * .75f);
                super.onMeasure(width, height);
            }
        };
        cover = new ShelfCover(context);
        cover.setElevation(dp(9));
        frame.addView(cover, new LayoutParams(dp(138), dp(184), Gravity.CENTER));
        jacket.addView(frame, new LinearLayout.LayoutParams(Ui.MATCH, 0, 1));

        note = Ui.text(context, "", 14, 0xDAFFFFFF);
        note.setGravity(Gravity.CENTER);
        note.setLineSpacing(dp(3), 1f);
        Ui.pad(note, 20, 5);
        jacket.addView(note, Ui.MATCH, Ui.WRAP);
        excerpt = Ui.text(context, "", 14, 0xD9FFFFFF);
        excerpt.setGravity(Gravity.CENTER);
        excerpt.setMinHeight(dp(36));
        excerpt.setMaxLines(2);
        excerpt.setEllipsize(TextUtils.TruncateAt.END);
        excerpt.setBackground(Ui.surface(context, 0x21000000, 8));
        Ui.pad(excerpt, 12, 6);
        LinearLayout.LayoutParams strip = new LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP);
        strip.setMargins(dp(20), 0, dp(20), dp(8));
        jacket.addView(excerpt, strip);

        words = Ui.text(context, "", 18, 0xA8FFFFFF);
        words.setLineSpacing(dp(10), 1);
        words.setPadding(dp(16), dp(18), dp(16), dp(18));
        transcript = new ScrollView(context) {
            @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
                super.onLayout(changed, l, t, r, b);
                Layout layout = words.getLayout();
                if (layout == null || (!changed && !needsScroll)) return;
                needsScroll = false;
                int line = layout.getLineForOffset(highlightStart);
                int target = words.getPaddingTop() + layout.getLineTop(line) - getHeight() * 2 / 5;
                scrollTo(0, Math.max(0, target));
            }
        };
        transcript.setVerticalScrollBarEnabled(false);
        transcript.setVerticalFadingEdgeEnabled(true);
        transcript.setFadingEdgeLength(dp(38));
        transcript.addView(words, Ui.MATCH, Ui.WRAP);
        transcript.setVisibility(GONE);
        addView(transcript, Ui.MATCH, Ui.MATCH);
    }

    void bindBook(Book book, Runnable follow, Consumer<Bitmap> thumbnail) {
        cover.bind(book.id, book.title);
        cover.onThumbnail(thumbnail);
        excerpt.setOnClickListener(v -> follow.run());
    }

    void bind(ReadAloudState state, String message, String preview, boolean following) {
        boolean active = state != null && state.isActive();
        boolean showText = following && active;
        jacket.setVisibility(showText ? GONE : VISIBLE);
        transcript.setVisibility(showText ? VISIBLE : GONE);
        if (!showText) {
            note.setVisibility(message.isEmpty() ? GONE : VISIBLE);
            note.setText(message);
            excerpt.setVisibility(preview.isEmpty() ? GONE : VISIBLE);
            excerpt.setText(preview);
            excerpt.setClickable(active);
            excerpt.setFocusable(active);
            displayedText = null;
            return;
        }
        String text = state.chapterText;
        if (text.isEmpty()) {
            displayedText = null;
            highlightStart = 0;
            words.setText(state.sentence.isEmpty() ? (state.phase == ReadAloudState.Phase.PAUSED
                    ? "继续播放后显示原文" : "正在准备原文…") : state.sentence);
            return;
        }
        int at = Math.min(text.length(), state.sentenceStart());
        if (displayedText == text && displayedOffset == at && displayedLength == state.sentence.length()) return;
        displayedText = text;
        displayedOffset = at;
        displayedLength = state.sentence.length();
        // Bound layout work even for unusually long, unbroken TXT chapters.
        int start = Math.max(0, at - 650);
        int end = Math.min(text.length(), at + displayedLength + 900);
        if (start > 0 && Character.isLowSurrogate(text.charAt(start))) start--;
        if (end < text.length() && Character.isLowSurrogate(text.charAt(end))) end++;
        SpannableString window = new SpannableString(text.substring(start, end));
        highlightStart = at - start;
        if (state.matchesSentence(text)) {
            int until = highlightStart + displayedLength;
            window.setSpan(new ForegroundColorSpan(Color.WHITE), highlightStart, until, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            window.setSpan(new StyleSpan(Typeface.BOLD), highlightStart, until, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        needsScroll = true;
        words.setText(window);
        transcript.requestLayout();
    }

    private int dp(int value) { return Ui.dp(getContext(), value); }
}
