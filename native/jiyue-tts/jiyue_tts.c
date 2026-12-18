#include "jiyue_tts.h"
#define SG_LOADER
#include "sg_internal.h"

#include "x40_network.h"
#include "x40_features.h"
#include "x40_vocoder.h"
#include "tx_encoder.h"
#include "tx_decoder.h"
#include "tx_front.h"
#include "tx_ops.h"
#include "tx_offsets.h"

/* Exactly one allocation owns the model and its immutable backing storage. */
struct JyModel { XfModel xf; float *weights; TxModel *tx; };

static unsigned checksum(const unsigned char *bytes, size_t length) {
    unsigned table[256];
    for (unsigned i = 0; i < 256; ++i) {
        unsigned c = i;
        for (int j = 0; j < 8; ++j) c = (c >> 1) ^ ((c & 1) ? 0xedb88320u : 0);
        table[i] = c;
    }
    unsigned crc = ~0u;
    for (size_t i = 0; i < length; ++i) crc = (crc >> 8) ^ table[(crc ^ bytes[i]) & 255];
    return ~crc;
}

JyModel *jy_open(int id, const void *bytes, size_t length) {
    if (!bytes || length < 16) return NULL;
    uint32_t header[4];
    memcpy(header, bytes, 16);
    const unsigned char *packed = (const unsigned char *)bytes + 16;
    if (header[1] != (unsigned)id || header[2] != length-16) return NULL;
    if (header[0] == 0x3154594a) { /* JYT1 */
        unsigned count = tx_weight_count(id, header[2], header[3]);
        if (!count || checksum(packed, header[2]) != header[3]) return NULL;
        JyModel *m = malloc(sizeof(*m) + sizeof(TxModel) + count*sizeof(float));
        if (!m) return NULL;
        m->tx = (TxModel *)(m + 1);
        m->weights = NULL;
        if (tx_model_init(m->tx, packed, header[2], (float *)(m->tx+1))) {
            free(m);
            return NULL;
        }
        return m;
    }
    if (header[0] == 0x3158594a) { /* JYX1 */
        if (header[2] != XF_PACKED_BYTES || !xf_valid_crc(id, header[3]) ||
            checksum(packed, XF_PACKED_BYTES) != header[3]) return NULL;
        static const int speakers[] = {60020, 65570, 62320};
        if (id < 50001 || id > 50003) return NULL;
        JyModel *m = malloc(sizeof(*m) + XF_PACKED_BYTES);
        if (!m) return NULL;
        m->weights = NULL;
        m->tx = NULL;
        uint8_t *payload = (uint8_t *)(m + 1);
        memcpy(payload, packed, XF_PACKED_BYTES);
        if (xf_model_init(&m->xf, payload, XF_PACKED_BYTES, speakers[id - 50001])) {
            free(m);
            return NULL;
        }
        return m;
    }
    if (header[0] != 0x3153594a || header[2] != SG_PACKED_BYTES ||
        !sg_valid_crc(id, header[3]) || checksum(packed, SG_PACKED_BYTES) != header[3]) return NULL;
    JyModel *m = malloc(sizeof(*m) + SG_WEIGHT_BYTES);
    if (!m) return NULL;
    m->tx = NULL;
    m->weights = (float *)(m + 1);
    for (size_t i = 0; i < sizeof(sg_spans)/sizeof(sg_spans[0]); ++i) {
        const unsigned char *src = packed + sg_spans[i].offset;
        float *dst = m->weights + sg_spans[i].dest;
        unsigned count = sg_spans[i].count;
        /* FixedGru multiplies signed bytes and rescales the integer sum.
         * Keep its four matrix scales and bytes in the existing aligned slots. */
        unsigned dest = sg_spans[i].dest;
        if (dest == SG_OFFSET_3_2_0 || dest == SG_OFFSET_3_2_1 ||
            dest == SG_OFFSET_3_3_0 || dest == SG_OFFSET_3_3_1) {
            memcpy(dst, src, sizeof(float) + count);
        } else if (sg_spans[i].fixed) {
            float scale;
            memcpy(&scale, src, sizeof(scale));
            const int8_t *quantized = (const int8_t *)(src + sizeof(scale));
            for (unsigned j = 0; j < count; ++j) dst[j] = quantized[j] / scale;
        } else {
            memcpy(dst, src, count * sizeof(float));
        }
    }
    return m;
}

void jy_close(JyModel *m) { free(m); }

int jy_sample_rate(const JyModel *m) {
    return m ? (m->tx ? m->tx->sample_rate : 16000) : 0;
}

enum { HOP = 320, PACKET_FRAMES = 10, PACKET = PACKET_FRAMES * HOP, DELAY = 800,
       BLOCK = 5 * PACKET_FRAMES, HISTORY = 27 + (DELAY + HOP - 1) / HOP };

/* A marker is one UTF-16 unit in the private synthesis copy. Preserve
 * natural punctuation in the model input, and map its predicted duration
 * back to the playback cursor without buffering or re-synthesizing PCM. */
enum { JOIN = 0x1f, SOURCE_LIMIT = 102, MIN_TAIL = 8 };
typedef struct {
    const uint8_t *before;
    size_t length;
} PhraseBreaks;
typedef struct {
    int end, labels, sample;
} Cue;
typedef struct {
    JyPcm emit;
    void *ctx;
    int count, current, sent;
    Cue cues[SOURCE_LIMIT];
    uint8_t tx_words[TX_MAX_TOKENS];
} Ranges;

static void time_cues(Ranges *r, const int *durations, int stride, int hop) {
    int frames = 0, at = 0;
    for (int i = 0; i < r->count; ++i) {
        Cue *cue = &r->cues[i];
        while (at < stride * cue->labels) frames += durations[at++];
        cue->sample = frames * hop;
    }
}

static int deliver(void *context, const int16_t *pcm, int count, int rate, int begin, int end) {
    Ranges *r = context;
    while (count > 0) {
        while (r->current < r->count && r->cues[r->current].sample <= r->sent) ++r->current;
        int start = r->current ? r->cues[r->current-1].end + 1 : begin;
        const Cue *next = r->current < r->count ? &r->cues[r->current] : NULL;
        int take = next && next->sample - r->sent < count ? next->sample - r->sent : count;
        if (r->emit(r->ctx, pcm, take, rate, start, next ? next->end : end)) return 1;
        r->sent += take;
        pcm += take;
        count -= take;
    }
    return 0;
}

static int stream(const float *w, float *mel, int n, float volume, JyPcm emit,
                  void *ctx, int begin, int end) {
    float *audio = malloc((HISTORY + BLOCK)*HOP*sizeof(float));
    int16_t *pcm = malloc(PACKET*sizeof(int16_t));
    float previous = 0;
    int rc = JY_MEMORY;
    if (!audio || !pcm) goto done;
    for (int start = 0; start < n;) {
        int count = start == 0 ? PACKET_FRAMES : BLOCK;
        if (count > n-start) count = n-start;
        int left = start > HISTORY ? start-HISTORY : 0;
        if (sg_vocode_stream(w, mel+left*80, start+count-left, left, audio)) goto done;
        /* libsgtts 0x20df74 / 0x20e3c0. The first ten frames yield
         * 2400 samples, right-aligned. Later packets continue that stream.
         * The final packet pads on the right without flushing the delay. */
        for (int q = start; q < start + count; q += PACKET_FRAMES) {
            int limit = n - q < PACKET_FRAMES ? (n - q)*HOP : PACKET;
            memset(pcm, 0, PACKET*sizeof(*pcm));
            for (int i = q ? 0 : DELAY; i < limit; ++i) {
                float raw = audio[(q-left)*HOP + i - DELAY];
                float weighted = .3f * previous;
                float sample = (raw - weighted) * 32768.f * volume;
                previous = raw;
                pcm[i] = sample > 32767 ? 32767 : sample < -32768 ? -32768 : (int16_t)sample;
            }
            if (emit(ctx, pcm, PACKET, 16000, begin, end)) {
                rc = JY_STOPPED;
                goto done;
            }
        }
        start += count;
    }
    rc = JY_OK;
done:
    free(audio);
    free(pcm);
    return rc;
}

static int xf_render(const XfModel *m, const uint8_t *binary, int n, float speed,
                     float volume, Ranges *ranges, int begin, int end) {
    int16_t duration[SG_MAX_PHONES * 6];
    int states[SG_MAX_PHONES * 5], frames = 0;
    if (n <= 0 || n > SG_MAX_PHONES || xf_duration(m, binary, n, duration)) return JY_INVALID;
    /* Keep the voice's five predicted state lengths for SP as well. */
    for (int p = 0; p < n; ++p) {
        for (int k = 0; k < 5; ++k) {
            int count = (int)(duration[p*6 + k + 1] / (speed * 256.f) + .5f);
            states[p*5 + k] = count > 1 ? count : 1;
            frames += states[p*5 + k];
        }
    }
    if (frames > 16000) return JY_TEXT;
    int *indices = malloc((size_t)frames * sizeof(int));
    float *features = malloc((size_t)frames * 11 * sizeof(float));
    int16_t *output = malloc((size_t)frames * 50 * sizeof(int16_t));
    int status = JY_MEMORY;
    if (!indices || !features || !output) goto done;
    int t = 0;
    for (int p = 0; p < n; ++p) {
        xf_frame_features(states + p*5, m->scales[0], m->scales[1], features + t*11);
        for (int k = 0; k < 5; ++k)
            for (int j = 0; j < states[p*5 + k]; ++j) indices[t++] = p;
    }
    /* At very slow speeds a pause may exceed the training duration range. */
    for (int i = 0; i < frames*11; ++i)
        if (features[i] > 127.f/64) features[i] = 127.f/64;
    if (xf_acoustic_indexed(m, binary, n, indices, features, frames, output)) {
        status = JY_INVALID;
        goto done;
    }
    time_cues(ranges, states, 5, 80);
    status = xf_stream(output, m->stats, frames, volume, deliver, ranges, begin, end);
done:
    free(indices);
    free(features);
    free(output);
    return status;
}

typedef struct {
    JyPcm emit;
    void *context;
    int begin, end, rate;
    float gain;
} TxOutput;

static int tx_emit(void *user, const float *audio, int count) {
    TxOutput *out = user;
    int16_t pcm[4096];
    while (count > 0) {
        int batch = count < 4096 ? count : 4096;
        for (int i = 0; i < batch; ++i) {
            double sample = (double)audio[i] * out->gain;
            pcm[i] = !__builtin_isfinite(sample) ? 0 :
                     sample >= 32767 ? 32767 : sample <= -32768 ? -32768 :
                     (int16_t)(sample + (sample < 0 ? -.5 : .5));
        }
        if (out->emit(out->context, pcm, batch, out->rate, out->begin, out->end)) return JY_STOPPED;
        count -= batch;
        audio += batch;
    }
    return JY_OK;
}

static int tx_render(const TxModel *model, const int *ids, int n, float speed,
                     float volume, Ranges *ranges, int begin, int end) {
    TxBlendPlan plan;
    float *latent = NULL;
    int counts[TX_MAX_TOKENS];
    int frames = tx_prepare(model, ids, n, speed, ranges->tx_words, 8192,
                            &latent, counts, &plan);
    if (frames <= 0) return frames < 0 ? JY_MEMORY : JY_TEXT;
    /* Counts follow the original labels and exclude the blended overlap. */
    time_cues(ranges, counts, 1, 256);
    TxOutput out = {deliver, ranges, begin, end, model->sample_rate, volume*32768.f};
    int rc = tx_decode_blended(model, latent, frames, &plan, tx_emit, &out);
    free(latent);
    return rc < 0 ? JY_MEMORY : rc;
}

static int digit(int c) { return c >= '0' && c <= '9'; }
static int letter(int c) { return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z'); }

static int inside_word(int a, int b) {
    if (a == 0xff0c || b == 0xff0c) return 0; /* A Chinese comma separates clauses. */
    if (a >= 0xff01 && a <= 0xff5e) a -= 0xfee0;
    if (b >= 0xff01 && b <= 0xff5e) b -= 0xfee0;
    if ((letter(a) || digit(a)) && (letter(b) || digit(b))) return 1;
    if (letter(a) && (b == '\'' || b == 0x2019 || b == '-')) return 1;
    if (letter(b) && (a == '\'' || a == 0x2019 || a == '-')) return 1;
    if ((a == '+' || a == '-') && (b == 0xffe5 || b == 0xa5)) return 1;
    if ((a == 0x4e07 || a == 0x4ebf) && b == 0x5143) return 1; /* 万元, 亿元 */
    if (digit(a) && (b == '.' || b == ',' || b == '-' || b == '/' || b == ':' || b == 0x2236 || b == '%' ||
                     b == 0x5143 || b == 0x4e07 || b == 0x4ebf || b == 0x5e74 || b == 0x6708 ||
                     b == 0x65e5 || b == 0x53f7 || b == 0x70b9 || b == 0x65f6 || b == 0x5206 ||
                     b == 0x79d2)) return 1;
    return digit(b) && (a == '.' || a == ',' || a == '-' || a == '/' || a == ':' || a == 0x2236 || a == '+' ||
                        a == 0xffe5 || a == 0xa5 || a == 0x5e74 || a == 0x6708 || a == 0x70b9 ||
                        a == 0x65f6 || a == 0x5206);
}

static int ending(int c) {
    return c == 0x3002 || c == 0xff01 || c == 0xff1f || c == '!' || c == '?';
}

static int trailing(int c) {
    return ending(c) || c == 0x2026 || c == 0x201d || c == 0x2019 || c == 0xff09 ||
           c == 0x3011 || c == 0x300d || c == 0x300f || c == 0x300b || c == 0x3015 ||
           c == 0x3009 || c == '"' || c == '\'' || c == ')' || c == ']' || c == '}';
}

static int clause(int c) {
    return c == 0xff0c || c == 0xff1b || c == 0xff1a || c == 0x3001 ||
           c == 0x2014 || c == 0x2026 || c == ',' || c == ';' || c == ':';
}

/* Keep a sentence intact when it fits. Look a few characters past the window
 * so a hard cut doesn't strand a very short final phrase. Never look through
 * a newline into the next logical sentence of a batched request. */
static int span(const unsigned char *s, int limit, int *units, const PhraseBreaks *groups) {
    const unsigned char *p = s;
    int total = 0, ended = 0;
    while (*p && *p != JOIN && total < limit + MIN_TAIL) {
        if (p != s && (*p == '\n' || *p == '\r')) break;
        const unsigned char *next = p;
        int c = sg_read_scalar(&next);
        if (c < 0) return -1;
        if (ended && !trailing(c)) break;
        p = next;
        total += c > 0xffff ? 2 : 1;
        if (c == '\n' || c == '\r') break;
        if (ending(c)) ended = 1;
    }
    if (total <= limit) {
        *units = total;
        return (int)(p - s);
    }

    int budget = total - MIN_TAIL;
    if (limit < 2 * MIN_TAIL || budget > limit) budget = limit;
    int length = 0, prev = 0, best = 0, rank = 0;
    const unsigned char *word_end = s;
    p = s;
    for (;;) {
        const unsigned char *next = p;
        int c = sg_read_scalar(&next);
        if (c <= 0) return -1;
        if ((c == ' ' || c == '\t') && (digit(prev) || (prev >= 0xff10 && prev <= 0xff19))) {
            /* The normalizer consumes the optional tag in "12:30 PM". */
            const unsigned char *tag = next;
            while (*tag == ' ' || *tag == '\t') ++tag;
            if ((*tag == 'a' || *tag == 'A' || *tag == 'p' || *tag == 'P') &&
                (tag[1] == 'm' || tag[1] == 'M') && !letter(tag[2])) word_end = tag + 2;
        }
        int boundary = p >= word_end;
        int after_phrase = p == word_end;
        if (boundary && c >= 0x3400) {
            const unsigned char *end = sg_word_end(p);
            if (end > next) word_end = end;
        }
        if (length && boundary && !inside_word(prev, c) &&
            !clause(c) && !trailing(c) && c != 0x200b &&
            prev != 0x201c && prev != 0x300a && prev != 0xff08) {
            /* A protected token may leave less than MIN_TAIL if unavoidable. */
            int priority = 2;
            if (length > budget) priority = 1;
            else if (length >= 12 && clause(prev)) priority = 5;
            else if (length >= 12 && (prev == 0x3000 || prev == ' ' || prev == '\t')) priority = 4;
            else if (length*3 >= budget*2 && groups && (size_t)length < groups->length
                    && groups->before[length])
                priority = groups->before[length] == JY_WORD ? 3 : 4;
            /* A boundary between two known phrases is stronger than a
             * single-character reading, especially in unpunctuated prose. */
            else if (length*3 >= budget*2 && after_phrase && word_end > next) priority = 3;
            if (priority >= rank) {
                rank = priority;
                best = (int)(p - s);
                *units = length;
            }
        }
        int width = c > 0xffff ? 2 : 1;
        if (length + width > limit) break;
        if (!rank && length + width <= budget) {
            best = (int)(next - s);
            *units = length + width;
        }
        length += width;
        if (c != 0x200b) prev = c;
        p = next;
    }
    /* A single oversized identifier must still advance by complete scalars. */
    return best;
}

/* Only rewrite the private copy. Keep the original UTF-16 positions, even
 * when a decoration is a supplementary code point or a joined emoji. */
static int clean_span(char *source) {
    const unsigned char *p = (const unsigned char *)source;
    char *out = source;
    while (*p) {
        const unsigned char *start = p;
        int c = sg_read_scalar(&p);
        if (c < 0) return -1;
        if (c == JOIN || c == 0x25aa || c == 0x2022 || c == 0x25e6 || c == 0xfffc ||
            c == 0xfeff || (c >= 0xfe00 && c <= 0xfe0f) ||
            (c >= 0x200b && c <= 0x200d) || c == 0x2060) continue;
        if ((c >= 0xff21 && c <= 0xff3a) || (c >= 0xff41 && c <= 0xff5a) ||
            c == 0xff0d || c == 0xff0b || c == 0xff0e) {
            *out++ = (char)(c - 0xfee0);
        } else if ((c >= 0x1f300 && c <= 0x1faff) || (c >= 0x2600 && c <= 0x27bf) ||
                   (c >= 0x2500 && c <= 0x259f) || (c >= 0x2000 && c <= 0x200a) ||
                   c == 0x202f || c == 0x203b || c == 0xff5e ||
                   c == 0x301c || c == '~' || c == '*' || c == '#' || c == '_') {
            if (out == source || out[-1] != ' ') *out++ = ' ';
        } else {
            while (start < p) *out++ = (char)*start++;
        }
    }
    *out = 0;
    return 0;
}

/* Add internal prosody labels only after choosing a source span. UTF-16
 * coordinates and the text shown by the reader never contain these labels.
 * An existing polyphonic dictionary phrase wins over a proposed break. */
static int mark_groups(const JyModel *m, const char *text, int bytes, PhraseBreaks groups, char *out) {
    if (!groups.length) {
        memcpy(out, text, bytes);
        out[bytes] = 0;
        return 0;
    }
    const unsigned char *p = (const unsigned char *)text, *end = p + bytes;
    const unsigned char *word_end = p;
    size_t at = 0;
    while (p < end) {
        const unsigned char *start = p;
        int c = sg_read_scalar(&p);
        if (c <= 0 || p > end) return -1;
        if (start >= word_end) {
            if (at && at < groups.length && groups.before[at]) {
                int space = c == ' ' || c == 0x3000;
                if (space) {
                    /* VoiceAI already tokenizes source spaces. */
                    if (!m->tx) *out++ = m->weights ? SG_EXPLICIT_PAUSE_MARKER : SG_GROUP_PAUSE_MARKER;
                } else {
                    *out++ = groups.before[at] == JY_WORD ?
                             SG_WORD_BOUNDARY_MARKER : SG_GROUP_PAUSE_MARKER;
                }
            }
            if (c >= 0x3400) word_end = sg_word_end(start);
        }
        while (start < p) *out++ = (char)*start++;
        at += c > 0xffff ? 2 : 1;
    }
    *out = 0;
    return 0;
}

/* VoiceAI's text budget is independent of its encoder token capacity.
 * Count the spoken text after expanding numbers. Quotes and repeated
 * punctuation at the end of a clause belong to the same source span. */
static int tx_fits(const char *normalized) {
    const unsigned char *p = (const unsigned char *)normalized;
    int cost = 0, clauses = 0, content = 0, ended = 0;
    while (*p) {
        int c = sg_read_scalar(&p);
        int han = sg_is_han(c);
        if (han || letter(c) || digit(c)) {
            cost += han ? 3 : 1;
            if (cost > 240 || clauses >= 3 || ended) return 0;
            content = 1;
        } else if (content && (ending(c) || clause(c))) {
            ++clauses;
            ended = ending(c);
            content = 0;
        }
    }
    return 1;
}

static int label_span(const JyModel *m, const char *text, int bytes, PhraseBreaks groups,
                      int *phones, int *tones, int *languages, uint8_t **binary, uint8_t *tx_words) {
    /* Up to three UTF-8 bytes and one optional marker per UTF-16 unit. */
    char source[4 * SOURCE_LIMIT + 1], normalized[2048];
    if (mark_groups(m, text, bytes, groups, source) || clean_span(source)) return JY_INVALID;
    int length = m->weights ? sg_normalize_durian(source, normalized, sizeof(normalized)) :
                              sg_normalize(source, normalized, sizeof(normalized));
    if (length < 0) return JY_INVALID;
    if (m->tx) {
        if (!tx_fits(normalized)) return JY_TEXT;
        return tx_tokens_words(normalized, phones, TX_MAX_TOKENS, m->tx->sample_rate, tx_words);
    }
    return m->weights ? sg_front(normalized, phones, tones, languages, SG_MAX_PHONES)
                      : xf_labels_utf8(normalized, binary);
}

/* The failed span can expand very differently across voices, particularly
 * for numbers. Probe the actual frontend on complete scalar prefixes only.
 * The chosen word or clause boundary is checked again before synthesis. */
static int fitting_units(const JyModel *m, const char *text, int bytes, PhraseBreaks groups,
                         int *phones, int *tones, int *languages) {
    const unsigned char *s = (const unsigned char *)text, *p = s;
    int ends[SOURCE_LIMIT+1], units[SOURCE_LIMIT+1] = {0};
    int lo = 0, hi = 0;
    while (p < s + bytes) {
        int c = sg_read_scalar(&p);
        if (c <= 0 || hi == SOURCE_LIMIT) return JY_TEXT;
        units[hi+1] = units[hi] + (c > 0xffff ? 2 : 1);
        ends[++hi] = (int)(p - s);
    }
    while (hi - lo > 1) {
        int mid = (lo + hi) / 2;
        uint8_t *binary = NULL;
        int n = label_span(m, text, ends[mid], groups, phones, tones, languages, &binary, NULL);
        free(binary);
        if (n == JY_MEMORY) return n;
        if (n < 0) hi = mid;
        else lo = mid;
    }
    return units[lo];
}

int jy_synthesize(const JyModel *m, const char *text, float speed, float volume,
                  JyPcm emit, void *ctx) {
    return jy_synthesize_phrased(m, text, speed, volume, NULL, 0, emit, ctx);
}

int jy_synthesize_phrased(const JyModel *m, const char *text, float speed, float volume,
                          const uint8_t *before, size_t length, JyPcm emit, void *ctx) {
    if (!m || !text || !*text || !emit || (!before && length) || !(speed >= .5f && speed <= 2.f) ||
        !(volume >= 0 && volume <= 4)) return JY_INVALID;
    int offset = 0, spoken = 0;
    while (*text) {
        if (*text == JOIN) {
            if (offset == INT32_MAX) return JY_TEXT;
            ++offset;
            ++text;
            continue;
        }
        const unsigned char *raw = (const unsigned char *)text;
        int units, bytes = span(raw, SOURCE_LIMIT, &units, NULL);
        if (bytes <= 0 || offset > INT32_MAX-units) return JY_TEXT;
        int phones[TX_MAX_TOKENS], tones[SG_MAX_PHONES], languages[SG_MAX_PHONES];
        int n, last_bytes = 0;
        uint8_t *binary = NULL;
        Ranges ranges = {.emit = emit, .ctx = ctx};
        PhraseBreaks groups = {0};
        if ((size_t)offset < length) {
            groups.before = before + offset;
            groups.length = length - offset;
        }
        for (;;) {
            n = label_span(m, text, bytes, groups, phones, tones, languages, &binary, ranges.tx_words);
            if (n == JY_MEMORY) return n;
            if (ranges.count && n - !!m->tx <= ranges.cues[ranges.count-1].labels) {
                // The last whole sentence did not fit. Render the accepted prefix.
                free(binary);
                binary = NULL;
                bytes = last_bytes;
                units = ranges.cues[--ranges.count].end - offset;
                last_bytes = -1;
                continue;
            }
            if (n == JY_TEXT && units > 1) {
                int limit = fitting_units(m, text, bytes, groups, phones, tones, languages);
                if (limit <= 0) return limit == JY_MEMORY ? JY_MEMORY : JY_TEXT;
                bytes = span(raw, limit, &units, &groups);
                if (bytes <= 0) return JY_TEXT;
                continue;
            }
            if (n <= 0 || last_bytes < 0 || text[bytes] != JOIN) break;
            int extra, more = span(raw + bytes + 1, SOURCE_LIMIT, &extra, NULL);
            if (more <= 0 || units + 1 + extra > SOURCE_LIMIT ||
                offset > INT32_MAX - units - 1 - extra) break;
            /* VoiceAI drops EOS. Sogou may retain a pause or only a boundary,
             * which can be determined once the final span has been accepted. */
            ranges.cues[ranges.count++] = (Cue){offset + units, n - !!m->tx, 0};
            last_bytes = bytes;
            free(binary);
            binary = NULL;
            bytes += 1 + more;
            units += 1 + extra;
        }
        if (n < 0) return n == JY_MEMORY ? JY_MEMORY : JY_TEXT;
        if (n > 0 && m->tx) {
            int status = tx_render(m->tx, phones, n, speed, volume, &ranges, offset, offset+units);
            if (status) return status;
            spoken = 1;
        } else if (n > 0 && !m->weights) {
            int status = xf_render(&m->xf, binary, n, speed, volume, &ranges, offset, offset+units);
            free(binary);
            if (status) return status;
            spoken = 1;
        } else if (n > 0) {
            float duration[SG_MAX_PHONES], *mel = NULL;
            float *encoded = malloc(n*256*sizeof(float));
            if (!encoded) return JY_MEMORY;
            int status = sg_encode(m->weights, phones, tones, languages, n, encoded, duration);
            /* Decoder and timeline consume the same predicted durations,
             * including pre-boundary lengthening and explicit short pauses. */
            int frames = status ? -1 : sg_decode(m->weights, encoded, duration, n, speed, &mel);
            free(encoded);
            if (frames <= 0) return JY_MEMORY;
            if (ranges.count) {
                int counts[SG_MAX_PHONES];
                sg_frame_counts(duration, n, counts);
                sg_mel_counts(counts, n, frames, speed);
                for (int i = 0; i < ranges.count; ++i)
                    ranges.cues[i].labels = sg_join_labels(phones, ranges.cues[i].labels);
                time_cues(&ranges, counts, 1, HOP);
                for (int i = 0; i < ranges.count; ++i) ranges.cues[i].sample += DELAY;
            }
            status = stream(m->weights, mel, frames, volume, deliver, &ranges, offset, offset+units);
            free(mel);
            if (status) return status;
            spoken = 1;
        }
        text += bytes;
        offset += units;
    }
    return spoken ? JY_OK : JY_TEXT;
}
