package com.jiyue.reader;

/** Stable slots shared by saved preferences, previews and models. Model identity is also checked inside jy_open. */
final class JiyueVoiceData {
    private static final String[] LABELS = {
        "小燕 · 讯飞", "小张 · 讯飞", "一菲 · 讯飞", "云龙 · 搜狗",
        "诡叔 · 搜狗", "嘉林 · 搜狗", "铃兰 · 搜狗", "雅欣 · 搜狗",
        "师兄 · 腾讯", "师妹 · 腾讯"
    };
    private static final int[] IDS = {50001, 50002, 50003, 10001, 10002, 10003, 20001, 20002,
                                      100001, 100002};
    // Offline speaker metadata in stable slot order, checked by catalog.py against
    // the three 7.9.486 configurations. All ten speed baselines are 1.
    private static final float[] LOUDNESS = {-19f, -25.5f, -20.9f, -27f, -28.4f, -32.6f,
                                              -27.6f, -27.5f, -22.3f, -19.4f};
    private static final String[] FILES = {"xiaoyan.jyx", "xiaozhang.jyx", "yifei.jyx", "yunlong.jys",
                                           "guishu.jys", "jialin.jys", "linglan.jys", "yaxin.jys",
                                           "shixiong.jyt", "shimei.jyt"};
    // Display order is independent of the stable slot stored in preferences and WAV names.
    private static final int[] ORDER = {0, 2, 6, 7, 9, 1, 3, 4, 5, 8};
    static final int COUNT = IDS.length;
    static int id(int slot) { return IDS[slot]; }
    static float loudness(int slot) { return LOUDNESS[slot]; }
    static boolean sogou(int slot) { return id(slot) < 50000; }
    static boolean tencent(int slot) { return id(slot) >= 100000; }
    static boolean resynthesizeOnSpeedChange(int slot) { return tencent(slot); }
    // X40 accepts integer speed settings 50..100. Apply its resolution only
    // at the model boundary, leaving the batch's recorded speed unchanged.
    static float modelSpeed(int slot, float requested) {
        if (!sogou(slot) && !tencent(slot) && requested >= 1f)
            return (int) (requested * 50f) / 50f;
        return requested;
    }
    static String label(int slot) { return LABELS[slot]; }
    static String asset(int slot) { return "jiyue-tts/" + FILES[slot]; }
    static String asset(int slot, int rate) {
        if (rate == 16000) return asset(slot);
        if (rate != 22050 || !tencent(slot)) throw new IllegalArgumentException("Invalid voice rate");
        return asset(slot).replace(".jyt", "_22k.jyt");
    }
    static String preview(int slot, int rate) {
        return "voice-previews/" + slot + (rate == 22050 ? "_22k" : "") + ".wav";
    }
    static int slot(int position) { return ORDER[position]; }
    static int position(int slot) {
        for (int i = 0; i < COUNT; ++i) if (slot == ORDER[i]) return i;
        return -1;
    }

    private JiyueVoiceData() {}
}
