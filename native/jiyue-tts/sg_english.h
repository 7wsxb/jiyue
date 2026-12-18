#ifndef SG_ENGLISH_H
#define SG_ENGLISH_H

/* engdict.dat v0.2.0. At a branch, the feature selects a letter from
 * the three preceding and three following positions, skipping the centre.
 * The virtual padding is "00#" on the left and "#00" on the right. */
static int sg_lts_letter(const unsigned char *word, int size, int i) {
    unsigned node = sg_lts_roots[word[i] - 'a'];
    for (unsigned depth = 0; depth < sizeof(sg_lts_nodes) / 6; ++depth) {
        const unsigned char *p = sg_lts_nodes + 6 * node;
        if (p[0] == 255) return sg_lts_outputs[p[1]];
        int at = i + p[0] - (p[0] <= 3 ? 4 : 3);
        int symbol = at == -1 || at == size ? 1 :
                     at < 0 || at >= size ? 2 : word[at] - 'a' + 3;
        int branch = p[1] == symbol ? 2 : 4;
        node = p[branch] | (p[branch + 1] << 8);
    }
    return -1;
}

static int sg_lts_abbreviation(const unsigned char *word, int size) {
    unsigned low = 0, high = sizeof(sg_lts_spell) / sizeof(sg_lts_spell[0]);
    while (low < high) {
        unsigned mid = (low + high) / 2;
        const unsigned char *entry = sg_lts_spell[mid];
        int length = 0;
        while (entry[length]) ++length;
        int order = compare(word, size, entry, length);
        if (!order) return 1;
        if (order < 0) high = mid;
        else low = mid + 1;
    }
    return 0;
}

/* English onsets use the CMU phone numbers in sg_dictionary.py. */
static int sg_lts_pair(int first, int second) {
    enum { B = 6, D = 8, F = 13, G = 14, K = 19, L = 20, M = 21, N = 22, P = 26, R = 27,
           S = 28, T = 30, TH = 31, W = 35, Y = 36 };
    if (second == L) return first == B || first == F || first == G || first == K ||
                            first == P || first == S;
    if (second == R) return first == B || first == D || first == F || first == G ||
                            first == K || first == P || first == T || first == TH;
    if (second == W) return first == D || first == G || first == K || first == S || first == T;
    if (second == Y) return first == B || first == F || first == K || first == L ||
                            first == P || first == M || first == N;
    return first == S && (second == K || second == P || second == T);
}

static int sg_lts_vowel(unsigned char ch) {
    return ch == 'a' || ch == 'e' || ch == 'i' || ch == 'o' || ch == 'u' || ch == 'y';
}

/* Approximate the spelling fallback for names outside the lexicon.
 * Reject unpronounceable consonant clusters before running the trees. */
static int sg_lts_spell_cluster(const unsigned char *word, int size) {
    static const char starts[][3] = {
        "bl","br","ch","cl","cr","dr","dw","fl","fr","gh","gl","gr","gw","kn","ph",
        "pl","pr","ps","sc","sh","sk","sl","sm","sn","sp","st","sw","th","tr","tw","wh","wr"
    };
    static const char ends[][3] = {
        "bs","ch","ck","ct","ds","ff","ft","gh","ks","ld","lf","lk","ll","lm","lp","ls","lt",
        "mb","mp","ms","nd","ng","nk","ns","nt","ph","ps","pt","rd","rk","rl","rm","rn","rs",
        "rt","sh","sk","sm","ss","st","th","ts","tt","wd","wl","wn","ws","wt"
    };
    int tail = size;
    while (tail && !sg_lts_vowel(word[tail - 1])) --tail;
    if (!tail || size - tail > 3) return 1;
    if (size - tail >= 2) {
        unsigned i = 0;
        while (i < sizeof(ends) / sizeof(ends[0]) &&
               (word[tail] != ends[i][0] || word[tail + 1] != ends[i][1])) ++i;
        if (i == sizeof(ends) / sizeof(ends[0])) return 1;
    }
    if (size < 2 || sg_lts_vowel(word[0]) || sg_lts_vowel(word[1])) return 0;
    for (unsigned i = 0; i < sizeof(starts) / sizeof(starts[0]); ++i)
        if (word[0] == starts[i][0] && word[1] == starts[i][1]) return 0;
    return 1;
}

/* Packed CMU phones use -1 after every word or spoken letter. */
static int sg_english_labels(const int *packed, int count, int *phones, int *tones,
                             int *languages, int capacity) {
    int start = 0, vowel = -1, n = 0;
    for (int i = 0; i < count; ++i) {
        if (packed[i] >= 64 && vowel < 0) {
            vowel = i;
            continue;
        }
        if (packed[i] >= 0 && packed[i] < 64) continue;
        int end = i;
        if (packed[i] >= 64) {
            if (end - vowel > 1) --end;
            if (end - vowel > 1 && sg_lts_pair(packed[end - 1], packed[end])) --end;
        }
        if (capacity - n < end - start + 1) return -2;
        while (start < end) {
            phones[n] = 96 + (packed[start++] & 63);
            tones[n] = 8;
            languages[n++] = 2;
        }
        phones[n] = i + 1 == count ? GROUP : SYLLABLE;
        tones[n] = i + 1 == count ? 7 : 0;
        languages[n++] = 0;
        if (packed[i] < 0) {
            start = i + 1;
            vowel = -1;
        } else vowel = i;
    }
    return n;
}

/* Mixed Mandarin runs join letters across weak punctuation before word
 * lookup. English-only input and the other two backends keep their own
 * segmentation. Do not consume trailing punctuation or a following Hanzi. */
static int sg_mixed_english(const unsigned char **cursor, int *phones, int *tones,
                            int *languages, int capacity) {
    unsigned char word[SG_MAX_PHONES];
    int size = 0, upper = 1, vowels = 0;
    const unsigned char *p = *cursor;
    while (letter(*p)) {
        if (size == SG_MAX_PHONES) return -2;
        unsigned char ch = lower(*p);
        if (ch == *p) upper = 0;
        if (sg_lts_vowel(ch)) ++vowels;
        word[size++] = ch;
        *cursor = ++p;
        while (*p && !letter(*p)) {
            const unsigned char *next = p;
            int c = sg_read_scalar(&next);
            if (c != ' ' && c != '\t' && c != '-' && c != '.' && c != '\'' &&
                c != ',' && c != 0xff0c && !internal_marker(c)) break;
            p = next;
        }
    }
    if (!size) return -1;
    int packed[SG_MAX_PHONES], count = 0;
    const unsigned char *known = lookup_en(word, size, &count);
    int spell = size == 1 || (upper && (size == 2 || sg_lts_abbreviation(word, size)));
    if (!vowels || ((!known || upper) && sg_lts_spell_cluster(word, size))) spell = 1;
    if (upper && !known && vowels == size && size <= 4) spell = 1;
    if (spell) {
        count = 0;
        for (int i = 0; i < size; ++i) {
            unsigned char name[] = {(unsigned char)(word[i] - 'a' + 'A'), 0};
            const unsigned char *letter_name = name;
            int added = sg_english_word(&letter_name, packed + count, SG_MAX_PHONES - count);
            if (added < 0) return added;
            count += added;
        }
    } else if (known) {
        if (count >= SG_MAX_PHONES) return -2;
        for (int j = 0; j < count; ++j) packed[j] = known[j];
    } else {
        for (int i = 0; i < size; ++i) {
            int pair = sg_lts_letter(word, size, i);
            if (pair < 0) return -1;
            for (; pair; pair >>= 8) {
                if (count == SG_MAX_PHONES) return -2;
                packed[count++] = pair & 255;
            }
        }
    }
    if (!count) return -1;
    if (packed[count - 1] != -1) {
        if (count == SG_MAX_PHONES) return -2;
        packed[count++] = -1;
    }
    return sg_english_labels(packed, count, phones, tones, languages, capacity);
}
#endif
