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

/* Limit the recurrent working set. Prefer sentence endings, then clauses.
 * Offset accounting precedes number and date expansion. */
static int span(const unsigned char *s, int *units) {
    int bytes = 0, soft = 0, soft_units = 0;
    *units = 0;
    while (s[bytes] && *units < 42) {
        const unsigned char *p = s + bytes;
        int width = *p < 128 ? 1 : *p < 194 ? 0 : *p < 224 ? 2 : *p < 240 ? 3 : *p < 245 ? 4 : 0;
        if (!width) return -1;
        for (int i = 1; i < width; ++i) if ((p[i] & 192) != 128) return -1;
        bytes += width;
        *units += width == 4 ? 2 : 1;
        int code = width == 3 ? ((p[0]&15)<<12) | ((p[1]&63)<<6) | (p[2]&63) : p[0];
        /* If the limit would cut through a word or amount, remember its start. */
        if (bytes > width && ((code >= 'A' && code <= 'Z') || (code >= 'a' && code <= 'z') ||
            (code >= '0' && code <= '9')) && p[-1] >= 128) {
            soft = bytes-width;
            soft_units = *units-1;
        }
        if (code == 0x3002 || code == 0xff01 || code == 0xff1f || code == '!' ||
            code == '?' || code == '\n') return bytes;
        if (code == 0xff0c || code == 0xff1b || (code == ',' && !(p[1] >= '0' && p[1] <= '9')) || code == ' ') {
            soft = bytes;
            soft_units = *units;
        }
    }
    if (*units >= 42 && s[bytes] && soft_units >= 12) {
        *units = soft_units;
        return soft;
    }
    return bytes;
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
    int offset = 0, spoken = 0;
    while (*text) {
        int units, bytes = span((const unsigned char *)text, &units);
        if (bytes <= 0 || offset > INT32_MAX-units) return JY_TEXT;
        char source[172], normalized[1024];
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
            if (n != -2 || units <= 1) break;
            do { --bytes; } while (bytes && (text[bytes] & 192) == 128);
            units -= (unsigned char)text[bytes] >= 240 ? 2 : 1;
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
