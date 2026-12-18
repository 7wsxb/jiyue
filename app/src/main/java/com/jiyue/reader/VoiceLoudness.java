package com.jiyue.reader;

import android.media.audiofx.AudioEffect;
import android.media.audiofx.LoudnessEnhancer;

import java.util.function.IntSupplier;

/** One optional effect per playback session, shared policy for previews and narration. */
final class VoiceLoudness {
    private VoiceLoudness() {}

    static int gainMb(float loudness) {
        if (loudness == 0 || !Float.isFinite(loudness)) return 0;
        float db = Math.max(-10f, Math.min(19f, -14f - loudness));
        return (int) (100f * db);
    }

    static LoudnessEnhancer attach(IntSupplier sessionId, int sid) {
        if (sid < 0 || sid >= JiyueVoiceData.COUNT) return null;
        int gain = gainMb(JiyueVoiceData.loudness(sid));
        if (gain == 0) return null;
        LoudnessEnhancer effect = null;
        try {
            int session = sessionId.getAsInt();
            if (session <= 0) return null;
            effect = new LoudnessEnhancer(session);
            effect.setTargetGain(gain);
            if (effect.setEnabled(true) == AudioEffect.SUCCESS) return effect;
        } catch (RuntimeException | LinkageError unavailable) {
            // Keep the original PCM on devices without a working session effect.
        }
        release(effect);
        return null;
    }

    static void release(LoudnessEnhancer effect) {
        if (effect == null) return;
        try {
            effect.release();
        } catch (RuntimeException | LinkageError ignored) {
            // Always let the player release its own resources.
        }
    }
}
