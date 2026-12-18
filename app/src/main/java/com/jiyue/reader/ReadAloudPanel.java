package com.jiyue.reader;

import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import java.util.Locale;

/** Full-screen player. Keep the controls mounted across speech callbacks and scrubbing. */
final class ReadAloudPanel extends FrameLayout {
    interface Actions {
        void dismiss();
        void startFromPage();
        void continueBookmark();
        void toggle();
        void position(int chapter, int offset);
        void shelf();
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

    private static final int MUTED = 0xBFFFFFFF;
    private final ReadingSettings appearance;
    private final Actions actions;
    private final Book book;
    private final VoicePicker voicePicker;
    private final ReadAloudContent content;
    private final LinearLayout tools, repair;
    private final TextView status, stop, chapter, subtitle, speed, follow, jump, seekLabel, voice, shelf;
    private final TextView primaryHint, fromPage;
    private final ImageButton previous, next, play, backSentence, nextSentence;
    private final SeekBar seek;
    private final LinearLayout progress, start;
    private Dialog sheet;
    private ReadAloudState current;
    private boolean following, dragging, dragCancelled;
    private int chapterIndex, dragChapter, pageHeight;
    private Runnable primary;

    ReadAloudPanel(Context context, ReadingSettings appearance, Book book, Actions actions) {
        super(context);
        this.appearance = appearance;
        this.actions = actions;
        this.book = book;
        voicePicker = new VoicePicker(context, appearance, actions);
        setClickable(true);
        int tint = ShelfCover.jacketColor(book.id);
        setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{
                shade(tint, .62f), shade(tint, .87f), shade(tint, .44f), shade(tint, .32f)}));

        ScrollView viewport = new ScrollView(context);
        viewport.setFillViewport(true);
        viewport.setVerticalScrollBarEnabled(false);
        addView(viewport, Ui.MATCH, Ui.MATCH);
        // A ScrollView first measures its child without a height limit. Constrain the
        // weighted center so a long transcript cannot push the controls below the screen.
        LinearLayout page = new LinearLayout(context) {
            @Override protected void onMeasure(int width, int height) {
                super.onMeasure(width, MeasureSpec.makeMeasureSpec(pageHeight, MeasureSpec.EXACTLY));
            }
        };
        page.setOrientation(LinearLayout.VERTICAL);
        viewport.addView(page, Ui.MATCH, Ui.WRAP);

        LinearLayout nav = Ui.row(context);
        Ui.pad(nav, 8, 0);
        ImageButton down = icon(R.drawable.reader_back, "收起听书面板", actions::dismiss, 10);
        down.setRotation(-90);
        LinearLayout.LayoutParams downPosition = new LinearLayout.LayoutParams(dp(44), dp(44));
        downPosition.setMarginEnd(dp(40));
        nav.addView(down, downPosition);
        status = label(13, MUTED);
        nav.addView(status, weight(44));
        stop = button("结束听书", 14, actions::stop);
        nav.addView(stop, dp(84), dp(44));
        page.addView(nav, Ui.MATCH, dp(44));

        LinearLayout heading = Ui.column(context);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        Ui.pad(heading, 16, 0);
        chapter = label(18, 0xF2FFFFFF);
        chapter.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        chapter.setEllipsize(TextUtils.TruncateAt.MARQUEE);
        chapter.setSelected(true);
        Ui.bold(chapter);
        heading.addView(chapter, Ui.MATCH, dp(28));
        subtitle = label(14, MUTED);
        subtitle.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        heading.addView(subtitle, Ui.MATCH, dp(23));
        page.addView(heading, Ui.MATCH, dp(68));

        content = new ReadAloudContent(context);
        content.bindBook(book, () -> setFollowing(true), this::shadeCover);
        page.addView(content, new LinearLayout.LayoutParams(Ui.MATCH, 0, 1));

        repair = Ui.row(context);
        Ui.pad(repair, 16, 0);
        repair.addView(button("安装语音数据", 14, actions::installVoice), weight(44));
        repair.addView(button("重新检测", 14, actions::retryVoice), weight(44));
        page.addView(repair, Ui.MATCH, Ui.WRAP);

        FrameLayout toolSlot = new FrameLayout(context);
        tools = Ui.row(context);
        speed = tool("语速", R.drawable.listen_speed, this::chooseSpeed);
        follow = tool("看原文", R.drawable.listen_text, () -> setFollowing(!following));
        jump = tool("跳到朗读处", R.drawable.listen_jump, actions::jump);
        tools.addView(speed, weight(48));
        tools.addView(follow, weight(48));
        tools.addView(jump, weight(48));
        toolSlot.addView(tools, Ui.MATCH, Ui.MATCH);
        seekLabel = label(16, Color.WHITE);
        seekLabel.setVisibility(GONE);
        toolSlot.addView(seekLabel, Ui.MATCH, Ui.MATCH);
        LinearLayout.LayoutParams toolPosition = new LinearLayout.LayoutParams(Ui.MATCH, dp(48));
        toolPosition.setMargins(dp(16), dp(6), dp(16), dp(8));
        page.addView(toolSlot, toolPosition);

        progress = Ui.row(context);
        Ui.pad(progress, 10, 0);
        backSentence = icon(R.drawable.listen_sentence, "上一句", () -> stepSentence(-1), 10);
        backSentence.setScaleX(-1);
        progress.addView(backSentence, dp(44), dp(44));
        seek = new SeekBar(context);
        seek.setContentDescription("章内听书进度");
        seek.setMax(1000);
        seek.setSplitTrack(false);
        seek.setProgressTintList(ColorStateList.valueOf(Color.WHITE));
        seek.setProgressBackgroundTintList(ColorStateList.valueOf(0x45FFFFFF));
        seek.setThumbTintList(ColorStateList.valueOf(Color.WHITE));
        seek.setOnSeekBarChangeListener(new Scrubber());
        progress.addView(seek, weight(44));
        nextSentence = icon(R.drawable.listen_sentence, "下一句", () -> stepSentence(1), 10);
        progress.addView(nextSentence, dp(44), dp(44));
        page.addView(progress, Ui.MATCH, dp(44));

        start = Ui.row(context);
        Ui.pad(start, 16, 0);
        primaryHint = button("", 14, () -> primary.run());
        start.addView(primaryHint, weight(44));
        fromPage = button("从当前页听", 14, actions::startFromPage);
        start.addView(fromPage, weight(44));
        page.addView(start, Ui.MATCH, Ui.WRAP);

        LinearLayout controls = Ui.row(context);
        Ui.pad(controls, 12, 0);
        shelf = tool("加书架", R.drawable.listen_add, actions::shelf);
        controls.addView(shelf, weight(56));
        previous = icon(R.drawable.listen_chapter, "上一章", () -> actions.position(chapterIndex - 1, 0), 10);
        previous.setScaleX(-1);
        controls.addView(previous, weight(52));
        FrameLayout center = new FrameLayout(context);
        play = icon(R.drawable.listen_play, "播放", () -> primary.run(), 13);
        GradientDrawable ring = Ui.surface(context, 0x0AFFFFFF, 32);
        ring.setStroke(dp(2), 0x70FFFFFF);
        play.setBackground(ripple(ring));
        center.addView(play, new LayoutParams(dp(64), dp(64), Gravity.CENTER));
        controls.addView(center, dp(80), dp(68));
        next = icon(R.drawable.listen_chapter, "下一章", () -> actions.position(chapterIndex + 1, 0), 10);
        controls.addView(next, weight(52));
        controls.addView(tool("目录", R.drawable.reader_directory, this::showDirectory), weight(56));
        page.addView(controls, Ui.MATCH, dp(80));

        voice = button("", 14, voicePicker::show);
        voice.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        voice.setCompoundDrawablePadding(dp(10));
        voice.setCompoundDrawablesRelative(iconDrawable(R.drawable.listen_wave, 18), null,
                iconDrawable(R.drawable.sheet_next, 16), null);
        voice.setBackground(ripple(Ui.surface(context, 0x19FFFFFF, 8)));
        Ui.pad(voice, 16, 0);
        LinearLayout.LayoutParams voicePosition = new LinearLayout.LayoutParams(Ui.MATCH, dp(44));
        voicePosition.setMargins(dp(20), dp(14), dp(20), dp(22));
        page.addView(voice, voicePosition);
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        pageHeight = Math.max(dp(480), MeasureSpec.getSize(heightSpec) - getPaddingTop() - getPaddingBottom());
        super.onMeasure(widthSpec, heightSpec);
    }

    void setSafeInsets(int left, int top, int right, int bottom) {
        setPadding(Math.max(0, left), Math.max(0, top), Math.max(0, right), Math.max(0, bottom));
    }

    boolean isFollowing() { return following; }

    void setFollowing(boolean value) {
        following = value;
        if (current != null && current.isActive()) updateTranscript();
    }

    private void updateTranscript() {
        follow.setText(following ? "看封面" : "看原文");
        setToolIcon(follow, following ? R.drawable.listen_cover : R.drawable.listen_text);
        content.bind(current, "", current.sentence, following);
        setKeepScreenOn(following && current.phase == ReadAloudState.Phase.PLAYING);
    }

    void render(ReadAloudState state, Library.ListenBookmark bookmark, int visibleChapter,
                String preview, boolean canStart, boolean onShelf) {
        current = state.isFor(book.id) ? state : null;
        boolean active = current != null && current.isActive();
        boolean error = current != null && state.phase == ReadAloudState.Phase.ERROR;
        boolean finished = current != null ? state.phase == ReadAloudState.Phase.FINISHED
                : bookmark != null && bookmark.finished;
        boolean resume = !active && !error && !finished && bookmark != null
                && bookmark.chapter >= 0 && bookmark.chapter < book.chapterCount();
        int visible = Math.max(0, Math.min(visibleChapter, book.chapterCount() - 1));
        chapterIndex = active || error ? state.chapter : resume ? bookmark.chapter : visible;
        chapter.setText(active || error ? state.chapterTitle : book.chapterTitle(chapterIndex));
        subtitle.setText(getContext().getString(R.string.listen_book_position, book.title,
                chapterIndex + 1, book.chapterCount()));
        stop.setVisibility(active || error ? VISIBLE : INVISIBLE);
        shelf.setText(onShelf ? "去书架" : "加书架");
        setToolIcon(shelf, onShelf ? R.drawable.listen_shelf : R.drawable.listen_add);
        String speaker = ReadAloudPreferences.selectedVoice(getContext()).label();
        voice.setText(getContext().getString(R.string.listen_voice, speaker));
        voice.setContentDescription("选择音色，当前为" + speaker);
        speed.setText(getContext().getString(R.string.listen_speed, speedLabel(state.speed)));
        enable(previous, chapterIndex > 0);
        enable(next, chapterIndex + 1 < book.chapterCount());
        repair.setVisibility(error && state.voiceMissing ? VISIBLE : GONE);
        progress.setVisibility(active ? VISIBLE : GONE);
        start.setVisibility(active ? GONE : VISIBLE);
        fromPage.setVisibility(resume ? VISIBLE : GONE);
        enable(fromPage, canStart);
        follow.setVisibility(active ? VISIBLE : GONE);
        jump.setVisibility(active ? VISIBLE : GONE);
        if (dragging && (!active || state.chapter != dragChapter || state.textLength == 0)) {
            dragCancelled = true;
            endDrag();
        }

        boolean paused = state.phase == ReadAloudState.Phase.PAUSED;
        String action;
        if (active) {
            status.setText(paused ? "已暂停" : state.phase == ReadAloudState.Phase.PREPARING
                    && state.sentence.isEmpty() ? "正在准备听书…" : "正在朗读");
            action = paused ? "继续" : "暂停";
            primary = actions::toggle;
            updateTranscript();
            boolean loaded = !state.chapterText.isEmpty();
            enable(seek, loaded);
            enable(backSentence, state.neighborOffset(-1) >= 0);
            enable(nextSentence, state.neighborOffset(1) >= 0);
            if (!dragging) seek.setProgress(state.textLength == 0 ? 0
                    : Math.round(state.offset * 1000f / state.textLength));
        } else {
            setKeepScreenOn(false);
            String message = "";
            String sample = "";
            if (error) {
                status.setText(state.voiceMissing ? "缺少离线音色" : "听书中断");
                message = state.message;
                action = "重试";
                primary = actions::retry;
            } else {
                status.setText(finished ? "已听完" : resume ? "上次听到" : "听书");
                if (state.isActive()) {
                    message = "正在听《" + state.bookTitle + "》\n开始本书会结束当前听书，并保存原书进度。";
                } else if (resume) {
                    message = "阅读位置 · " + book.chapterTitle(visible);
                }
                sample = canStart ? (preview.isEmpty() ? "" : "起听句：" + preview)
                        : "正文尚未完成排版，请稍后再试。";
                action = resume ? "继续听" : "从当前页听";
                primary = resume ? actions::continueBookmark : actions::startFromPage;
            }
            content.bind(null, message, sample, false);
            primaryHint.setText(action);
            enable(primaryHint, error || resume || canStart);
        }
        play.setImageResource(active && !paused ? R.drawable.listen_pause : R.drawable.listen_play);
        play.setContentDescription(action);
        enable(play, active || error || resume || canStart);
    }

    private void stepSentence(int direction) {
        if (current == null) return;
        int target = current.neighborOffset(direction);
        if (target >= 0) actions.position(chapterIndex, target);
    }

    private final class Scrubber implements SeekBar.OnSeekBarChangeListener {
        @Override public void onStartTrackingTouch(SeekBar bar) {
            dragging = true;
            dragCancelled = false;
            dragChapter = chapterIndex;
            tools.setVisibility(INVISIBLE);
            seekLabel.setVisibility(VISIBLE);
            seekLabel.setText(percent(bar.getProgress()));
        }

        @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
            if (!fromUser || dragCancelled) return;
            if (dragging) seekLabel.setText(percent(value));
            else commit(value); // Keyboard or accessibility action.
        }

        @Override public void onStopTrackingTouch(SeekBar bar) {
            boolean valid = dragging && chapterIndex == dragChapter;
            dragCancelled = false;
            endDrag();
            if (valid) commit(bar.getProgress());
            else if (current != null && current.textLength > 0) {
                bar.setProgress(Math.round(current.offset * 1000f / current.textLength));
            }
        }

        private String percent(int value) {
            return String.format(Locale.ROOT, "本章 %.1f%%", value / 10f);
        }

        private void commit(int value) {
            if (current != null && current.isActive() && current.textLength > 0) {
                actions.position(chapterIndex, Math.min(current.textLength - 1,
                        Math.round(current.textLength * (value / 1000f))));
            }
        }
    }

    private void endDrag() {
        dragging = false;
        tools.setVisibility(VISIBLE);
        seekLabel.setVisibility(GONE);
    }

    private void chooseSpeed() {
        ActionSheet dialog = new ActionSheet(getContext(), appearance, "语速");
        dialog.dockAtBottom();
        LinearLayout row = Ui.row(dialog.getContext());
        float selected = ReadAloudPreferences.speed(getContext());
        LinearLayout options = Ui.column(dialog.getContext());
        dialog.setTitle("语速 " + speedLabel(selected));
        LinearLayout fine = Ui.row(dialog.getContext());
        fine.setGravity(Gravity.CENTER_VERTICAL);
        Ui.pad(fine, 8, 0);
        fine.addView(Ui.text(dialog.getContext(), "0.5×", 13, appearance.panelText()));
        SeekBar scale = new SeekBar(dialog.getContext());
        scale.setContentDescription("调节朗读速度");
        scale.setMax(ReadAloudPreferences.SPEED_STEPS);
        scale.setProgress(ReadAloudPreferences.speedStep(selected));
        scale.setSplitTrack(false);
        scale.setProgressTintList(ColorStateList.valueOf(Ui.accent(appearance)));
        scale.setThumbTintList(ColorStateList.valueOf(Ui.accent(appearance)));
        scale.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            private boolean tracking;

            @Override public void onStartTrackingTouch(SeekBar bar) { tracking = true; }
            @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                float rate = ReadAloudPreferences.speedAt(value);
                dialog.setTitle("语速 " + speedLabel(rate));
                if (fromUser && !tracking) actions.speed(rate); // Keyboard or accessibility.
            }
            @Override public void onStopTrackingTouch(SeekBar bar) {
                tracking = false;
                dialog.dismiss();
                actions.speed(ReadAloudPreferences.speedAt(bar.getProgress()));
            }
        });
        fine.addView(scale, weight(48));
        fine.addView(Ui.text(dialog.getContext(), "3.0×", 13, appearance.panelText()));
        options.addView(fine, Ui.MATCH, Ui.WRAP);
        for (float rate : ReadAloudPreferences.SPEEDS) {
            TextView option = Ui.text(dialog.getContext(), speedLabel(rate), 14, appearance.panelText());
            option.setGravity(Gravity.CENTER);
            option.setSelected(rate == selected);
            if (rate == selected) {
                option.setBackground(Ui.surface(dialog.getContext(), appearance.panelInk(20), 10));
                option.setTextColor(Ui.accent(appearance));
                Ui.bold(option);
            }
            option.setOnClickListener(v -> {
                dialog.dismiss();
                actions.speed(rate);
            });
            row.addView(option, weight(48));
        }
        options.addView(row, Ui.MATCH, Ui.WRAP);
        dialog.content(options);
        dialog.action(Dialog.BUTTON_NEGATIVE, "取消", null);
        show(dialog);
    }

    private void showDirectory() {
        Dialog dialog = new Dialog(getContext(), appearance.dark() ? R.style.JiyueSheetNight : R.style.JiyueSheetDay);
        ChapterDirectory directory = new ChapterDirectory(dialog.getContext(), book, chapterIndex,
                appearance, dialog::dismiss, target -> {
                    dialog.dismiss();
                    actions.position(target, 0);
                }, true);
        dialog.setContentView(directory);
        Window window = dialog.getWindow();
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.setGravity(Gravity.BOTTOM);
        window.setLayout(Math.min(dp(600), getWidth()), Math.max(dp(160),
                getHeight() - getPaddingTop() - getPaddingBottom() - dp(120)));
        show(dialog);
    }

    private void show(Dialog dialog) {
        sheet = dialog;
        dialog.setOnDismissListener(d -> { if (sheet == dialog) sheet = null; });
        dialog.show();
    }

    void closeVoicePicker() {
        voicePicker.close();
        if (sheet != null) sheet.dismiss();
    }

    @Override protected void onDetachedFromWindow() {
        closeVoicePicker();
        super.onDetachedFromWindow();
    }

    private String speedLabel(float speed) { return Float.toString(speed) + "×"; }

    private void enable(View view, boolean enabled) {
        view.setEnabled(enabled);
        view.setAlpha(enabled ? 1f : .35f);
    }

    private TextView tool(String text, int resource, Runnable action) {
        TextView tool = button(text, 11, action);
        tool.setTextColor(MUTED);
        tool.setCompoundDrawablePadding(dp(3));
        setToolIcon(tool, resource);
        return tool;
    }

    private void setToolIcon(TextView view, int resource) {
        if (Integer.valueOf(resource).equals(view.getTag())) return;
        view.setTag(resource);
        view.setCompoundDrawables(null, iconDrawable(resource, 23), null, null);
    }

    private Drawable iconDrawable(int resource, int size) {
        Drawable drawable = getContext().getDrawable(resource).mutate();
        drawable.setTint(Color.WHITE);
        drawable.setBounds(0, 0, dp(size), dp(size));
        return drawable;
    }

    private TextView label(int size, int color) {
        TextView text = Ui.text(getContext(), "", size, color);
        text.setGravity(Gravity.CENTER);
        text.setSingleLine();
        text.setEllipsize(TextUtils.TruncateAt.END);
        return text;
    }

    private TextView button(String text, int size, Runnable action) {
        TextView button = label(size, Color.WHITE);
        button.setText(text);
        button.setBackground(ripple(Ui.surface(getContext(), Color.TRANSPARENT, 10)));
        button.setOnClickListener(v -> action.run());
        button.setFocusable(true);
        return button;
    }

    private ImageButton icon(int resource, String name, Runnable action, int padding) {
        ImageButton icon = new ImageButton(getContext());
        icon.setContentDescription(name);
        icon.setBackground(ripple(Ui.surface(getContext(), Color.TRANSPARENT, 26)));
        icon.setImageResource(resource);
        icon.setColorFilter(Color.WHITE);
        icon.setScaleType(ImageButton.ScaleType.FIT_CENTER);
        Ui.pad(icon, padding, padding);
        icon.setOnClickListener(v -> action.run());
        return icon;
    }

    private RippleDrawable ripple(GradientDrawable drawable) {
        return new RippleDrawable(ColorStateList.valueOf(0x26FFFFFF), drawable, null);
    }

    private void shadeCover(Bitmap image) {
        // Enlarge a small colour sample instead of allocating a blurred screen-sized bitmap.
        BitmapDrawable colors = new BitmapDrawable(getResources(), Bitmap.createScaledBitmap(image, 6, 9, true));
        colors.setGravity(Gravity.FILL);
        colors.setFilterBitmap(true);
        GradientDrawable mask = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xB010151B, 0xA010151B, 0xDA10151B});
        setBackground(new LayerDrawable(new Drawable[]{new ColorDrawable(0xFF313131), colors, mask}));
    }

    private int shade(int tint, float factor) {
        return Color.rgb((int) (Color.red(tint) * factor), (int) (Color.green(tint) * factor),
                (int) (Color.blue(tint) * factor));
    }

    private LinearLayout.LayoutParams weight(int height) {
        return new LinearLayout.LayoutParams(0, dp(height), 1);
    }

    private int dp(int value) { return Ui.dp(getContext(), value); }
}
