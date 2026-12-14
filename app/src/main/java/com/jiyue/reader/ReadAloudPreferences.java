package com.jiyue.reader;

import android.content.Context;

/** Global read-aloud choices, kept independently of per-book bookmarks. */
final class ReadAloudPreferences {
    static final float[] SPEEDS = {0.75f, 1.0f, 1.25f, 1.5f, 2.0f};
    static final float DEFAULT_SPEED = 1.0f;
    private static final String FILE = "read-aloud";

    private ReadAloudPreferences() {}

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
