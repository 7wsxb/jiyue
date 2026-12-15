/* Mandarin and English labels for the local Sogou network. */
#include "sg_internal.h"
#include "sg_dictionary.h"

enum { PAUSE = 1, SILENCE = 3, SYLLABLE = 222, GROUP = 223, END = 225 };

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
static unsigned at_depth(unsigned index, unsigned depth) {
    unsigned start = sg_word_offsets[index];
    if (start + depth >= sg_word_offsets[index + 1]) return 0;
    return sg_entries[start + depth] >> 12;
}

static unsigned bound(unsigned lo, unsigned hi, unsigned depth, unsigned c) {
    while (lo < hi) {
        unsigned mid = lo + (hi - lo) / 2;
        if (at_depth(mid, depth) < c) lo = mid + 1;
        else hi = mid;
    }
    return lo;
}

static unsigned longest_word(const unsigned char **cursor, unsigned *offset) {
    unsigned lo = 0, hi = sizeof(sg_word_offsets) / sizeof(sg_word_offsets[0]) - 1;
    const unsigned char *p = *cursor;
    unsigned matched = 0;
    for (unsigned depth = 0; depth < SG_MAX_WORD && lo < hi; ++depth) {
        int scalar = next_scalar(&p);
        if (scalar <= 0) break;
        lo = bound(lo, hi, depth, (unsigned)scalar);
        hi = bound(lo, hi, depth, (unsigned)scalar + 1);
        if (lo < hi && sg_word_offsets[lo + 1] - sg_word_offsets[lo] == depth + 1) {
            *cursor = p;
            *offset = sg_word_offsets[lo++];
            matched = depth + 1;
        }
    }
    return matched;
}

/* -1 denotes unsupported input, 1 an audible pause, 0 ignored punctuation. */
static int punctuation(int c) {
    switch (c) {
        case '\n': case ',': case '.': case ';': case ':': case '!': case '?':
        case 0x3001: case 0x3002: case 0x2026: case 0xff0c: case 0xff1b:
        case 0xff1a: case 0xff01: case 0xff1f:
            return 1;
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
        int scalar = next_scalar(cursor);
        int kind = punctuation(scalar);
        if (kind <= 0) return kind;
        switch (scalar) {
            case '\n': case '.': case '!': case '?':
            case 0x3002: case 0x2026: case 0xff01: case 0xff1f:
                *pause = 10;
                break;
            default:
                *pause = 8;
        }
        return 0;
    }
    if ((int)count > capacity) return -2;
    for (unsigned j = 0; j < count; ++j)
        packed[j] = sg_syllables[sg_entries[offset + j] & 4095];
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

/* Return the label count, zero for a silent span or a negative error. Capacity is in int elements
 * per output array. All three arrays are written in lockstep. */
int sg_front(const char *text, int *phones, int *tones, int *languages, int capacity) {
    if (!text || !phones || !tones || !languages) return -1;
    if (capacity < 2) return -2;
    const unsigned char *cursor = (const unsigned char *)text;
    int n = 1, pending = 0, odd = 0;
    phones[0] = SILENCE;
    tones[0] = languages[0] = 0;
    while (*cursor) {
        unsigned offset = 0;
        int is_english = letter(*cursor);
        unsigned count = is_english ? 0 : longest_word(&cursor, &offset);
        if (!is_english && !count) {
            int kind = punctuation(next_scalar(&cursor));
            if (kind < 0) return -1;
            if (kind && n > 1) pending = 1;
            continue;
        }
        if (pending) {
            if (n == capacity) return -2;
            phones[n - 1] = END;
            tones[n - 1] = 7;
            phones[n] = PAUSE;
            tones[n] = languages[n] = 0;
            ++n;
            pending = odd = 0;
        }
        if (is_english) {
            int added = sg_english_word(&cursor, phones + n, capacity - n);
            if (added < 0) return added;
            for (int j = n; j < n + added; ++j) {
                int group = phones[j] < 0;
                phones[j] = group ? GROUP : 96 + (phones[j] & 63);
                tones[j] = group ? 7 : 8;
                languages[j] = group ? 0 : 2;
            }
            n += added;
            odd = 0;
            continue;
        }
        for (unsigned j = 0; j < count; ++j) {
            unsigned packed = sg_syllables[sg_entries[offset + j] & 4095];
            int initial = (int)(packed >> 16);
            int final = (int)((packed >> 8) & 255);
            int tone = (int)(packed & 255);
            if (capacity - n < (initial ? 3 : 2)) return -2;
            if (initial) {
                phones[n] = initial;
                tones[n] = tone;
                languages[n++] = 1;
            }
            phones[n] = final;
            tones[n] = tone;
            languages[n++] = 1;
            odd ^= 1;
            phones[n] = odd ? SYLLABLE : GROUP;
            tones[n] = odd ? 0 : 7;
            languages[n++] = 0;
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
