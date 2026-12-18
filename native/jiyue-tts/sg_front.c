/* Mandarin and English labels for the local Sogou network. */
#include "sg_internal.h"
#include "sg_dictionary.h"
#include "sg_context.h"

enum { PAUSE = 1, SHORT_PAUSE = 2, SILENCE = 3, SYLLABLE = 222, GROUP = 223,
       PHRASE = 224, END = 225 };

static int internal_marker(int c) {
    return c == SG_WORD_BOUNDARY_MARKER || c == SG_GROUP_PAUSE_MARKER ||
           c == SG_EXPLICIT_PAUSE_MARKER;
}

static int contains(const unsigned *set, unsigned c) {
    while (*set && *set != c) ++set;
    return *set != 0;
}

/* Decode one scalar without reading beyond a truncated NUL-terminated string. */
static int next_scalar(const unsigned char **cursor) {
    const unsigned char *p = *cursor;
    unsigned c = *p++;
    if (c < 128) {
        if (c) *cursor = p;
        return (int)c;
    }
    if (c < 0xc2 || c > 0xf4) return -1;
    int n = c < 0xe0 ? 1 : c < 0xf0 ? 2 : 3;
    unsigned minimum = n == 1 ? 0x80 : n == 2 ? 0x800 : 0x10000;
    c &= 0x7fU >> (n + 1);
    while (n--) {
        unsigned tail = *p++;
        if ((tail & 0xc0) != 0x80) return -1;
        c = (c << 6) | (tail & 0x3f);
    }
    if (c < minimum || (c >= 0xd800 && c <= 0xdfff) || c > 0x10ffff) return -1;
    *cursor = p;
    return (int)c;
}

/* The mixed frontend needs to distinguish punctuation in each language. */
int sg_read_scalar(const unsigned char **cursor) { return next_scalar(cursor); }

/* The lexicon is sorted by Unicode scalar sequence. Each packed entry is
 * (codepoint << 12) | reading. Narrow the prefix range by one scalar each step. */
static unsigned at_depth(const unsigned *offsets, unsigned index, unsigned depth) {
    unsigned start = offsets[index];
    if (start + depth >= offsets[index + 1]) return 0;
    return sg_entries[start + depth] >> 12;
}

static unsigned bound(const unsigned *offsets, unsigned lo, unsigned hi, unsigned depth, unsigned c) {
    while (lo < hi) {
        unsigned mid = lo + (hi - lo) / 2;
        if (at_depth(offsets, mid, depth) < c) lo = mid + 1;
        else hi = mid;
    }
    return lo;
}

static unsigned find_word(const unsigned *offsets, unsigned hi,
                          const unsigned char **cursor, unsigned *offset) {
    unsigned lo = 0;
    const unsigned char *p = *cursor;
    unsigned matched = 0;
    for (unsigned depth = 0; depth < SG_MAX_WORD && lo < hi; ++depth) {
        int scalar = next_scalar(&p);
        if (scalar <= 0) break;
        lo = bound(offsets, lo, hi, depth, (unsigned)scalar);
        hi = bound(offsets, lo, hi, depth, (unsigned)scalar + 1);
        if (lo < hi && offsets[lo + 1] - offsets[lo] == depth + 1) {
            *cursor = p;
            *offset = offsets[lo++];
            matched = depth + 1;
        }
    }
    return matched;
}

static unsigned longest_word(const unsigned char **cursor, unsigned *offset) {
    return find_word(sg_word_offsets, sizeof(sg_word_offsets)/sizeof(unsigned) - 1, cursor, offset);
}

/* Prefer the native reading on a tie. X40 and VoiceAI only see the
 * shared dictionary and retain their own pronunciation and segmentation. */
static unsigned durian_word(const unsigned char **cursor, unsigned *offset) {
    const unsigned char *p = *cursor;
    unsigned shared = longest_word(cursor, offset);
    unsigned entry = 0;
    unsigned count = find_word(sg_phrase_offsets, sizeof(sg_phrase_offsets)/sizeof(unsigned) - 1,
                               &p, &entry);
    if (!count || count < shared) return shared;
    *cursor = p;
    *offset = entry;
    return count;
}

/* Advance only over a shared entry. The caller handles unrecognized characters. */
const unsigned char *sg_word_end(const unsigned char *cursor) {
    unsigned offset;
    longest_word(&cursor, &offset);
    return cursor;
}

/* Sogou character rules are ordered within each headword. Offsets refer to
 * Unicode scalars in the original span, including intervening punctuation. */
static unsigned context_reading(unsigned scalar, unsigned fallback,
                                const unsigned char *text, const unsigned char *left,
                                const unsigned char *right) {
    const unsigned size = sizeof(sg_context) / sizeof(sg_context[0]);
    unsigned lo = 0, hi = size;
    while (lo < hi) {
        unsigned mid = lo + (hi - lo) / 2;
        if (sg_context[mid].scalar < scalar) lo = mid + 1;
        else hi = mid;
    }
    if (lo == size || sg_context[lo].scalar != scalar) return fallback;

    unsigned around[7] = {0};
    /* Synthetic group boundaries do not occupy dictionary context slots. */
    for (int i = 1; i <= 3 && left > text;) {
        do --left; while (left > text && (*left & 0xc0) == 0x80);
        if (internal_marker(*left)) continue;
        const unsigned char *previous = left;
        around[3 - i] = next_scalar(&previous);
        ++i;
    }
    for (int i = 1; i <= 3 && *right;) {
        int c = next_scalar(&right);
        if (c < 0) break; /* The main loop reports invalid UTF-8. */
        if (internal_marker(c)) continue;
        around[3 + i] = (unsigned)c;
        ++i;
    }
    for (; lo < size && sg_context[lo].scalar == scalar; ++lo) {
        int j = 0;
        while (j < 3 && sg_context[lo].shift[j]) {
            unsigned c = around[3 + sg_context[lo].shift[j]];
            if (!contains(sg_context[lo].allowed[j], c)) break;
            ++j;
        }
        if (j == 3 || !sg_context[lo].shift[j]) return sg_context[lo].reading;
    }
    return fallback;
}

/* Positive strengths let real punctuation override adjacent group markers. */
static int punctuation(int c) {
    switch (c) {
        case SG_GROUP_PAUSE_MARKER:
            return SG_GROUP_PAUSE_STRENGTH;
        case '\n': case '.': case '!': case '?':
        case 0x3002: case 0x2026: case 0xff01: case 0xff1f:
            return 10;
        case ',': case ';': case ':':
        case 0x3001: case 0xff0c: case 0xff1b: case 0xff1a:
            return 8;
        case ' ': case '\t': case '\r': case '\v': case '\f': case 0x3000:
        case 0xa0: case '"': case '\'': case '(': case ')': case '[': case ']':
        case '{': case '}': case '-': case '/': case 0xff08: case 0xff09:
        case 0x2014: case 0x2018: case 0x2019: case 0x201c: case 0x201d:
        case 0x00b7: case 0xfeff:
            return 0;
        default:
            return (c >= 0x3008 && c <= 0x301b) ? 0 : -1;
    }
}

/* Share the packed Mandarin lexicon with the X40 frontend. The caller
 * advances one word or punctuation scalar at a time and supplies a buffer
 * measured in syllables. A zero result denotes punctuation or whitespace. */
int sg_mandarin_word(const unsigned char **cursor, int *packed, int capacity, int *pause) {
    unsigned offset = 0;
    unsigned count = longest_word(cursor, &offset);
    *pause = 0;
    if (!count) {
        int kind = punctuation(next_scalar(cursor));
        if (kind < 0) return kind;
        *pause = kind;
        return 0;
    }
    if ((int)count > capacity) return -2;
    for (unsigned j = 0; j < count; ++j)
        packed[j] = sg_syllables[sg_entries[offset + j] & 4095] & 0xffffff;
    return (int)count;
}

static unsigned char lower(unsigned char c) {
    return c >= 'A' && c <= 'Z' ? (unsigned char)(c + 'a' - 'A') : c;
}

static int letter(unsigned char c) { return lower(c) >= 'a' && lower(c) <= 'z'; }

static int compare(const unsigned char *a, int na, const unsigned char *b, int nb) {
    for (int i = 0; i < na && i < nb; ++i)
        if (a[i] != b[i]) return a[i] - b[i];
    return na - nb;
}

/* Each dictionary block starts with a full word. Within a block, recover
 * words using the prefix length, suffix length and pronunciation length. */
static const unsigned char *lookup_en(const unsigned char *word, int length, int *count) {
    unsigned lo = 0, hi = sizeof(sg_en_offsets) / sizeof(sg_en_offsets[0]) - 1;
    while (lo + 1 < hi) {
        unsigned mid = lo + (hi - lo) / 2;
        const unsigned char *start = sg_en + sg_en_offsets[mid];
        if (compare(start + 3, start[1], word, length) <= 0) lo = mid;
        else hi = mid;
    }
    unsigned char entry[SG_EN_MAX];
    for (unsigned i = sg_en_offsets[lo]; i < sg_en_offsets[lo + 1];) {
        int prefix = sg_en[i++], suffix = sg_en[i++], size = sg_en[i++];
        memcpy(entry + prefix, sg_en + i, (size_t)suffix);
        i += suffix;
        int order = compare(entry, prefix + suffix, word, length);
        if (!order) {
            *count = size;
            return sg_en + i;
        }
        if (order > 0) break;
        i += size;
    }
    return NULL;
}

/* Output packed CMU readings, separated by -1, for either acoustic frontend. */
int sg_english_word(const unsigned char **cursor, int *packed, int capacity) {
    const unsigned char *start = *cursor;
    unsigned char key[SG_EN_MAX];
    int upper = 1, size = 0;
    while (letter(**cursor) || (**cursor == '\'' && letter((*cursor)[1]))) {
        unsigned char c = *(*cursor)++;
        if (c == lower(c)) upper = 0;
        if (size < SG_EN_MAX) key[size++] = lower(c);
    }
    int n = 0, count = 0;
    const unsigned char *reading = NULL;
    if (*cursor - start <= SG_EN_MAX && !(upper && size <= 3))
        reading = lookup_en(key, size, &count);
    /* Unknown words and short uppercase abbreviations are spelled locally. */
    int spell = !reading;
    for (const unsigned char *p = start; p < *cursor; ++p) {
        if (spell) {
            if (!letter(*p)) continue;
            unsigned char c = lower(*p);
            static const unsigned char name_a[] = {12 | (2 << 6)}; /* EY1 */
            if (c == 'a') { reading = name_a; count = 1; }
            else reading = lookup_en(&c, 1, &count);
            if (!reading) return -1;
        }
        if (capacity - n < count + 1) return -2;
        for (int j = 0; j < count; ++j) packed[n++] = reading[j];
        packed[n++] = -1;
        if (!spell) break;
    }
    return n;
}

/* gen_durian_feat_zh (ARM64 0x20e5b8) receives the text analyzer's
 * normalized boundaries. Its actual labels differ from dict.dat's initial
 * punctuation classes. A comma uses pau and a sentence break uses sil. */
enum { WORD_EDGE = 1, PHRASE_EDGE, PROSODIC_PAUSE, EXPLICIT_SPACE, COMMA_EDGE, SENTENCE_EDGE };

static int sogou_boundary(int c) {
    if (c == SG_EXPLICIT_PAUSE_MARKER || c == ' ') return EXPLICIT_SPACE;
    if (c == SG_WORD_BOUNDARY_MARKER || c == '(' || c == 0xff08) return WORD_EDGE;
    if (c == SG_GROUP_PAUSE_MARKER) return PHRASE_EDGE;
    if (c == ',' || c == 0xff0c) return COMMA_EDGE;
    if (c == 0x3001 || c == 0x2026 || c == 0x3002 || c == 0xff01 || c == 0xff1f ||
        c == 0xff1a || c == 0xff1b || c == '!' || c == '?' || c == ':' || c == ';' ||
        c == '\n') return SENTENCE_EDGE;
    if (contains(sg_punc_w, c) || contains(sg_punc_m, c) || contains(sg_punc_str, c)) return 0;
    return punctuation(c) < 0 ? -1 : 0;
}

#include "sg_english.h"

static int english_labels(const unsigned char **cursor, int *phones, int *tones,
                          int *languages, int capacity) {
    int packed[SG_MAX_PHONES];
    int size = sg_english_word(cursor, packed, SG_MAX_PHONES);
    if (size < 0) return size;
    return sg_english_labels(packed, size, phones, tones, languages, capacity);
}

static int has_han(const unsigned char *p) {
    while (*p) {
        int c = next_scalar(&p);
        if (c < 0) return 0;
        if (sg_is_han(c)) return 1;
    }
    return 0;
}

/* Only merge productive suffixes. An independent er2 (女儿, 儿子)
 * must keep its own syllable and tone. IDs follow the rhotic final bank. */
static int rhotic(int before, int previous) {
    switch (previous) {
        case U'会': return 89; /* ueir */
        case U'点': return 79; /* iar */
        case U'那': case U'哪': return 72; /* ar */
        case U'孩': return before == U'小' || before == U'女' ? 72 : 0;
        case U'这': return 17; /* er */
        case U'玩': case U'块': case U'花': return 88; /* uar */
        case U'鸟': return 78; /* iaor */
        case U'猫': return 71; /* aor */
        case U'今': return 83; /* ir */
        case U'事': return 73; /* eir */
        default: return 0;
    }
}

/* Fallback when the caller has no lexical hints. Attach particles and
 * calendar units to their stems. Keep a final three-syllable foot together. */
static int group_end(int size, int scalar, int before, const unsigned char *rest) {
    const unsigned char *start = rest;
    int next = next_scalar(&rest);
    if (!sg_is_han(next)) return size >= 2;
    int after = next_scalar(&rest);
    if (next == U'儿' && rhotic(before, scalar)) return 0;
    if (size == 1) {
        if (contains(U"零〇一二三四五六七八九十", next) &&
            contains(U"零〇一二三四五六七八九十", after) &&
            !contains(U"第零〇一二三四五六七八九十", scalar)) return 1;
        if (!sg_is_han(after) || after == scalar) return 0;
        if (scalar == U'去' || (next == U'什' && after == U'么')) return 1;
        if (contains(U"他她", scalar) && !contains(U"在和的把就也", next)) return 1;
        if (contains(U"我你听是", scalar)) {
            if (contains(U"很不一", next)) return 1;
            unsigned offset;
            return durian_word(&start, &offset) > 1;
        }
        if (contains(U"过了", after) && sg_is_han(next_scalar(&rest)) && next != scalar)
            return 1;
        return 0;
    }
    if (size == 2) {
        if (contains(U"了一", scalar) && before == next) return 0;
        if (contains(U"的们了着过吗呀呢吧嘛啦", next)) return 0;
        if (contains(U"年月日号章点元", next) && contains(U"零〇一二三四五六七八九十", scalar)) return 0;
        if (contains(U"这那", before) && contains(U"个本只扇位", scalar)) return 0;
        if (!sg_is_han(after) && !(contains(U"好您", next) && sogou_boundary(after) == SENTENCE_EDGE)
            && !contains(U"和与见说", next)) return 0;
    }
    if (size == 3 && before == U'了' && next == U'说') return 0;
    return 1;
}

static int final_digits(const unsigned char *p) {
    int count = 0, c;
    while (contains(U"零〇一二三四五六七八九", c = next_scalar(&p))) ++count;
    return count >= 3 && c == U'。';
}

/* Apply sandhi to the initial and final together. The model has separate
 * channels for a lexical second tone and a third tone in connected speech. */
static void sandhi(int *tones, int first, int limit, int previous, int current,
                   int before, int tone, int same_group) {
    int t = tones[first];
    if (t == 3 && tone == 3 && same_group) t = 6;
    if (previous == U'不' && t == 4 && tone == 4) t = 2;
    if (previous == U'一' && before != U'第' && t != 5) {
        if (before == current && !contains(U"零〇一二三四五六七八九十", current)) t = 5;
        else if (t == 1 && !contains(U"零〇一二三四五六七八九", current)
                && !contains(U"零〇一二三四五六七八九十", before))
            t = tone == 4 ? 2 : 4;
    }
    for (int i = first; i < limit; ++i) tones[i] = t;
}

/* The standalone prefix ends with sil. In a joined sequence its slot is
 * either a pause or, for a boundary alone, the next syllable's first phone. */
int sg_join_labels(const int *phones, int labels) {
    if (!phones || labels <= 0) return 0;
    int last = phones[labels - 1];
    return last == PAUSE || last == SHORT_PAUSE || last == SILENCE ? labels : labels - 1;
}

/* Return the label count, zero for a silent span or a negative error. Capacity is in int elements
 * per output array. All three arrays are written in lockstep. */
int sg_front_paused(const char *text, int *phones, int *tones, int *languages,
                    int capacity, uint8_t *pauses) {
    if (!text || !phones || !tones || !languages) return -1;
    if (capacity < 2) return -2;
    const unsigned char *cursor = (const unsigned char *)text;
    int n = 1, pending = 0, group_size = 0, marked = -1, mixed = -1;
    int previous = 0, before = 0, first = 0;
    phones[0] = SILENCE;
    tones[0] = languages[0] = 0;
    while (*cursor) {
        unsigned offset = 0;
        const unsigned char *start = cursor;
        int is_english = letter(*cursor);
        unsigned count = is_english ? 0 : durian_word(&cursor, &offset);
        if (!is_english && !count) {
            int c = next_scalar(&cursor);
            int kind = sogou_boundary(c);
            if (kind < 0) return -1;
            if (c != SG_WORD_BOUNDARY_MARKER && c != SG_GROUP_PAUSE_MARKER) {
                marked = -1;
                previous = before = 0;
            }
            if (kind > pending && n > 1) pending = kind;
            continue;
        }
        if (n > 1 && ((languages[n - 2] == 2) != is_english ||
                      (is_english && pending == EXPLICIT_SPACE))) pending = WORD_EDGE;
        if (pending) {
            phones[n - 1] = pending >= COMMA_EDGE ? END : pending == WORD_EDGE ? GROUP : PHRASE;
            tones[n - 1] = 7;
            if (pending >= PROSODIC_PAUSE) {
                if (n == capacity) return -2;
                phones[n] = pending == SENTENCE_EDGE ? SILENCE : PAUSE;
                if (pending == EXPLICIT_SPACE && pauses) pauses[n] = 1;
                tones[n] = languages[n] = 0;
                ++n;
                previous = before = 0;
            }
            pending = group_size = 0;
        }
        if (is_english) {
            previous = before = 0;
            if (mixed < 0) mixed = n > 1 || has_han(cursor);
            int added = mixed
                ? sg_mixed_english(&cursor, phones + n, tones + n, languages + n, capacity - n)
                : english_labels(&cursor, phones + n, tones + n, languages + n, capacity - n);
            if (added < 0) return added;
            n += added;
            group_size = 0;
            marked = -1;
            continue;
        }
        if (marked < 0) marked = sg_has_word_hints(start);
        for (unsigned j = 0; j < count; ++j) {
            unsigned entry = sg_entries[offset + j];
            int scalar = (int)(entry >> 12);
            unsigned packed = sg_syllables[entry & 4095];
            /* Keep phrase pronunciations and tone sandhi intact. Other engines
             * use sg_mandarin_word and do not inherit Sogou's character rules. */
            if (count == 1)
                packed = context_reading(sg_entries[offset] >> 12, packed,
                                         (const unsigned char *)text, start, cursor);
            int initial = (int)((packed >> 16) & 255);
            int final = (int)((packed >> 8) & 255);
            int tone = packed & (1u << 24) ? 6 : (int)(packed & 255);
            if (scalar == U'二') final = 72; /* ar4, distinct from 儿 er2 */
            if (scalar == U'嗯' && count == 1) { final = 15; tone = 4; } /* en4 */
            if (scalar == U'上' && contains(U"早晚", previous)) tone = 5;
            if (scalar == U'过' && contains(U"吹流走路经", previous)) tone = 4;
            if (scalar == U'朴' && count == 1) {
                const unsigned char *p = cursor;
                if (contains(U"宝智有", next_scalar(&p))) { final = 25; tone = 2; }
            }
            int suffix = packed & (1u << 25) ? final :
                         scalar == U'儿' && j + 1 == count ? rhotic(before, previous) : 0;
            if (suffix && previous && phones[n - 1] == SYLLABLE) {
                phones[n - 2] = suffix;
                if (!marked && j + 1 == count && group_end(group_size, scalar, previous, cursor)) {
                    phones[n - 1] = GROUP;
                    tones[n - 1] = 7;
                    group_size = 0;
                }
                previous = before = 0;
                continue;
            }
            if (previous)
                sandhi(tones, first, n - 1, previous, scalar, before, tone == 6 ? 3 : tone,
                       phones[n - 1] == SYLLABLE || (phones[n - 1] == GROUP &&
                       (!before || (previous == U'点' && contains(U"零一二三四五六七八九", scalar)))));
            before = previous;
            previous = scalar;
            first = n;
            if (capacity - n < (initial ? 3 : 2)) return -2;
            if (initial) {
                phones[n] = initial;
                tones[n] = tone;
                languages[n++] = 1;
            }
            phones[n] = final;
            tones[n] = tone;
            languages[n++] = 1;
            ++group_size;
            int end_group = !marked && j + 1 == count &&
                            group_end(group_size, scalar, before, cursor);
            /* Word pronunciations do not always delimit prosodic words.
             * Preserve the two halves of idioms and the interrogative 什么. */
            if (!marked && j + 2 < count && sg_entries[offset+j+1] >> 12 == U'什' &&
                sg_entries[offset+j+2] >> 12 == U'么') end_group = 1;
            if (!marked && j == 0 && count == 3 && scalar == U'很') end_group = 1;
            if (!marked && j == 0 && group_size == 3 && contains(U"个本只扇位", before))
                end_group = 1;
            if (!marked && j == 0 && group_size == 2 && contains(U"上下进出", scalar) &&
                contains(U"走跑跳爬冲飞", before)) end_group = 1;
            if (!marked && j == 1 && count == 4 && group_size == 2 &&
                (packed & (1u << 26))) end_group = 1;
            /* The pronunciation dictionary can include an entire greeting.
             * Its closing accented syllable may still start a new foot. */
            if (!marked && group_size == 2 && j + 2 == count &&
                contains(U"好您", sg_entries[offset + j + 1] >> 12)) {
                const unsigned char *p = cursor;
                end_group = sogou_boundary(next_scalar(&p)) == SENTENCE_EDGE;
            }
            if (end_group && group_size >= 2 && !contains(U"零〇一二三四五六七八九十", scalar)
                    && final_digits(cursor)) pending = PROSODIC_PAUSE;
            if (!marked && count == 1 && scalar == U'啊') {
                const unsigned char *p = cursor;
                int next = next_scalar(&p);
                int after = sg_is_han(next) ? next_scalar(&p) : 0;
                if (n == 2 && sg_is_han(after) &&
                    (next != scalar || after != scalar || next_scalar(&p) == scalar))
                    pending = PROSODIC_PAUSE;
                if (before == scalar && next == scalar) end_group = 0;
            }
            phones[n] = end_group ? GROUP : SYLLABLE;
            tones[n] = end_group ? 7 : 0;
            languages[n++] = 0;
            if (end_group) group_size = 0;
        }
    }
    if (n == 1) return 0;
    if (n == capacity) return -2;
    phones[n - 1] = END;
    tones[n - 1] = 7;
    phones[n] = SILENCE;
    tones[n] = languages[n] = 0;
    return n + 1;
}

int sg_front(const char *text, int *phones, int *tones, int *languages, int capacity) {
    return sg_front_paused(text, phones, tones, languages, capacity, NULL);
}
