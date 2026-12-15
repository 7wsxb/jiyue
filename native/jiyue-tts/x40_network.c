/* Fixed-point X40 v2.3 duration and acoustic networks for JYX1 weights. */
#include "x40_network.h"
#include "x40_tables.h"

#if __STDC_HOSTED__
#include <string.h>
#else
void *memcpy(void *, const void *, size_t);
#endif

#define W16(offset) ((const int16_t *)(m->payload + (offset)))
#define W8(offset) ((const int8_t *)(m->payload + (offset)))

int xf_model_init(XfModel *model, const uint8_t *payload, size_t bytes, int speaker_id) {
    if (!model || !payload || bytes != XF_PACKED_BYTES || ((uintptr_t)payload & 3u))
        return -1;
    uint32_t meta[2];
    memcpy(meta, payload, sizeof(meta));
    if ((speaker_id != 60020 && speaker_id != 65570 && speaker_id != 62320) ||
        meta[0] != (uint32_t)speaker_id || meta[1] != (speaker_id == 60020 ? 9u : 8u))
        return -1;
    XfModel view = {.payload = payload, .stats = (const float *)(payload + 16),
                    .cell_q = (int)meta[1]};
    memcpy(view.scales, payload + 8, sizeof(view.scales));
    for (int i = 0; i < 2; ++i)
        if (!(view.scales[i] > 0 && view.scales[i] < 1)) return -1;
    for (int i = 0; i < 50; ++i)
        if (!__builtin_isfinite(view.stats[i]) || !__builtin_isfinite(view.stats[i+50]) ||
            !(view.stats[i+50] > 0)) return -1;
    *model = view;
    return 0;
}

static inline int clip(int x, int lo, int hi) {
    return x < lo ? lo : x > hi ? hi : x;
}

static inline int sat16(int x) {
    return clip(x, -32768, 32767);
}

static inline int16_t elu(int x) {
    return x >= 0 ? (int16_t)x : xf_elu[x < -7808 ? 0 : x + 7808];
}

/* Duration MACs use wrapping 32-bit sums. Accumulate unsigned so the compiler
 * cannot assume a signed overflow is impossible on atypical labels. */
static inline int32_t dot16(const int16_t *a, const int16_t *b, int n) {
    uint32_t sum = 0;
    for (int i = 0; i < n; ++i) sum += (uint32_t)(a[i] * b[i]);
    return (int32_t)sum;
}

static inline int32_t dot_mixed(const int16_t *a, const int8_t *b, int n) {
    int32_t sum = 0;
    for (int i = 0; i < n; ++i) sum += a[i] * b[i];
    return sum;
}

/* Each of the eight byte-product lanes wraps to int16 independently before
 * the horizontal reduction. All byte-by-byte matrices have input width 128. */
static inline int32_t dot8(const int8_t *a, const int8_t *b) {
    uint16_t lanes[8] = {0};
    for (int i = 0; i < 128; i += 8)
        for (int j = 0; j < 8; ++j)
            lanes[j] += a[i + j] * b[i + j];
    int32_t sum = 0;
    for (int j = 0; j < 8; ++j) sum += (int16_t)lanes[j];
    return sum;
}

static int project(const uint8_t *binary, int features, int count, const int *indices,
                   const int16_t *table,
                   const int16_t *bias, int width, int scale, int16_t *output) {
    int32_t sum[512];
    for (int i = 0; i < width; ++i) sum[i] = bias[i] * scale;
    for (int t = 0; t < count; ++t) {
        const uint8_t *answers = binary + (indices ? (size_t)indices[t] * 1009
                                                   : (size_t)t * features);
        for (int k = 0; k < features; ++k) {
            if (!answers[k]) continue;
            if (answers[k] != 1) return -1;
            const int16_t *row = table + (t * features + k) * width;
            for (int i = 0; i < width; ++i) sum[i] += row[i];
        }
    }
    for (int i = 0; i < width; ++i) output[i] = (int16_t)(sum[i] / scale);
    return 0;
}

/* Gates are contiguous blocks [input, forget, output, candidate]. The grids
 * store Q14 and support both Q14 duration and Q7 acoustic activations. */
static inline int activate(const int16_t *table, int x, int q_in, int q_gate) {
    int index = clip((x >> (q_in - 8)) + 4096, 0, 8192);
    return table[index] >> (14 - q_gate);
}

static inline int cell_step(const int32_t *logits, int width, int16_t *cell,
                            int q_logits, int q_gate, int q_cell) {
    int i = activate(xf_sigmoid, logits[0], q_logits, q_gate);
    int f = activate(xf_sigmoid, logits[width], q_logits, q_gate);
    int o = activate(xf_sigmoid, logits[2 * width], q_logits, q_gate);
    int g = activate(xf_tanh, logits[3 * width], q_logits, q_gate);
    *cell = (int16_t)(((f * *cell) >> q_gate) + ((i * g) >> (2 * q_gate - q_cell)));
    int h = o * activate(xf_tanh, *cell, q_cell, q_gate);
    return (h + (1 << (q_gate - 1))) >> q_gate;
}

static void duration_layer(const int16_t *x, int width, const int16_t *wi,
                           const int16_t *wh, const int16_t *bias,
                           int16_t *cell, int16_t *hidden) {
    int32_t logits[1024];
    float scale = width == 512 ? 1.f / 1024 : 1.f / 16384;
    for (int j = 0; j < 1024; ++j) {
        int32_t a = (int32_t)(dot16(x, wi + j * width, width) * scale + bias[j]);
        logits[j] = (int32_t)(dot16(hidden, wh + j * 256, 256) / 16384.f + a);
    }
    for (int j = 0; j < 256; ++j)
        hidden[j] = (int16_t)cell_step(logits + j, 256, cell + j, 12, 14, 9);
}

int xf_duration(const XfModel *m, const uint8_t *binary, int nphones, int16_t *output) {
    if (!m || !m->payload || nphones < 0 || (nphones && (!binary || !output)) ||
        (size_t)nphones > SIZE_MAX / 1009) return -1;
    int16_t cell[2][256] = {{0}}, hidden[2][256] = {{0}}, x[512];
    for (int t = 0; t < nphones; ++t, binary += 1009, output += 6) {
        if (project(binary, 1009, 1, NULL, W16(XF_D0), W16(XF_D1), 512, 4, x)) return -1;
        for (int i = 0; i < 512; ++i) x[i] = elu(x[i]);
        duration_layer(x, 512, W16(XF_D4), W16(XF_D5), W16(XF_D6), cell[0], hidden[0]);
        duration_layer(hidden[0], 256, W16(XF_D7), W16(XF_D8), W16(XF_D9), cell[1], hidden[1]);
        for (int j = 0; j < 6; ++j) {
            int32_t dot = dot16(hidden[1], W16(XF_D2) + j * 256, 256);
            output[j] = (int16_t)(int32_t)((dot / 16384.f + W16(XF_D3)[j]) * .5f);
        }
    }
    return 0;
}

static void acoustic_layer(const int16_t *first, const int8_t *prev, const int8_t *wi,
                           const int8_t *wh, const int16_t *bias, int q_cell,
                           int16_t *cell, int8_t *hidden) {
    int32_t logits[512];
    for (int j = 0; j < 512; ++j) {
        float dot = first ? dot_mixed(first, wi + j * 256, 256) / 64.f
                          : dot8(prev, wi + j * 128) / 8.f;
        int a = sat16((int)(dot + bias[j]));
        float recurrent = dot8(hidden, wh + j * 128) / (first ? 4.f : 8.f);
        logits[j] = 4 * sat16((int)(recurrent + a));
    }
    for (int j = 0; j < 128; ++j)
        hidden[j] = (int8_t)clip(cell_step(logits + j, 128, cell + j, 11, 7, q_cell), -128, 127);
}

static int acoustic(const XfModel *m, const uint8_t *binary, const int *indices,
                    const float *continuous, int nframes, int16_t *output) {
    if (!m || !m->payload || nframes < 0 || (nframes && (!binary || !continuous || !output)) ||
        (size_t)nframes > SIZE_MAX / 898) return -1;
    int16_t cell[3][128] = {{0}}, previous[200] = {0}, current[200], x[256];
    int8_t hidden[3][128] = {{0}};
    while (nframes) {
        int count = nframes < 4 ? nframes : 4;
        if (project(binary, 898, count, indices, W16(XF_A0), W16(XF_A2), 256, 8, x)) return -1;
        int8_t aux[44] = {0};
        for (int j = 0; j < count * 11; ++j) {
            float value = continuous[j] * 64.f + .5f;
            if (!(continuous[j] >= 0 && value < 128)) return -1;
            aux[j] = (int8_t)value;
        }
        for (int j = 0; j < 256; ++j) {
            int32_t dot = dot_mixed(W16(XF_A1) + j * 44, aux, 44);
            x[j] = elu(sat16((int)(dot / 512.f + x[j])) * 4);
        }
        acoustic_layer(x, NULL, W8(XF_A6), W8(XF_A7), W16(XF_A8), m->cell_q, cell[0], hidden[0]);
        acoustic_layer(NULL, hidden[0], W8(XF_A9), W8(XF_A10), W16(XF_A11),
                       m->cell_q, cell[1], hidden[1]);
        acoustic_layer(NULL, hidden[1], W8(XF_A12), W8(XF_A13), W16(XF_A14),
                       m->cell_q, cell[2], hidden[2]);
        for (int j = 0; j < 200; ++j) {
            int32_t dot = dot_mixed(W16(XF_A3) + j * 128, hidden[2], 128);
            int a = sat16((int)((dot / 128.f + W16(XF_A4)[j]) * .25f));
            int32_t feedback = dot16(previous, W16(XF_A5) + j * 200, 200);
            current[j] = (int16_t)(int32_t)(feedback / 2048.f + a);
        }
        memcpy(previous, current, sizeof(previous));
        memcpy(output, current, (size_t)count * 50 * sizeof(*output));
        if (indices) indices += count;
        else binary += count * 898;
        continuous += count * 11;
        output += count * 50;
        nframes -= count;
    }
    return 0;
}

int xf_acoustic(const XfModel *m, const uint8_t *binary, const float *continuous,
                int nframes, int16_t *output) {
    return acoustic(m, binary, NULL, continuous, nframes, output);
}

int xf_acoustic_indexed(const XfModel *m, const uint8_t *phone_rows, int nphones,
                        const int *indices, const float *continuous, int nframes, int16_t *output) {
    if (nphones < 0 || (size_t)nphones > SIZE_MAX / 1009 || (nframes && !indices) ||
        (size_t)nframes > SIZE_MAX / 898) return -1;
    for (int t = 0; t < nframes; ++t)
        if (indices[t] < 0 || indices[t] >= nphones) return -1;
    return acoustic(m, phone_rows, indices, continuous, nframes, output);
}
