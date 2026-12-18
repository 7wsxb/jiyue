/* X40 label and frame expansion. Both lexicons are shared with sg_front. */
#include "sg_internal.h"
#include "x40_features.h"

int sg_mandarin_word(const unsigned char **cursor, int *packed, int capacity, int *pause);
int sg_english_word(const unsigned char **cursor, int *packed, int capacity);

enum { XF_SP = 49, XF_SIL = 50, XF_DIM = 1009 };
enum { XF_EQ, XF_LE, XF_SET };
struct xf_question {
    uint16_t column;
    uint8_t question;
    uint8_t op;
    int16_t argument;
};
#include "x40_tables.inc"

/* An initial, its final, and any optional short pause share one syllable.
 * edges[i] is the strength of the boundary BEFORE syllable i. */
struct utterance {
    uint8_t phone[SG_MAX_PHONES], edges[SG_MAX_PHONES + 1];
    int8_t tone[SG_MAX_PHONES];
    int owner[SG_MAX_PHONES], count, size;
};

/* Each vowel starts a new syllable along with at most one preceding
 * consonant. The high bits of the CMU reading identify vowel stress. */
static int english(struct utterance *u, const int *word, int length,
                   int *count, int *size, int *position) {
    if (*count + length + 1 > SG_MAX_PHONES || length <= 0) return -2;
    if (u->phone[*count - 1] >= 54 && u->edges[*size] < 2) u->edges[*size] = 2;
    for (int start = 0; start < length;) {
        int vowel = start;
        while (vowel < length && !(word[vowel] >> 6)) ++vowel;
        int stress = vowel < length ? (word[vowel] >> 6) - 1 : 0;
        int next = vowel + 1;
        while (next < length && !(word[next] >> 6)) ++next;
        int end = next >= length ? length : next == vowel + 1 ? next : next - 1;
        for (int i = start; i < end; ++i) {
            unsigned id = (unsigned)word[i] & 63;
            if (id >= sizeof(xf_english) / sizeof(xf_english[0])) return -1;
            int phone = xf_english[id];
            u->phone[*count] = phone == 29 && !stress ? 39 : (uint8_t)phone;
            u->owner[(*count)++] = *size;
        }
        u->tone[(*size)++] = (int8_t)(-1 - stress);
        ++*position;
        u->edges[*size] = end < length ? 0 : *position % 4 ? 2 : 4;
        start = end;
    }
    return 0;
}

static int parse(const char *text, struct utterance *u, uint8_t *pauses) {
    const unsigned char *cursor = (const unsigned char *)text;
    /* Each English reading can end with a separator in addition to phones. */
    int packed[SG_MAX_PHONES * 2];
    int n = 1, size = 0, position = 0, group_size = 0, pending = 0;
    int word_hints = -1;
    u->phone[0] = XF_SIL;
    u->owner[0] = -1;
    u->edges[0] = 10;
    while (*cursor) {
        if (*cursor == SG_WORD_BOUNDARY_MARKER) {
            /* A lexical edge changes the position and context questions,
             * without inserting a pause phone or restarting the clause. */
            if (size && !pending) u->edges[size] = 2;
            group_size = 0;
            ++cursor;
            continue;
        }
        const unsigned char *start = cursor;
        int pause = 0;
        int letter = (*cursor >= 'A' && *cursor <= 'Z') || (*cursor >= 'a' && *cursor <= 'z');
        int count = letter ? sg_english_word(&cursor, packed, SG_MAX_PHONES * 2)
                           : sg_mandarin_word(&cursor, packed, SG_MAX_PHONES, &pause);
        if (count < 0) return count;
        if (!count) {
            if (*start != SG_GROUP_PAUSE_MARKER) word_hints = -1;
            if (pause > pending) pending = pause;
            continue;
        }
        if (pending && size) {
            if (n + 2 > SG_MAX_PHONES) return -2;
            u->edges[size] = (uint8_t)pending;
            u->phone[n] = XF_SP;
            if (pauses && pending == SG_GROUP_PAUSE_STRENGTH) pauses[n] = 1;
            u->owner[n++] = size - 1;
            position = group_size = 0;
        }
        pending = 0;
        if (letter) {
            word_hints = -1;
            int start = 0;
            for (int k = 0; k < count; ++k) if (packed[k] < 0) {
                int rc = english(u, packed + start, k - start, &n, &size, &position);
                if (rc < 0) return rc;
                start = k + 1;
            }
            /* Preserve the existing cadence across English syllables. */
            position %= 4;
            group_size = position % 2;
            continue;
        }
        if (word_hints < 0) word_hints = sg_has_word_hints(start);
        for (int k = 0; k < count; ++k) {
            unsigned raw = (unsigned)packed[k];
            unsigned initial = raw >> 16, final = (raw >> 8) & 255;
            if (initial > 255 || (initial && !xf_initial[initial]) || !xf_final[final])
                return -1;
            /* Include the final silence in the bound before any writes. */
            if (n + !!initial + 2 > SG_MAX_PHONES) return -2;
            if (initial) {
                u->phone[n] = xf_initial[initial];
                u->owner[n++] = size;
            }
            u->phone[n] = xf_final[final];
            u->owner[n++] = size;
            u->tone[size++] = (int8_t)(raw & 255);
            /* The dictionary fallback is for input without lexical hints.
             * Never manufacture a second boundary inside a supplied word. */
            ++position;
            ++group_size;
            u->edges[size] = 0;
            if (!word_hints && k + 1 == count && group_size >= 2) {
                u->edges[size] = position >= 4 ? 4 : 2;
                group_size = 0;
                if (position >= 4) position = 0;
            }
        }
    }
    if (!size) return 0;
    u->edges[size] = 10;
    u->phone[n] = XF_SIL;
    u->owner[n++] = size - 1;
    u->size = size;
    u->count = n;
    return n;
}

static int boundary_type(int before, int after, int count) {
    if (before >= 8) {
        if (after >= 8) return 3;
        if (after >= 2) return 10;
        return count > 1 ? 1 : 4;
    }
    if (after >= 8) return 2;
    if (after >= 4) return 5;
    if (before >= 2 && after >= 2) return 9;
    if (before >= 4) return 4;
    if (before >= 2) return 6;
    return after >= 2 ? 7 : 8;
}

static int position_code(int first, int last) {
    static const int code[] = {2077, 2084, 2072, 2065};
    return code[2 * first + last];
}

/* Length and relative position at syllable, word, phrase and clause level.
 * Each level is split at its own threshold of boundary strength. */
static void prosody(const struct utterance *u, int j, int *a) {
    const uint8_t *edges = u->edges;
    static const int level[] = {0, 2, 4, 8};
    int start[4], end[4];
    for (int k = 0; k < 4; ++k) {
        int lo = j, hi = j + 1;
        while (edges[lo] < level[k]) --lo;
        while (edges[hi] < level[k]) ++hi;
        start[k] = lo;
        end[k] = hi;
    }
    a[19] = boundary_type(edges[j], edges[j + 1], u->size);
    a[25] = end[2] - start[2];
    a[26] = end[3] - start[3];
    a[38] = edges[j];
    a[40] = edges[j + 1];
    a[42] = edges[start[1]];
    a[44] = edges[end[1]];
    /* child, parent, position question, distance from start/end questions */
    static const int pairs[][5] = {
        {0, 1, 21, 0, 0}, {1, 2, 22, 28, 32}, {1, 3, 23, 29, 33},
        {2, 3, 24, 30, 34}, {0, 2, 0, 0, 31}
    };
    for (unsigned t = 0; t < sizeof(pairs) / sizeof(pairs[0]); ++t) {
        const int *p = pairs[t];
        int child = p[0], parent = p[1];
        if (p[2]) a[p[2]] = position_code(edges[start[child]] >= level[parent],
                                         edges[end[child]] >= level[parent]);
        if (p[3]) {
            a[p[3]] = 1;
            for (int k = start[parent] + 1; k <= start[child]; ++k)
                a[p[3]] += edges[k] >= level[child];
        }
        if (p[4]) {
            a[p[4]] = 1;
            for (int k = end[child]; k < end[parent]; ++k)
                a[p[4]] += edges[k] >= level[child];
        }
    }
}

static int tone_at(const struct utterance *u, int j, int offset, int pause) {
    if (pause && !offset) return -5;
    int other = j + offset + (pause && offset < 0);
    if (other < 0 || other >= u->size) return -5;
    for (int k = j; k < other; ++k) if (u->edges[k + 1] >= 8) return -5;
    for (int k = j; k > other; --k) if (u->edges[k] >= 8) return -5;
    return u->tone[other];
}

static void encode(const struct utterance *u, int i, uint8_t *row) {
    int current = u->phone[i];
    int previous = i ? u->phone[i - 1] : 51;
    int following = i + 1 < u->count ? u->phone[i + 1] : 52;
    const int context[] = {previous, current, following};
    for (unsigned role = 0; role < 3; ++role) {
        unsigned key = role * XF_ROLE_STRIDE + context[role];
        for (unsigned p = xf_offsets[key]; p < xf_offsets[key + 1]; ++p)
            row[xf_columns[p]] = 1;
    }
    if (current == XF_SIL) return;
    if (current >= 54) row[0x394] = row[0x3b9] = row[0x3de] = 0;
    row[9] = previous >= 72;
    int vowel = (current >= 27 && current <= 47) || current >= 75;
    int consonant = (previous >= 1 && previous <= 26) || (previous >= 54 && previous <= 74);
    row[10] = vowel && !consonant;
    row[11] = current >= 72;
    row[12] = following >= 72;

    /* The two SIL rows are handled above, so both neighbors are valid. */
    int j = u->owner[i], pause = current == XF_SP;
    int a[120] = {0};
    prosody(u, j, a);
    a[20] = position_code(u->owner[i - 1] != j,
                          u->owner[i + 1] != j || following == XF_SP || following == XF_SIL);
    a[88] = pause ? 2 : 0;
    a[119] = 2;
    if (current < 48 || (pause && previous < 48)) {
        int p = i;
        while (p >= 0 && u->owner[p] == j && (u->phone[p] < 27 || u->phone[p] > 47)) --p;
        a[119] = p >= 0 && u->owner[p] == j;
    }
    for (int k = 0; k < 5; ++k) a[9 + k] = tone_at(u, j, k - 2, pause);
    if (!pause && a[11] == a[12]) a[17] = a[11];
    if (!pause && a[10] == a[11]) a[18] = a[11];

    for (unsigned k = 0; k < sizeof(xf_questions) / sizeof(xf_questions[0]); ++k) {
        const struct xf_question *q = &xf_questions[k];
        int v = a[q->question];
        if (q->question == 119 && v == 1) row[q->column] = q->argument != 0;
        else if (q->op == XF_EQ) row[q->column] = v == q->argument;
        else if (q->op == XF_LE) row[q->column] = v <= q->argument;
        else row[q->column] = v >= 0 && v < 16 && (q->argument & (1 << v));
    }
}

int xf_labels_paused(const char *text, uint8_t **binary, uint8_t *pauses) {
    if (!binary) return -1;
    *binary = NULL;
    if (!text) return -1;
    struct utterance u;
    int n = parse(text, &u, pauses);
    if (n <= 0) return n;
    uint8_t *result = calloc((size_t)n, XF_DIM);
    if (!result) return -3;
    for (int i = 0; i < n; ++i) encode(&u, i, result + i * XF_DIM);
    *binary = result;
    return n;
}

int xf_labels_utf8(const char *text, uint8_t **binary) {
    return xf_labels_paused(text, binary, NULL);
}

void xf_frame_features(const int *counts, float state_scale, float phone_scale, float *out) {
    int total = 0;
    for (int s = 0; s < 5; ++s) total += counts[s];
    int k = 0;
    for (int s = 0; s < 5; ++s) {
        int count = counts[s];
        for (int j = 0; j < count; ++j, ++k, out += 11) {
            for (int h = 0; h < 5; ++h) out[h] = (float)(s == h);
            out[5] = (float)count * state_scale;
            out[6] = (float)total * phone_scale;
            out[7] = (float)(j + 1) / count;
            out[8] = (float)(count - j) / count;
            out[9] = (float)(k + 1) / total;
            out[10] = (float)(total - k) / total;
        }
    }
}
