package com.jiyue.reader;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

import java.util.function.IntConsumer;

final class SettingsPanel extends ScrollView {
    private final ReadingSettings state;
    private final Runnable refresh, close;
    private final LinearLayout content;
    private int swatchScroll;

    SettingsPanel(Activity activity, ReadingSettings state, Runnable refresh, Runnable close) {
        super(activity);
        this.state = state;
        this.refresh = refresh;
        this.close = close;
        setVerticalScrollBarEnabled(false);
        setFillViewport(false);
        setClickable(true);
        content = Ui.column(activity);
        addView(content);
    }

    void display() {
        content.removeAllViews();
        content.setPadding(dp(16), 0, dp(16), dp(10));
        switch (state.page()) {
            case "font": fontPage(); break;
            case "flip": flipPage(); break;
            case "display": displayPage(); break;
            case "more": morePage(); break;
            default: mainPage();
        }
    }

    void pageChanged() {
        scrollTo(0, 0);
        display();
        refresh.run();
    }

    private void navigate(String page) {
        state.restorePage(page);
        pageChanged();
    }

    private void changed(boolean redraw) {
        state.save();
        if (redraw) display();
        refresh.run();
    }

    private void mainPage() {
        Ui.gap(content, 10);
        LinearLayout light = row(56);
        light.addView(label("亮度", 13, state.panelText()));
        Ui.gap(light, 8);
        SeekBar brightness = slider("阅读亮度", 25, Math.round((state.light - 1) / 10.16f), p -> {
            state.light = 1 + Math.round(p * 10.16f);
            changed(false);
        });
        brightness.setEnabled(!state.systemLight);
        brightness.setAlpha(state.systemLight ? .5f : 1f);
        light.addView(brightness, weighted(40));
        Ui.gap(light, 4);
        compactSwitch(light, "随系统", state.systemLight, () -> {
            state.systemLight = !state.systemLight;
            changed(true);
        });
        Ui.gap(light, 6);
        compactSwitch(light, "护眼", state.eyeComfort, () -> {
            state.eyeComfort = !state.eyeComfort;
            changed(true);
        });

        LinearLayout size = row(56);
        size.addView(label("字号", 13, state.panelText()));
        Ui.gap(size, 12);
        LinearLayout stepper = Ui.row(getContext());
        stepper.setBackground(shape(fill(), 8, 0));
        size.addView(stepper, weighted(36));
        Button smaller = button("A−", 16, Color.TRANSPARENT, state.panelText(), () -> {
            state.size = Math.max(14, state.size - 1);
            changed(true);
        });
        smaller.setContentDescription("减小字号");
        smaller.setEnabled(state.size > 14);
        smaller.setAlpha(smaller.isEnabled() ? 1f : .38f);
        stepper.addView(smaller, weighted(36));
        TextView value = label(Integer.toString(state.size), 15, state.panelText());
        value.setGravity(Gravity.CENTER);
        stepper.addView(value, weighted(36));
        Button bigger = button("A+", 16, Color.TRANSPARENT, state.panelText(), () -> {
            state.size = Math.min(36, state.size + 1);
            changed(true);
        });
        bigger.setContentDescription("增大字号");
        bigger.setEnabled(state.size < 36);
        bigger.setAlpha(bigger.isEnabled() ? 1f : .38f);
        stepper.addView(bigger, weighted(36));
        Ui.gap(size, 8);
        Button font = button("字体与间距  ›", 14, fill(), state.panelText(), () -> navigate("font"));
        size.addView(font, new LinearLayout.LayoutParams(Math.min(dp(144), getResources().getDisplayMetrics().widthPixels / 3), dp(36)));

        themeRow();
        LinearLayout actions = row(48);
        smallAction(actions, state.autoRead() ? "退出自动阅读" : "自动阅读", () -> {
            state.toggleAutoRead();
            changed(true);
            close.run();
        });
        smallAction(actions, "翻页方式", () -> navigate("flip"));
        smallAction(actions, "显示设置", () -> navigate("display"));
        smallAction(actions, "更多设置", () -> navigate("more"));
        if (state.autoRead()) speedRow();
    }

    private void smallAction(LinearLayout row, String name, Runnable action) {
        if (row.getChildCount() > 0) Ui.gap(row, 6);
        row.addView(button(name, 13, fill(), state.panelText(), action), weighted(36));
    }

    private void themeRow() {
        HorizontalScrollView strip = new HorizontalScrollView(getContext());
        strip.setHorizontalScrollBarEnabled(false);
        LinearLayout swatches = Ui.row(getContext());
        strip.addView(swatches);
        for (ReadingSettings.Paper p : ReadingSettings.Paper.values()) {
            boolean selected = p == state.paper;
            if (swatches.getChildCount() > 0) Ui.gap(swatches, 16);
            Button swatch = button(selected ? "✓" : "", 16, p.paper, p.ink, () -> {
                swatchScroll = strip.getScrollX();
                state.selectPaper(p);
                changed(true);
            });
            swatch.setBackground(ripple(shape(p.paper, 18, selected ? state.panelText() : 0x33808080)));
            swatch.setSelected(selected);
            swatch.setContentDescription("纸色：" + p.label);
            swatch.setMinWidth(0);
            swatches.addView(swatch, dp(36), dp(36));
        }
        LinearLayout holder = row(56);
        holder.addView(strip, Ui.MATCH, Ui.WRAP);
        strip.post(() -> strip.scrollTo(swatchScroll, 0));
    }

    private void fontPage() {
        heading("文字设置");
        LinearLayout controls = row(80);
        LinearLayout margin = Ui.column(getContext());
        margin.addView(label("边距", 13, state.panelText()));
        margin.addView(range("边距", "窄", "宽", ReadingSettings.MARGINS.length - 1, state.marginStep(), val -> {
            state.marginDp = ReadingSettings.MARGINS[val];
            changed(false);
        }));
        controls.addView(margin, weighted(Ui.WRAP));
        Ui.gap(controls, 12);
        LinearLayout leading = Ui.column(getContext());
        leading.addView(label("行距", 13, state.panelText()));
        leading.addView(range("行距", "小", "大", ReadingSettings.LINES.length - 1, state.lineStep, val -> {
            state.lineStep = val;
            changed(false);
        }));
        controls.addView(leading, weighted(Ui.WRAP));

        LinearLayout fonts = row(58);
        for (int i = 0; i < ReadingSettings.FONTS.length; i++) {
            final int index = i;
            if (i > 0) Ui.gap(fonts, 8);
            boolean selected = state.font == i;
            Button b = button(ReadingSettings.FONT_LABELS[i], 14, fill(), state.panelText(), () -> {
                state.font = index;
                changed(true);
            });
            b.setSelected(selected);
            b.setTypeface(ReadingSettings.FONTS[i]);
            if (selected) b.setBackground(ripple(shape(fill(), 8, state.panelText())));
            fonts.addView(b, weighted(40));
        }
    }

    private void flipPage() {
        heading("翻页方式");
        segmented("分栏排版", new String[]{"单列", "双列"}, state.dual ? 1 : 0, state.flip == ReadingSettings.Flip.SCROLL ? 1 : -1,
                val -> { state.dual = val == 1; changed(true); });
        segmented("翻页效果", new String[]{"覆盖", "滑动", "仿真", "无", "滚屏"}, state.flip.ordinal(), -1, val -> {
            state.flip = ReadingSettings.Flip.values()[val];
            if (state.flip == ReadingSettings.Flip.SCROLL) state.dual = false;
            changed(true);
        });
        if (state.flip == ReadingSettings.Flip.SCROLL) {
            content.addView(label("滚屏阅读仅支持单列模式", 12, muted()));
            Ui.gap(content, 6);
        }
    }

    private void displayPage() {
        heading("显示设置");
        switchRow("显示顶部系统状态栏", "显示系统时间、电量等信息", state.statusBar, () -> {
            state.statusBar = !state.statusBar;
            changed(true);
        });
        switchRow("显示底部系统导航栏", "", state.navigationBar, () -> {
            state.navigationBar = !state.navigationBar;
            changed(true);
        });
    }

    private void morePage() {
        heading("更多设置");
        switchRow("单手模式", "点击左侧区域翻到下一页", state.singleHand, () -> {
            state.singleHand = !state.singleHand;
            changed(true);
        });
        switchRow("音量键翻页", "", state.volume, () -> { state.volume = !state.volume; changed(true); });
        speedRow();
    }

    private void speedRow() {
        Ui.gap(content, 6);
        content.addView(label("自动阅读速度", 13, state.panelText()));
        content.addView(range("自动阅读速度", "慢", "快", 6, state.speed, val -> {
            state.speed = val;
            changed(false);
        }));
    }

    private void segmented(String name, String[] labels, int selection, int disabled, IntConsumer action) {
        Ui.gap(content, 10);
        content.addView(label(name, 13, muted()));
        LinearLayout group = row(52);
        for (int i = 0; i < labels.length; i++) {
            final int value = i;
            if (i > 0) Ui.gap(group, 5);
            boolean selected = i == selection;
            Button b = button(labels[i], 14, fill(), state.panelText(), () -> action.accept(value));
            b.setEnabled(i != disabled);
            b.setSelected(selected);
            b.setAlpha(i == disabled ? .4f : 1f);
            if (selected) b.setBackground(ripple(shape(fill(), 8, state.panelText())));
            group.addView(b, weighted(36));
        }
    }

    private void switchRow(String name, String hint, boolean checked, Runnable toggle) {
        LinearLayout line = row(60);
        LinearLayout words = Ui.column(getContext());
        words.addView(label(name, 15, state.panelText()));
        if (!hint.isEmpty()) words.addView(label(hint, 12, muted()));
        line.addView(words, weighted(Ui.WRAP));
        Switch control = toggle(name, checked);
        line.addView(control);
        line.setOnClickListener(v -> toggle.run());
        control.setOnCheckedChangeListener((v, on) -> toggle.run());
    }

    private void compactSwitch(LinearLayout row, String text, boolean checked, Runnable onToggle) {
        TextView title = label(text, 12, state.panelText());
        row.addView(title);
        Switch control = toggle(text, checked);
        control.setSwitchMinWidth(dp(34));
        row.addView(control, Ui.WRAP, dp(40));
        title.setOnClickListener(v -> onToggle.run());
        control.setOnCheckedChangeListener((v, on) -> onToggle.run());
    }

    private Switch toggle(String text, boolean checked) {
        Switch s = new Switch(getContext());
        s.setShowText(false);
        s.setGravity(Gravity.CENTER);
        s.setContentDescription(text);
        s.setChecked(checked);
        int[][] states = {{android.R.attr.state_checked}, {}};
        s.setTrackTintList(new ColorStateList(states, new int[]{accent(), state.panelInk(100)}));
        s.setThumbTintList(ColorStateList.valueOf(Color.WHITE));
        return s;
    }

    private LinearLayout range(String description, String low, String high, int max, int initial, IntConsumer listener) {
        LinearLayout line = Ui.row(getContext());
        line.setMinimumHeight(dp(38));
        line.addView(label(low, 12, muted()));
        line.addView(slider(description, max, initial, listener), weighted(40));
        line.addView(label(high, 12, muted()));
        return line;
    }

    private SeekBar slider(String name, int max, int initial, IntConsumer change) {
        SeekBar s = new SeekBar(getContext());
        s.setMax(max);
        s.setProgress(initial);
        s.setContentDescription(name);
        s.setPadding(dp(9), 0, dp(9), 0);
        s.setProgressTintList(ColorStateList.valueOf(muted()));
        s.setProgressBackgroundTintList(ColorStateList.valueOf(state.panelInk(72)));
        s.setThumbTintList(ColorStateList.valueOf(state.panelText()));
        s.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int value, boolean user) {
                if (user) change.accept(value);
            }
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {}
        });
        return s;
    }

    private void heading(String name) {
        FrameLayout head = new FrameLayout(getContext());
        TextView title = label(name, 17, state.panelText());
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        title.setGravity(Gravity.CENTER);
        head.addView(title, new FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH));
        Button back = button("‹", 27, Color.TRANSPARENT, state.panelText(), state::back);
        back.setContentDescription("返回阅读设置");
        head.addView(back, new FrameLayout.LayoutParams(dp(44), Ui.MATCH, Gravity.START));
        content.addView(head, Ui.MATCH, dp(56));
        Ui.rule(content, state.panelInk(40));
    }

    private LinearLayout row(int height) {
        LinearLayout line = Ui.row(getContext());
        line.setMinimumHeight(dp(height));
        content.addView(line, Ui.MATCH, Ui.WRAP);
        return line;
    }

    private Button button(String text, int sp, int fill, int ink, Runnable action) {
        Button b = new Button(getContext(), null, android.R.attr.borderlessButtonStyle);
        b.setAllCaps(false);
        b.setText(text);
        b.setTextSize(sp);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setSingleLine();
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(2), 0, dp(2), 0);
        b.setTextColor(ink);
        b.setStateListAnimator(null);
        b.setBackgroundTintList(null);
        b.setBackground(ripple(shape(fill, 8, 0)));
        b.setOnClickListener(v -> action.run());
        return b;
    }

    private TextView label(String text, int sp, int color) {
        TextView label = Ui.text(getContext(), text, sp, color);
        label.setGravity(Gravity.CENTER_VERTICAL);
        return label;
    }

    private GradientDrawable shape(int color, int radius, int stroke) {
        GradientDrawable d = Ui.surface(getContext(), color, radius);
        if (stroke != 0) d.setStroke(dp(1), stroke);
        return d;
    }

    private RippleDrawable ripple(GradientDrawable d) {
        return new RippleDrawable(ColorStateList.valueOf(0x24888888), d, null);
    }

    private LinearLayout.LayoutParams weighted(int height) {
        return new LinearLayout.LayoutParams(0, height < 0 ? height : dp(height), 1);
    }

    private int fill() { return state.panelInk(24); }
    private int muted() { return state.panelInk(205); }
    private int accent() { return state.dark() ? 0xFFFF6169 : 0xFFE5353E; }
    private int dp(int value) { return Ui.dp(getContext(), value); }
}
