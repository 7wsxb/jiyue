/* Sogou graphs 0 and 1. The offline converter supplies dequantized OIK tensors. */
#include "sg_internal.h"

/* Keep frame inputs reproducible before each int8 requantization. */
#if defined(__clang__)
#pragma clang fp contract(off)
#elif defined(__GNUC__)
#pragma GCC optimize ("fp-contract=off")
#endif

enum { WIDTH = 256 };

/* Accumulate in channel/tap order. Interleave independent output channels
 * rather than splitting a dot product, which changes the last few bits. */
void sg_linear(const float *x, int in, float *y, int out, const float *bias, const float *w) {
    int i = 0;
    for (; i + 3 < out; i += 4, w += 4 * in) {
        float a = 0, b = 0, c = 0, d = 0;
        for (int j = 0; j < in; ++j) {
            a = sg_mac(w[j], x[j], a);
            b = sg_mac(w[in+j], x[j], b);
            c = sg_mac(w[2*in+j], x[j], c);
            d = sg_mac(w[3*in+j], x[j], d);
        }
        y[i] = a;
        y[i+1] = b;
        y[i+2] = c;
        y[i+3] = d;
    }
    for (; i < out; ++i, w += in) {
        float sum = 0;
        for (int j = 0; j < in; ++j) sum = sg_mac(w[j], x[j], sum);
        y[i] = sum;
    }
    if (bias) for (i = 0; i < out; ++i) y[i] += bias[i];
}

/* evalite_sgemv 0xcffe4 through 0xd0060 uses four NEON accumulators.
 * The recurrent width is 128, always an exact multiple of 16. */
static float recurrent_dot(const float *w, const float *state) {
    float v[16] = {0};
    for (int j = 0; j < WIDTH / 2; j += 16)
        for (int i = 0; i < 16; ++i)
            v[i] = sg_mac(w[j+i], state[j+i], v[i]);
    for (int i = 0; i < 4; ++i) v[i] = (v[i] + v[4+i]) + (v[8+i] + v[12+i]);
    return v[0] + v[1] + v[2] + v[3];
}

/* The ARM64 DurIAN kernels at 0x23fb30 and 0x2406d8 evaluate exp(-abs(x))
 * with an IEEE-754 exponent and a polynomial on the normalized mantissa.
 * Rounding each instruction matters before the decoder requantizes state. */
static float exp_neg_abs(float x) {
    float scaled = 1065353216.f - (x < 0 ? -x : x) * 12102203.f;
    uint32_t bits = scaled > 0 ? (uint32_t)scaled : 0;
    uint32_t m = (bits & 0x7fffffu) | 0x3f800000u, e = bits & 0x7f800000u;
    float t, power;
    __builtin_memcpy(&t, &m, sizeof(t));
    __builtin_memcpy(&power, &e, sizeof(power));
    float p = .01355574746f * t - .00219061994f;
    p = ((p * t + .16661714017f) * t + .31214672327f) * t + .50987100601f;
    return p * power;
}

float sg_sigmoid(float x) {
    float e = exp_neg_abs(x);
    return (x > 0 ? 1.f : e) / (1.f + e);
}

void sg_gru_step(const float *a, const float *b, const float *bias,
                 int hidden, float *state, float *out) {
    for (int k = 0; k < hidden; ++k) {
        int u = hidden + k, h = 2*hidden + k;
        float r = sg_sigmoid(a[k] + b[k] + bias[k]);
        float z = sg_sigmoid(a[u] + b[u] + bias[u]);
        float x = a[h] + r * (b[h] + bias[h]);
        float e = exp_neg_abs(x);
        float magnitude = 2.f / (1.f + e * e);
        float candidate = x > 0 ? magnitude - 1.f : 1.f - magnitude;
        out[k] = state[k] = (candidate - z * candidate) + z * state[k];
    }
}

static void encoder_gru(const float *wi, const float *wh, const float *bi, const float *bh,
                        const float *x, int n, int reverse, float *out) {
    enum { HIDDEN = WIDTH / 2 };
    float state[HIDDEN] = {0};
    float a[3 * HIDDEN], b[3 * HIDDEN];
    for (int step = 0; step < n; ++step) {
        int t = reverse ? n - 1 - step : step;
        const float *row = x + t * WIDTH;
        sg_linear(row, WIDTH, a, 3 * HIDDEN, bi, wi);
        for (int k = 0; k < 3 * HIDDEN; ++k)
            b[k] = recurrent_dot(wh + k * HIDDEN, state);
        sg_gru_step(a, b, bh, HIDDEN, state, out + t * WIDTH);
    }
}

/* The input is sparse. Read just two nonzero channels per token and tap. */
static void label_conv(const float *weights, const int *phones, const int *tones,
                       int n, float *out) {
    const float *w = SG(weights, 0, 0, 0);
    const float *bias = SG(weights, 0, 0, 1);
    for (int t = 0; t < n; ++t) {
        /* Sort the ten or fewer nonzero inputs by flattened OIK offset. */
        int indices[10], size = 0;
        for (int k = 0; k < 5; ++k) {
            int pos = t + k - 2;
            if (pos < 0 || pos >= n) continue;
            indices[size++] = phones[pos]*5 + k;
            indices[size++] = (226 + tones[pos])*5 + k;
        }
        for (int j = 1; j < size; ++j) {
            int index = indices[j], p = j;
            while (p && indices[p-1] > index) {
                indices[p] = indices[p-1];
                --p;
            }
            indices[p] = index;
        }
        for (int i = 0; i < WIDTH; ++i) {
            const float *filter = w + i * 235 * 5;
            float y = 0;
            for (int j = 0; j < size; ++j) y += filter[indices[j]];
            out[t * WIDTH + i] = y + bias[i];
        }
    }
}

static void conv(const float *w, const float *bias, const float *x,
                 int n, int kernel, float *out) {
    float window[WIDTH * 5];
    for (int t = 0; t < n; ++t) {
        for (int k = 0; k < kernel; ++k) {
            int pos = t + k - kernel / 2;
            for (int c = 0; c < WIDTH; ++c)
                window[c * kernel + k] = pos >= 0 && pos < n ? x[pos * WIDTH + c] : 0;
        }
        sg_linear(window, WIDTH * kernel, out + t * WIDTH, WIDTH, bias, w);
    }
}

static void batch_relu(const float *mean, const float *var, const float *gain,
                       const float *bias, float *x, int n) {
    float factor[WIDTH], offset[WIDTH];
    for (int c = 0; c < WIDTH; ++c) {
        factor[c] = gain[c] / sqrtf(var[c] + 1e-5f);
        offset[c] = bias[c] - mean[c] * factor[c];
    }
    for (int t = 0; t < n; ++t, x += WIDTH) {
        for (int c = 0; c < WIDTH; ++c) {
            float y = x[c] * factor[c] + offset[c];
            x[c] = y < 0 ? 0 : y;
        }
    }
}

static void layer_relu(const float *gain, const float *bias, float *x, int n) {
    /* LayerNorm at 0x258a5c only rounds back to float after the affine step. */
    for (int t = 0; t < n; ++t, x += WIDTH) {
        double mean = 0, variance = 0;
        for (int c = 0; c < WIDTH; ++c) mean += x[c];
        mean /= WIDTH;
        for (int c = 0; c < WIDTH; ++c) {
            double centered = x[c] - mean;
            variance += centered * centered;
        }
        double deviation = sqrt(variance / WIDTH + 1e-5f);
        for (int c = 0; c < WIDTH; ++c) {
            float y = (float)((x[c] - mean) * gain[c] / deviation + bias[c]);
            x[c] = y < 0 ? 0 : y;
        }
    }
}

int sg_encode(const float *weights, const int *phones, const int *tones, const int *languages,
              int n, float *encoded, float *log_duration) {
    if (!weights || !phones || !tones || !languages || !encoded || !log_duration ||
        n <= 0 || n > 0x7fffffff / (2 * WIDTH * (int)sizeof(float))) return -1;
    for (int t = 0; t < n; ++t)
        if ((unsigned)phones[t] >= 226 || (unsigned)tones[t] >= 9 ||
            (unsigned)languages[t] >= 5) return -1;
    float *a = malloc(2 * n * WIDTH * sizeof(float));
    if (!a) return -2;
    float *b = a + n * WIDTH;

    label_conv(weights, phones, tones, n, a);
    batch_relu(SG(weights, 0, 1, 0), SG(weights, 0, 1, 1),
               SG(weights, 0, 1, 2), SG(weights, 0, 1, 3), a, n);
    conv(SG(weights, 0, 3, 0), SG(weights, 0, 3, 1), a, n, 5, b);
    batch_relu(SG(weights, 0, 4, 0), SG(weights, 0, 4, 1),
               SG(weights, 0, 4, 2), SG(weights, 0, 4, 3), b, n);
    conv(SG(weights, 0, 6, 0), SG(weights, 0, 6, 1), b, n, 5, a);
    batch_relu(SG(weights, 0, 7, 0), SG(weights, 0, 7, 1),
               SG(weights, 0, 7, 2), SG(weights, 0, 7, 3), a, n);
    encoder_gru(SG(weights, 0, 9, 0), SG(weights, 0, 9, 1),
                SG(weights, 0, 9, 2), SG(weights, 0, 9, 3), a, n, 0, encoded);
    encoder_gru(SG(weights, 0, 9, 4), SG(weights, 0, 9, 5),
                SG(weights, 0, 9, 6), SG(weights, 0, 9, 7), a, n, 1, encoded + WIDTH / 2);

    const float *embeddings = SG(weights, 0, 11, 0);
    const float *projection = SG(weights, 0, 12, 0);
    const float *shift = SG(weights, 1, 0, 0);
    float projected[5][WIDTH];
    int ready[5] = {0};
    for (int t = 0; t < n; ++t) {
        int id = languages[t];
        if (!ready[id]) {
            sg_linear(embeddings + id * 64, 64, projected[id], WIDTH, NULL, projection);
            ready[id] = 1;
        }
        for (int c = 0; c < WIDTH; ++c) {
            int pos = t * WIDTH + c;
            encoded[pos] += projected[id][c];
            a[pos] = encoded[pos] + shift[c];
        }
    }
    conv(SG(weights, 1, 1, 0), SG(weights, 1, 1, 1), a, n, 3, b);
    layer_relu(SG(weights, 1, 2, 0), SG(weights, 1, 2, 1), b, n);
    conv(SG(weights, 1, 4, 0), SG(weights, 1, 4, 1), b, n, 3, a);
    layer_relu(SG(weights, 1, 5, 0), SG(weights, 1, 5, 1), a, n);
    const float *out_bias = SG(weights, 1, 7, 0);
    const float *out_weight = SG(weights, 1, 7, 1);
    for (int t = 0; t < n; ++t) {
        float y;
        sg_linear(a + t * WIDTH, WIDTH, &y, 1, out_bias, out_weight);
        log_duration[t] = y < 0 ? 0 : y;
    }
    free(a);
    return 0;
}
