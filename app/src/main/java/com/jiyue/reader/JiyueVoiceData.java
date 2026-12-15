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
    private static final String[] FILES = {"xiaoyan.jyx", "xiaozhang.jyx", "yifei.jyx", "yunlong.jys",
                                           "guishu.jys", "jialin.jys", "linglan.jys", "yaxin.jys",
                                           "shixiong.jyt", "shimei.jyt"};
    // Display order is independent of the stable slot stored in preferences and WAV names.
    private static final int[] ORDER = {0, 2, 6, 7, 9, 1, 3, 4, 5, 8};
    static final int COUNT = IDS.length;
    static int id(int slot) { return IDS[slot]; }
    static String label(int slot) { return LABELS[slot]; }
    static String asset(int slot) { return "jiyue-tts/" + FILES[slot]; }
    static int slot(int position) { return ORDER[position]; }
    static int position(int slot) {
        for (int i = 0; i < COUNT; ++i) if (slot == ORDER[i]) return i;
        return -1;
    }

    private JiyueVoiceData() {}
}
