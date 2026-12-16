package com.jiyue.reader;

import java.text.BreakIterator;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Splits source text into speakable fragments while preserving the original UTF-16 ranges.
 * The caller may feed a chapter in arbitrary chunks; finish() scans the accumulated text.
 */
final class SpeechSegmenter {
    static final int DEFAULT_MAX_LENGTH = 160;
    private static final int MIN_TAIL = 8;
    private static final ThreadLocal<BreakIterator> WORDS =
            ThreadLocal.withInitial(() -> BreakIterator.getWordInstance(Locale.CHINESE));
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

    /** One playback job, with the original chapter coordinates of each sentence intact. */
    static final class Batch {
        final List<Segment> sentences = new ArrayList<>();
        final String text;
        final Segment next;

        Batch(CharSequence chapter, Segment first, ReadingVoice voice) {
            StringBuilder spoken = new StringBuilder(first.text);
            sentences.add(first);
            Segment current = first;
            int count = first.text.length();
            while (true) {
                Segment candidate = next(chapter, current.end, voice.segmentLength());
                if (candidate == null || count >= voice.batchTarget()
                        || hasBlankLine(chapter, current, candidate)
                        || !hasSpeech(current) || !hasSpeech(candidate)) {
                    next = candidate;
                    break;
                }
                // Give native a definite boundary even after quotes, ellipses and
                // English periods. Separators are never counted as chapter text.
                spoken.append('\n').append(candidate.text);
                count += candidate.text.length();
                sentences.add(candidate);
                current = candidate;
            }
            text = spoken.toString();
        }

        private static boolean hasSpeech(Segment segment) {
            return segment.text.codePoints().anyMatch(Character::isLetterOrDigit);
        }

        private static boolean hasBlankLine(CharSequence chapter, Segment left, Segment right) {
            int breaks = 0;
            for (int i = left.end - 1; i < right.start; i++) {
                char c = chapter.charAt(i);
                if (c == '\n' || (c == '\r' && chapter.charAt(i + 1) != '\n')) {
                    if (++breaks == 2) return true;
                }
            }
            return false;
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
        return firstAtOrAfter(text, 0, offset, maxLength);
    }

    static Segment firstAtOrAfter(CharSequence text, int start, int offset, int maxLength) {
        return find(text, 0, start, Math.max(start, offset), maxLength);
    }

    /** Continue at a known segment boundary without rescanning the chapter. */
    static Segment next(CharSequence text, int start, int maxLength) {
        return find(text, 0, start, start, maxLength);
    }

    private static void scan(CharSequence text, int base, int maxLength, Sink sink) {
        int start = 0;
        Segment segment;
        while ((segment = find(text, base, start, start, maxLength)) != null) {
            sink.onSegment(segment);
            start = segment.end - base;
        }
    }

    private static Segment find(CharSequence text, int base, int start, int minimum, int maxLength) {
        int maximum = Math.max(4, maxLength);
        int n = text.length();
        while (start < n) {
            // Keep indentation in the bookmark, but don't spend synthesis capacity on it.
            int from = start;
            while (from < n && isWhitespace(text.charAt(from))
                    && text.charAt(from) != '\n' && text.charAt(from) != '\r') from++;
            if (from == n) return null;
            int limit = from + Math.min(n - from, maximum);
            int end = sentenceEnd(text, from, limit, n);
            int split = end <= limit ? end : longSplit(text, from, limit);
            if (split > minimum) {
                int to = split;
                while (to > from && isWhitespace(text.charAt(to - 1))) to--;
                if (from < to) {
                    return new Segment(base + start, base + split,
                            text.subSequence(from, to).toString());
                }
            }
            start = split;
        }
        return null;
    }

    private static int sentenceEnd(CharSequence text, int start, int limit, int n) {
        for (int i = start; i < limit; i++) {
            char c = text.charAt(i);
            if (c == '\n' || c == '\r') {
                if (c == '\r' && i + 1 < n && text.charAt(i + 1) == '\n') return i + 2;
                return i + 1;
            }
            if (isTerminator(c) && !(c == '．' && insideToken(text, i))) {
                int end = i + 1;
                while (end <= limit && end < n && (isTerminator(text.charAt(end)) || isClosing(text.charAt(end)))) {
                    end++;
                }
                return end;
            }
            if (c == '.' && periodBoundary(text, start, i, n)) {
                int end = i + 1;
                while (end <= limit && end < n && (text.charAt(end) == '.' || isClosing(text.charAt(end)))) end++;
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
        int window = limit - start;
        int end = limit;
        // Look only as far as a short tail. The next sentence may be followed by
        // thousands more characters, so chapter length is not a useful proxy.
        if (window >= 2 * MIN_TAIL) {
            int tail = 0;
            while (tail < MIN_TAIL && limit + tail < n) {
                int at = limit + tail;
                char c = text.charAt(at);
                if (c == '\r' || c == '\n') break;
                tail++;
                if ((isTerminator(c) && !(c == '．' && insideToken(text, at))) || isClosing(c)
                        || (c == '.' && periodBoundary(text, start, at, n))) break;
            }
            if (tail > 0) end -= MIN_TAIL - tail;
        }
        // Prefer a clause break in the latter part of the window. An early
        // "他说，" shouldn't become an isolated utterance ahead of a long quote.
        int minimum = start + Math.min(15, window / 3);
        int space = -1;
        for (int i = end - 1; i > minimum; i--) {
            char c = text.charAt(i);
            if (isWhitespace(c)) {
                if (space < 0) space = i + 1;
            } else if (isSplitPunctuation(c) && !insideToken(text, i)) {
                return i + 1;
            }
        }
        if (space >= 0) return space;
        // Ask the device's word breaker only at a forced Han-to-Han cut. Keep
        // a small local context so a seek never sends the entire chapter to ICU.
        if (window >= 2 * MIN_TAIL && end < n && Character.isIdeographic(text.charAt(end - 1))
                && Character.isIdeographic(text.charAt(end))) {
            int from = Math.max(start, end - 2 * MIN_TAIL);
            int to = end + Math.min(n - end, MIN_TAIL);
            BreakIterator words = WORDS.get();
            words.setText(text.subSequence(from, to).toString());
            int boundary = words.preceding(end - from + 1);
            if (boundary > 0 && from + boundary >= end - MIN_TAIL) return from + boundary;
        }
        // An English word, amount or date may start immediately after a Han character.
        if (end < n && (tokenChar(text.charAt(end)) || insideToken(text, end))) {
            int before = end;
            while (before > start && (tokenChar(text.charAt(before - 1))
                    || insideToken(text, before - 1))) before--;
            if (before > start) end = before;
        }
        if (end < n && Character.isHighSurrogate(text.charAt(end - 1))
                && Character.isLowSurrogate(text.charAt(end))) end--;
        return end;
    }

    private static boolean tokenChar(char c) {
        return Character.isDigit(c) || (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                || (c >= 'Ａ' && c <= 'Ｚ') || (c >= 'ａ' && c <= 'ｚ');
    }

    private static boolean insideToken(CharSequence text, int i) {
        char c = text.charAt(i);
        char prev = i > 0 ? text.charAt(i - 1) : 0;
        if ("年月日号元%％".indexOf(c) >= 0 && Character.isDigit(prev)) return true;
        if (i + 1 >= text.length()) return false;
        char next = text.charAt(i + 1);
        if ("￥¥$+-＋－".indexOf(c) >= 0 && Character.isDigit(next)) return true;
        if (c == '-' || c == '\'' || c == '’') return tokenChar(prev) && tokenChar(next);
        return ".,:/．：／".indexOf(c) >= 0 && Character.isDigit(prev) && Character.isDigit(next);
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

    static boolean isWhitespace(char c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c);
    }
}
