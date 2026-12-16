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
        if (header[2] != TX_PACKED_BYTES || !tx_valid_crc(id, header[3]) ||
            checksum(packed, TX_PACKED_BYTES) != header[3]) return NULL;
        JyModel *m = malloc(sizeof(*m) + sizeof(TxModel) + TX_WEIGHT_COUNT*sizeof(float));
        if (!m) return NULL;
        m->tx = (TxModel *)(m + 1);
        m->weights = NULL;
        if (tx_model_init(m->tx, packed, TX_PACKED_BYTES, (float *)(m->tx+1))) {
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
        if (sg_spans[i].fixed) {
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

enum { BLOCK = 48, HISTORY = 27, FUTURE = 3, HOP = 320 };

static int stream(const float *w, float *mel, int n, float volume, JyPcm emit,
                  void *ctx, int begin, int end) {
    float *audio = malloc((HISTORY + BLOCK + FUTURE)*HOP*sizeof(float));
    int16_t *pcm = malloc(BLOCK*HOP*sizeof(int16_t));
    int rc = JY_MEMORY;
    if (!audio || !pcm) goto done;
    for (int start = 0; start < n;) {
        int count = start == 0 ? 12 : BLOCK;
        if (count > n-start) count = n-start;
        int left = start > HISTORY ? start-HISTORY : 0;
        int right = start+count+FUTURE;
        if (right > n) right = n;
        if (sg_vocode(w, mel+left*80, right-left, audio)) goto done;
        for (int i = 0; i < count*HOP; ++i) {
            float sample = audio[(start-left)*HOP+i] * volume * 32768.f;
            pcm[i] = sample > 32767 ? 32767 : sample < -32768 ? -32768 : (int16_t)sample;
        }
        if (emit(ctx, pcm, count*HOP, 16000, begin, end)) {
            rc = JY_STOPPED;
            goto done;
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
                     float volume, JyPcm emit, void *ctx, int begin, int end) {
    int16_t duration[SG_MAX_PHONES * 6];
    int states[SG_MAX_PHONES * 5], frames = 0;
    if (n <= 0 || n > SG_MAX_PHONES || xf_duration(m, binary, n, duration)) return JY_INVALID;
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
    status = xf_stream(output, m->stats, frames, volume, emit, ctx, begin, end);
done:
    free(indices);
    free(features);
    free(output);
    return status;
}

typedef struct {
    JyPcm emit;
    void *context;
    int begin, end;
    float gain;
} TxOutput;

static int tx_emit(void *user, const float *audio, int count) {
    TxOutput *out = user;
    int16_t pcm[4096];
    while (count > 0) {
        int batch = count < 4096 ? count : 4096;
        for (int i = 0; i < batch; ++i) {
            float sample = audio[i] * out->gain;
            pcm[i] = sample > 32767 ? 32767 : sample < -32768 ? -32768 : (int16_t)sample;
        }
        if (out->emit(out->context, pcm, batch, 16000, out->begin, out->end)) return JY_STOPPED;
        count -= batch;
        audio += batch;
    }
    return JY_OK;
}

static int tx_render(const TxModel *model, const int *ids, int n, float speed,
                     float volume, JyPcm emit, void *ctx, int begin, int end) {
    float *mean = malloc((size_t)n * (2*TX_HIDDEN_CHANNELS + 1)*sizeof(float));
    if (!mean) return JY_MEMORY;
    float *logs = mean + n*TX_HIDDEN_CHANNELS, *duration = logs + n*TX_HIDDEN_CHANNELS;
    float *latent = NULL;
    int rc = tx_encode(model->encoder, ids, n, mean, logs, duration);
    int frames = rc ? 0 : tx_path_attention(mean, logs, duration, n, speed,
                                             1.f, .667f, 8192, &latent, NULL);
    free(mean);
    if (!frames) return rc ? JY_MEMORY : JY_TEXT;
    TxOutput out = {emit, ctx, begin, end, volume*32768.f};
    rc = tx_decode_stream(model->decoder, latent, frames, tx_emit, &out);
    free(latent);
    return rc < 0 ? JY_MEMORY : rc;
}

/* A Chinese character typically needs 2 X40 phones, 3 Sogou labels or 4
 * Tencent tokens. The frontend checks the actual cost after normalization. */
enum { XF_LIMIT = 72, SG_LIMIT = 60, TX_LIMIT = 42, MIN_TAIL = 8 };

static int digit(int c) { return c >= '0' && c <= '9'; }
static int letter(int c) { return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z'); }

static int inside_word(int a, int b) {
    if (a == 0xff0c || b == 0xff0c) return 0; /* A Chinese comma separates clauses. */
    if (a >= 0xff01 && a <= 0xff5e) a -= 0xfee0;
    if (b >= 0xff01 && b <= 0xff5e) b -= 0xfee0;
    if ((letter(a) || digit(a)) && (letter(b) || digit(b))) return 1;
    if (letter(a) && (b == '\'' || b == 0x2019 || b == '-')) return 1;
    if (letter(b) && (a == '\'' || a == 0x2019 || a == '-')) return 1;
    if (digit(a) && (b == '.' || b == ',' || b == '-' || b == '/' || b == '%' ||
                     b == 0x5143 || b == 0x5e74 || b == 0x6708 || b == 0x65e5)) return 1;
    return digit(b) && (a == '.' || a == ',' || a == '-' || a == '/' || a == '+' ||
                        a == 0xffe5 || a == 0xa5 || a == 0x5e74 || a == 0x6708);
}

/* Keep a sentence intact when it fits. Look a few characters past the window
 * so a hard cut doesn't strand a very short final phrase. Never look through
 * a newline into the next logical sentence of a batched request. */
static int span(const unsigned char *s, int limit, int *units) {
    const unsigned char *p = s;
    int total = 0;
    while (*p && total < limit + MIN_TAIL) {
        if (p != s && (*p == '\n' || *p == '\r')) break;
        int c = sg_read_scalar(&p);
        if (c < 0) return -1;
        total += c > 0xffff ? 2 : 1;
        if (c == 0x3002 || c == 0xff01 || c == 0xff1f || c == '!' ||
            c == '?' || c == '\n' || c == '\r') break;
    }
    if (total <= limit) {
        *units = total;
        return (int)(p - s);
    }

    int budget = total - MIN_TAIL;
    if (limit < 2 * MIN_TAIL || budget > limit) budget = limit;
    int length = 0, prev = 0, safe = 0, safe_units = 0, clause = 0, clause_units = 0;
    p = s;
    for (;;) {
        const unsigned char *next = p;
        int c = sg_read_scalar(&next);
        if (c <= 0) return -1;
        if (!inside_word(prev, c)) {
            safe = (int)(p - s);
            safe_units = length;
            if (length >= 12 && (prev == 0xff0c || prev == 0xff1b || prev == 0xff1a ||
                    prev == 0x3001 || prev == 0x2014 || prev == 0x3000 || prev == ',' ||
                    prev == ';' || prev == ':' || prev == ' ' || prev == '\t')) {
                clause = safe;
                clause_units = length;
            }
        }
        int width = c > 0xffff ? 2 : 1;
        if (length + width > budget) break;
        length += width;
        prev = c;
        p = next;
    }
    /* A single oversized identifier must still advance by complete scalars. */
    *units = clause ? clause_units : safe ? safe_units : length;
    return clause ? clause : safe ? safe : (int)(p - s);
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
        if (c == 0xfeff || (c >= 0xfe00 && c <= 0xfe0f) ||
            (c >= 0x200b && c <= 0x200d) || c == 0x2060) continue;
        if ((c >= 0xff21 && c <= 0xff3a) || (c >= 0xff41 && c <= 0xff5a) ||
            c == 0xff0d || c == 0xff0b || c == 0xff0e) {
            *out++ = (char)(c - 0xfee0);
        } else if ((c >= 0x1f300 && c <= 0x1faff) || (c >= 0x2600 && c <= 0x27bf) ||
                   (c >= 0x2500 && c <= 0x259f) || (c >= 0x2000 && c <= 0x200a) ||
                   c == 0x2022 || c == 0x202f || c == 0x203b || c == 0xff5e ||
                   c == 0x301c || c == '~' || c == '*' || c == '#' || c == '_') {
            if (out == source || out[-1] != ' ') *out++ = ' ';
        } else {
            while (start < p) *out++ = (char)*start++;
        }
    }
    *out = 0;
    return 0;
}

int jy_synthesize(const JyModel *m, const char *text, float speed, float volume,
                  JyPcm emit, void *ctx) {
    if (!m || !text || !*text || !emit || !(speed >= .5f && speed <= 2.f) ||
        !(volume >= 0 && volume <= 4)) return JY_INVALID;
    int limit = m->tx ? TX_LIMIT : m->weights ? SG_LIMIT : XF_LIMIT;
    int offset = 0, spoken = 0;
    while (*text) {
        int units, bytes = span((const unsigned char *)text, limit, &units);
        if (bytes <= 0 || offset > INT32_MAX-units) return JY_TEXT;
        /* One UTF-16 unit takes at most three UTF-8 bytes. */
        char source[3 * XF_LIMIT + 1], normalized[1024];
        int phones[SG_MAX_PHONES], tones[SG_MAX_PHONES], languages[SG_MAX_PHONES];
        int n;
        uint8_t *binary = NULL;
        for (;;) {
            memcpy(source, text, bytes);
            source[bytes] = 0;
            if (clean_span(source) || sg_normalize(source, normalized, sizeof(normalized)) < 0)
                return JY_TEXT;
            n = m->tx ? tx_tokens(normalized, phones, SG_MAX_PHONES)
              : m->weights ? sg_front(normalized, phones, tones, languages, SG_MAX_PHONES)
                           : xf_labels_utf8(normalized, &binary);
            if (n != JY_TEXT || units <= 1) break;
            /* Expanded numbers and spelled-out letters can fill the label
             * budget early. Reuse the same boundary policy on a shorter span. */
            bytes = span((const unsigned char *)text, units - 1, &units);
            if (bytes <= 0) return JY_TEXT;
        }
        if (n < 0) return n == JY_MEMORY ? JY_MEMORY : JY_TEXT;
        if (n > 0 && m->tx) {
            int status = tx_render(m->tx, phones, n, speed, volume, emit, ctx, offset, offset+units);
            if (status) return status;
            spoken = 1;
        } else if (n > 0 && !m->weights) {
            int status = xf_render(&m->xf, binary, n, speed, volume, emit, ctx, offset, offset+units);
            free(binary);
            if (status) return status;
            spoken = 1;
        } else if (n > 0) {
            float duration[SG_MAX_PHONES], *mel = NULL;
            float *encoded = malloc(n*256*sizeof(float));
            if (!encoded) return JY_MEMORY;
            int status = sg_encode(m->weights, phones, tones, languages, n, encoded, duration);
            int frames = status ? -1 : sg_decode(m->weights, encoded, duration, n, speed, &mel);
            free(encoded);
            if (frames <= 0) return JY_MEMORY;
            status = stream(m->weights, mel, frames, volume, emit, ctx, offset, offset+units);
            free(mel);
            if (status) return status;
            spoken = 1;
        }
        text += bytes;
        offset += units;
    }
    return spoken ? JY_OK : JY_TEXT;
}
