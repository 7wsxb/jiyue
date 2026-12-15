/* Sogou graphs 0 and 1. The offline converter supplies dequantized OIK tensors. */
#include "sg_internal.h"

enum { WIDTH = 256, MAX_HIDDEN = 256 };

/* Independent accumulators allow vectorization without fast-math. */
static float dot_product(const float *a, const float *b, int size) {
    float s0 = 0, s1 = 0, s2 = 0, s3 = 0;
    int i = 0;
    for (; i + 3 < size; i += 4) {
        s0 += a[i] * b[i];
        s1 += a[i + 1] * b[i + 1];
        s2 += a[i + 2] * b[i + 2];
        s3 += a[i + 3] * b[i + 3];
    }
    float result = (s0 + s1) + (s2 + s3);
    for (; i < size; ++i) result += a[i] * b[i];
    return result;
}

static float sigmoid(float x) {
    if (x < -80.f) return 0.f;
    return 1.f / (1.f + expf(-x));
}

void sg_gru(const float *wi, const float *wh, const float *bi, const float *bh,
            const float *x, int n, int input, int hidden, int reverse, float *out, int stride) {
    float state[MAX_HIDDEN] = {0};
    float a[3 * MAX_HIDDEN], b[3 * MAX_HIDDEN];
    if (hidden < 1 || hidden > MAX_HIDDEN || stride < hidden) return;
    for (int step = 0; step < n; ++step) {
        int t = reverse ? n - 1 - step : step;
        const float *row = x + t * input;
        for (int k = 0; k < 3 * hidden; ++k) {
            a[k] = bi[k] + dot_product(wi + k * input, row, input);
            b[k] = bh[k] + dot_product(wh + k * hidden, state, hidden);
        }
        for (int k = 0; k < hidden; ++k) {
            float r = sigmoid(a[k] + b[k]);
            float z = sigmoid(a[hidden + k] + b[hidden + k]);
            float candidate = tanhf(a[2 * hidden + k] + r * b[2 * hidden + k]);
            state[k] = candidate + z * (state[k] - candidate);
            out[t * stride + k] = state[k];
        }
    }
}

/* The input is sparse. Read just two nonzero channels per token and tap. */
static void label_conv(const float *weights, const int *phones, const int *tones,
                       int n, float *out) {
    const float *w = SG(weights, 0, 0, 0);
    const float *bias = SG(weights, 0, 0, 1);
    for (int t = 0; t < n; ++t) {
        for (int i = 0; i < WIDTH; ++i) {
            const float *filter = w + i * 235 * 5;
            float y = bias[i];
            for (int k = 0; k < 5; ++k) {
                int pos = t + k - 2;
                if (pos < 0 || pos >= n) continue;
                y += filter[phones[pos] * 5 + k] + filter[(226 + tones[pos]) * 5 + k];
            }
            out[t * WIDTH + i] = y;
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
        for (int i = 0; i < WIDTH; ++i)
            out[t * WIDTH + i] = bias[i] + dot_product(w + i * WIDTH * kernel, window,
                                                      WIDTH * kernel);
    }
}

static void batch_relu(const float *mean, const float *var, const float *gain,
                       const float *bias, float *x, int n) {
    float factor[WIDTH];
    for (int c = 0; c < WIDTH; ++c) factor[c] = gain[c] / sqrtf(var[c] + 1e-5f);
    for (int t = 0; t < n; ++t, x += WIDTH) {
        for (int c = 0; c < WIDTH; ++c) {
            float y = (x[c] - mean[c]) * factor[c] + bias[c];
            x[c] = y < 0 ? 0 : y;
        }
    }
}

static void layer_relu(const float *gain, const float *bias, float *x, int n) {
    for (int t = 0; t < n; ++t, x += WIDTH) {
        float mean = 0, variance = 0;
        for (int c = 0; c < WIDTH; ++c) mean += x[c];
        mean /= WIDTH;
        for (int c = 0; c < WIDTH; ++c) {
            x[c] -= mean;
            variance += x[c] * x[c];
        }
        float scale = 1.f / sqrtf(variance / WIDTH + 1e-5f);
        for (int c = 0; c < WIDTH; ++c) {
            float y = x[c] * scale * gain[c] + bias[c];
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
    sg_gru(SG(weights, 0, 9, 0), SG(weights, 0, 9, 1),
           SG(weights, 0, 9, 2), SG(weights, 0, 9, 3),
           a, n, WIDTH, WIDTH / 2, 0, encoded, WIDTH);
    sg_gru(SG(weights, 0, 9, 4), SG(weights, 0, 9, 5),
           SG(weights, 0, 9, 6), SG(weights, 0, 9, 7),
           a, n, WIDTH, WIDTH / 2, 1, encoded + WIDTH / 2, WIDTH);

    const float *embeddings = SG(weights, 0, 11, 0);
    const float *projection = SG(weights, 0, 12, 0);
    const float *shift = SG(weights, 1, 0, 0);
    float projected[5][WIDTH];
    int ready[5] = {0};
    for (int t = 0; t < n; ++t) {
        int id = languages[t];
        if (!ready[id]) {
            for (int c = 0; c < WIDTH; ++c)
                projected[id][c] = dot_product(embeddings + id * 64, projection + c * 64, 64);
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
        float y = out_bias[0] + dot_product(out_weight, a + t * WIDTH, WIDTH);
        log_duration[t] = y < 0 ? 0 : y;
    }
    free(a);
    return 0;
}
