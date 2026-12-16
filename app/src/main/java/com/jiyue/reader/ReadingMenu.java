package com.jiyue.reader;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import java.text.NumberFormat;

/** Full-size touch layer; the book's viewport and scroll position stay independent of its controls. */
final class ReadingMenu extends FrameLayout {
    static final int BAR_HEIGHT_DP = 52 + 54;

    interface Callbacks {
        void onShelf();
        void onDownload();
        void onShelfAction();
        void onDismiss();
        void onContents();
        void onListen();
        void onListenHere();
        void onListenPosition();
        void onSeekPreview(boolean showing);
        void onNight();
        void onSettings();
        void onStep(int direction);
        void onSeek(float bookFraction);
    }

    private final Book book;
    private final Callbacks actions;
    private final FrameLayout topBar;
    private final ImageButton back;
    private final TextView downloadAction;
    private final TextView shelfAction;
    private final LinearLayout bottomBar;
    private final LinearLayout navigation;
    private final LinearLayout tools;
    private View settingsPanel;
    private boolean secondaryPage;
    private final LinearLayout previous;
    private final LinearLayout next;
    private final SeekBar progress;
    private final TextView chapterTitle;
    private final TextView percentage;
    private final LinearLayout preview;
    private final LinearLayout directory;
    private final ImageButton listen;
    private final LinearLayout listening;
    private boolean listeningToBook;
    private final LinearLayout nightMode;
    private final LinearLayout settings;
    private final NumberFormat percentFormat = NumberFormat.getPercentInstance();
    private boolean tracking;
    private boolean cancelSeek;
    private float savedFraction;

    ReadingMenu(Context context, Book book, Callbacks actions) {
        super(context);
        this.book = book;
        this.actions = actions;
        setClickable(true);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);

        View backdrop = new View(context);
        backdrop.setContentDescription("收起阅读菜单");
        backdrop.setOnClickListener(v -> actions.onDismiss());
        GestureDetector dismissTap = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent e) { return true; }
            @Override public boolean onSingleTapUp(MotionEvent e) { return backdrop.performClick(); }
        });
        dismissTap.setOnDoubleTapListener(null);
        backdrop.setOnTouchListener((v, event) -> {
            dismissTap.onTouchEvent(event);
            return true;
        });
        addView(backdrop, new LayoutParams(Ui.MATCH, Ui.MATCH));

        topBar = new FrameLayout(context);
        topBar.setClickable(true);
        topBar.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        back = backButton(context, "返回书架", actions::onShelf);
        topBar.addView(back, new LayoutParams(dp(44), dp(44), Gravity.START | Gravity.CENTER_VERTICAL));
        LinearLayout actionsBar = Ui.row(context);
        downloadAction = topAction(actions::onDownload);
        shelfAction = topAction(actions::onShelfAction);
        actionsBar.addView(downloadAction, Ui.WRAP, dp(44));
        actionsBar.addView(shelfAction, Ui.WRAP, dp(44));
        actionsBar.setPaddingRelative(0, 0, dp(4), 0);
        topBar.addView(actionsBar, new LayoutParams(Ui.WRAP, dp(44), Gravity.END | Gravity.CENTER_VERTICAL));
        addView(topBar, new LayoutParams(Ui.MATCH, dp(44), Gravity.TOP));

        bottomBar = Ui.column(context);
        bottomBar.setClickable(true);
        bottomBar.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        navigation = Ui.row(context);
        navigation.setPadding(dp(8), 0, dp(8), 0);
        previous = stepButton("上一章", false);
        next = stepButton("下一章", true);
        navigation.addView(previous, dp(72), dp(40));
        progress = new SeekBar(context) {
            @Override public boolean onTouchEvent(MotionEvent event) {
                cancelSeek = event.getActionMasked() == MotionEvent.ACTION_CANCEL;
                return super.onTouchEvent(event);
            }
        };
        progress.setContentDescription("全书阅读进度");
        progress.setMax(1000);
        progress.setSplitTrack(false);
        progress.setPadding(dp(6), 0, dp(6), 0);
        navigation.addView(progress, new LinearLayout.LayoutParams(0, dp(48), 1));
        navigation.addView(next, dp(72), dp(40));
        bottomBar.addView(navigation, Ui.MATCH, dp(52));

        tools = Ui.row(context);
        tools.setPadding(dp(8), 0, dp(8), 0);
        directory = actionButton("目录", R.drawable.reader_directory, actions::onContents);
        nightMode = actionButton("夜间", R.drawable.reader_night, actions::onNight);
        settings = actionButton("设置", R.drawable.reader_settings, actions::onSettings);
        addTool(directory);
        addTool(nightMode);
        addTool(settings);
        bottomBar.addView(tools, Ui.MATCH, dp(54));
        LayoutParams bottomPlacement = new LayoutParams(Ui.MATCH, Ui.WRAP, Gravity.BOTTOM);
        bottomPlacement.topMargin = dp(44);
        addView(bottomBar, bottomPlacement);

        listen = new ImageButton(context);
        listen.setImageResource(R.drawable.reader_listen);
        listen.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        Ui.pad(listen, 10, 10);
        listen.setStateListAnimator(null);
        listen.setContentDescription("听书");
        listen.setOnClickListener(v -> actions.onListen());
        LayoutParams entry = new LayoutParams(dp(48), dp(48), Gravity.BOTTOM | Gravity.END);
        entry.setMarginEnd(dp(16));
        entry.bottomMargin = dp(BAR_HEIGHT_DP + 13);
        addView(listen, entry);

        listening = Ui.row(context);
        listening.addView(listenShortcut("去朗读页", actions::onListenPosition), Ui.WRAP, dp(32));
        Ui.gap(listening, 12);
        listening.addView(listenShortcut("从本页读", actions::onListenHere), Ui.WRAP, dp(32));
        LayoutParams shortcuts = new LayoutParams(Ui.WRAP, dp(32), Gravity.BOTTOM | Gravity.END);
        shortcuts.setMarginEnd(dp(16));
        shortcuts.bottomMargin = dp(BAR_HEIGHT_DP + 20);
        listening.setVisibility(GONE);
        addView(listening, shortcuts);

        preview = Ui.column(context);
        preview.setGravity(Gravity.CENTER);
        preview.setElevation(dp(3));
        Ui.pad(preview, 16, 0);
        chapterTitle = Ui.text(context, "", 14, Color.WHITE);
        chapterTitle.setSingleLine();
        chapterTitle.setEllipsize(TextUtils.TruncateAt.END);
        chapterTitle.setGravity(Gravity.CENTER);
        percentage = Ui.text(context, "", 12, 0xB3FFFFFF);
        percentage.setGravity(Gravity.CENTER);
        preview.addView(chapterTitle, Ui.MATCH, Ui.WRAP);
        preview.addView(percentage, Ui.MATCH, Ui.WRAP);
        LayoutParams previewPlacement = new LayoutParams(Ui.MATCH, dp(52), Gravity.BOTTOM);
        previewPlacement.setMargins(dp(16), 0, dp(16), dp(BAR_HEIGHT_DP + 16));
        preview.setVisibility(GONE);
        addView(preview, previewPlacement);
        percentFormat.setMaximumFractionDigits(1);

        progress.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onStartTrackingTouch(SeekBar bar) {
                tracking = true;
                updateListeningControls();
                actions.onSeekPreview(true);
                showPreview(bar.getProgress());
            }
            @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                if (!fromUser) return;
                if (tracking) showPreview(value);
                else actions.onSeek(value / (float) bar.getMax()); // Keyboard or accessibility change.
            }
            @Override public void onStopTrackingTouch(SeekBar bar) {
                tracking = false;
                preview.setVisibility(GONE);
                updateListeningControls();
                actions.onSeekPreview(false);
                if (cancelSeek) bar.setProgress(Math.round(savedFraction * bar.getMax()));
                else actions.onSeek(bar.getProgress() / (float) bar.getMax());
            }
        });
        setVisibility(GONE);
    }

    void setSettingsPanel(View panel, boolean secondary) {
        if (settingsPanel == panel && secondaryPage == secondary) return;
        if (settingsPanel != panel) {
            if (settingsPanel != null) bottomBar.removeView(settingsPanel);
            settingsPanel = panel;
            if (panel != null) {
                // The pane is a ScrollView. Its weight lets the navigation actions keep their height
                // even when the available height shrinks in landscape or with a large system font.
                bottomBar.addView(panel, 1, new LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP, 1));
            }
        }
        secondaryPage = secondary;
        navigation.setVisibility(panel == null ? VISIBLE : GONE);
        tools.setVisibility(panel != null && secondary ? GONE : VISIBLE);
        preview.setVisibility(GONE);
        updateListeningControls();
    }

    void setListeningToBook(boolean active) {
        listeningToBook = active;
        updateListeningControls();
    }

    private void updateListeningControls() {
        boolean show = settingsPanel == null && !tracking;
        listen.setVisibility(show && !listeningToBook ? VISIBLE : GONE);
        listening.setVisibility(show && listeningToBook ? VISIBLE : GONE);
    }

    @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        // Leave the mini player on the left. Stack the shortcuts above it on narrow screens.
        if (listening.getVisibility() == VISIBLE) {
            int room = getWidth() - getPaddingLeft() - getPaddingRight();
            boolean stack = room < dp(ReadAloudFloat.WIDTH_DP + 12 + 8 + 16) + listening.getWidth();
            listening.setTranslationY(stack ? -dp(56) : 0);
        }
    }

    private TextView listenShortcut(String title, Runnable action) {
        TextView button = Ui.text(getContext(), title, 14, Color.WHITE);
        if (button.getTextSize() > dp(18)) button.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18);
        button.setSingleLine();
        button.setIncludeFontPadding(false);
        button.setGravity(Gravity.CENTER);
        Ui.pad(button, 10, 0);
        button.setFocusable(true);
        button.setOnClickListener(v -> action.run());
        return button;
    }

    void setPosition(int chapter, float bookFraction) {
        savedFraction = Math.max(0, Math.min(1, bookFraction));
        if (!tracking) progress.setProgress(Math.round(savedFraction * progress.getMax()));
        setEnabled(previous, chapter > 0);
        setEnabled(next, chapter + 1 < book.chapterCount());
    }

    private TextView topAction(Runnable action) {
        TextView button = Ui.text(getContext(), "", 15, Ui.INK);
        if (button.getTextSize() > dp(20)) button.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 20);
        button.setSingleLine();
        button.setGravity(Gravity.CENTER);
        Ui.pad(button, 12, 0);
        wireButton(button, null, action); // TextView announces its current label.
        return button;
    }

    void setBookActions(boolean visible, boolean onShelf, boolean downloaded, boolean running) {
        downloadAction.setVisibility(visible ? VISIBLE : GONE);
        shelfAction.setVisibility(visible ? VISIBLE : GONE);
        if (!visible) return;
        downloadAction.setText(downloaded ? "已下载" : running ? "下载中" : "下载");
        downloadAction.setEnabled(!downloaded && !running);
        downloadAction.setAlpha(downloadAction.isEnabled() ? 1f : 0.65f);
        shelfAction.setText(onShelf ? "去书架" : "加书架");
    }

    private void showPreview(int progressValue) {
        float fraction = progressValue / (float) progress.getMax();
        chapterTitle.setText(book.chapterTitle(book.chapterAtProgress(fraction)));
        percentage.setText(percentFormat.format(fraction));
        preview.setVisibility(VISIBLE);
    }

    private static void setEnabled(View view, boolean enabled) {
        view.setEnabled(enabled);
        view.setAlpha(enabled ? 1f : 0.38f);
    }

    void applyColors(ReadingSettings appearance) {
        appearance.applyPaper(topBar);
        appearance.applyPaper(bottomBar);
        boolean night = appearance.dark();
        int ink = appearance.panelText();
        int secondary = appearance.panelInk(205);
        preview.setBackground(Ui.surface(getContext(), appearance.background(), 16));
        chapterTitle.setTextColor(ink);
        percentage.setTextColor(secondary);
        back.setColorFilter(ink);
        downloadAction.setTextColor(ink);
        shelfAction.setTextColor(ink);
        ((TextView) nightMode.getChildAt(1)).setText(night ? "日间" : "夜间");
        ((ImageView) nightMode.getChildAt(0)).setImageResource(night ? R.drawable.reader_day : R.drawable.reader_night);
        nightMode.setContentDescription(night ? "日间模式" : "夜间模式");
        // Dark grey base with the reader tint at 20% opacity.
        int fill = night ? 0xFF666666 : 0xFF616161;
        for (View button : new View[]{listen, listening.getChildAt(0), listening.getChildAt(2)}) {
            button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x40FFFFFF),
                    Ui.surface(getContext(), fill, 24), null));
        }
        for (LinearLayout item : new LinearLayout[]{previous, next, directory, nightMode, settings}) {
            for (int i = 0; i < item.getChildCount(); i++) {
                View child = item.getChildAt(i);
                if (child instanceof TextView) ((TextView) child).setTextColor(secondary);
                if (child instanceof ImageView) ((ImageView) child).setColorFilter(ink);
            }
        }
        progress.setProgressTintList(ColorStateList.valueOf(secondary));
        progress.setProgressBackgroundTintList(ColorStateList.valueOf(appearance.panelInk(72)));
        progress.setThumbTintList(ColorStateList.valueOf(ink));
    }

    private LinearLayout stepButton(String label, boolean forward) {
        LinearLayout item = Ui.row(getContext());
        item.setGravity(Gravity.CENTER);
        ImageView arrow = icon(R.drawable.reader_back);
        if (forward) arrow.setRotation(180);
        TextView text = Ui.text(getContext(), label, 12, Ui.MUTED);
        if (forward) item.addView(text);
        item.addView(arrow, dp(16), dp(16));
        if (!forward) item.addView(text);
        wireButton(item, label, () -> actions.onStep(forward ? 1 : -1));
        return item;
    }

    private LinearLayout actionButton(String label, int glyph, Runnable action) {
        LinearLayout item = Ui.column(getContext());
        item.setGravity(Gravity.CENTER);
        item.addView(icon(glyph), dp(24), dp(24));
        TextView text = Ui.text(getContext(), label, 10, Ui.MUTED);
        text.setIncludeFontPadding(false);
        text.setGravity(Gravity.CENTER);
        item.addView(text, Ui.WRAP, Ui.WRAP);
        wireButton(item, label, action);
        return item;
    }

    private void addTool(LinearLayout tool) {
        tool.setGravity(Gravity.CENTER);
        tools.addView(tool, new LinearLayout.LayoutParams(0, dp(54), 1));
    }

    private ImageView icon(int resId) {
        ImageView icon = new ImageView(getContext());
        icon.setImageResource(resId);
        icon.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        return icon;
    }

    static ImageButton backButton(Context c, String label, Runnable action) {
        ImageButton button = new ImageButton(c);
        button.setImageResource(R.drawable.reader_back);
        Ui.pad(button, 10, 10);
        wireButton(button, label, action);
        return button;
    }

    private static void wireButton(View view, String label, Runnable action) {
        view.setContentDescription(label);
        view.setFocusable(true);
        view.setOnClickListener(v -> action.run());
        view.setBackground(new RippleDrawable(ColorStateList.valueOf(0x387F7F7F), null,
                new ColorDrawable(Color.WHITE)));
    }

    private int dp(int value) { return Ui.dp(getContext(), value); }
}
