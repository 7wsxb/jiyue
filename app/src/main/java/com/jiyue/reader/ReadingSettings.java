package com.jiyue.reader;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.view.View;
import android.view.WindowManager;

import java.lang.ref.WeakReference;

final class ReadingSettings {
    enum Flip { COVER, SLIDE, CURL, NONE, SCROLL }

    enum Paper {
        WHITE("白纸", 0xFFF6F6F6, 0xFF262626, 0xFFED424B),
        NIGHT("夜色", 0xFF1A1A1A, 0xFFB2B2B2, 0xFFFF4D55),
        BLACK("纯黑", 0xFF000000, 0xFFB2B2B2, 0xFFFF4D55),
        JADE("青玉",  0xFFD2E4D2, 0xFF132013, 0xFF2E8B57),
        KRAFT("牛皮纸", 0xFFC9B282, 0xFF302303, 0xFF986600),
        WOOD("木色",  0xFFD2A679, 0xFF302303, 0xFF844E00);

        final String label;
        final int paper;
        final int ink;
        final int highlight;
        Paper(String label, int paper, int ink, int highlight) {
            this.label = label;
            this.paper = paper;
            this.ink = ink;
            this.highlight = highlight;
        }
        boolean dark() { return this == NIGHT || this == BLACK; }
    }

    static final String[] FONT_LABELS = {"系统字体", "衬线字体", "粗体"};
    static final Typeface[] FONTS = {Typeface.DEFAULT, Typeface.SERIF, Typeface.DEFAULT_BOLD};
    static final int[] MARGINS = {8, 16, 24, 36, 48};
    static final float[] LINES = {1.05f, 1.15f, 1.25f, 1.35f, 1.5f, 1.65f, 1.8f};
    private static final Paper[] LEGACY_PAPERS = {Paper.WHITE, Paper.KRAFT, Paper.JADE, Paper.NIGHT};
    private final SharedPreferences prefs;
    Paper paper;
    private Paper lastDay, lastNight;
    Flip flip;
    int font, size, marginDp, lineStep, light, speed;
    boolean systemLight, eyeComfort, singleHand, dual, volume, statusBar, navigationBar;
    private boolean autoRead;
    private String page = "main";
    private WeakReference<SettingsPanel> panel = new WeakReference<>(null);

    ReadingSettings(Context c) {
        prefs = c.getSharedPreferences("appearance", Context.MODE_PRIVATE);
        Paper old = LEGACY_PAPERS[clamp(prefs.getInt("paper", 0), 0, LEGACY_PAPERS.length - 1)];
        paper = readPaper("paperName", old);
        lastDay = readPaper("dayPaper", paper.dark() ? Paper.WHITE : paper);
        lastNight = readPaper("nightPaper", paper.dark() ? paper : Paper.NIGHT);
        try { flip = Flip.valueOf(prefs.getString("flip", Flip.COVER.name())); }
        catch (IllegalArgumentException e) { flip = Flip.COVER; }
        font = clamp(prefs.getInt("font", 0), 0, FONTS.length - 1);
        size = clamp(prefs.getInt("size", 20), 14, 36);
        marginDp = clamp(prefs.getInt("margin", 24), 8, 48);
        lineStep = clamp(prefs.getInt("lineStep", 3), 0, LINES.length - 1);
        light = clamp(prefs.getInt("screenLight", 128), 1, 255);
        speed = clamp(prefs.getInt("speed", 3), 0, 6);
        systemLight = prefs.getBoolean("systemLight", true);
        eyeComfort = prefs.getBoolean("eyeComfort", false);
        singleHand = prefs.getBoolean("singleHand", false);
        volume = prefs.getBoolean("volumeTurn", false);
        dual = prefs.getBoolean("dualColumn", false) && flip != Flip.SCROLL;
        statusBar = prefs.getBoolean("statusBar", false);
        navigationBar = prefs.getBoolean("navigationBar", false);
    }

    private Paper readPaper(String key, Paper fallback) {
        try { return Paper.valueOf(prefs.getString(key, fallback.name())); }
        catch (IllegalArgumentException e) { return fallback; }
    }

    int background() {
        return applyEyeComfort(paper.paper);
    }

    int shelfBackground() {
        return applyEyeComfort(dark() ? 0xFF1A1A1A : 0xFFF6F6F6);
    }

    private int applyEyeComfort(int color) {
        if (!eyeComfort) return color;
        return Color.rgb(Color.red(color), Math.round(0.96f * Color.green(color)),
                Math.round(0.84f * Color.blue(color)));
    }

    int foreground() { return paper.ink; }
    int panelText() { return dark() ? 0xFFD2D2D2 : 0xFF191919; }
    int panelInk(int alpha) {
        return Color.argb(alpha, Color.red(panelText()), Color.green(panelText()), Color.blue(panelText()));
    }

    private PaperTexture paperTexture() { return PaperTexture.forPaper(paper, background()); }

    void applyPaper(View view) {
        PaperTexture texture = paperTexture();
        if (texture == null) view.setBackgroundColor(background());
        else view.setBackground(texture.drawable());
    }
    boolean dark() { return paper.dark(); }
    boolean showStatusBar() { return statusBar; }
    boolean showNavigationBar() { return navigationBar; }
    boolean volumeTurns() { return volume; }
    boolean autoRead() { return autoRead; }
    int autoIntervalMillis() { return 24000 - speed * 3000; }
    void stopAutoRead() {
        if (!autoRead) return;
        autoRead = false;
        updateVisiblePanel();
    }
    void toggleAutoRead() { autoRead = !autoRead; }

    int marginStep() {
        int nearest = 0;
        for (int i = 1; i < MARGINS.length; i++) {
            if (Math.abs(marginDp - MARGINS[i]) < Math.abs(marginDp - MARGINS[nearest])) nearest = i;
        }
        return nearest;
    }

    void selectPaper(Paper selected) {
        paper = selected;
        if (paper.dark()) lastNight = paper; else lastDay = paper;
    }

    void toggleNight() {
        selectPaper(dark() ? lastDay : lastNight);
        save();
        updateVisiblePanel();
    }

    private void updateVisiblePanel() {
        SettingsPanel view = panel.get();
        if (view != null && view.isAttachedToWindow()) view.display();
    }

    void apply(ReadingView reader) {
        reader.applyStyle(background(), foreground(), FONTS[font], size, marginDp,
                LINES[lineStep], flip, singleHand);
        reader.setDoubleColumn(dual && flip != Flip.SCROLL);
        reader.setHighlightColor(paper.highlight);
        reader.setPaperTexture(paperTexture());
    }

    void applyWindow(Activity activity, boolean reading) {
        WindowManager.LayoutParams attrs = activity.getWindow().getAttributes();
        float value = reading && !systemLight ? light / 255f : WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
        if (attrs.screenBrightness != value) {
            attrs.screenBrightness = value;
            activity.getWindow().setAttributes(attrs);
        }
    }

    void save() {
        prefs.edit().putString("paperName", paper.name()).putString("dayPaper", lastDay.name())
                .putString("nightPaper", lastNight.name()).putInt("size", size).putInt("font", font)
                .putInt("margin", marginDp).putInt("lineStep", lineStep).putString("flip", flip.name())
                .putBoolean("singleHand", singleHand).putBoolean("dualColumn", dual)
                .putBoolean("volumeTurn", volume).putBoolean("statusBar", statusBar)
                .putBoolean("navigationBar", navigationBar).putBoolean("eyeComfort", eyeComfort)
                .putBoolean("systemLight", systemLight).putInt("screenLight", light)
                .putInt("speed", speed).apply();
    }

    View panel(Activity activity, Runnable refresh, Runnable close) {
        SettingsPanel view = new SettingsPanel(activity, this, refresh, close);
        panel = new WeakReference<>(view);
        view.display();
        return view;
    }

    String page() { return page; }

    void restorePage(String target) {
        if ("font".equals(target) || "flip".equals(target) || "display".equals(target) || "more".equals(target)) {
            page = target;
        } else {
            page = "main";
        }
    }

    boolean back() {
        if ("main".equals(page)) return false;
        page = "main";
        SettingsPanel view = panel.get();
        if (view != null) view.pageChanged();
        return true;
    }

    static int clamp(int value, int min, int max) { return Math.max(min, Math.min(max, value)); }
}
