package com.jiyue.reader;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Splits source text into speakable fragments while preserving the original UTF-16 ranges.
 * The caller may feed a chapter in arbitrary chunks; finish() scans the accumulated text.
 */
final class SpeechSegmenter {
    static final int DEFAULT_MAX_LENGTH = 160;
    private static final Set<String> ABBREVIATIONS = new HashSet<>(Arrays.asList(
            "mr", "mrs", "ms", "dr", "prof", "sr", "jr", "st", "vs", "etc", "no", "fig",
            "vol", "ch", "e.g", "i.e", "a.m", "p.m", "inc", "ltd", "co", "u.s", "u.k",
            "approx", "dept", "est", "min", "max"));

    static final class Segment {
        final int start, end;
        final String text;

        Segment(int start, int end, String text) {
            this.start = start;
            this.end = end;
            this.text = text;
        }
    }

    interface Sink {
        void onSegment(Segment segment);
    }

    private final int maxLength;
    private final StringBuilder pending = new StringBuilder();
    private int base = -1;

    SpeechSegmenter() {
        this(DEFAULT_MAX_LENGTH);
    }

    SpeechSegmenter(int maxLength) {
        this.maxLength = Math.max(4, maxLength);
    }

    void feed(CharSequence chunk, int offset) {
        if (chunk == null || chunk.length() == 0) return;
        if (base < 0) base = offset;
        pending.append(chunk);
    }

    void finish(Sink sink) {
        if (base < 0) base = 0;
        scan(pending, base, maxLength, sink);
        pending.setLength(0);
        base = -1;
    }

    static void scan(CharSequence text, int maxLength, Sink sink) {
        scan(text, 0, maxLength, sink);
    }

    static Segment firstAtOrAfter(CharSequence text, int offset, int maxLength) {
        final Segment[] found = new Segment[1];
        final int minimum = Math.max(0, offset);
        scan(text, 0, maxLength, segment -> {
            if (found[0] == null && segment.end > minimum) found[0] = segment;
        });
        return found[0];
    }

    private static void scan(CharSequence text, int base, int maxLength, Sink sink) {
        int maximum = Math.max(4, maxLength);
        int n = text.length();
        int index = 0;
        while (index < n) {
            int limit = Math.min(n, index + maximum);
            int end = sentenceEnd(text, index, n);
            int split = end <= limit ? end : longSplit(text, index, limit);
            emit(text, base, index, split, sink);
            index = split;
        }
    }

    private static void emit(CharSequence text, int base, int start, int end, Sink sink) {
        int from = start, to = end;
        while (from < to && isWhitespace(text.charAt(from))) from++;
        while (to > from && isWhitespace(text.charAt(to - 1))) to--;
        if (from >= to) return;
        sink.onSegment(new Segment(base + start, base + end,
                text.subSequence(from, to).toString()));
    }

    private static int sentenceEnd(CharSequence text, int start, int n) {
        for (int i = start; i < n; i++) {
            char c = text.charAt(i);
            if (c == '\n' || c == '\r') {
                if (c == '\r' && i + 1 < n && text.charAt(i + 1) == '\n') return i + 2;
                return i + 1;
            }
            if (isTerminator(c)) {
                int end = i + 1;
                while (end < n && (isTerminator(text.charAt(end)) || isClosing(text.charAt(end)))) {
                    end++;
                }
                return end;
            }
            if (c == '.' && periodBoundary(text, start, i, n)) {
                int end = i + 1;
                while (end < n && (text.charAt(end) == '.' || isClosing(text.charAt(end)))) end++;
                return end;
            }
        }
        return n;
    }

    private static boolean periodBoundary(CharSequence text, int start, int dot, int n) {
        if (dot + 1 >= n) return !abbreviated(text, start, dot);
        char next = text.charAt(dot + 1);
        char prev = dot > start ? text.charAt(dot - 1) : '\0';
        if (next == '.') return false;
        if (Character.isDigit(prev) && Character.isDigit(next)) return false;
        if (Character.isLetterOrDigit(next)) return false;
        if (!(isWhitespace(next) || isClosing(next) || next == '\n' || next == '\r'
                || isTerminator(next))) return false;
        return !abbreviated(text, start, dot);
    }

    private static boolean abbreviated(CharSequence text, int start, int dot) {
        int from = dot - 1;
        while (from >= start && (Character.isLetter(text.charAt(from)) || text.charAt(from) == '.')) {
            from--;
        }
        String word = text.subSequence(from + 1, dot).toString().toLowerCase(Locale.ROOT);
        if (word.isEmpty()) return false;
        if (ABBREVIATIONS.contains(word)) return true;
        char last = text.charAt(dot - 1);
        return word.length() == 1 && Character.isUpperCase(last);
    }

    private static int longSplit(CharSequence text, int start, int limit) {
        int n = text.length();
        int end = limit;
        for (int i = limit - 1; i > start; i--) {
            if (isSplitPunctuation(text.charAt(i))) {
                end = i + 1;
                break;
            }
        }
        if (end <= start) end = limit;
        if (end < n && end > start && Character.isHighSurrogate(text.charAt(end - 1))
                && Character.isLowSurrogate(text.charAt(end))) {
            if (end - 1 > start) end--;
            else end++;
        }
        if (end <= start) end = Math.min(n, start + 1);
        if (end < n && end > start && Character.isHighSurrogate(text.charAt(end - 1))
                && Character.isLowSurrogate(text.charAt(end))) {
            end = Math.min(n, end + 1);
        }
        return Math.min(end, n);
    }

    private static boolean isTerminator(char c) {
        return c == '。' || c == '！' || c == '？' || c == '!' || c == '?' || c == '…' || c == '．';
    }

    private static boolean isClosing(char c) {
        return c == '”' || c == '’' || c == '」' || c == '』' || c == '》' || c == '）'
                || c == '】' || c == '〕' || c == '〉' || c == '"' || c == '\'' || c == ')'
                || c == ']' || c == '}';
    }

    private static boolean isSplitPunctuation(char c) {
        return c == '，' || c == ',' || c == '；' || c == ';' || c == '：' || c == ':'
                || c == '、' || c == '—' || c == '-' || c == ' ' || c == '\t' || c == '\u3000';
    }

    private static boolean isWhitespace(char c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c);
    }
}
