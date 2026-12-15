package com.jiyue.reader;

import android.content.Context;
import android.content.SharedPreferences;

/** Global read-aloud choices, kept independently of per-book bookmarks. */
final class ReadAloudPreferences {
    static final float[] SPEEDS = {0.75f, 1.0f, 1.25f, 1.5f, 2.0f};
    static final float DEFAULT_SPEED = 1.0f;
    private static final String FILE = "read-aloud";
    private static final String VOICE_SLOT = "jiyue.sid";
    private static final String LEGACY_SLOT = "kokoro16.sid";

    private ReadAloudPreferences() {}

    static ReadingVoice selectedVoice(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE);
        if (!prefs.contains(VOICE_SLOT) && prefs.contains(LEGACY_SLOT)) {
            // Only the explicit system choice has the same meaning in both catalogs.
            int previous = prefs.getInt(LEGACY_SLOT, 0);
            int migrated = previous == ReadingVoice.SYSTEM.sid ? previous : 0;
            prefs.edit().putInt(VOICE_SLOT, migrated).remove(LEGACY_SLOT).apply();
        }
        int sid = prefs.getInt(VOICE_SLOT, 0);
        if (sid == ReadingVoice.SYSTEM.sid) return ReadingVoice.SYSTEM;
        return ReadingVoice.local(sid >= 0 && sid < ReadingVoice.COUNT ? sid : 0);
    }

    static void saveSelectedVoice(Context context, ReadingVoice voice) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
                .putInt(VOICE_SLOT, voice.sid).remove(LEGACY_SLOT).apply();
    }

    static float speed(Context context) {
        return normalize(context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
                .getFloat("speed", DEFAULT_SPEED));
    }

    static float normalize(float value) {
        float best = DEFAULT_SPEED;
        float distance = Float.MAX_VALUE;
        for (float option : SPEEDS) {
            float current = Math.abs(option - value);
            if (current < distance) {
                distance = current;
                best = option;
            }
        }
        return best;
    }

    static void saveSpeed(Context context, float value) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
                .putFloat("speed", normalize(value)).apply();
    }

    static String voice(Context context) {
        return context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString("voice", "");
    }

    static String engine(Context context) {
        return context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString("engine", "");
    }

    static void saveVoice(Context context, String engine, String voice) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
                .putString("engine", engine == null ? "" : engine)
                .putString("voice", voice == null ? "" : voice).apply();
    }
}
