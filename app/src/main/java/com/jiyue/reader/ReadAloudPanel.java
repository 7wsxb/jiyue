package com.jiyue.reader;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Centered overlay for starting, controlling and inspecting the read-aloud session. */
final class ReadAloudPanel extends FrameLayout {
    interface Actions {
        void dismiss();
        void startFromPage();
        void continueBookmark();
        void toggle();
        void previous();
        void next();
        void jump();
        void stop();
        void speed(float value);
        void installVoice();
        void retryVoice();
        void retry();
        void selectVoice(ReadingVoice voice);
        void previewVoice(ReadingVoice voice, Runnable finished);
        void stopPreview();
    }

    private static final String[] SPEED_LABELS = {"0.75×", "1.0×", "1.25×", "1.5×", "2.0×"};
    private final ReadingSettings appearance;
    private final Actions actions;
    private final String bookId, bookTitle;
    private final LinearLayout card;
    private final FrameLayout safeArea;
    private final VoicePicker voicePicker;

    ReadAloudPanel(Context context, ReadingSettings appearance, Book book, Actions actions) {
        super(context);
        this.appearance = appearance;
        this.actions = actions;
        voicePicker = new VoicePicker(context, appearance, actions);
        this.bookId = book.id;
        this.bookTitle = book.title;
        setClickable(true);

        View backdrop = new View(context);
        backdrop.setContentDescription("收起听书面板");
        backdrop.setBackgroundColor(appearance.dark() ? 0x66000000 : 0x33000000);
        backdrop.setOnClickListener(v -> actions.dismiss());
        addView(backdrop, new LayoutParams(Ui.MATCH, Ui.MATCH));

        safeArea = new FrameLayout(context);
        safeArea.setClickable(false);
        addView(safeArea, new LayoutParams(Ui.MATCH, Ui.MATCH));

        BoundedScrollView scroller = new BoundedScrollView(context);
        scroller.setVerticalScrollBarEnabled(false);
        card = Ui.column(context);
        card.setClickable(true);
        card.setElevation(dp(6));
        Ui.pad(card, 18, 12);
        scroller.addView(card, Ui.MATCH, Ui.WRAP);
        FrameLayout.LayoutParams placement = new FrameLayout.LayoutParams(Ui.MATCH, Ui.WRAP, Gravity.CENTER);
        placement.setMargins(dp(10), dp(10), dp(10), dp(10));
        safeArea.addView(scroller, placement);

    }

    void setSafeInsets(int left, int top, int right, int bottom) {
        safeArea.setPadding(Math.max(0, left), Math.max(0, top),
                Math.max(0, right), Math.max(0, bottom));
    }

    void closeVoicePicker() { voicePicker.close(); }

    @Override protected void onDetachedFromWindow() {
        closeVoicePicker();
        super.onDetachedFromWindow();
    }

    void render(ReadAloudState state, Library.ListenBookmark bookmark, String bookmarkChapterTitle,
                String previewSentence, String visibleChapterTitle, boolean canStart) {
        card.removeAllViews();
        card.setBackground(shape(appearance.background(), 20, 0));
        int ink = appearance.panelText();
        int muted = appearance.panelInk(205);
        boolean same = state.isFor(bookId);
        boolean otherActive = !state.bookId.isEmpty() && !same
                && (state.phase == ReadAloudState.Phase.PREPARING
                || state.phase == ReadAloudState.Phase.PLAYING
                || state.phase == ReadAloudState.Phase.PAUSED);

        LinearLayout header = Ui.row(getContext());
        header.setMinimumHeight(dp(48));
        TextView title = label(bookTitle, 18, ink);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        title.setSingleLine();
        title.setEllipsize(TextUtils.TruncateAt.END);
        header.addView(title, Ui.weight());
        Button closeButton = button("×", 24, Color.TRANSPARENT, muted, actions::dismiss);
        closeButton.setContentDescription("收起听书面板");
        header.addView(closeButton, dp(44), dp(44));
        card.addView(header, Ui.MATCH, Ui.WRAP);

        String voice = ReadAloudPreferences.selectedVoice(getContext()).label();
        Button choose = button("音色　" + voice, 14, fill(), ink, voicePicker::show);
        choose.setContentDescription("选择音色，当前为" + voice);
        choose.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        choose.setEllipsize(TextUtils.TruncateAt.END);
        Ui.pad(choose, 12, 0);
        Drawable next = getContext().getDrawable(R.drawable.sheet_next).mutate();
        next.setTint(muted);
        choose.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, next, null);
        card.addView(choose, Ui.MATCH, dp(48));
        Ui.gap(card, 8);

        if (otherActive) {
            card.addView(label("正在听《" + state.bookTitle + "》", 13, accentColor()));
            card.addView(label("开始本书会结束当前听书，并保存原书进度。", 12, muted));
            Ui.gap(card, 8);
        }

        if (same) renderSession(state, ink, muted, canStart);
        else renderIdle(bookmark, bookmarkChapterTitle, previewSentence, visibleChapterTitle,
                canStart, ink, muted);
    }

    private void renderSession(ReadAloudState state, int ink, int muted, boolean canStart) {
        String status;
        switch (state.phase) {
            case PREPARING: status = "正在准备听书…"; break;
            case PLAYING: status = "正在朗读"; break;
            case PAUSED: status = "已暂停"; break;
            case ERROR: status = state.voiceMissing ? "缺少离线音色" : "听书中断"; break;
            case FINISHED: status = "已听完"; break;
            default: status = ""; break;
        }
        LinearLayout statusRow = Ui.row(getContext());
        statusRow.setMinimumHeight(dp(36));
        statusRow.addView(label(status, 15, ink), Ui.weight());
        if (state.chapterCount > 0) {
            statusRow.addView(label((state.chapter + 1) + " / " + state.chapterCount, 12, muted));
        }
        card.addView(statusRow, Ui.MATCH, Ui.WRAP);

        if (!state.chapterTitle.isEmpty() && state.phase != ReadAloudState.Phase.FINISHED) {
            TextView chapter = label(state.chapterTitle, 14, muted);
            chapter.setSingleLine();
            chapter.setEllipsize(TextUtils.TruncateAt.END);
            card.addView(chapter, Ui.MATCH, Ui.WRAP);
        }
        if (state.phase == ReadAloudState.Phase.ERROR) {
            TextView message = label(state.message, 14, ink);
            message.setLineSpacing(dp(2), 1f);
            Ui.gap(card, 6);
            card.addView(message, Ui.MATCH, Ui.WRAP);
            if (state.voiceMissing) {
                card.addView(label("可点上方「音色」选择内置声音，或为系统引擎安装中文语音数据。",
                        12, muted));
                Ui.gap(card, 8);
                LinearLayout voice = Ui.row(getContext());
                voice.addView(button("安装语音数据", 14, fill(), ink, actions::installVoice), weight(48));
                Ui.gap(voice, 8);
                voice.addView(button("重新检测", 14, fill(), ink, actions::retryVoice), weight(48));
                card.addView(voice, Ui.MATCH, Ui.WRAP);
            } else {
                Ui.gap(card, 8);
                LinearLayout retryRow = Ui.row(getContext());
                retryRow.addView(button("重试", 14, accentFill(), accentInk(), actions::retry), weight(48));
                Ui.gap(retryRow, 8);
                retryRow.addView(button("结束听书", 14, fill(), ink, actions::stop), weight(48));
                card.addView(retryRow, Ui.MATCH, Ui.WRAP);
            }
        } else if (state.phase == ReadAloudState.Phase.FINISHED) {
            card.addView(label("全书已听完。可以从当前页重新开始听。", 13, muted));
            Ui.gap(card, 8);
            Button start = button("从当前页听", 14, accentFill(), accentInk(), actions::startFromPage);
            start.setEnabled(canStart);
            start.setAlpha(canStart ? 1f : .38f);
            card.addView(start, Ui.MATCH, dp(48));
            if (!canStart) card.addView(label("正文尚未完成排版，请稍后再试。", 12, muted), Ui.MATCH, Ui.WRAP);
            return;
        } else {
            if (!state.sentence.isEmpty()) {
                TextView sentence = label("「" + state.sentence + "」", 14, muted);
                sentence.setMaxLines(3);
                sentence.setEllipsize(TextUtils.TruncateAt.END);
                sentence.setLineSpacing(dp(2), 1f);
                Ui.gap(card, 6);
                card.addView(sentence, Ui.MATCH, Ui.WRAP);
            }
            Ui.gap(card, 10);
            LinearLayout primary = Ui.row(getContext());
            String actionLabel = state.phase == ReadAloudState.Phase.PAUSED ? "继续" : "暂停";
            primary.addView(button(actionLabel, 15, accentFill(), accentInk(), actions::toggle),
                    new LinearLayout.LayoutParams(0, dp(48), 2f));
            Ui.gap(primary, 8);
            primary.addView(button("结束听书", 14, fill(), ink, actions::stop),
                    new LinearLayout.LayoutParams(0, dp(48), 1f));
            card.addView(primary, Ui.MATCH, Ui.WRAP);
            Ui.gap(card, 8);
            speedRow(state.speed, ink);
            Ui.gap(card, 8);
            card.addView(navRow(state, ink), Ui.MATCH, Ui.WRAP);
            return;
        }
        if (state.phase == ReadAloudState.Phase.ERROR && !state.voiceMissing) return;
        if (state.voiceMissing) {
            Ui.gap(card, 8);
            card.addView(button("结束听书", 14, fill(), ink, actions::stop), Ui.MATCH, dp(48));
            return;
        }
        // Only the active playback states reach here.
        Ui.gap(card, 8);
        card.addView(navRow(state, ink), Ui.MATCH, Ui.WRAP);
    }

    private LinearLayout navRow(ReadAloudState state, int ink) {
        LinearLayout row = Ui.row(getContext());
        boolean hasPrevious = state.chapter > 0;
        boolean hasNext = state.chapterCount > 0 && state.chapter + 1 < state.chapterCount;
        Button previous = button("上一章", 14, fill(), ink, actions::previous);
        previous.setEnabled(hasPrevious);
        previous.setAlpha(hasPrevious ? 1f : .38f);
        row.addView(previous, weight(44));
        Ui.gap(row, 6);
        Button jump = button("跳到朗读处", 14, fill(), ink, actions::jump);
        jump.setEnabled(state.phase != ReadAloudState.Phase.FINISHED
                && state.phase != ReadAloudState.Phase.ERROR);
        jump.setAlpha(jump.isEnabled() ? 1f : .38f);
        row.addView(jump, new LinearLayout.LayoutParams(0, dp(44), 1.5f));
        Ui.gap(row, 6);
        Button next = button("下一章", 14, fill(), ink, actions::next);
        next.setEnabled(hasNext);
        next.setAlpha(hasNext ? 1f : .38f);
        row.addView(next, weight(44));
        return row;
    }

    private void speedRow(float current, int ink) {
        LinearLayout row = Ui.row(getContext());
        row.addView(label("语速", 12, appearance.panelInk(205)));
        Ui.gap(row, 6);
        int selected = -1;
        float best = Float.MAX_VALUE;
        for (int i = 0; i < ReadAloudPreferences.SPEEDS.length; i++) {
            float delta = Math.abs(ReadAloudPreferences.SPEEDS[i] - current);
            if (delta < best) {
                best = delta;
                selected = i;
            }
        }
        for (int i = 0; i < ReadAloudPreferences.SPEEDS.length; i++) {
            final float value = ReadAloudPreferences.SPEEDS[i];
            Button option = button(SPEED_LABELS[i], 13, fill(), ink, () -> actions.speed(value));
            option.setSelected(i == selected);
            if (i == selected) option.setBackground(ripple(shape(fill(), 8, ink)));
            option.setContentDescription(SPEED_LABELS[i] + " 语速");
            row.addView(option, weight(36));
            if (i < ReadAloudPreferences.SPEEDS.length - 1) Ui.gap(row, 4);
        }
        card.addView(row, Ui.MATCH, Ui.WRAP);
    }

    private void renderIdle(Library.ListenBookmark bookmark, String bookmarkChapterTitle,
                            String previewSentence, String visibleChapterTitle, boolean canStart,
                            int ink, int muted) {
        boolean finished = bookmark != null && bookmark.finished;
        boolean hasBookmark = bookmark != null && !finished;
        if (visibleChapterTitle != null && !visibleChapterTitle.isEmpty()) {
            card.addView(label("阅读位置 · " + visibleChapterTitle, 13, muted), Ui.MATCH, Ui.WRAP);
        }
        Ui.gap(card, 6);
        if (hasBookmark) {
            String title = bookmarkChapterTitle == null || bookmarkChapterTitle.isEmpty()
                    ? "第 " + (bookmark.chapter + 1) + " 节" : bookmarkChapterTitle;
            card.addView(label("继续听 · " + title, 14, ink), Ui.MATCH, Ui.WRAP);
            Ui.gap(card, 8);
            LinearLayout actionsRow = Ui.row(getContext());
            actionsRow.addView(button("继续听", 15, accentFill(), accentInk(), actions::continueBookmark),
                    new LinearLayout.LayoutParams(0, dp(48), 1.4f));
            Ui.gap(actionsRow, 8);
            Button start = button("从当前页听", 14, fill(), ink, actions::startFromPage);
            start.setEnabled(canStart);
            start.setAlpha(canStart ? 1f : .38f);
            actionsRow.addView(start, new LinearLayout.LayoutParams(0, dp(48), 1f));
            card.addView(actionsRow, Ui.MATCH, Ui.WRAP);
        } else if (finished) {
            card.addView(label("已听完", 15, ink), Ui.MATCH, Ui.WRAP);
            card.addView(label("已听完，仍可从当前页重新开始。", 12, muted), Ui.MATCH, Ui.WRAP);
            Ui.gap(card, 8);
            Button start = button("从当前页听", 15, accentFill(), accentInk(), actions::startFromPage);
            start.setEnabled(canStart);
            start.setAlpha(canStart ? 1f : .38f);
            card.addView(start, Ui.MATCH, dp(48));
        } else {
            Button start = button("从当前页听", 15, accentFill(), accentInk(), actions::startFromPage);
            start.setEnabled(canStart);
            start.setAlpha(canStart ? 1f : .38f);
            card.addView(start, Ui.MATCH, dp(48));
        }
        Ui.gap(card, 8);
        if (!canStart) {
            card.addView(label("正文尚未完成排版，请稍后再试。", 12, muted), Ui.MATCH, Ui.WRAP);
        } else {
            String preview = previewSentence == null ? "" : previewSentence;
            TextView line = label(preview.isEmpty() ? "将从当前页开始朗读。" : "起听句：" + preview,
                    13, muted);
            line.setMaxLines(3);
            line.setEllipsize(TextUtils.TruncateAt.END);
            line.setLineSpacing(dp(2), 1f);
            card.addView(line, Ui.MATCH, Ui.WRAP);
        }
        card.addView(label("合上面板或锁屏后会继续播放。", 12, muted), Ui.MATCH, Ui.WRAP);
    }

    private int accentColor() { return Ui.accent(appearance); }
    private int accentFill() { return Ui.accent(appearance); }
    private int accentInk() { return appearance.dark() ? 0xFF142821 : Color.WHITE; }
    private int fill() { return appearance.panelInk(24); }

    private Button button(String text, int sp, int background, int ink, Runnable action) {
        Button button = new Button(getContext(), null, android.R.attr.borderlessButtonStyle);
        button.setAllCaps(false);
        button.setText(text);
        button.setTextSize(sp);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(dp(36));
        button.setMinimumHeight(0);
        button.setSingleLine(true);
        button.setGravity(Gravity.CENTER);
        button.setTextColor(ink);
        button.setStateListAnimator(null);
        button.setBackgroundTintList(null);
        button.setBackground(ripple(shape(background, 10, 0)));
        button.setOnClickListener(v -> action.run());
        return button;
    }

    private TextView label(String text, int sp, int color) {
        TextView view = Ui.text(getContext(), text, sp, color);
        view.setGravity(Gravity.CENTER_VERTICAL);
        return view;
    }

    private GradientDrawable shape(int color, int radius, int stroke) {
        GradientDrawable drawable = Ui.surface(getContext(), color, radius);
        if (stroke != 0) drawable.setStroke(dp(1), stroke);
        return drawable;
    }

    private RippleDrawable ripple(GradientDrawable drawable) {
        return new RippleDrawable(ColorStateList.valueOf(0x24888888), drawable, null);
    }

    private LinearLayout.LayoutParams weight(int heightDp) {
        return new LinearLayout.LayoutParams(0, dp(heightDp), 1);
    }

    private int dp(int value) { return Ui.dp(getContext(), value); }

    private static final class BoundedScrollView extends ScrollView {
        BoundedScrollView(Context context) { super(context); }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            int maximum = (int) (getResources().getDisplayMetrics().heightPixels * 0.78f);
            int mode = MeasureSpec.getMode(heightSpec);
            int limit = mode == MeasureSpec.UNSPECIFIED ? maximum
                    : Math.min(MeasureSpec.getSize(heightSpec), maximum);
            super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST));
        }
    }
}
