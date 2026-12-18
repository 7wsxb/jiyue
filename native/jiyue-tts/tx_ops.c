/* VoiceAI custom layers and the bridge from encdp to flowdec.
 * See voiceai_graph.py for the corresponding NumPy reference. */
#include "tx_ops.h"
#include "tx_model.h"
#include <stddef.h>
#include <stdint.h>
#if __STDC_HOSTED__
#include <math.h>
#include <stdlib.h>
#include <string.h>
#else
void *malloc(size_t);
void free(void *);
void *memcpy(void *, const void *, size_t);
void *memset(void *, int, size_t);
double exp(double);
double ceil(double);
float cosf(float);
float sinf(float);
float sqrtf(float);
float logf(float);
float expf(float);
#endif

/* NCNN shape arguments are signed ints, also check byte counts on 32-bit. */
#define TX_MAX_ELEMS (SIZE_MAX / sizeof(float) < INT32_MAX ? SIZE_MAX / sizeof(float) : INT32_MAX)

int tx_flip(const float *x, float *out, const int *shape, int rank,
            const int *axes, int axis_count) {
    if (!x || !out || !shape || rank < 1 || rank > 4 ||
        axis_count < 0 || (axis_count && !axes)) return 0;
    unsigned reverse = 0;
    for (int i = 0; i < axis_count; ++i) {
        int axis = axes[i];
        if (axis < -rank || axis >= rank) return 0;
        reverse |= 1u << (axis < 0 ? axis + rank : axis);
    }
    size_t total = 1;
    for (int i = 0; i < rank; ++i) {
        if (shape[i] <= 0 || total > TX_MAX_ELEMS / (size_t)shape[i]) return 0;
        total *= shape[i];
    }
    /* Both graph variants reverse axis 0. Copy contiguous runs at once. */
    size_t run = 1;
    while (rank && !(reverse & (1u << (rank - 1)))) run *= shape[--rank];
    for (size_t i = 0; i < total / run; ++i) {
        size_t index = i, src = 0, stride = run;
        for (int a = rank - 1; a >= 0; --a) {
            size_t pos = index % shape[a];
            index /= shape[a];
            if (reverse & (1u << a)) pos = shape[a] - 1 - pos;
            src += pos * stride;
            stride *= shape[a];
        }
        size_t dst = i * run;
        if (x != out) {
            memcpy(out + dst, x + src, run * sizeof(float));
        } else if (src < dst) {
            for (size_t j = 0; j < run; ++j) {
                float tmp = out[dst + j];
                out[dst + j] = out[src + j];
                out[src + j] = tmp;
            }
        }
    }
    return 1;
}

int tx_relative_embeddings(const float *x, float *out, int batch, int n, int inverse) {
    if (!x || !out || x == out || batch <= 0 || n <= 0 ||
        (inverse != 0 && inverse != 1) ||
        (size_t)batch > TX_MAX_ELEMS / (size_t)n / (size_t)(n > 9 ? n : 9)) return 0;
    size_t cols = inverse ? 9 : n;
    memset(out, 0, batch * (size_t)n * cols * sizeof(float));
    for (int b = 0; b < batch; ++b) {
        for (int i = 0; i < n; ++i) {
            size_t row = (size_t)b * n + i;
            for (int j = i < 4 ? 0 : i - 4; j < n && j <= i + 4; ++j) {
                size_t rel = row * 9 + (j - i + 4), abs = row * n + j;
                if (inverse) out[rel] = x[abs];
                else out[abs] = x[rel];
            }
        }
    }
    return 1;
}

/* libliteavsdk_voiceai.so arm64 25be9fd3, 0x6737e4..0x673c0c. The
 * duration spline uses separate, rounded float operations throughout.
 * In particular, scaling precedes max subtraction, and the sums are serial. */
#if defined(__clang__)
#pragma clang fp contract(off)
#endif
static void knots(const float *logits, float *out) {
    float scores[10], sum = 0, cumulative = 0;
    /* 1/sqrt(192), also used by the 96-channel speech model. */
    for (int j = 0; j < 10; ++j) scores[j] = logits[j] * 0.07216878235340118f;
    float peak = scores[0];
    for (int j = 1; j < 10; ++j) if (scores[j] > peak) peak = scores[j];
    for (int j = 0; j < 10; ++j) {
        scores[j] = expf(scores[j] - peak);
        sum += scores[j];
    }
    out[0] = -5;
    for (int j = 0; j < 9; ++j) {
        cumulative += (scores[j] / sum) * .99f + .001f;
        out[j + 1] = cumulative * 10.f - 5.f;
    }
    out[10] = 5;
}

static float slope(const float *params, int k) {
    float v = k == 0 || k == 10 ? .5397424697875977f : params[19 + k];
    float softplus = v > 0 ? v + logf(1.f + expf(-v)) : logf(1.f + expf(v));
    return softplus + .001f;
}

int tx_inverse_spline(const float *params, const float *values, float *out, int n) {
    if (!params || !values || !out || n <= 0 || (size_t)n > TX_MAX_ELEMS / 29) return 0;
    for (int i = 0; i < n; ++i, params += 29) {
        float y = values[i];
        if (!__builtin_isfinite(y)) return 0;
        for (int j = 0; j < 29; ++j) if (!__builtin_isfinite(params[j])) return 0;
        if (y < -5 || y > 5) {
            out[i] = y;
            continue;
        }
        float xk[11], yk[11];
        knots(params, xk);
        knots(params + 10, yk);
        int k = 0;
        while (k < 9 && y >= yk[k + 1]) ++k;
        float width = xk[k + 1] - xk[k], height = yk[k + 1] - yk[k];
        float delta = height / width, dy = y - yk[k];
        float d0 = slope(params, k), d1 = slope(params, k + 1);
        float term = dy * ((d0 + d1) - (delta + delta));
        float a = height * (delta - d0) + term;
        float b = height * d0 - term, c = dy * -delta;
        float disc = b * b + c * (-4.f * a);
        float t = (c + c) / (-b - sqrtf(disc > 0 ? disc : 0.f));
        out[i] = xk[k] + width * t;
        if (!__builtin_isfinite(out[i])) return 0;
    }
    return 1;
}

static float uniform(uint64_t *state) {
    uint64_t z = (*state += UINT64_C(0x9E3779B97F4A7C15));
    z = (z ^ (z >> 30)) * UINT64_C(0xBF58476D1CE4E5B9);
    z = (z ^ (z >> 27)) * UINT64_C(0x94D049BB133111EB);
    return (float)(z ^ (z >> 31)) * 0x1p-64f;
}

static float normal(uint64_t *state, float *second) {
    float u = uniform(state);
    float radius = sqrtf(-2 * logf(u < 1e-7f ? 1e-7f : u));
    float angle = uniform(state) * 6.283185307179586f;
    if (second) *second = radius * sinf(angle);
    return radius * cosf(angle);
}

int tx_encoder_noise(float *out, int n, float noise_w) {
    if (!out || n <= 0 || (size_t)n > TX_MAX_ELEMS / 2 ||
        !__builtin_isfinite(noise_w) || noise_w < 0) return 0;
    if (noise_w == 0) {
        memset(out, 0, 2 * (size_t)n * sizeof(float));
        return 1;
    }
    uint64_t state = 1234;
    for (int i = 0; i < n; ++i) {
        float second;
        out[2 * i] = normal(&state, &second) * noise_w;
        out[2 * i + 1] = second * noise_w;
        if (!__builtin_isfinite(out[2 * i]) || !__builtin_isfinite(out[2 * i + 1])) return 0;
    }
    return 1;
}

int tx_path_attention(const float *mean, const float *log_scale, const float *log_duration,
                      int n, float speed, float length_scale, float noise_scale,
                      int max_frames, float **latent, int *durations, int channels) {
    if (!latent) return 0;
    *latent = NULL;
    if (n <= 0 || n > max_frames || (channels != TX_CHANNELS_16K && channels != TX_CHANNELS_22K)
            || (size_t)n > TX_MAX_ELEMS / channels) return 0;
    int *d = durations ? durations : malloc((size_t)n * sizeof(int));
    if (!d) return 0;
    int frames = tx_frame_counts(log_duration, n, speed, length_scale, max_frames, d)
            ? tx_path_frames(mean, log_scale, d, n, noise_scale, max_frames, latent, channels) : 0;
    if (!durations) free(d);
    return frames;
}

int tx_frame_counts(const float *log_duration, int n, float speed, float length_scale,
                    int max_frames, int *d) {
    if (!log_duration || !d || n <= 0 || n > max_frames ||
        !__builtin_isfinite(speed) || speed <= 0 ||
        !__builtin_isfinite(length_scale) || length_scale <= 0) return 0;
    float effective_speed = speed * (1.0f / length_scale);
    if (!__builtin_isfinite(effective_speed) || effective_speed <= 0) return 0;
    /* 0x67138c..0x671414 multiplies by a double reciprocal before rounding. */
    double factor = 1.0 / effective_speed;
    int frames = 0;
    for (int i = 0; i < n; ++i) {
        if (!__builtin_isfinite(log_duration[i])) return 0;
        double count = ceil(exp((double)log_duration[i]) * factor);
        if (count < 1) count = 1;
        if (!(count <= max_frames - frames)) return 0;
        d[i] = (int)count;
        frames += d[i];
    }
    return frames;
}

int tx_path_frames(const float *mean, const float *log_scale, const int *d,
                   int n, float noise_scale, int max_frames, float **latent, int channels) {
    if (!latent) return 0;
    *latent = NULL;
    if (!mean || !log_scale || !d || n <= 0 || n > max_frames ||
        (channels != TX_CHANNELS_16K && channels != TX_CHANNELS_22K) ||
        (size_t)n > TX_MAX_ELEMS / channels ||
        !__builtin_isfinite(noise_scale) || noise_scale < 0) return 0;
    int frames = 0;
    for (int i = 0; i < n; ++i) {
        if (d[i] < 1 || d[i] > max_frames - frames) return 0;
        frames += d[i];
    }
    if ((size_t)frames > TX_MAX_ELEMS / channels) return 0;
    float *out = malloc((size_t)frames * channels * sizeof(float));
    if (!out) return 0;
    uint64_t state = 1234;
    int frame = 0;
    for (int i = 0; i < n; ++i) {
        float sigma[TX_CHANNELS_22K];
        for (int c = 0; c < channels; ++c) {
            int idx = c * n + i;
            float scale = log_scale[idx];
            if (!__builtin_isfinite(mean[idx]) || !__builtin_isfinite(scale)) goto fail;
            if (noise_scale) sigma[c] = expf(scale < -10 ? -10 : scale > 10 ? 10 : scale);
        }
        /* Sample frame-major, store channel-major for the decoder graph. */
        for (int j = 0; j < d[i]; ++j, ++frame) {
            for (int c = 0; c < channels; ++c) {
                float value = mean[c * n + i];
                if (noise_scale) value += noise_scale * (normal(&state, NULL) * sigma[c]);
                if (!__builtin_isfinite(value)) goto fail;
                out[c * frames + frame] = value;
            }
        }
    }
    *latent = out;
    return frames;

fail:
    free(out);
    return 0;
}
