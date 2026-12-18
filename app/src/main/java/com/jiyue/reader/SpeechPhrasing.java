package com.jiyue.reader;

import java.text.BreakIterator;
import java.util.Locale;

/** Intra-sentence rhythm for the offline voices. Offsets refer to the unmodified batch. */
final class SpeechPhrasing {
    // Shared with jy_synthesize_phrased. A word boundary carries no silence.
    static final byte PHRASE = 1, WORD = 2;
    private static final ThreadLocal<BreakIterator> WORDS =
            ThreadLocal.withInitial(() -> BreakIterator.getWordInstance(Locale.CHINESE));
    private static final String NUMERALS = "零〇一二两三四五六七八九十百千万亿点第";

    private SpeechPhrasing() {}

    static byte[] breaks(String text) {
        return breaks(text, false);
    }

    static byte[] breaks(String text, boolean wordsOnly) {
        byte[] before = new byte[text.length()];
        for (int i = 0; i < text.length();) {
            int start = i;
            while (i < text.length() && Character.isIdeographic(text.codePointAt(i)))
                i += Character.charCount(text.codePointAt(i));
            if (text.codePointCount(start, i) >= (wordsOnly ? 2 : 5))
                group(text.substring(start, i), start, before, wordsOnly);
            if (i == text.length()) break;
            if (!wordsOnly && i > start && i + 1 < text.length()
                    && (text.charAt(i) == ' ' || text.charAt(i) == '　')
                    && Character.isIdeographic(text.codePointAt(i + 1))) before[i] = PHRASE;
            i += Character.charCount(text.codePointAt(i));
        }
        for (byte b : before) if (b != 0) return before;
        return null;
    }

    private static void group(String line, int start, byte[] before, boolean wordsOnly) {
        BreakIterator words = WORDS.get();
        words.setText(line);
        // Count spoken characters while keeping all indices in source UTF-16.
        int previous = words.first(), boundary = words.next();
        int length = line.codePointCount(previous, boundary), groupLength = length;
        boolean dictionaryWord = length > 1;
        for (int next = words.next(); next != BreakIterator.DONE; next = words.next()) {
            int following = line.codePointCount(boundary, next);
            dictionaryWord |= following > 1;
            // VoiceAI needs actual word extents for its second pass, including
            // particles. It makes its own decision after duration prediction.
            byte level = wordsOnly ? WORD : boundaryLevel(line, boundary, groupLength, length, following);
            before[start + boundary] = level;
            if (level == PHRASE) groupLength = 0;
            groupLength += following;
            length = following;
            boundary = next;
        }
        // An iterator that returns every scalar separately provides no word
        // evidence. Leave that run to the native pronunciation dictionary.
        if (!dictionaryWord) java.util.Arrays.fill(before, start, start + line.length(), (byte) 0);
    }

    static byte boundaryLevel(String line, int at, int spoken, int previous, int following) {
        int left = line.codePointBefore(at), right = line.codePointAt(at);
        if (NUMERALS.indexOf(left) >= 0 || NUMERALS.indexOf(right) >= 0
                || "的地得把被给跟从向在和与或而对到将让不没很最正每这那去还".indexOf(left) >= 0
                || "的地得了着过吗呢吧啊呀嘛啦们儿".indexOf(right) >= 0
                || (following == 1 && "里内外中上下前后旁边".indexOf(right) >= 0)) return 0;
        // Aspect particles can complete a word without ending the verb phrase.
        if ("了着过".indexOf(left) >= 0) return WORD;
        // Keep short constituents visible to the duration model. Only promote
        // a boundary if a whole word can start the next phrase.
        if (spoken >= 3 && following > 1) return PHRASE;
        return previous > 1 || following > 1 || spoken == 1 ? WORD : 0;
    }
}
