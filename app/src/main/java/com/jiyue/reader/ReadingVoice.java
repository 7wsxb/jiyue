package com.jiyue.reader;

final class ReadingVoice {
    static final ReadingVoice SYSTEM = new ReadingVoice(-1);
    static final int COUNT = JiyueVoiceData.COUNT;
    final int sid;

    private ReadingVoice(int sid) { this.sid = sid; }

    static ReadingVoice local(int sid) {
        if (sid < 0 || sid >= COUNT) throw new IllegalArgumentException("Invalid speaker " + sid);
        return new ReadingVoice(sid);
    }

    String label() { return builtIn() ? JiyueVoiceData.label(sid) : "系统语音"; }
    boolean builtIn() { return sid >= 0; }

    // The front ends expand one character into different numbers of phones/tokens.
    // Keep these windows in sync with the working limits in jiyue_tts.c.
    int segmentLength() {
        if (!builtIn()) return SpeechSegmenter.DEFAULT_MAX_LENGTH;
        int id = JiyueVoiceData.id(sid);
        if (id >= 100000) return 42; // Tencent
        if (id >= 50000) return 72;  // X40
        return 60;                   // Sogou
    }

    // Stop adding whole sentences after this many characters. System TTS owns
    // its own range callbacks and continues to receive one sentence at a time.
    int batchTarget() {
        if (!builtIn()) return 0;
        return JiyueVoiceData.id(sid) < 50000 ? 20 : segmentLength();
    }

    @Override public boolean equals(Object other) {
        return other instanceof ReadingVoice && ((ReadingVoice) other).sid == sid;
    }

    @Override public int hashCode() { return sid; }
}
