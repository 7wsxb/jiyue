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
    int segmentLength() { return builtIn() ? JiyueSpeech.MAX_LENGTH : SpeechSegmenter.DEFAULT_MAX_LENGTH; }

    @Override public boolean equals(Object other) {
        return other instanceof ReadingVoice && ((ReadingVoice) other).sid == sid;
    }

    @Override public int hashCode() { return sid; }
}
