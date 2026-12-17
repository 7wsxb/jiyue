package com.jiyue.reader;

import android.content.Context;
import android.speech.tts.TextToSpeech;
import android.speech.tts.Voice;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Offline-only voice policy for the optional Android speech engine. */
final class SystemVoiceSelector {
    private SystemVoiceSelector() {}

    static boolean apply(Context context, TextToSpeech tts) {
        Set<Voice> available = null;
        Voice defaultVoice = null;
        String engine = "";
        try { available = tts.getVoices(); } catch (RuntimeException ignored) {}
        try { defaultVoice = tts.getDefaultVoice(); } catch (RuntimeException ignored) {}
        try {
            String value = tts.getDefaultEngine();
            if (value != null) engine = value;
        } catch (RuntimeException ignored) {}

        String previous = engine.equals(ReadAloudPreferences.engine(context))
                ? ReadAloudPreferences.voice(context) : "";
        for (Voice voice : candidates(available, defaultVoice, previous)) {
            try {
                int language = tts.setLanguage(voice.getLocale());
                if (language == TextToSpeech.LANG_MISSING_DATA
                        || language == TextToSpeech.LANG_NOT_SUPPORTED) continue;
                if (tts.setVoice(voice) == TextToSpeech.SUCCESS) {
                    ReadAloudPreferences.saveVoice(context, engine, voice.getName());
                    return true;
                }
            } catch (RuntimeException ignored) { /* Try the next local Chinese voice. */ }
        }
        return false;
    }

    static List<Voice> candidates(Set<Voice> available, Voice defaultVoice, String previous) {
        List<Voice> choices = new ArrayList<>();
        if (available != null) {
            for (Voice voice : available) if (isOfflineChinese(voice)) choices.add(voice);
        }
        if (isOfflineChinese(defaultVoice)) {
            choices.removeIf(voice -> sameVoice(voice, defaultVoice));
            choices.add(defaultVoice);
        }
        choices.sort(Comparator.comparingInt((Voice voice) -> {
            if (!previous.isEmpty() && previous.equals(voice.getName())) return -2;
            if (voice == defaultVoice) return -1;
            return voiceRank(voice);
        }).thenComparing(voice -> voice.getName() == null ? "" : voice.getName()));
        return choices;
    }

    private static boolean sameVoice(Voice first, Voice second) {
        return first.getName() != null && first.getName().equals(second.getName())
                && first.getLocale().equals(second.getLocale());
    }

    private static boolean isOfflineChinese(Voice voice) {
        if (voice == null || voice.getLocale() == null) return false;
        Locale locale = voice.getLocale();
        if (!"zh".equals(locale.getLanguage())) return false;
        try {
            if (voice.isNetworkConnectionRequired()) return false;
            Set<String> features = voice.getFeatures();
            return features == null || !features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static int voiceRank(Voice voice) {
        Locale locale = voice.getLocale();
        if (locale == null || !"zh".equals(locale.getLanguage())) return 3;
        String country = locale.getCountry();
        String script = locale.getScript();
        if ("CN".equals(country) || "Hans".equals(script)) return 0;
        if ("TW".equals(country) || "HK".equals(country) || "Hant".equals(script)) return 2;
        return 1;
    }
}
