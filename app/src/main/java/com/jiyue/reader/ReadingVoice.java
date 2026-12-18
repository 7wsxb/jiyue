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

    // Regular offline mode consumes the character at index > 100. Native
    // front ends enforce their own phone budgets after number expansion.
    int segmentLength() {
        return builtIn() ? 102 : SpeechSegmenter.DEFAULT_MAX_LENGTH;
    }

    // Stop adding whole sentences after this many characters. System TTS owns
    // its own range callbacks and continues to receive one sentence at a time.
    int batchTarget() {
        if (!builtIn()) return 0;
        return JiyueVoiceData.id(sid) < 50000 ? 20 : 300;
    }

    @Override public boolean equals(Object other) {
        return other instanceof ReadingVoice && ((ReadingVoice) other).sid == sid;
    }

    @Override public int hashCode() { return sid; }
}
