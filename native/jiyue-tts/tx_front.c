/* VoiceAI mixed text frontend. All lookups use the reader's local dictionaries. */
#include "sg_internal.h"
#include "tx_front.h"

struct tx_syllable { uint16_t key; uint8_t initial, final; };
struct tx_inventory {
    const uint8_t *cmu;
    uint8_t br, space, comma, colon, semicolon, stop, query, exclaim;
};
#include "tx_tables.inc"
_Static_assert(TX_REPAIR_COMMA == TX_SPACE && TX_REPAIR_PAD == TX_PAD,
               "VoiceAI punctuation and padding IDs must match both inventories");

typedef struct {
    int *ids;
    int capacity, size, full;
    uint8_t *words;
} Tokens;

static void append(Tokens *out, int id) {
    if (out->size >= out->capacity) out->full = 1;
    else {
        if (out->words) out->words[out->size] = 0;
        out->ids[out->size++] = id;
    }
}

static int letter(int c) {
    if ((c >= 0xff21 && c <= 0xff3a) || (c >= 0xff41 && c <= 0xff5a)) c -= 0xfee0;
    return ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')) ? c : 0;
}

static int whitespace(int c) {
    return (c >= 9 && c <= 13) || c == 32 || c == 0xa0 || c == 0x3000 ||
           (c >= 0x2000 && c <= 0x200a) || c == 0x2028 || c == 0x2029;
}

/* Fold full-width Latin letters and curly apostrophes inside contractions. */
static int english(Tokens *out, const unsigned char **cursor, const struct tx_inventory *map) {
    unsigned char word[SG_MAX_PHONES * 2 + 1];
    int packed[SG_MAX_PHONES * 2];
    int n = 0;
    while (**cursor) {
        const unsigned char *next = *cursor;
        int c = sg_read_scalar(&next);
        if (c == 0x2019 || c == '\'') {
            const unsigned char *after = next;
            if (!letter(sg_read_scalar(&after))) break;
            c = '\'';
        } else if (!(c = letter(c))) break;
        if (n == SG_MAX_PHONES * 2) return -2;
        word[n++] = (unsigned char)c;
        *cursor = next;
    }
    word[n] = 0;
    const unsigned char *p = word;
    int count = sg_english_word(&p, packed, SG_MAX_PHONES * 2);
    if (count < 0) return count;
    if (count < 2 || *p || packed[count-1] != -1) return -1;
    for (int i = 0; i < count-1; ++i) {
        int id = packed[i] < 0 ? map->space : map->cmu[packed[i]];
        if (!id) return -1;
        append(out, id);
        append(out, TX_PAD);
    }
    return 0;
}

static int mandarin(Tokens *out, const unsigned char **cursor) {
    int packed[SG_MAX_PHONES], pause;
    int count = sg_mandarin_word(cursor, packed, SG_MAX_PHONES, &pause);
    if (count <= 0) return count < 0 ? count : -1;
    if (out->size == 1) {
        append(out, TX_SPACE);
        append(out, TX_PAD);
    }
    for (int i = 0; i < count; ++i) {
        int key = packed[i] >> 8, tone = packed[i] & 255;
        int lo = 0, hi = (int)(sizeof(tx_zh) / sizeof(tx_zh[0]));
        while (lo < hi) {
            int mid = (lo + hi) / 2;
            if (tx_zh[mid].key < key) lo = mid + 1;
            else hi = mid;
        }
        if (lo == (int)(sizeof(tx_zh) / sizeof(tx_zh[0])) || tx_zh[lo].key != key ||
            tone < 1 || tone > 5) return -1;
        append(out, tx_zh[lo].initial);
        append(out, tx_zh[lo].final);
        append(out, tx_tone[tone-1]);
        append(out, TX_PAD);
        if (out->words && !out->full)
            out->words[out->size-1] = i+1 < count ? TX_INSIDE_WORD : TX_WORD_END;
    }
    return 0;
}

static int punctuation(int c, const struct tx_inventory *en) {
    switch (c) {
        case '.': case 0xff0e: return en ? en->stop : TX_STOP;
        case '?': return en ? en->query : TX_QUERY;
        case '!': return en ? en->exclaim : TX_EXCLAIM;
        case ',': return en ? en->comma : TX_SPACE;
        case ':': return en ? en->colon : TX_SPACE;
        case ';': return en ? en->semicolon : TX_SPACE;
        case 0x3002: return TX_STOP;
        case 0xff1f: return TX_QUERY;
        case 0xff01: return TX_EXCLAIM;
        case 0x3001: case 0xff0c: case 0xff1a: case 0xff1b:
        case 0x2026: case 0x2014: case '-': case 0xff0d: return TX_SPACE;
        case 0x2018: case 0x2019: case 0x201c: case 0x201d: case 0xfeff:
        case 0x00b7: case 0xff08: case 0xff09: case '"': case '\'':
        case '(': case ')': case '[': case ']': case '{': case '}': case '/': return 0;
        default: return c >= 0x3008 && c <= 0x301b ? 0 : -1;
    }
}

int tx_tokens_words(const char *normalized, int *ids, int capacity, int sample_rate,
                    uint8_t *words) {
    if (!normalized || !ids || capacity < 0) return -1;
    const struct tx_inventory *map;
    if (sample_rate == 16000) map = &tx_16k;
    else if (sample_rate == 22050) map = &tx_22k;
    else return -1;
    Tokens out = {ids, capacity, 0, 0, words};
    append(&out, TX_BOS);
    int spoken = 0, en = 0, space = 0, word_hints = -1;
    const unsigned char *p = (const unsigned char *)normalized;
    while (*p) {
        const unsigned char *next = p;
        int c = sg_read_scalar(&next);
        if (c < 0) return -1;
        if (c == SG_GROUP_PAUSE_MARKER || c == SG_WORD_BOUNDARY_MARKER) {
            p = next;
            continue;
        }
        if (!sg_is_han(c)) word_hints = -1;
        if (whitespace(c)) {
            if (c == '\r' || c == '\n') space = map->br;
            else if (!space) space = TX_SPACE;
            p = next;
            continue;
        }
        if (space && out.size > 1) {
            append(&out, space == TX_SPACE && en && letter(c) ? map->space : space);
            append(&out, TX_PAD);
            if (space == map->br) en = 0;
        }
        space = 0;
        if (letter(c)) {
            int rc = english(&out, &p, map);
            if (rc) return rc;
            spoken = en = 1;
        } else if (punctuation(c, en ? map : NULL) < 0) {
            /* Check the compiled lexicon, including its private-use Han readings. */
            if (words && word_hints < 0) word_hints = sg_has_word_hints(p);
            int rc = mandarin(&out, &p);
            if (rc) return rc;
            /* With explicit lexical hints a single word may span several
             * dictionary matches. The next marker or non-Han ends it. */
            if (words && word_hints && !out.full) {
                const unsigned char *after = p;
                if (*after && sg_is_han(sg_read_scalar(&after))) words[out.size-1] = TX_INSIDE_WORD;
            }
            spoken = 1;
            en = 0;
        } else {
            p = next;
            if (c == '.' && p[0] == '.' && p[1] == '.') {
                while (*p == '.') ++p;
                c = 0x2026;
            } else if (c == 0x2026 || c == 0x2014) {
                while (*p) {
                    const unsigned char *more = p;
                    if (sg_read_scalar(&more) != c) break;
                    p = more;
                }
            }
            int id = punctuation(c, en ? map : NULL);
            if (id < 0) return -1;
            if (id) {
                append(&out, id);
                append(&out, TX_PAD);
                if (c == '-' || (c > 127 && c != 0xff0e)) en = 0;
            }
        }
        if (spoken && out.full) return -2;
    }
    if (!spoken) return 0;
    append(&out, TX_EOS);
    return out.full ? -2 : out.size;
}

int tx_tokens_rate(const char *normalized, int *ids, int capacity, int sample_rate) {
    return tx_tokens_words(normalized, ids, capacity, sample_rate, NULL);
}

int tx_tokens(const char *normalized, int *ids, int capacity) {
    return tx_tokens_rate(normalized, ids, capacity, 16000);
}
